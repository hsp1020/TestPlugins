package com.hsp1020.elevate

import android.os.Handler
import android.os.Looper
import android.os.Build
import android.text.SpannableStringBuilder
import android.view.View
import android.widget.FrameLayout
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import androidx.media3.extractor.text.SubtitleParser
import androidx.annotation.OptIn
import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.player.CustomDecoder
import com.lagradost.cloudstream3.ui.player.CustomDecoder.Companion.fixSubtitleAlignment
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import okhttp3.CacheControl
import okhttp3.Request
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import android.net.Uri
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin

// Normalize only the request URI; the native subtitle URL remains its identity.
internal fun subtitleRequestUrl(raw: String): String {
    val url = if (raw.startsWith("http:", true) || raw.startsWith("https:", true) ||
        raw.startsWith("//") || raw.startsWith("\\/\\/")) raw.replace("\\/", "/") else raw
    // Same protocol-relative fallback as CloudStream's SubtitleData.getFixedUrl().
    return if (url.startsWith("//")) "https:$url" else url
}

internal fun isSubtitleRequestUrl(raw: String): Boolean {
    val url = subtitleRequestUrl(raw)
    return url.startsWith("https://", true) || url.startsWith("http://", true) ||
        url.startsWith("content://", true) || url.startsWith("file://", true)
}

@OptIn(UnstableApi::class)
internal object ElevateSubtitleRefreshRegistry {
    data class TimedCues(val startTimeMs: Long, val endTimeMs: Long, val cues: List<Cue>)
    data class Prepared(
        val cues: List<TimedCues>, val timeline: SubtitleTimeline,
        val preserveAssLayout: Boolean = false,
        // Keep only small ordinary external files in the existing four-entry
        // cue cache so a following translation can reuse the exact source bytes.
        val sourceBytes: ByteArray? = null,
        val mimeType: String = MimeTypes.APPLICATION_SUBRIP
    )

    data class Entry(val originalUrl: String, val headers: Map<String, String>, val embedded: Boolean)

    fun entryFor(subtitle: SubtitleData): Entry? {
        val embedded = subtitle.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        if (!embedded && !isSubtitleRequestUrl(subtitle.url)) return null
        return Entry(subtitle.url, subtitle.headers.orEmpty(), embedded)
    }

    private var refreshBaseClient: OkHttpClient? = null
    private var refreshClient: OkHttpClient? = null

    @Synchronized
    private fun noCacheClient(): OkHttpClient {
        val base = app.baseClient
        refreshClient?.takeIf { refreshBaseClient === base }?.let { return it }
        return base.newBuilder().cache(null).build().also {
            refreshBaseClient = base
            refreshClient = it
        }
    }
    private val cacheControl = CacheControl.Builder().noCache().noStore().build()
    private const val MAX_SUB_BYTES = 4 * 1024 * 1024

    internal suspend fun readBytes(url: String, headers: Map<String, String>, max: Int): ByteArray {
        val requestUrl = subtitleRequestUrl(url)
        if (requestUrl.startsWith("content://", true) || requestUrl.startsWith("file://", true)) {
            return withContext(Dispatchers.IO) {
                val source = if (requestUrl.startsWith("content://", true)) {
                    CloudStreamApp.context?.contentResolver?.openInputStream(Uri.parse(requestUrl))
                } else {
                    java.io.File(java.net.URI(requestUrl)).inputStream()
                } ?: error("Subtitle URI unavailable")
                source.use { stream ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        ensureActive()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        check(out.size() + count <= max) { "Subtitle exceeds limit" }
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
            }
        }
        require(requestUrl.startsWith("https://", true) || requestUrl.startsWith("http://", true))
        val request = Request.Builder().url(requestUrl).cacheControl(cacheControl).apply {
            app.defaultHeaders.forEach { (name, value) -> header(name, value) }
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        return suspendCancellableCoroutine { continuation ->
            val call = noCacheClient().newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            check(response.isSuccessful) { "HTTP " + response.code }
                            val body = response.body ?: error("Empty subtitle response")
                            require(body.contentLength() <= max || body.contentLength() < 0)
                            body.byteStream().use { stream ->
                                val out = ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    if (!continuation.isActive) throw IOException("Cancelled")
                                    val count = stream.read(buffer)
                                    if (count < 0) break
                                    check(out.size() + count <= max) { "Subtitle response exceeds limit" }
                                    out.write(buffer, 0, count)
                                }
                                out.toByteArray()
                            }
                        }
                        continuation.resume(bytes)
                    } catch (e: Exception) {
                        continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    suspend fun refresh(entry: Entry): Prepared = withContext(Dispatchers.IO) {
        val bytes = readBytes(entry.originalUrl, entry.headers, MAX_SUB_BYTES)
        check(bytes.isNotEmpty()) { "Empty subtitle" }
        val decoded = decode(bytes)
        if (bytes.size <= 1024 * 1024) decoded.copy(sourceBytes = bytes) else decoded
    }

    suspend fun fromTranslation(fileUrl: String): Prepared = withContext(Dispatchers.IO) {
        val bytes = readBytes(fileUrl, emptyMap(), MAX_SUB_BYTES)
        SubtitleSwitchDiagnostics.trPayload("PLAYBACK_FILE", SubtitleSwitchDiagnostics.key(fileUrl), bytes)
        decode(bytes)
    }

    // Media3's SSA parser strips override tags but otherwise treats drawing
    // commands as text. Filter only the display copy, never upload/cache bytes.
    private val assOverride = Regex("""\{[^}]*\}""")
    private val drawingMode = Regex("""\\p\s*(-?\d+)""", RegexOption.IGNORE_CASE)

    private fun assDisplayBytes(bytes: ByteArray): ByteArray {
        // Reversible single-byte view: preserve UTF-8 and legacy codepage bytes
        // so the host decoder still receives the original character encoding.
        val script = bytes.toString(Charsets.ISO_8859_1)
        if (!drawingMode.containsMatchIn(script)) return bytes
        var events = false
        var columns = 0
        return script.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart('\uFEFF', ' ', '\t')
            if (trimmed.startsWith("[")) {
                events = trimmed.trimEnd().equals("[Events]", true)
                columns = 0
            } else if (events && trimmed.startsWith("Format:", true)) {
                val names = trimmed.substringAfter(':').split(',').map { it.trim() }
                columns = if (names.lastOrNull().equals("Text", true)) names.size else 0
            }
            if (!events || columns < 2 || !trimmed.startsWith("Dialogue:", true)) line
            else {
                val fields = line.split(',', limit = columns)
                if (fields.size != columns || !drawingMode.containsMatchIn(fields.last())) line
                else {
                    val raw = fields.last()
                    val visible = buildString {
                        var cursor = 0
                        var drawing = false
                        for (tag in assOverride.findAll(raw)) {
                            if (!drawing) append(raw, cursor, tag.range.first)
                            append(tag.value)
                            drawingMode.findAll(tag.value).forEach { mode ->
                                drawing = (mode.groupValues[1].toIntOrNull() ?: 0) > 0
                            }
                            cursor = tag.range.last + 1
                        }
                        if (!drawing) append(raw, cursor, raw.length)
                    }
                    fields.dropLast(1).joinToString(",") + "," + visible
                }
            }
        }.toByteArray(Charsets.ISO_8859_1)
    }

    suspend fun preview(text: String): Prepared = withContext(Dispatchers.Default) {
        decode(text.toByteArray(Charsets.UTF_8))
    }

    private suspend fun decode(bytes: ByteArray): Prepared {
        val preview = bytes.copyOfRange(0, minOf(bytes.size, 256)).toString(Charsets.UTF_8)
        check(!preview.contains("<html", true)) { "Unexpected HTML" }
        val type = ElevateSubtitleTranslation.subtitleMime(bytes)
        val isAss = type == MimeTypes.TEXT_SSA
        val prepared = withContext(Dispatchers.Default) {
            val decoder = CustomDecoder(Format.Builder().setSampleMimeType(type).build())
            val parsed = ArrayList<TimedCues>()
            val displayBytes = if (isAss) assDisplayBytes(bytes) else bytes
            decoder.parse(displayBytes, 0, displayBytes.size, SubtitleParser.OutputOptions.allCues()) { output ->
                // CustomDecoder records unshifted timing before invoking this callback.
                // Keep Media3's styled cues, without changing its global subtitle offset.
                val timing = decoder.currentSubtitleCues.lastOrNull()
                if (timing != null && timing.durationMs > 0 &&
                    output.cues.any { !it.text.isNullOrBlank() }) {
                    parsed.add(TimedCues(timing.startTimeMs, timing.endTimeMs, output.cues.toList()))
                }
            }
            ensureActive()
            val cues = parsed.sortedBy { it.startTimeMs }
            val timeline = SubtitleTimeline(
                cues.map { it.startTimeMs }.toLongArray(), cues.map { it.endTimeMs }.toLongArray()
            )
            Prepared(cues, timeline, isAss, mimeType = type)
        }
        check(prepared.cues.isNotEmpty()) { "No valid subtitle cues" }
        return prepared
    }
}

/** Only active for the selected subtitle after an explicit successful refresh. */
@OptIn(UnstableApi::class)
internal class ElevateRefreshedSubtitleOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var fragment: GeneratorPlayer? = null
    private var mediaPlayer: Player? = null
    private var original: SubtitleView? = null
    private var originalOutput: View? = null
    private var originalOutputAlpha = 1f
    private var overlay: SubtitleView? = null
    private var host: FragmentActivity? = null
    private var targetUrl: String? = null
    private var previewAllowed: (() -> Boolean)? = null
    private var previewRendered: ((Long, List<Cue>) -> Unit)? = null
    private fun outputAllowed(candidate: GeneratorPlayer, url: String?) =
        previewAllowed?.invoke() ?: (candidate.player.getCurrentPreferredSubtitle()?.url == url)
    private var cues: List<ElevateSubtitleRefreshRegistry.TimedCues> = emptyList()
    private var timeline: SubtitleTimeline? = null
    private var preserveAssLayout = false
    private var rendered: List<Int>? = null
    private var lastOffset = Long.MIN_VALUE
    private val tick = Runnable { synchronize() }
    private val pipListener = Consumer<PictureInPictureModeChangedInfo> { applyAppearance() }
    private val styleListener: (com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle) -> Unit = {
        overlay?.post { if (overlay != null) { applyAppearance(); rendered = null; synchronize() } }
    }

    fun onPlayerEvent() {
        if (overlay != null) {
            ensureOutputVisible()
            synchronize()
        }
    }

    fun onSubtitleOffsetChanged() {
        if (overlay == null) return
        // Core setSubtitleOffset() resets TextRenderer's position and native cues.
        // Retain the refreshed layer above the native output without reloading it.
        ensureOutputVisible()
        rendered = null
        synchronize()
    }

    private fun ensureOutputVisible() {
        val native = original ?: return
        val view = overlay ?: return
        val output = native.getChildAt(0)
        val reordered = view.parent === native &&
            native.indexOfChild(view) != native.childCount - 1
        val repaired = output != null && output !== view && output.alpha != 0f
        if (repaired) output?.alpha = 0f
        if (reordered) view.bringToFront()
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
        if (view.alpha != 1f) view.alpha = 1f
    }

    fun isAttached(candidate: GeneratorPlayer, url: String): Boolean =
        fragment === candidate && candidate.playerView?.player === mediaPlayer &&
            targetUrl == url && overlay != null && overlay?.parent === original

    fun bind(candidate: GeneratorPlayer) {
        if (fragment == null) return
        if (fragment !== candidate || candidate.playerView?.player !== mediaPlayer ||
            !outputAllowed(candidate, targetUrl) || candidate.subView !== original) {
            detach()
        } else if (candidate.player.getSubtitleOffset() != lastOffset) {
            // Native offset apply/reset emits a seek event, including while paused.
            rendered = null
            synchronize()
        }
    }

    fun attach(candidate: GeneratorPlayer, subtitleUrl: String,
               prepared: ElevateSubtitleRefreshRegistry.Prepared,
               allowed: (() -> Boolean)? = null,
               onRendered: ((Long, List<Cue>) -> Unit)? = null) {
        val parsed = prepared.cues
        val player = candidate.playerView?.player
        val native = candidate.subView
        val nativeOutput = native?.getChildAt(0)
        val selectedUrl = candidate.player.getCurrentPreferredSubtitle()?.url
        if (player == null || native == null || nativeOutput == null ||
            !(allowed?.invoke() ?: (selectedUrl == subtitleUrl))) {
            return
        }
        if (fragment === candidate && mediaPlayer === player &&
            original === native && targetUrl == subtitleUrl && overlay != null) {
            previewAllowed = allowed
            previewRendered = onRendered
            if (cues !== parsed) {
                cues = parsed
                timeline = prepared.timeline
                preserveAssLayout = prepared.preserveAssLayout
                rendered = null
                synchronize()
            }
            return
        }
        detach()
        fragment = candidate
        mediaPlayer = player
        original = native
        originalOutput = nativeOutput
        originalOutputAlpha = nativeOutput.alpha
        targetUrl = subtitleUrl
        previewAllowed = allowed
        previewRendered = onRendered
        cues = parsed
        timeline = prepared.timeline
        preserveAssLayout = prepared.preserveAssLayout
        val view = SubtitleView(native.context).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        // Inherit CloudStream's control-avoidance translation from the native subtitle view.
        native.addView(view, FrameLayout.LayoutParams(-1, -1))
        overlay = view
        nativeOutput.alpha = 0f
        SubtitleSwitchDiagnostics.log("OVERLAY_ATTACH", "id=${SubtitleSwitchDiagnostics.key(subtitleUrl)} nativeAlpha=${nativeOutput.alpha}")
        host = candidate.activity as? FragmentActivity
        host?.addOnPictureInPictureModeChangedListener(pipListener)
        SubtitlesFragment.applyStyleEvent += styleListener
        applyAppearance()
        synchronize()

    }

    private fun applyAppearance() {
        val view = overlay ?: return
        val saved = SubtitlesFragment.getCurrentSavedStyle()
        SubtitlesFragment.setSubtitleViewStyle(view, saved, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && host?.isInPictureInPictureMode == true) {
            view.setPadding(view.paddingLeft, 0, view.paddingRight, view.paddingBottom)
            view.translationY = 0f
            view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.5f)
            view.setBottomPaddingFraction(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION)
        } else {
            // Parent subView already applies subtitle elevation and control avoidance.
            view.translationY = 0f
        }
    }

    private fun synchronize() {
        main.removeCallbacks(tick)
        val candidate = fragment ?: return
        val player = mediaPlayer ?: return
        val view = overlay ?: return
        if (candidate.playerView?.player !== player ||
            !outputAllowed(candidate, targetUrl)) {
            detach()
            return
        }
        val offset = candidate.player.getSubtitleOffset()
        lastOffset = offset
        val time = player.currentPosition + offset
        val indexes = timeline?.activeAt(time) ?: emptyList()
        if (indexes != rendered) {
            val style = SubtitlesFragment.getCurrentSavedStyle()
            val active = indexes.flatMap { index -> cues[index].cues }
            val visible = if (!preserveAssLayout && active.size > 1 &&
                active.all { !it.text.isNullOrBlank() && it.bitmap == null }) {
                // SRT has no ASS layout coordinates: stack overlapping dialogue in one cue.
                val text = SpannableStringBuilder()
                active.forEachIndexed { index, cue ->
                    if (index > 0) text.append('\n')
                    text.append(cue.text)
                }
                listOf(active.first().buildUpon().setText(text)
                    .fixSubtitleAlignment().applyStyle(style).build())
            } else {
                active.map { cue ->
                    cue.buildUpon().fixSubtitleAlignment().applyStyle(style).apply {
                        if (preserveAssLayout) {
                            setLine(cue.line, cue.lineType)
                            setLineAnchor(cue.lineAnchor)
                            setPosition(cue.position)
                            setPositionAnchor(cue.positionAnchor)
                            setTextAlignment(cue.textAlignment)
                        }
                    }.build()
                }
            }
            view.setCues(visible)
            rendered = indexes
            previewRendered?.invoke(time, active)
        }
        if (!player.isPlaying) return
        val next = timeline?.nextAfter(time) ?: return
        val speed = player.playbackParameters.speed.coerceAtLeast(0.1f)
        val wait = ((next - time) / speed).toLong().coerceAtLeast(1L)
        main.postDelayed(tick, wait)
    }

    fun detach(clearPreviousCues: Boolean = false) {
        main.removeCallbacks(tick)
        host?.removeOnPictureInPictureModeChangedListener(pipListener)
        if (overlay != null) SubtitlesFragment.applyStyleEvent -= styleListener
        val view = overlay
        if (view != null) SubtitleSwitchDiagnostics.log("OVERLAY_DETACH", "id=${SubtitleSwitchDiagnostics.key(targetUrl)} " +
            "overlayCues=${SubtitleSwitchDiagnostics.viewCues(view)} nativeCues=${SubtitleSwitchDiagnostics.viewCues(original)} restoreAlpha=$originalOutputAlpha")
        // Clear native cues before restoring alpha only while the previous track is still
        // selected. Same-track refresh/style/sync and already-switched tracks
        // must keep their current native cues.
        if (clearPreviousCues && view != null &&
            fragment?.player?.getCurrentPreferredSubtitle()?.url == targetUrl) {
            original?.setCues(emptyList())
        }
        (view?.parent as? FrameLayout)?.removeView(view)
        originalOutput?.alpha = originalOutputAlpha
        // TextRenderer can replace its output when the subtitle offset changes.
        // Restore the current native output too if it is no longer the original view.
        original?.getChildAt(0)?.takeIf { it !== originalOutput && it !== view }
            ?.alpha = originalOutputAlpha
        originalOutput = null
        overlay = null
        original = null
        fragment = null
        mediaPlayer = null
        host = null
        targetUrl = null
        previewAllowed = null
        previewRendered = null
        cues = emptyList()
        timeline = null
        preserveAssLayout = false
        rendered = null
        lastOffset = Long.MIN_VALUE
    }
}

/** Immutable index built off the UI thread. Intervals are start-inclusive, end-exclusive. */
internal class SubtitleTimeline(private val starts: LongArray, private val ends: LongArray) {
    val boundaries = (starts.asSequence() + ends.asSequence()).distinct().sorted().toList().toLongArray()
    private val prefixEnds = LongArray(ends.size)

    init {
        require(starts.size == ends.size)
        var end = Long.MIN_VALUE
        for (index in starts.indices) {
            require(ends[index] > starts[index])
            require(index == 0 || starts[index - 1] <= starts[index])
            end = maxOf(end, ends[index])
            prefixEnds[index] = end
        }
    }

    fun activeAt(time: Long): List<Int> {
        var low = 0
        var high = prefixEnds.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (prefixEnds[middle] <= time) low = middle + 1 else high = middle
        }
        val active = ArrayList<Int>(2)
        for (index in low until starts.size) {
            if (starts[index] > time) break
            if (time < ends[index]) active.add(index)
        }
        return active
    }

    fun nextAfter(time: Long): Long? {
        var low = 0
        var high = boundaries.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (boundaries[middle] <= time) low = middle + 1 else high = middle
        }
        return boundaries.getOrNull(low)
    }
}
