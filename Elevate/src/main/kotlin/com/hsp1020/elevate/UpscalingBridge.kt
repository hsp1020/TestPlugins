package com.hsp1020.elevate

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.os.Handler
import android.util.Log
import android.view.Surface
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
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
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
    @Volatile private var selectedInput: UpscalingSize? = null
    private var lastDecodedInput: UpscalingSize? = null
    private var lastChoice: UpscalingChoice? = null
    private var lastTarget: UpscalingSize? = null
    private var firstFrameSeen = false
    @Volatile private var effectGeneration = 0L
    private data class EffectStatus(val generation: Long, val value: String)
    private val effectStatus = AtomicReference(EffectStatus(0L, "Preparing"))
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
        Log.i(TAG, "INSTALL_START method=${requested.get().method} mode=${requested.get().mode} quality=${requested.get().quality} display=${outputSize.get()} runtime=${MediaLibraryInfo::class.java.getField("VERSION").get(null)}")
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
        // Media3 1.11.1 calls VideoSink.initialize before creating the decoder.
        // Resolve the native fields before installing our graph; if the ABI ever
        // differs, leave native playback untouched instead of partially hooking it.
        val nativeDisplay = MediaCodecVideoRenderer::class.java.getDeclaredField("displaySurface").apply { isAccessible = true }
        val nativeFirstFrame = MediaCodecVideoRenderer::class.java.getDeclaredField("nextVideoSinkFirstFrameReleaseInstruction").apply { isAccessible = true }
        val nativeStart = MediaCodecVideoRenderer::class.java.getDeclaredField("startPositionUs").apply { isAccessible = true }
        val nativePending = MediaCodecVideoRenderer::class.java.getDeclaredField("pendingVideoSinkInputStreamChange").apply { isAccessible = true }
        val nativeCodec = MediaCodecRenderer::class.java.getDeclaredField("codec").apply { isAccessible = true }
        val processedAtStart = MediaCodecRenderer::class.java.getDeclaredField("experimentalEnableProcessedStreamChangedAtStart").apply { isAccessible = true }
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
                val nativeReleaseControl = timing.get(hw) as VideoFrameReleaseControl
                val originalProcessedAtStart = processedAtStart.getBoolean(hw)
                val originalStart = nativeStart.getLong(hw)
                val originalPending = nativePending.getBoolean(hw)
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
                val wrapper = PlaybackVideoGraphWrapper.Builder(hostContext, nativeReleaseControl)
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
                                Log.w(TAG, reason)
                                // This is the *initial* MediaCodecRenderer processing-pipeline
                                // callback, before the decoder exists or any GL input is registered.
                                // After detaching the sink, the renderer's same initialization call
                                // proceeds to native getSurfaceForCodec(), without a reload.
                                if (method.name == "initialize" && !delegated.isInitialized &&
                                    nativeCodec.get(hw) == null && sink.get(hw) === self &&
                                    owned.getBoolean(hw) && initialized.getBoolean(hw)) {
                                    val instruction = nativeFirstFrame.getInt(hw)
                                    if (instruction == VideoSink.RELEASE_FIRST_FRAME_IMMEDIATELY ||
                                        instruction == VideoSink.RELEASE_FIRST_FRAME_WHEN_STARTED) {
                                        val bypassed = runCatching {
                                            // Mirror MediaCodecVideoRenderer.onEnabled's native branch.
                                            // The graph has not registered input yet; its default sink
                                            // already forwards clock, speed, strategy, start/stop.
                                            nativeReleaseControl.setClock(clock)
                                            nativeReleaseControl.setOutputSurface(nativeDisplay.get(hw) as? Surface)
                                            nativeReleaseControl.onStreamChanged(instruction)
                                            processedAtStart.setBoolean(hw, originalProcessedAtStart)
                                            nativeStart.setLong(hw, originalStart)
                                            nativePending.setBoolean(hw, originalPending)
                                            videoEffects.set(hw, null)
                                            sink.set(hw, null)
                                            // Keep hasSetVideoSink true: a later enable in this
                                            // renderer must not recreate the unsupported graph.
                                        }.onFailure { Log.w(TAG, "NATIVE_INITIAL_BYPASS_FAILED", it) }.isSuccess
                                        if (bypassed) {
                                            installed.set(false)
                                            pending.set(false)
                                            renderer = null
                                            appHandler.removeCallbacks(startupWatchdog)
                                            // The renderer no longer owns this uninitialized graph.
                                            runCatching { wrapper.release() }.onFailure { Log.w(TAG, "Native bypass graph cleanup failed", it) }
                                            processingExecutor?.shutdown()
                                            updateStatus(reason)
                                            Log.i(TAG, "NATIVE_BYPASS_BEFORE_CODEC reason=$reason")
                                            return@newProxyInstance true
                                        }
                                    }
                                }
                                // A later incompatible track/format may already own a codec
                                // and GL surface. Keep the existing controlled recovery only
                                // for that situation or a failed native restoration.
                                val failure = UnsupportedVideo(reason)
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

    private fun publishSelectionStatus(value: String) {
        // Do not temporarily hide an already reported format or GPU limitation.
        val previous = state.get()
        if (previous.startsWith("FORMAT_UNSUPPORTED") || previous == "HDR bypass" ||
            previous == "GLES3 unavailable") return
        updateStatus(value)
    }

    private fun recordEffectStatus(generation: Long, choice: UpscalingChoice, value: String) {
        // Remember what the registered graph actually reported, even if a different
        // preset was selected while it was preparing. Reject stale generations.
        while (true) {
            val previous = effectStatus.get()
            if (previous.generation != generation) return
            if (effectStatus.compareAndSet(previous, EffectStatus(generation, value))) break
        }
        if (live.get() && generation == effectGeneration && requested.get() == choice) updateStatus(value)
    }

    private fun applyEffect(force: Boolean) {
        val targetRenderer = renderer ?: return
        val choice = requested.get()
        val display = outputSize.get()
        val input = selectedInput
        val target = input?.let { UpscalingPlan.displayTarget(it, display) } ?: display
        val noOp = UpscalingPlan.noOpStatus(choice, input, display)
        val registered = effectStatus.get()
        if (!force && lastChoice == choice && lastTarget == target) {
            // A quick A -> B -> A selection can be coalesced before the graph
            // changes; restore the registered effect's actual status.
            if (registered.generation == effectGeneration) {
                val value = registered.value
                publishSelectionStatus(if (noOp != null && value in setOf("Preparing", "Processing first frame", "Active",
                    "No upscale needed", "Disabled for this video")) noOp else value)
            }
            return
        }
        if (!force && noOp != null && registered.generation == effectGeneration &&
            UpscalingPlan.canReusePassThrough(lastChoice, registered.value, choice, input, display)) {
            // Both the confirmed old graph and newly selected preset are pass-through.
            // Retain the real registered choice so a future geometry change can make
            // the requested preset eligible and re-register it then.
            lastTarget = target
            publishSelectionStatus(noOp)
            Log.i(TAG, "EFFECT_REUSE_PASS_THROUGH method=${choice.method} input=$input display=$display")
            return
        }
        Log.i(TAG, "EFFECT_APPLY method=${choice.method} mode=${choice.mode} quality=${choice.quality} target=$target initial=$force")
        val generation = ++effectGeneration
        effectStatus.set(EffectStatus(generation, "Preparing"))
        firstFrameSeen = false
        publishSelectionStatus(noOp ?: "Preparing")
        val effect: Effect = UpscalingEffect(assets, choice, generation, outputSize::get, { value ->
            recordEffectStatus(generation, choice, value)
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
            publishSelectionStatus(UpscalingPlan.noOpStatus(choice, selectedInput, outputSize.get()) ?: "Preparing")
        }
        queueUpdate()
    }

    fun stop() {
        if (!live.compareAndSet(true, false)) return
        appHandler.removeCallbacks(startupWatchdog)
        // Renderer owns and releases the graph. Re-registering effects while an
        // input is still being configured can deadlock the playback thread.
        Log.i(TAG, "BRIDGE_STOP without effect re-registration")
    }
}


