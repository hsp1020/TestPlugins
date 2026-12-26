package com.hsp1020.elevate

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

/**
 * Media3's Java default listener methods can be desugared to abstract methods in
 * the host APK. A plugin compiled against the AAR must not depend on those
 * defaults: the proxy implements every method of the runtime interface.
 * Unknown/unused callbacks are no-ops; only the modern discontinuity is handled.
 */
internal fun benchmarkPlayerListener(event: (String, Array<out Any?>?) -> Unit): Player.Listener =
    Proxy.newProxyInstance(Player.Listener::class.java.classLoader, arrayOf(Player.Listener::class.java)) { self, method, args ->
        when (method.name) {
            "equals" -> self === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(self)
            "toString" -> "ElevateUpscalingBenchmarkListener"
            "onPositionDiscontinuity" -> {
                if (args?.size == 3) event(method.name, args)
                null
            }
            "onMediaItemTransition", "onPlayerError", "onPlaybackParametersChanged",
            "onPlayWhenReadyChanged", "onPlaybackStateChanged" -> {
                event(method.name, args)
                null
            }
            else -> null
        }
    } as Player.Listener

/** Explicit benchmark only; normal playback has no listener, timer, or frame samples. */
@OptIn(UnstableApi::class)
internal class UpscalingBenchmark(
    private val player: ExoPlayer,
    private val handler: Handler,
    private val change: (UpscalingChoice) -> Unit,
    private val capture: UpscalingFrameCapture,
    private val changed: () -> Unit,
    private val notice: (String) -> Unit,
    private val onCaptureRead: () -> Unit,
    private val context: Context? = null,
) {
    private data class Anchor(val media: MediaItem, val index: Int, val period: Any?, val positionMs: Long,
                              val startPtsUs: Long? = null, val targetPtsUs: Long? = null)
    private data class Saved(val choice: UpscalingChoice, val positionMs: Long, val speed: PlaybackParameters, val playing: Boolean)
    private data class Counts(val dropped: Int, val skipped: Int, val rendered: Int, val droppedInput: Int)
    private data class Case(val method: UpscalingMethod, val qsn: QsnBenchmarkVariant? = null, val label: String = method.name)
    private class Run(val id: String, val optimized: Boolean, val saved: Saved, var anchor: Anchor,
                      val cases: List<Case>, val quickSrNet: Boolean) {
        val type: String get() = if (quickSrNet) "QSN" else if (optimized) "OPTIMIZED" else "BASIC"
        val currentCase: Case? get() = cases.getOrNull(index)
        val diagnostic: Boolean get() = currentCase?.qsn == QsnBenchmarkVariant.PROFILE
        var index = -1
        var seekPending = false
        var retries = 0
        var success = 0
        var failed = 0
        var current: Window? = null
    }
    private class Window(val run: Run, val choice: UpscalingChoice, val first: Long?, val target: Long?,
                         val retry: Boolean = false) {
        var warmupFrom: Long? = null
        var seekQueued = false
        var sought = false
        var expectedSeekPts: Long? = null
        var buffering = 0
        var measuringFrom: Long? = null
        var firstNs = 0L
        val qsnFrameMs = if (run.quickSrNet && !retry) ArrayList<Double>(512) else null
        var count = 0L
        var finished = false
        var generation: Long? = null
        var counts: Counts? = null
    }
    private val methods = UpscalingMethod.entries.filter { it != UpscalingMethod.NONE }.map { Case(it) }
    private val qsnCases = listOf(
        QsnBenchmarkVariant.BASELINE, QsnBenchmarkVariant.RECT, QsnBenchmarkVariant.SHARED_MEMORY,
        QsnBenchmarkVariant.BATCH, QsnBenchmarkVariant.GRAPH, QsnBenchmarkVariant.NEON,
        QsnBenchmarkVariant.GPU_UNPACK, QsnBenchmarkVariant.PIPELINE, QsnBenchmarkVariant.BURST,
        QsnBenchmarkVariant.BASELINE, QsnBenchmarkVariant.PROFILE
    ).mapIndexed { index, variant ->
        Case(UpscalingMethod.QUICKSRNET, variant, if (index == 9) "BASELINE_REPEAT" else variant.name)
    }
    private val active = AtomicReference<Window?>(null)
    // Application thread only except active Window's synchronized frame fields.
    private var run: Run? = null
    private var sharedAnchor: Anchor? = null
    private var timeout: Runnable? = null
    val running: Boolean get() = run != null
    val status: String get() = run?.let { "${if (it.quickSrNet) "QuickSRNet" else if (it.optimized) "Optimized" else "Basic"} benchmark ${it.index + 1}/${it.cases.size} · ${it.currentCase?.label.orEmpty()}" } ?: "Benchmark"
    private fun sameMedia(anchor: Anchor): Boolean = player.currentMediaItem == anchor.media &&
        player.currentMediaItemIndex == anchor.index && periodUid() == anchor.period
    private fun periodUid(): Any? = runCatching {
        player.currentTimeline.getUidOfPeriod(player.currentPeriodIndex)
    }.getOrNull()
    private fun decoderCounts(): Counts? = runCatching {
        player.videoDecoderCounters?.let { c ->
            c.ensureUpdated()
            Counts(c.droppedBufferCount, c.skippedOutputBufferCount, c.renderedOutputBufferCount, c.droppedInputBufferCount)
        }
    }.getOrNull()
    private fun energySnapshot(run: Run, phase: String, generation: Long) {
        if (!run.quickSrNet) return
        val ctx = context
        val battery = runCatching { ctx?.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager }.getOrNull()
        fun property(id: Int): Long? = runCatching { battery?.getLongProperty(id) }
            .getOrNull()?.takeUnless { it == Long.MIN_VALUE || it == Int.MIN_VALUE.toLong() }
        val sticky = runCatching { ctx?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val temperature = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        val thermal = if (Build.VERSION.SDK_INT >= 29) runCatching {
            (ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus
        }.getOrNull() else null
        val voltage = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        Log.i(TAG, "QSN_ENERGY_SAMPLE run=${run.id} case=${run.currentCase?.label} phase=$phase generation=$generation elapsedNs=${SystemClock.elapsedRealtimeNanos()} " +
            "batteryTempDeciC=${temperature ?: "unmeasured"} thermalStatus=${thermal ?: "unmeasured"} " +
            "batteryCurrentUa=${property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: "unmeasured"} " +
            "chargeCounterUah=${property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: "unmeasured"} " +
            "batteryStatus=${status ?: "unmeasured"} batteryVoltageMv=${voltage ?: "unmeasured"} energyCounterNwh=${property(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER) ?: "unmeasured"} diagnostic=${run.diagnostic} scope=device snapshot=true")
    }

    private val listener by lazy {
        benchmarkPlayerListener { name, args ->
            when (name) {
                // ExoPlayer 1.9.3 and 1.11.1 send both the deprecated one-argument
                // event and the modern three-argument event for one seek. Handle
                // only the latter so the same seek cannot cancel the benchmark.
                "onPositionDiscontinuity" -> {
                    val reason = args?.getOrNull(2) as? Int
                    run?.let { r ->
                        if (!sameMedia(r.anchor)) cancel("media changed", restorePosition = false)
                        else if (r.seekPending && reason == Player.DISCONTINUITY_REASON_SEEK) r.seekPending = false
                        else if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
                            cancel("external position change", restorePosition = false)
                    }
                }
                "onMediaItemTransition" -> run?.let { if (!sameMedia(it.anchor)) cancel("media changed", restorePosition = false) }
                "onPlayerError" -> cancel("player error", restorePosition = false)
                "onPlaybackParametersChanged" -> {
                    val value = args?.getOrNull(0) as? PlaybackParameters
                    if (value != null && value != PlaybackParameters.DEFAULT) run?.let {
                        finish(it, "playback rate changed", false, restoreSpeed = false)
                    }
                }
                "onPlayWhenReadyChanged" -> if (args?.getOrNull(0) == false && run != null)
                    cancel("playback paused", restorePosition = false) else Unit
                "onPlaybackStateChanged" -> {
                    val state = args?.getOrNull(0) as? Int
                    if (state == Player.STATE_BUFFERING) run?.current?.let { w ->
                        synchronized(w) { if (w.measuringFrom != null && !w.finished) w.buffering++ }
                    }
                    if (state == Player.STATE_ENDED) cancel("video ended")
                }
            }
        }
    }

    fun start(optimized: Boolean, originalChoice: UpscalingChoice): Boolean = startRun(optimized, originalChoice, false)

    fun startQuickSrNet(originalChoice: UpscalingChoice): Boolean = startRun(true, originalChoice, true)

    private fun startRun(optimized: Boolean, originalChoice: UpscalingChoice, quickSrNet: Boolean): Boolean {
        if (running || capture.busy || player.isCurrentMediaItemLive || !player.isCurrentMediaItemSeekable ||
            player.duration == C.TIME_UNSET || player.duration < 25_000L || player.currentMediaItem == null ||
            player.videoFormat == null || player.playbackState != Player.STATE_READY) return false
        val item = player.currentMediaItem ?: return false
        val anchor = sharedAnchor?.takeIf { !quickSrNet && sameMedia(it) && it.positionMs + 24_000L <= player.duration }
            ?: Anchor(item, player.currentMediaItemIndex, periodUid(), player.currentPosition.coerceIn(0L, player.duration - 24_000L))
        val r = Run(System.currentTimeMillis().toString(), optimized,
            Saved(originalChoice, player.currentPosition, player.playbackParameters, player.playWhenReady), anchor,
            if (quickSrNet) qsnCases else methods, quickSrNet)
        run = r
        if (quickSrNet) capture.beginQsnQuality(r.id)
        player.addListener(listener)
        player.playbackParameters = PlaybackParameters.DEFAULT
        Log.i(TAG, "BENCHMARK_START run=${r.id} type=${r.type} methods=${r.cases.size} timingCases=${r.cases.count { it.qsn != QsnBenchmarkVariant.PROFILE }} seekMs=${anchor.positionMs} startPtsUs=${anchor.startPtsUs} targetPtsUs=${anchor.targetPtsUs}")
        // Give preparation a safe lead-in even if the user opened the benchmark
        // close to the end. A second seek occurs once the requested effect is ready.
        if (player.duration - player.currentPosition < 24_000L) seek(r, anchor.positionMs)
        next(r)
        return true
    }

    private fun armTimeout(r: Run, w: Window) {
        timeout?.let(handler::removeCallbacks)
        timeout = Runnable {
            if (run === r && r.current === w) {
                Log.w(TAG, "BENCHMARK_UNAVAILABLE run=${r.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} reason=timeout")
                failStep(r)
            }
        }.also { handler.postDelayed(it, 90_000L) }
    }
    private fun seek(r: Run, position: Long) {
        r.seekPending = true
        player.seekTo(position)
        // Some same-position seeks produce no discontinuity.
        handler.post { if (run === r) r.seekPending = false }
        player.playWhenReady = true
    }
    private fun next(r: Run) {
        if (run !== r) return
        active.set(null)
        timeout?.let(handler::removeCallbacks)
        if (!sameMedia(r.anchor)) { cancel("media changed", false); return }
        if (++r.index >= r.cases.size) { finish(r, "complete", true); return }
        r.retries = 0
        val case = r.cases[r.index]
        val method = case.method
        val choice = UpscalingChoice(method, Anime4KMode.A, Anime4KQuality.FAST,
            if (r.quickSrNet) UpscalingVariant.OPTIMIZED else method.benchmarkVariant(r.optimized),
            qsnBenchmarkVariant = case.qsn)
        val w = Window(r, choice, r.anchor.startPtsUs, r.anchor.targetPtsUs)
        r.current = w
        Log.i(TAG, "BENCHMARK_METHOD run=${r.id} index=${r.index + 1} method=$method variant=${choice.variant} qsnCase=${case.label} qsnRequested=${case.qsn ?: "none"} diagnostic=${r.diagnostic} seekMs=${r.anchor.positionMs}")
        // Prepare the new effect/NPU first; seek only once actual Active output arrives.
        active.set(w)
        change(choice)
        player.playWhenReady = true
        armTimeout(r, w)
        changed()
    }

    /** Called after normal effect timing while the final FBO is bound. */
    fun onFrame(size: UpscalingSize, pts: Long, generation: Long, actual: UpscalingChoice, requested: UpscalingChoice, status: String, qsnFrameMs: Double? = null) {
        val w = active.get() ?: return
        if (requested != w.choice) return
        synchronized(w) {
            if (active.get() !== w || w.finished) return
            if (status == "No upscale needed" || status == "Disabled for this video") {
                w.finished = true
                handler.post { if (run === w.run && w.run.current === w) {
                    Log.w(TAG, "BENCHMARK_UNAVAILABLE run=${w.run.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} reason=$status")
                    failStep(w.run)
                } }
                return
            }
            if (status != "Active") {
                if (status.startsWith("QuickSRNet benchmark unsupported") || status == "HDR bypass" || status == "GLES3 unavailable" ||
                    status == "Shader setup failed" || status == "Frame processing failed" ||
                    status == "QuickSRNet resolution unsupported" || status.startsWith("FORMAT_UNSUPPORTED")) {
                    w.finished = true
                    handler.post { if (run === w.run && w.run.current === w) {
                        Log.w(TAG, "BENCHMARK_UNAVAILABLE run=${w.run.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} reason=$status")
                        failStep(w.run)
                    } }
                }
                return
            }
            if (actual != w.choice) {
                w.finished = true
                handler.post { if (run === w.run && w.run.current === w) {
                    Log.w(TAG, "BENCHMARK_UNAVAILABLE run=${w.run.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} requested=${w.choice.variant} actual=${actual.variant} qsnRequested=${w.choice.qsnBenchmarkVariant} qsnActual=${actual.qsnBenchmarkVariant} reason=fallback")
                    failStep(w.run)
                } }
                return
            }
            if (w.generation == null) w.generation = generation
            if (w.generation != generation) return
            if (!w.sought) {
                if (!w.seekQueued) {
                    w.seekQueued = true
                    handler.post {
                        if (run !== w.run || w.run.current !== w) return@post
                        val r = w.run
                        // Estimate only for rejecting pre-seek queued frames; exact comparison uses GL PTS.
                        val seekMs = if (w.retry && r.anchor.startPtsUs != null && r.anchor.targetPtsUs != null) {
                            // Change the approach to a dropped frame on each capture-only retry.
                            // Only the exact PTS is accepted, never the position estimate.
                            val targetMs = r.anchor.positionMs + 3000L +
                                (checkNotNull(r.anchor.targetPtsUs) - checkNotNull(r.anchor.startPtsUs)) / 1000L
                            (targetMs - if (r.retries == 1) 2000L else 6000L)
                                .coerceIn(r.anchor.positionMs, player.duration - 1L)
                        } else r.anchor.positionMs
                        val estimate = r.anchor.startPtsUs?.minus(3_000_000L)?.plus((seekMs - r.anchor.positionMs) * 1000L)
                            ?: pts + (seekMs - player.currentPosition) * 1000
                        if (w.retry) Log.i(TAG, "BENCHMARK_CAPTURE_RETRY run=${r.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} attempt=${r.retries} seekMs=$seekMs")
                        seek(r, seekMs)
                        synchronized(w) { w.expectedSeekPts = estimate; w.sought = true }
                        armTimeout(r, w)
                    }
                }
                return
            }
            val expected = w.expectedSeekPts
            if (w.warmupFrom == null && expected != null && kotlin.math.abs(pts - expected) > 2_000_000L) return
            val target = w.target
            if (w.retry) {
                if (w.warmupFrom == null) w.warmupFrom = pts
                if (target != null && pts >= target) {
                    w.finished = true
                    if (pts == target) frameCapture(w, size, pts, generation, actual)
                    else handler.post { if (run === w.run && w.run.current === w) miss(w, pts) }
                }
                return
            }
            val warmup = w.warmupFrom ?: pts.also { w.warmupFrom = it }
            val start = w.first ?: (warmup + 3_000_000L)
            if (pts < start) return
            if (w.measuringFrom == null) {
                w.measuringFrom = pts
                if (w.first != null && pts - w.first > 100_000L) {
                    Log.w(TAG, "BENCHMARK_WINDOW_PARTIAL run=${w.run.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} expectedStartPtsUs=${w.first} actualStartPtsUs=$pts")
                }
                w.firstNs = System.nanoTime()
                handler.post { if (run === w.run && w.run.current === w) {
                    w.counts = decoderCounts()
                    energySnapshot(w.run, "START", generation)
                    Log.i(TAG, "BENCHMARK_WINDOW_START run=${w.run.id} method=${actual.method} qsnCase=${w.run.currentCase?.label} qsnApplied=${actual.qsnBenchmarkVariant} diagnostic=${w.run.diagnostic} variant=${actual.variant} generation=$generation ptsUs=$pts expectedStartPtsUs=${w.first ?: pts} sourceFps=${player.videoFormat?.frameRate} input=${player.videoFormat?.width}x${player.videoFormat?.height} output=${size.width}x${size.height}")
                } }
            }
            val end = target ?: (w.measuringFrom!! + 15_000_000L)
            if (pts < end) {
                w.count++
                if (qsnFrameMs != null && qsnFrameMs.isFinite()) w.qsnFrameMs?.add(qsnFrameMs)
                return
            }
            w.finished = true
            val duration = (System.nanoTime() - w.firstNs) / 1e9
            handler.post {
                if (run !== w.run || w.run.current !== w) return@post
                val r = w.run
                val first = w.measuringFrom!!
                if (r.anchor.targetPtsUs == null) {
                    r.anchor = r.anchor.copy(startPtsUs = first, targetPtsUs = pts)
                    if (!r.quickSrNet) sharedAnchor = r.anchor
                }
                val before = w.counts
                val after = decoderCounts()
                energySnapshot(r, "END", generation)
                val decoder = if (before != null && after != null && after.rendered >= before.rendered && after.dropped >= before.dropped &&
                    after.skipped >= before.skipped && after.droppedInput >= before.droppedInput)
                    "decoderRendered=${after.rendered-before.rendered} decoderDropped=${after.dropped-before.dropped} decoderSkipped=${after.skipped-before.skipped} decoderDroppedInput=${after.droppedInput-before.droppedInput}"
                    else "decoderCounters=unavailable"
                w.qsnFrameMs?.let { times ->
                    val sorted = times.sorted()
                    if (sorted.isNotEmpty() && sorted.size.toLong() == w.count) {
                        val p95 = sorted[(kotlin.math.ceil(sorted.size * 0.95).toInt() - 1).coerceAtLeast(0)]
                        Log.i(TAG, "QSN_WINDOW_FRAME_TIMING run=${r.id} case=${r.currentCase?.label} generation=$generation samples=${sorted.size} avgMs=${sorted.average()} p95Ms=$p95 maxMs=${sorted.last()} diagnostic=${r.diagnostic}")
                    } else Log.w(TAG, "QSN_WINDOW_FRAME_TIMING_UNMEASURED run=${r.id} case=${r.currentCase?.label} samples=${times.size} expected=${w.count}")
                }
                Log.i(TAG, "BENCHMARK_WINDOW_END run=${r.id} method=${actual.method} qsnCase=${w.run.currentCase?.label} qsnApplied=${actual.qsnBenchmarkVariant} diagnostic=${w.run.diagnostic} variant=${actual.variant} generation=$generation startPtsUs=$first endPtsUs=$pts expectedStartPtsUs=${r.anchor.startPtsUs} expectedEndPtsUs=${r.anchor.targetPtsUs} count=${w.count} buffering=${w.buffering} comparable=${!r.diagnostic && w.buffering == 0 && first - (r.anchor.startPtsUs ?: first) <= 100_000L && pts == r.anchor.targetPtsUs} wallSec=$duration outputFps=${w.count/duration} $decoder")
            }
            if (target == null || pts == target) frameCapture(w, size, pts, generation, actual)
            else handler.post { if (run === w.run && w.run.current === w) miss(w, pts) }
        }
    }

    private fun frameCapture(w: Window, size: UpscalingSize, pts: Long, generation: Long, actual: UpscalingChoice) {
        if (active.get() !== w) return
        val id = if (w.run.quickSrNet) "${w.run.id}_QSN_${w.run.currentCase?.label}" else "${w.run.id}_${if (w.run.optimized) "OPT" else "BASIC"}"
        if (capture.requestBenchmark(generation, actual, pts, null, id) { ok, captured ->
                handler.post {
                    val r = w.run
                    if (run === r && r.current === w) {
                        if (ok && captured == r.anchor.targetPtsUs) {
                            r.success++
                            next(r)
                        } else miss(w, captured)
                    }
                }
            }) {
            if (capture.onFrame(size, pts, generation, actual)) onCaptureRead()
        } else handler.post { if (run === w.run && w.run.current === w) miss(w, null) }
    }

    private fun miss(w: Window, actualPts: Long?) {
        val r = w.run
        Log.w(TAG, "BENCHMARK_CAPTURE_MISS run=${r.id} method=${w.choice.method} qsnCase=${w.run.currentCase?.label} targetPtsUs=${r.anchor.targetPtsUs} receivedPtsUs=$actualPts")
        if (r.retries++ < 2 && r.anchor.targetPtsUs != null && !capture.busy) {
            // Rewind and replay; never accept an adjacent frame.
            val retry = Window(r, w.choice, r.anchor.startPtsUs, r.anchor.targetPtsUs, retry = true)
            r.current = retry
            active.set(null)
            active.set(retry)
            armTimeout(r, retry)
        } else failStep(r)
    }
    private fun failStep(r: Run) {
        active.set(null)
        // Detach old callback's identity before cancelling.
        r.current = null
        capture.cancelPending("benchmark step ended")
        r.failed++
        if (r.quickSrNet && r.index == 0) {
            finish(r, "baseline unavailable", true)
        } else next(r)
    }

    fun abandon(reason: String) {
        val r = run ?: return
        run = null
        active.set(null)
        timeout?.let(handler::removeCallbacks)
        timeout = null
        runCatching { player.removeListener(listener) }
        capture.cancelPending(reason)
        if (r.quickSrNet) capture.endQsnQuality(r.id)
        Log.i(TAG, "BENCHMARK_END run=${r.id} success=${r.success} failed=${r.failed} reason=$reason")
    }
    fun cancel(reason: String, restorePosition: Boolean = true) {
        run?.let { finish(it, reason, restorePosition) }
    }
    private fun finish(r: Run, reason: String, restorePosition: Boolean, restoreSpeed: Boolean = true) {
        if (run !== r) return
        run = null
        active.set(null)
        timeout?.let(handler::removeCallbacks)
        timeout = null
        player.removeListener(listener)
        capture.cancelPending("benchmark ended")
        if (r.quickSrNet) capture.endQsnQuality(r.id)
        runCatching {
            val same = sameMedia(r.anchor)
            change(r.saved.choice)
            if (restoreSpeed) player.playbackParameters = r.saved.speed
            if (same && restorePosition) {
                player.playWhenReady = false
                player.seekTo(r.saved.positionMs)
                player.playWhenReady = r.saved.playing
            }
        }.onFailure { Log.w(TAG, "BENCHMARK_RESTORE_FAILED run=${r.id} reason=${it.javaClass.simpleName}") }
        notice("Benchmark $reason: ${r.success}/${r.cases.size} exact PNGs saved. Failed: ${r.failed}. Download/Elevate/Benchmarks")
        Log.i(TAG, "BENCHMARK_END run=${r.id} success=${r.success} failed=${r.failed} reason=$reason")
        changed()
    }
    private companion object { const val TAG = "ElevateUpscaling" }
}
