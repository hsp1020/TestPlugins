package com.hsp1020.elevate

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.ViewTreeObserver
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import androidx.annotation.OptIn
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData

/** Temporary diagnostics only. No subtitle requests, selection or output mutations. */
@OptIn(UnstableApi::class)
internal object SubtitleDiagnostics {
    private const val TAG = "ElevateSubDiag"
    private val last = LruCache<String, String>(256)
    fun key(url: String?): String = url?.let { Integer.toHexString(it.hashCode()) } ?: "-"
    fun sub(s: SubtitleData?): String = if (s == null) "-" else
        "id=" + key(s.url) + " origin=" + s.origin + " lang=" + s.languageCode +
            " mime=" + s.mimeType + " scheme=" + s.url.substringBefore(':').takeIf {
                it in setOf("http", "https", "file", "content")
            } + " numeric=" + (s.url.toIntOrNull() != null)
    // Temporary download-list diagnostics. Never log request URLs or headers.
    fun dlText(value: String): String = value.replace('\n', ' ').replace('\r', ' ').take(300)
    fun dlRow(s: SubtitleData?): String = if (s == null) "-" else
        sub(s) + " source=" + when {
            ElevateSubtitleCacheHook.isEmbedded(s.url) -> "embedded"
            ElevateSubtitleCacheHook.isAnissia(s.url) -> "anissia"
            ElevateSubtitleCacheHook.isLocalPack(s.url) -> "local_pack"
            ElevateSubtitleCacheHook.isLocal(s.url) -> "translation"
            else -> "other"
        } + " name=[" + dlText(s.originalName) + "] suffix=[" + dlText(s.nameSuffix) + "]"
    fun log(event: String, data: String) {
        Log.i(TAG, "t=" + SystemClock.elapsedRealtime() + " event=" + event + " " + data)
    }
    // Temporary Google subtitle text trace. Split escaped fields to stay below Logcat's entry limit.
    fun translationText(trace: String, index: Int, stage: String, vararg fields: Pair<String, String?>) {
        val payload = fields.joinToString(" ") { (name, value) ->
            name + "=" + (value?.let { org.json.JSONObject.quote(it) } ?: "null")
        }
        // Preserve supplementary characters at chunk boundaries.
        val parts = ArrayList<String>()
        var start = 0
        while (start < payload.length) {
            var end = minOf(start + 700, payload.length)
            if (end < payload.length && Character.isHighSurrogate(payload[end - 1]) &&
                Character.isLowSurrogate(payload[end])) end--
            parts.add(payload.substring(start, end))
            start = end
        }
        parts.forEachIndexed { part, data ->
            log("BATCH_TRANSLATION_TEXT",
                "id=$trace index=$index stage=$stage part=${part + 1}/${parts.size} $data")
        }
    }
    // Failure diagnostics must not expose exception messages containing URLs or credentials.
    fun failure(error: Throwable): String {
        val message = error.message
        val reason = when {
            message == null -> "-"
            message.matches(Regex("http-[0-9]{3}")) -> message
            message in setOf("etag-changed", "range-size-changed", "content-range",
                "range-coverage", "missing-parts", "multipart-boundary", "single-part-206",
                "source-changed-before-index", "source-or-track-invalid", "extraction-timeout",
                "Native MKV subtitle index unavailable", "Native embedded subtitle index unavailable", "Check failed.", "Failed requirement.",
                "Required value was null.", "Missing ASS/SSA header") -> message
            else -> "(redacted)"
        }
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("com.hsp1020.elevate.") }
            ?: error.stackTrace.firstOrNull()
        return "error=${error.javaClass.simpleName} reason=$reason at=${frame ?: "-"}"
    }

    fun changed(event: String, identity: String, data: String) {
        val id = event + ":" + identity
        if (synchronized(last) { last.put(id, data) } != data) log(event, data)
    }
    fun cues(items: List<Cue>?): String {
        if (items == null) return "unavailable"
        return items.size.toString() + ":" + items.take(2).joinToString("|") { cue ->
            cue.text?.toString()?.take(100)?.replace('\n', ' ')?.replace('\r', ' ')
                ?: if (cue.bitmap != null) "<bitmap>" else "<empty>"
        }
    }
    // Media3 exposes setCues but not the SubtitleView's retained cue list.
    // Read the field only for diagnostics; a different host version may hide it.
    private val cueField by lazy {
        runCatching { SubtitleView::class.java.getDeclaredField("cues").apply { isAccessible = true } }.getOrNull()
    }
    @Suppress("UNCHECKED_CAST")
    fun viewCues(view: SubtitleView?): String = if (view == null) "absent" else
        cues(runCatching { cueField?.get(view) as? List<Cue> }.getOrNull())

    class Probe {
        private val main = Handler(Looper.getMainLooper())
        private var target: GeneratorPlayer? = null
        private var tree: ViewTreeObserver? = null
        private var listener: ViewTreeObserver.OnPreDrawListener? = null
        private var start = 0L
        private var lastFrame: String? = null
        private var frames = 0
        private var requested: String? = null
        private val timeout = Runnable { stop() }

        fun begin(player: GeneratorPlayer, url: String?) {
            stop()
            target = player
            requested = url
            start = SystemClock.elapsedRealtime()
            frames = 0
            lastFrame = null
            sample("BEFORE")
            main.postDelayed(timeout, 5000L)
            val observer = player.view?.viewTreeObserver ?: return
            if (!observer.isAlive) return
            val callback = ViewTreeObserver.OnPreDrawListener {
                frames++
                sample("PRE_DRAW")
                if (frames >= 600) stop()
                true
            }
            tree = observer
            listener = callback
            observer.addOnPreDrawListener(callback)
        }

        fun sample(stage: String) {
            val player = target ?: return
            if (SystemClock.elapsedRealtime() - start > 5000L) return
            runCatching {
                val media = player.playerView?.player
                val view = player.subView
                val output = view?.getChildAt(0)
                val extra = view?.let { v ->
                    (0 until v.childCount).mapNotNull { v.getChildAt(it) as? SubtitleView }
                        .joinToString("|") { "alpha=" + it.alpha + ":" + viewCues(it) }
                }
                val state = "requested=" + key(requested) +
                    " preferred=" + key(player.player.getCurrentPreferredSubtitle()?.url) +
                    " player=" + System.identityHashCode(media) +
                    " nativeView=" + System.identityHashCode(view) +
                    " nativeAlpha=" + output?.alpha + " nativeVisible=" + output?.isShown +
                    " playerCues=" + cues(media?.currentCues?.cues) +
                    " nativeCues=" + viewCues(view) + " overlays=" + extra
                if (stage == "BEFORE" || stage == "AFTER_DETACH" || state != lastFrame) {
                    log("SWITCH_" + stage, "dt=" + (SystemClock.elapsedRealtime() - start) +
                        " frame=" + frames + " " + state)
                    if (stage == "PRE_DRAW") lastFrame = state
                }
            }.onFailure { changed("PROBE_ERROR", stage, "stage=" + stage + " type=" + it.javaClass.simpleName) }
        }

        fun stop() {
            main.removeCallbacks(timeout)
            val old = listener
            if (old != null) tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(old)
            listener = null
            tree = null
            target = null
            requested = null
            lastFrame = null
        }
    }
}
