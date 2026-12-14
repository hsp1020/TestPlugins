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
internal object SubtitleSwitchDiagnostics {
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
            ElevateSubtitleCacheHook.isLocal(s.url) -> "translation"
            else -> "other"
        } + " name=[" + dlText(s.originalName) + "] suffix=[" + dlText(s.nameSuffix) + "]"
    fun log(event: String, data: String) {
        Log.i(TAG, "t=" + SystemClock.elapsedRealtime() + " event=" + event + " " + data)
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
                "Native MKV subtitle index unavailable", "Check failed.", "Failed requirement.",
                "Required value was null.", "Missing ASS/SSA header") -> message
            else -> "(redacted)"
        }
        val frame = error.stackTrace.firstOrNull { it.className.startsWith("com.hsp1020.elevate.") }
            ?: error.stackTrace.firstOrNull()
        return "error=${error.javaClass.simpleName} reason=$reason at=${frame ?: "-"}"
    }

    // Temporary translation integrity probe. Capture only subtitle payloads, never
    // request JSON, URLs, headers or configuration. Identical bytes are emitted once.
    private val trCaptured = LruCache<String, Boolean>(128)
    private val trFileLock = Any()
    fun trPayload(stage: String, identity: String, bytes: ByteArray, detail: String = "") {
        runCatching {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            log("TR_PAYLOAD", "stage=$stage id=$identity sha256=$hash bytes=${bytes.size} $detail")
            if (synchronized(trCaptured) { trCaptured.get(hash) != null }) return
            val compressed = java.io.ByteArrayOutputStream().apply {
                java.util.zip.GZIPOutputStream(this).use { it.write(bytes) }
            }.toByteArray()
            if (compressed.size <= 96 * 1024) {
                val encoded = android.util.Base64.encodeToString(compressed, android.util.Base64.NO_WRAP)
                val chunkSize = 1600
                val count = (encoded.length + chunkSize - 1) / chunkSize
                for (part in 0 until count) {
                    log("TR_DATA", "sha256=$hash part=${part + 1}/$count gzip64=" +
                        encoded.substring(part * chunkSize, minOf(encoded.length, (part + 1) * chunkSize)))
                }
            } else {
                // Large payloads stay out of logcat. Use a bounded app cache directory.
                val ctx = com.lagradost.cloudstream3.CloudStreamApp.context
                    ?: error("No application context")
                synchronized(trFileLock) {
                    val dir = java.io.File(ctx.externalCacheDir ?: ctx.cacheDir, "elevate-subdiag")
                    check(dir.isDirectory || dir.mkdirs())
                    val file = java.io.File(dir, "$hash.bin")
                    if (!file.isFile) {
                        val temp = java.io.File.createTempFile("trace-", ".tmp", dir)
                        try {
                            temp.writeBytes(bytes)
                            check(temp.renameTo(file))
                        } finally { temp.delete() }
                    }
                    var total = 0L
                    var kept = 0
                    dir.listFiles()?.filter { it.extension == "bin" }
                        ?.sortedByDescending { if (it == file) Long.MAX_VALUE else it.lastModified() }
                        ?.forEach {
                            if (kept < 16 && total + it.length() <= 32L * 1024 * 1024) {
                                total += it.length()
                                kept++
                            } else if (it != file) it.delete()
                        }
                    log("TR_DATA_FILE", "sha256=$hash path=${file.absolutePath}")
                }
            }
            synchronized(trCaptured) { trCaptured.put(hash, true) }
        }.onFailure { log("TR_CAPTURE_ERROR", "stage=$stage id=$identity type=${it.javaClass.simpleName}") }
    }

    fun trFile(stage: String, identity: String, file: java.io.File, detail: String = "") {
        runCatching {
            if (!file.isFile || file.length() > 8L * 1024 * 1024) {
                log("TR_FILE_UNAVAILABLE", "stage=$stage id=$identity size=${file.length()}")
            } else trPayload(stage, identity, file.readBytes(), detail)
        }.onFailure { log("TR_CAPTURE_ERROR", "stage=$stage id=$identity type=${it.javaClass.simpleName}") }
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
