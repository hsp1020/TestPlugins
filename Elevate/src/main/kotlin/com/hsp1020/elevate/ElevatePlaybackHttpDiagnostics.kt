package com.hsp1020.elevate

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.chromium.net.CronetEngine
import org.chromium.net.RequestFinishedInfo
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * Observe host playback only. Never replace a datasource, initiate requests,
 * change playback callbacks, or create/release the host's shared Cronet engine.
 */
@OptIn(UnstableApi::class)
internal object ElevatePlaybackHttpDiagnostics {
    private const val TAG = "ElevatePlaybackHttp"
    private const val MAX_REQUESTS = 24
    private val nextSession = AtomicInteger()
    private var enabled = false
    private var engine = WeakReference<CronetEngine>(null)
    private val engineField by lazy {
        CS3IPlayer::class.java.getDeclaredField("cronetEngine").apply { isAccessible = true }
    }

    // Request completion runs on a background executor; the rest is main-thread.
    @Volatile private var active: Session? = null

    private class Session(val player: WeakReference<ExoPlayer>, val id: Int,
                          val source: String, val elapsed: Long, val wall: Long) {
        @Volatile var firstFrameWall = 0L
        var tracksLogged = false
        var decoderLogged = false
        val requests = AtomicInteger()
        var loadEvents = 0
        var analytics: AnalyticsListener? = null
    }

    fun start() { enabled = true }

    private fun guarded(action: () -> Unit) {
        try { action() }
        catch (e: Exception) { Log.w(TAG, "DIAGNOSTIC_UNAVAILABLE type=${e.javaClass.simpleName}") }
        catch (e: LinkageError) { Log.w(TAG, "DIAGNOSTIC_UNAVAILABLE type=${e.javaClass.simpleName}") }
    }

    private fun millis(a: Long, b: Long): Long =
        if (a >= 0 && b >= a) b - a else -1L

    private fun numberHeader(headers: Map<String, List<String>>?, name: String): String =
        headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value?.firstOrNull()?.takeIf { it.length <= 48 && it.all { c -> c in '0'..'9' } }
            ?: "-"

    private val rangePattern = Regex("bytes (?:[0-9]+-[0-9]+|\\*)/(?:[0-9]+|\\*)")
    private fun contentRange(headers: Map<String, List<String>>?): String =
        headers?.entries?.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()?.takeIf { it.length <= 80 && rangePattern.matches(it) } ?: "-"

    private val requestListener by lazy {
        object : RequestFinishedInfo.Listener(Dispatchers.IO.asExecutor()) {
            override fun onRequestFinished(info: RequestFinishedInfo) = guarded {
                val session = active ?: return@guarded
                val response = info.responseInfo
                // Do not collect other requests made using the shared engine.
                if (info.url != session.source && response?.urlChain?.contains(session.source) != true)
                    return@guarded
                val metrics = info.metrics
                val start = metrics.requestStart?.time ?: -1L
                val end = metrics.requestEnd?.time ?: -1L
                val headersAt = metrics.responseStart?.time ?: -1L
                val first = session.firstFrameWall
                if (start >= 0 && (start < session.wall || (first > 0L && start > first)))
                    return@guarded
                if (session.requests.incrementAndGet() > MAX_REQUESTS) return@guarded
                val headers = response?.allHeaders
                val reason = when (info.finishedReason) {
                    RequestFinishedInfo.SUCCEEDED -> "success"
                    RequestFinishedInfo.CANCELED -> "canceled"
                    RequestFinishedInfo.FAILED -> "failed"
                    else -> "unknown"
                }
                val protocol = response?.negotiatedProtocol?.takeIf {
                    it.length <= 20 && it.all { c -> c.isLetterOrDigit() || c in "/.-_" }
                } ?: "-"
                // Cronet TTFB includes redirects and response headers, not the first
                // application body byte. Network byte count includes the redirects.
                Log.i(TAG, "HTTP_FINISHED session=${session.id} reason=$reason " +
                    "start_wall_ms=$start headers_wall_ms=$headersAt end_wall_ms=$end " +
                    "ttfb_ms=${metrics.ttfbMs ?: -1L} total_ms=${millis(start, end)} " +
                    "after_headers_ms=${millis(headersAt, end)} " +
                    "dns_ms=${millis(metrics.dnsStart?.time ?: -1L, metrics.dnsEnd?.time ?: -1L)} " +
                    "connect_ms=${millis(metrics.connectStart?.time ?: -1L, metrics.connectEnd?.time ?: -1L)} " +
                    "tls_ms=${millis(metrics.sslStart?.time ?: -1L, metrics.sslEnd?.time ?: -1L)} " +
                    "status=${response?.httpStatusCode ?: -1} protocol=$protocol " +
                    "content_range=${contentRange(headers)} content_length=${numberHeader(headers, "Content-Length")} " +
                    "network_bytes=${metrics.receivedByteCount ?: -1L} " +
                    "redirects=${((response?.urlChain?.size ?: 1) - 1).coerceAtLeast(0)}")
            }
        }
    }

    private fun detachAnalytics(session: Session?) {
        session?.analytics?.let { listener ->
            guarded { session.player.get()?.removeAnalyticsListener(listener) }
        }
    }

    // Older compile-only Cronet places these methods on ExperimentalCronetEngine,
    // while runtime implementations may expose them on CronetEngine itself.
    private fun updateRequestListener(target: CronetEngine, add: Boolean) {
        val name = if (add) "addRequestFinishedListener" else "removeRequestFinishedListener"
        target.javaClass.getMethod(name, RequestFinishedInfo.Listener::class.java)
            .apply { isAccessible = true }.invoke(target, requestListener)
    }

    private fun attachEngine() {
        val current = engineField.get(null) as? CronetEngine ?: return
        if (engine.get() === current) return
        engine.get()?.let { old -> guarded { updateRequestListener(old, false) } }
        engine = WeakReference(null)
        updateRequestListener(current, true)
        engine = WeakReference(current)
    }

    fun playerUpdated(player: Any?) {
        // Ignore the null release callback so in-flight completion statistics can arrive.
        if (!enabled || player !is ExoPlayer || active?.player?.get() === player) return
        guarded {
            val old = active
            active = null
            detachAnalytics(old)
            val item = player.currentMediaItem ?: (if (player.mediaItemCount > 0) player.getMediaItemAt(0) else null)
            val source = item?.localConfiguration?.uri?.toString() ?: return@guarded
            val uri = Uri.parse(source)
            if (uri.scheme != "http" && uri.scheme != "https") return@guarded
            val session = Session(WeakReference(player), nextSession.incrementAndGet(),
                source, SystemClock.elapsedRealtime(), System.currentTimeMillis())
            active = session
            guarded { attachEngine() }
            // Implement the runtime interface via Proxy, as existing Elevate
            // analytics observers do, so added Media3 callbacks are just ignored.
            val listener = Proxy.newProxyInstance(AnalyticsListener::class.java.classLoader,
                arrayOf(AnalyticsListener::class.java)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ElevatePlaybackHttpAnalytics"
                    else -> {
                        if (active === session) guarded {
                            val elapsed = SystemClock.elapsedRealtime() - session.elapsed
                            when (method.name) {
                                "onTracksChanged" -> if (!session.tracksLogged) {
                                    session.tracksLogged = true
                                    Log.i(TAG, "TRACKS session=${session.id} elapsed_ms=$elapsed")
                                }
                                "onVideoDecoderInitialized" -> if (!session.decoderLogged) {
                                    session.decoderLogged = true
                                    Log.i(TAG, "DECODER session=${session.id} elapsed_ms=$elapsed")
                                }
                                "onRenderedFirstFrame" -> if (session.firstFrameWall == 0L) {
                                    session.firstFrameWall = System.currentTimeMillis()
                                    Log.i(TAG, "FIRST_FRAME session=${session.id} elapsed_ms=$elapsed wall_ms=${session.firstFrameWall}")
                                }
                                "onLoadStarted", "onLoadCompleted", "onLoadCanceled", "onLoadError" -> {
                                    val info = args?.getOrNull(1) as? LoadEventInfo
                                    val data = args?.getOrNull(2) as? MediaLoadData
                                    if (info != null && data?.dataType == C.DATA_TYPE_MEDIA &&
                                        info.dataSpec.uri.toString() == session.source &&
                                        session.loadEvents++ < MAX_REQUESTS &&
                                        (session.firstFrameWall == 0L || method.name != "onLoadStarted")) {
                                        Log.i(TAG, "MEDIA_LOAD session=${session.id} event=${method.name} " +
                                            "task=${info.loadTaskId} elapsed_ms=$elapsed " +
                                            "position=${info.dataSpec.position} length=${info.dataSpec.length} " +
                                            "load_ms=${info.loadDurationMs} body_bytes=${info.bytesLoaded} " +
                                            "content_range=${contentRange(info.responseHeaders)}")
                                    }
                                }
                            }
                        }
                        null
                    }
                }
            } as AnalyticsListener
            player.addAnalyticsListener(listener)
            session.analytics = listener
            Log.i(TAG, "ATTACH session=${session.id} wall_ms=${session.wall} " +
                "resume_ms=${player.currentPosition} cronet_attached=${engine.get() != null}")
        }
    }

    fun stop() {
        enabled = false
        val previous = active
        active = null
        detachAnalytics(previous)
        engine.get()?.let { old -> guarded { updateRequestListener(old, false) } }
        engine.clear()
    }
}
