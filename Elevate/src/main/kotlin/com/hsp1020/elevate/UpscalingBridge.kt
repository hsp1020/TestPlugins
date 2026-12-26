package com.hsp1020.elevate

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.Debug
import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.VideoFrameProcessor
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultVideoFrameProcessor
import androidx.media3.effect.SingleInputVideoGraph
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.PlaybackVideoGraphWrapper
import androidx.media3.exoplayer.video.VideoFrameReleaseControl
import androidx.media3.exoplayer.video.VideoSink
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Explicit factory avoids the host's Class.forName lookup into a child .cs3.
 * Only the stock MediaCodec renderer's uninitialized sink is patched. */
@OptIn(UnstableApi::class)
internal class UpscalingBridge(
    private val hostContext: Context,
    private val resources: Resources,
    private val assets: UpscalingAssets,
    private val player: ExoPlayer,
    choice: UpscalingChoice,
    display: UpscalingSize,
    private val onInputSizeChanged: (UpscalingSize) -> Unit,
    private val onStatusChanged: () -> Unit,
    private val onStall: (String) -> Unit,
) {
    companion object {
        const val VERSION = "1.11.1"
        private const val TAG = "ElevateUpscaling"

        fun supportedRuntime(): Boolean = runCatching {
            MediaLibraryInfo::class.java.getField("VERSION").get(null) == VERSION
        }.getOrDefault(false)

        fun ownFailure(error: Throwable): Boolean {
            val playback = error as? PlaybackException
            return playback?.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
                playback?.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
                unsupportedFailureReason(error) != null
        }

        fun unsupportedFailureReason(error: Throwable): String? =
            generateSequence(error) { cause -> cause.cause?.takeUnless { it === cause } }
                .take(12).filterIsInstance<UnsupportedVideo>().firstOrNull()?.reason

        private fun unsupported(format: Format): Boolean {
            val codec = format.codecs.orEmpty().lowercase()
            return format.drmInitData != null ||
                format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
                listOf("dvhe", "dvh1", "dvav", "dva1", "dav1").any { codec.startsWith(it) } ||
                ColorInfo.isTransferHdr(format.colorInfo) ||
                (format.colorInfo?.lumaBitdepth ?: Format.NO_VALUE) > 8
        }

        // Only initialize resources owned by the plugin loader. Never mutate a
        // host's R class or install a dex into its class loader.
        private fun bindSymbols(resources: Resources): Boolean {
            return runCatching {
                val raw = Class.forName("androidx.media3.effect.R\$raw", false, UpscalingBridge::class.java.classLoader)
                require(raw.classLoader === UpscalingBridge::class.java.classLoader)
                val fields = raw.fields.filter { it.type == Int::class.javaPrimitiveType &&
                    java.lang.reflect.Modifier.isStatic(it.modifiers) }
                require(fields.size == 19)
                val ids = fields.map { field ->
                    field to resources.getIdentifier(field.name, "raw", "com.example").also { require(it != 0) }
                }
                ids.forEach { (field, id) -> field.setInt(null, id) }
                Log.i(TAG, "RESOURCES_OK count=${ids.size}")
                true
            }.getOrElse { Log.w(TAG, "Effect resource binding failed", it); false }
        }
    }

    private class UnsupportedVideo(val reason: String) : IllegalStateException(reason)
    private val requested = AtomicReference(choice)
    private val outputSize = AtomicReference(display)
    private val state = AtomicReference("Preparing")
    val status: String get() = state.get()
    private val live = AtomicBoolean(true)
    private val installed = AtomicBoolean(false)
    private val anyFrameProcessed = AtomicBoolean(false)
    private val appHandler = Handler(player.applicationLooper)
    private val startupWatchdog = Runnable {
        if (live.get() && installed.get() && !anyFrameProcessed.get()) {
            val reason = "Upscaling first frame initialization timeout"
            Log.e(TAG, reason)
            onStall(reason)
        }
    }
    val attached: Boolean get() = installed.get()
    private val pending = AtomicBoolean(false)
    private var renderer: MediaCodecVideoRenderer? = null
    private var selectedInput: UpscalingSize? = null
    private var lastDecodedInput: UpscalingSize? = null
    private var lastChoice: UpscalingChoice? = null
    private var lastTarget: UpscalingSize? = null
    private var firstFrameSeen = false
    @Volatile private var effectGeneration = 0L
    private data class OutputSeries(val generation: Long, val choice: UpscalingChoice, val firstPtsUs: Long, val ready: Boolean)
    private fun benchmarkReady(status: String): Boolean =
        status == "Active" || status == "No upscale needed" || status == "Disabled for this video"
    private val outputSeries = AtomicReference<OutputSeries?>(null)
    private val capture = UpscalingFrameCapture(hostContext) {
        if (live.get()) onStatusChanged()
    }
    private val captureEpoch = AtomicLong()
    private val benchmark = UpscalingBenchmark(player, appHandler, ::change, capture,
        changed = { if (live.get()) onStatusChanged() },
        notice = { android.widget.Toast.makeText(hostContext, it, android.widget.Toast.LENGTH_LONG).show() },
        onCaptureRead = { captureEpoch.incrementAndGet() }, context = hostContext)

    val benchmarkRunning: Boolean get() = benchmark.running
    val benchmarkStatus: String get() = benchmark.status
    fun startBenchmark(optimized: Boolean): Boolean =
        live.get() && installed.get() && benchmarkReady(state.get()) && benchmark.start(optimized, requested.get())
    fun startQuickSrNetBenchmark(): Boolean =
        live.get() && installed.get() && benchmarkReady(state.get()) && benchmark.startQuickSrNet(requested.get())
    fun cancelBenchmark(reason: String) { benchmark.cancel(reason) }
    val capturedPtsUs: Long? get() = capture.lastPtsUs
    val capturedPositionMs: Long? get() = capture.lastPositionMs
    val captureBusy: Boolean get() = capture.busy
    val actualChoice: UpscalingChoice? get() = outputSeries.get()?.takeIf { it.generation == effectGeneration }?.choice

    fun requestCapture(samePts: Boolean): Boolean {
        if (benchmark.running) return false
        val series = outputSeries.get()?.takeIf { it.generation == effectGeneration } ?: return false
        if (!live.get() || !installed.get() || !series.ready || !benchmarkReady(state.get())) return false
        // Display-only approximation for finding the frame again. Exact matching
        // continues to use the signed GL presentation timestamp.
        val positionMs = if (android.os.Looper.myLooper() == player.applicationLooper)
            player.currentPosition.takeIf { it >= 0 } else null
        return capture.request(series.generation, requested.get(), samePts, positionMs)
    }
    private val acceptedInputs = AtomicLong()
    private val refusedAttempts = AtomicLong()
    private data class DecoderSample(
        val series: OutputSeries, val captureEpoch: Long, val counters: Any, val dropped: Int, val skipped: Int,
        val droppedInput: Int, val rendered: Int, val accepted: Long, val refused: Long,
        val outputs: Long, val timeNs: Long, val ptsUs: Long,
    )
    // Application looper only. Counter deltas are never reused across decoder resets.
    private var previousDecoderSample: DecoderSample? = null
    private var memorySampledSeries: OutputSeries? = null

    private fun reportPlayback(series: OutputSeries, outputs: Long, ptsUs: Long) {
        val generation = series.generation
        val choice = series.choice
        val epoch = captureEpoch.get()
        val now = System.nanoTime()
        val accepted = acceptedInputs.get()
        val refused = refusedAttempts.get()
        appHandler.post {
            if (!live.get() || generation != effectGeneration || outputSeries.get() !== series) return@post
            try {
                val counters = player.videoDecoderCounters ?: return@post
                counters.ensureUpdated()
                val sample = DecoderSample(series, epoch, counters, counters.droppedBufferCount,
                    counters.skippedOutputBufferCount, counters.droppedInputBufferCount, counters.renderedOutputBufferCount,
                    accepted, refused, outputs, now, ptsUs)
                val prev = previousDecoderSample
                previousDecoderSample = sample
                // Warmed, once per real output series, on the application thread.
                // No PSS scan, GPU synchronization, or per-frame diagnostic.
                if (outputs >= 120 && !capture.busy && memorySampledSeries !== series) {
                    memorySampledSeries = series
                    val runtime = Runtime.getRuntime()
                    Log.i(TAG, "MEMORY_PERF generation=$generation method=${choice.method} mode=${choice.mode} quality=${choice.quality} variant=${choice.variant}" +
                        " javaUsedBytes=${runtime.totalMemory()-runtime.freeMemory()} javaCommittedBytes=${runtime.totalMemory()} nativeHeapAllocatedBytes=${Debug.getNativeHeapAllocatedSize()} scope=process")
                }
                if (capture.busy || captureEpoch.get() != epoch || prev == null || prev.series !== series || prev.captureEpoch != epoch || prev.counters !== counters ||
                    sample.dropped < prev.dropped || sample.skipped < prev.skipped ||
                    sample.droppedInput < prev.droppedInput || sample.rendered < prev.rendered ||
                    outputs <= prev.outputs || now <= prev.timeNs) return@post
                val elapsed = (now-prev.timeNs)/1e9
                Log.i(TAG, "PLAYBACK_PERF generation=$generation method=${choice.method} mode=${choice.mode} quality=${choice.quality} variant=${choice.variant}" +
                    " sourceFps=${player.videoFormat?.frameRate?.takeIf { it > 0f } ?: "unknown"} speed=${player.playbackParameters.speed} playing=${player.isPlaying} state=${player.playbackState} outputs=${outputs-prev.outputs} wallSec=$elapsed" +
                    " outputFps=${(outputs-prev.outputs)/elapsed} ptsSpanUs=${ptsUs-prev.ptsUs}" +
                    " accepted=${accepted-prev.accepted} refusedAttempts=${refused-prev.refused}" +
                    " decoderDropped=${sample.dropped-prev.dropped} decoderSkipped=${sample.skipped-prev.skipped}" +
                    " decoderDroppedInput=${sample.droppedInput-prev.droppedInput} decoderRendered=${sample.rendered-prev.rendered}" +
                    " decoderDropCounterPct=${100.0*(sample.dropped-prev.dropped)/maxOf(1, sample.dropped-prev.dropped+sample.rendered-prev.rendered)}" +
                    " ptsOutputFps=${if (ptsUs>prev.ptsUs) (outputs-prev.outputs)*1e6/(ptsUs-prev.ptsUs) else -1.0}" +
                    " maxConsecutiveDropped=${counters.maxConsecutiveDroppedBufferCount}")
            } catch (failure: Exception) {
                Log.w(TAG, "PLAYBACK_PERF_UNAVAILABLE ${failure.javaClass.simpleName}")
            } catch (failure: LinkageError) {
                Log.w(TAG, "PLAYBACK_PERF_UNAVAILABLE ${failure.javaClass.simpleName}")
            }
        }
    }

    private var loggedInputAttempt = false
    private var loggedInputAccepted = false
    private val looper = player.playbackLooper
    private val handler = Handler(looper)

    private fun updateStatus(value: String) {
        if (state.getAndSet(value) != value) {
            Log.i(TAG, "STATUS $value")
            appHandler.post { if (live.get()) onStatusChanged() }
        }
    }

    fun install(): Boolean {
        Log.i(TAG, "INSTALL_START method=${requested.get().method} mode=${requested.get().mode} quality=${requested.get().quality} variant=${requested.get().variant} display=${outputSize.get()} runtime=${MediaLibraryInfo::class.java.getField("VERSION").get(null)}")
        fun skip(reason: String): Boolean {
            updateStatus(reason)
            Log.w(TAG, "INSTALL_SKIP reason=$reason")
            return false
        }
        if (!supportedRuntime()) return skip("Unsupported Media3 version")
        val parameters = player.trackSelectionParameters as? DefaultTrackSelector.Parameters
        // Unknown selector configurations are not safe for changing the video sink.
        if (parameters == null) return skip("Unsupported track selector")
        if (parameters.tunnelingEnabled) return skip("Unavailable with tunneling")
        if (player.currentMediaItem?.localConfiguration?.drmConfiguration != null) {
            return skip("Protected video")
        }
        val hw = (0 until player.rendererCount).map { player.getRenderer(it) }
            .firstOrNull { it.javaClass == MediaCodecVideoRenderer::class.java } as? MediaCodecVideoRenderer
            ?: return skip("Hardware renderer unavailable")
        Log.i(TAG, "RENDERER_OK ${hw.javaClass.name}")
        if (!bindSymbols(resources)) return skip("Effect resources unavailable")
        val sink = MediaCodecVideoRenderer::class.java.getDeclaredField("videoSink").apply { isAccessible = true }
        val timing = MediaCodecVideoRenderer::class.java.getDeclaredField("videoFrameReleaseControl").apply { isAccessible = true }
        val owned = MediaCodecVideoRenderer::class.java.getDeclaredField("ownsVideoSink").apply { isAccessible = true }
        val videoEffects = MediaCodecVideoRenderer::class.java.getDeclaredField("videoEffects").apply { isAccessible = true }
        val initialized = MediaCodecVideoRenderer::class.java.getDeclaredField("hasSetVideoSink").apply { isAccessible = true }
        Log.i(TAG, "REFLECTION_OK")
        val clock = player.clock
        player.createMessage { _, _ ->
            var graph: PlaybackVideoGraphWrapper? = null
            var proxy: VideoSink? = null
            var processingExecutor: ThreadPoolExecutor? = null
            try {
                if (!live.get() || hw.state != Renderer.STATE_DISABLED || sink.get(hw) != null ||
                    !owned.getBoolean(hw) || initialized.getBoolean(hw) || videoEffects.get(hw) != null) {
                    val reason = "ATTACH_SKIP rendererState=${hw.state} existingSink=${sink.get(hw) != null} owned=${owned.getBoolean(hw)} initialized=${initialized.getBoolean(hw)} effects=${videoEffects.get(hw) != null}"
                    Log.w(TAG, reason)
                    updateStatus(reason)
                    return@createMessage
                }
                val resourceContext = object : ContextWrapper(hostContext) {
                    override fun getResources(): Resources = this@UpscalingBridge.resources
                    override fun getAssets() = this@UpscalingBridge.resources.assets
                    override fun getApplicationContext(): Context = this
                }
                val scopedFactory = VideoFrameProcessor.Factory { _, debug, color, auto, executor, listener ->
                    Log.i(TAG, "Creating Media3 frame processor")
                    // Media3 submits GL work as Futures and catches Exception, but a LinkageError
                    // in any submitted task is otherwise silent. Use the supported executor API
                    // to make such a failure visible and route it to the normal player fallback.
                    val reported = AtomicBoolean(false)
                    val outputLogged = AtomicBoolean(false)
                    var countedSeries: OutputSeries? = null
                    var outputFrames = 0L
                    val tracedListener = Proxy.newProxyInstance(VideoFrameProcessor.Listener::class.java.classLoader,
                        arrayOf(VideoFrameProcessor.Listener::class.java)) trace@{ _, method, args ->
                        when (method.name) {
                            "onInputStreamRegistered" -> {
                                Log.i(TAG, "PROCESSOR_INPUT_REGISTERED")
                                // SingleInputVideoGraph intentionally inherits this no-op default.
                                // Its host DEX desugars the interface; reflective dispatch of the
                                // non-overridden default raises AbstractMethodError. Observe only.
                                return@trace null
                            }
                            "onOutputSizeChanged" -> Log.i(TAG, "PROCESSOR_OUTPUT_SIZE ${args?.getOrNull(0)}x${args?.getOrNull(1)}")
                            "onOutputFrameAvailableForRendering" -> {
                                if (outputLogged.compareAndSet(false, true)) Log.i(TAG, "PROCESSOR_FIRST_OUTPUT")
                                val series = outputSeries.get()
                                val pts = args?.getOrNull(0) as? Long
                                if (series != null && series.generation == effectGeneration && series.ready && pts != null &&
                                    (countedSeries === series || pts >= series.firstPtsUs) &&
                                    args?.getOrNull(1) != true) {
                                    if (countedSeries !== series) {
                                        countedSeries = series
                                        outputFrames = 0
                                    }
                                    outputFrames++
                                    if (outputFrames == 1L || outputFrames % 60 == 0L)
                                        reportPlayback(series, outputFrames, pts)
                                }
                            }
                            "onError" -> Log.e(TAG, "PROCESSOR_ERROR", args?.getOrNull(0) as? Throwable)
                            "onEnded" -> Log.i(TAG, "PROCESSOR_ENDED")
                        }
                        try { if (args.isNullOrEmpty()) method.invoke(listener) else method.invoke(listener, *args) }
                        catch (failure: InvocationTargetException) { throw failure.targetException }
                    } as VideoFrameProcessor.Listener
                    val worker = object : ThreadPoolExecutor(
                        1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>(),
                        { runnable -> Thread(runnable, "ElevateUpscaling-GL") }
                    ) {
                        override fun afterExecute(task: Runnable, throwable: Throwable?) {
                            super.afterExecute(task, throwable)
                            val failure = throwable ?: (task as? Future<*>)?.let { future ->
                                if (!future.isDone || future.isCancelled) null else try {
                                    future.get()
                                    null
                                } catch (e: ExecutionException) {
                                    e.cause ?: e
                                } catch (e: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    null
                                } catch (_: java.util.concurrent.CancellationException) { null }
                            }
                            if (failure != null && reported.compareAndSet(false, true)) {
                                Log.e(TAG, "Uncaught GL executor failure", failure)
                                executor.execute { tracedListener.onError(VideoFrameProcessingException(failure)) }
                            }
                        }
                    }
                    processingExecutor = worker
                    try {
                        val factory = DefaultVideoFrameProcessor.Factory.Builder()
                            .setSdrWorkingColorSpace(DefaultVideoFrameProcessor.WORKING_COLOR_SPACE_ORIGINAL)
                            .setExecutorService(worker)
                            .build()
                        factory.create(resourceContext, debug, color, auto, executor, tracedListener).also { Log.i(TAG, "PROCESSOR_CREATED") }
                    } catch (failure: Throwable) {
                        worker.shutdown()
                        throw failure
                    }
                }
                val wrapper = PlaybackVideoGraphWrapper.Builder(hostContext, timing.get(hw) as VideoFrameReleaseControl)
                    .setVideoGraphFactory(SingleInputVideoGraph.Factory(scopedFactory))
                    .setEnablePlaylistMode(true)
                    .setClock(clock)
                    .build()
                graph = wrapper
                wrapper.setTotalVideoInputCount(1)
                val delegated = wrapper.getSink(0)
                Log.i(TAG, "GRAPH_CREATED")
                proxy = Proxy.newProxyInstance(VideoSink::class.java.classLoader, arrayOf(VideoSink::class.java)) { self, method, args ->
                    when (method.name) {
                        "equals" -> return@newProxyInstance self === args?.getOrNull(0)
                        "hashCode" -> return@newProxyInstance System.identityHashCode(self)
                        "toString" -> return@newProxyInstance "ElevateUpscalingVideoSink"
                        "initialize", "onInputStreamChanged" -> {
                            val format = args?.firstOrNull { it is Format } as? Format
                            if (format != null && unsupported(format)) {
                                val reason = "FORMAT_UNSUPPORTED mime=${format.sampleMimeType} color=${format.colorInfo} codec=${format.codecs} drm=${format.drmInitData != null}"
                                val failure = UnsupportedVideo(reason)
                                Log.w(TAG, reason)
                                updateStatus(reason)
                                if (method.name == "initialize") throw VideoSink.VideoSinkException(failure, format)
                                throw failure
                            }
                            if (format != null && format.width > 0 && format.height > 0)
                                selectedInput = UpscalingSize(format.width, format.height)
                            Log.i(TAG, "${method.name}: ${format?.width}x${format?.height} sourceFps=${format?.frameRate}")
                        }
                        "setOutputSurfaceInfo" -> {
                            (args?.getOrNull(1) as? Size)?.let {
                                if (it.width > 0 && it.height > 0) {
                                    val next = UpscalingSize(it.width, it.height)
                                    if (outputSize.getAndSet(next) != next) Log.i(TAG, "Output surface: ${next.width}x${next.height}")
                                }
                            }
                            // React only to the native surface size event; no per-frame polling.
                            queueUpdate()
                        }
                        "release" -> {
                            Log.i(TAG, "SINK_RELEASE")
                            appHandler.removeCallbacks(startupWatchdog)
                            live.set(false)
                            appHandler.post { benchmark.cancel("sink released", restorePosition = false) }
                            capture.cancelPending("sink released")
                            installed.set(false)
                            pending.set(false)
                            renderer = null
                        }
                    }
                    if (method.name == "handleInputFrame" && !loggedInputAttempt) {
                        Log.i(TAG, "DECODER_FIRST_BUFFER_START")
                        appHandler.postDelayed(startupWatchdog, 15000L)
                    }
                    try {
                        val result = if (args.isNullOrEmpty()) method.invoke(delegated) else method.invoke(delegated, *args)
                        when (method.name) {
                            "initialize", "onInputStreamChanged", "getInputSurface", "setOutputSurfaceInfo", "release" -> Log.i(TAG, "SINK_${method.name}_OK")
                        }
                        if (method.name == "onInputStreamChanged") {
                            // Only report a real decoded size transition, not the initial stream.
                            // Media3 supplies the cropped/rotation-adjusted input format here.
                            val format = args?.firstOrNull { it is Format } as? Format
                            if (format != null && format.width > 0 && format.height > 0) {
                                val size = UpscalingSize(format.width, format.height)
                                val previous = lastDecodedInput
                                lastDecodedInput = size
                                if (previous != null && previous != size) {
                                    appHandler.post {
                                        if (live.get() && installed.get()) onInputSizeChanged(size)
                                    }
                                }
                            }
                        }
                        if (method.name == "handleInputFrame") {
                            if (result == true) acceptedInputs.incrementAndGet()
                            else if (result == false) refusedAttempts.incrementAndGet()
                            if (!loggedInputAttempt) {
                                loggedInputAttempt = true
                                Log.i(TAG, "First decoder buffer offered: result=$result")
                            }
                            if (result == true && !loggedInputAccepted) {
                                loggedInputAccepted = true
                                Log.i(TAG, "First decoder buffer accepted by graph")
                            }
                        }
                        result
                    } catch (failure: InvocationTargetException) {
                        Log.e(TAG, "SINK_${method.name}_ERROR", failure.targetException)
                        throw failure.targetException
                    }
                    finally { if (method.name == "release") processingExecutor?.shutdown() }
                } as VideoSink
                renderer = hw
                sink.set(hw, proxy)
                applyEffect(force = true)
                installed.set(true)
                updateStatus("Waiting for video")
                Log.i(TAG, "VideoSink attached")
            } catch (failure: Exception) {
                if (proxy != null && runCatching { sink.get(hw) === proxy }.getOrDefault(false)) runCatching {
                    videoEffects.set(hw, null)
                    sink.set(hw, null)
                }
                runCatching { graph?.release() }
                processingExecutor?.shutdown()
                renderer = null
                updateStatus("Connection failed")
                Log.w(TAG, "VideoSink setup failed; native playback", failure)
            } catch (failure: LinkageError) {
                if (proxy != null && runCatching { sink.get(hw) === proxy }.getOrDefault(false)) runCatching {
                    videoEffects.set(hw, null)
                    sink.set(hw, null)
                }
                runCatching { graph?.release() }
                processingExecutor?.shutdown()
                renderer = null
                updateStatus("Incompatible media library")
                Log.w(TAG, "VideoSink linkage failed; native playback", failure)
            }
        }.send()
        return true
    }

    private fun queueUpdate() {
        if (!live.get() || !pending.compareAndSet(false, true)) return
        handler.post {
            pending.set(false)
            if (!live.get() || !installed.get() || !firstFrameSeen) return@post
            try { applyEffect(force = false) }
            catch (failure: Exception) {
                updateStatus("Mode change failed")
                Log.w(TAG, "Effect update failed", failure)
                appHandler.post { if (live.get()) onStall("Upscaling mode change failed") }
            }
        }
    }

    private fun applyEffect(force: Boolean) {
        val targetRenderer = renderer ?: return
        val choice = requested.get()
        val display = outputSize.get()
        val target = selectedInput?.let { UpscalingPlan.displayTarget(it, display) } ?: display
        if (!force && lastChoice == choice && lastTarget == target) return
        Log.i(TAG, "EFFECT_APPLY method=${choice.method} mode=${choice.mode} quality=${choice.quality} variant=${choice.variant} qsnCandidate=${choice.qsnBenchmarkVariant} target=$target initial=$force")
        capture.cancelPending("effect changed")
        val generation = ++effectGeneration
        outputSeries.set(null)
        firstFrameSeen = false
        updateStatus("Preparing")
        val effect: Effect = UpscalingEffect(assets, choice, generation, outputSize::get, { value ->
            if (live.get() && generation == effectGeneration && requested.get() == choice) updateStatus(value)
        }, onOutputFrame = { actualSize, ptsUs, actualChoice, qsnFrameMs ->
            if (live.get() && generation == effectGeneration) {
                val previous = outputSeries.get()
                val outputStatus = state.get()
                val ready = benchmarkReady(outputStatus)
                if (previous == null || previous.generation != generation || previous.choice != actualChoice || previous.ready != ready) {
                    outputSeries.set(OutputSeries(generation, actualChoice, ptsUs, ready))
                    Log.i(TAG, "OUTPUT_SERIES generation=$generation method=${actualChoice.method} mode=${actualChoice.mode} quality=${actualChoice.quality} variant=${actualChoice.variant} requestedVariant=${choice.variant} qsnCandidate=${actualChoice.qsnBenchmarkVariant} requestedQsnCandidate=${choice.qsnBenchmarkVariant} ready=$ready ptsUs=$ptsUs output=${actualSize.width}x${actualSize.height}")
                    appHandler.post { if (live.get() && generation == effectGeneration) onStatusChanged() }
                }
                benchmark.onFrame(actualSize, ptsUs, generation, actualChoice, choice, outputStatus, qsnFrameMs)
                if (ready) {
                    if (capture.onFrame(actualSize, ptsUs, generation, actualChoice)) captureEpoch.incrementAndGet()
                } else if (capture.busy) capture.cancelPending("upscaler warming up")
            }
        }) { configuredDisplay ->
            anyFrameProcessed.set(true)
            appHandler.removeCallbacks(startupWatchdog)
            // Do not re-register a Media3 input stream during its initial configuration.
            // The first GL program reads the most recent surface size on configuration.
            handler.post {
                if (!live.get() || !installed.get() || generation != effectGeneration) return@post
                firstFrameSeen = true
                lastTarget = selectedInput?.let { UpscalingPlan.displayTarget(it, configuredDisplay) } ?: configuredDisplay
                queueUpdate()
            }
        }
        targetRenderer.setVideoEffects(listOf(effect))
        lastChoice = choice
        lastTarget = target
    }

    fun change(choice: UpscalingChoice) {
        if (requested.getAndSet(choice) != choice && installed.get()) {
            capture.cancelPending("selection changed")
            updateStatus("Preparing")
        }
        queueUpdate()
    }

    fun stop() {
        if (!live.compareAndSet(true, false)) return
        benchmark.abandon("player closed")
        capture.cancelPending("player closed")
        appHandler.removeCallbacks(startupWatchdog)
        // Renderer owns and releases the graph. Re-registering effects while an
        // input is still being configured can deadlock the playback thread.
        Log.i(TAG, "BRIDGE_STOP without effect re-registration")
    }
}

