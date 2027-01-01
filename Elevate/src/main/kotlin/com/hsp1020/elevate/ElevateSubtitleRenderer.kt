package com.hsp1020.elevate

import android.content.Context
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
import androidx.media3.extractor.text.ttml.TtmlParser
import androidx.annotation.OptIn
import androidx.fragment.app.FragmentActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.player.CustomDecoder
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyle
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.CacheControl
import okhttp3.Request
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
internal object ElevateSubtitleLoader {
    data class TimedCues(val startTimeMs: Long, val endTimeMs: Long, val cues: List<Cue>)
    data class Prepared(
        val cues: List<TimedCues>, val timeline: SubtitleTimeline,
        val preserveAssLayout: Boolean = false,
        // Keep only small ordinary external files in the existing four-entry
        // cue cache so a following translation can reuse the exact source bytes.
        val sourceBytes: ByteArray? = null,
        val mimeType: String = MimeTypes.APPLICATION_SUBRIP,
        val drawingFixEnabled: Boolean = false,
        val sourceEntry: Entry? = null,
        // Native output stays in charge until alignment succeeds.
        val analysisOnly: Boolean = false,
        // Full original script (not Media3's drawing-filtered display copy).
        // Used only by the existing native libass renderer, including retimed output.
        val assScript: ByteArray? = null,
        val encodingPolicy: String? = null
    ) {
        fun matchesDrawingPolicy() = !preserveAssLayout || drawingFixEnabled == AssDrawingFix.enabled
        fun matchesEncodingPolicy() = encodingPolicy == null || encodingPolicy == currentEncodingPolicy()
        fun matchesDecodingPolicy() = matchesDrawingPolicy() && matchesEncodingPolicy()
    }

    // Same preference key and automatic (empty) value as the host CustomDecoder.
    fun currentEncodingPolicy(): String = CloudStreamApp.context?.let { ctx ->
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            .getString(ctx.getString(com.lagradost.cloudstream3.R.string.subtitles_encoding_key), null)
            ?.takeUnless(String::isBlank)
    }.orEmpty()

    data class Entry(val originalUrl: String, val headers: Map<String, String>, val embedded: Boolean,
                     val ttml: Boolean = false)

    fun entryFor(subtitle: SubtitleData): Entry? {
        val embedded = subtitle.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        if (!embedded && !isSubtitleRequestUrl(subtitle.url)) return null
        return Entry(subtitle.url, subtitle.headers.orEmpty(), embedded,
            subtitle.mimeType == MimeTypes.APPLICATION_TTML)
    }

    /** Common external decode route for selection, auto-sync and whole-track summaries. */
    suspend fun loadExternal(context: Context?, sub: SubtitleData, entry: Entry,
                             sourceReferer: () -> String?): Prepared =
        when {
            ElevateSubtitleCacheHook.isOnline(sub.url) -> refresh(entry, sourceReferer())
            ElevateSubtitleCacheHook.isLocal(sub.url) -> {
                val file = ElevateSubtitleCacheHook.resolveAliasFile(
                    context ?: error("Player detached"), sub.url)
                    ?: error("Subtitle cache expired")
                fromTranslation(Uri.fromFile(file).toString())
            }
            sub.origin == SubtitleOrigin.DOWNLOADED_FILE -> fromTranslation(sub.url)
            else -> refresh(entry, sourceReferer())
        }

    private var refreshBaseClient: OkHttpClient? = null
    private var refreshClient: OkHttpClient? = null

    @Synchronized
    private fun noCacheClient(): OkHttpClient {
        val base = app.baseClient
        refreshClient?.takeIf { refreshBaseClient === base }?.let { return it }
        return base.newBuilder().cache(null).readTimeout(30, TimeUnit.SECONDS).build().also {
            refreshBaseClient = base
            refreshClient = it
        }
    }
    private val cacheControl = CacheControl.Builder().noCache().noStore().build()
    private const val MAX_SUB_BYTES = 4 * 1024 * 1024
    private class HttpFailure(val status: Int) : IOException("HTTP $status")
    // Mark failures of the HTTP transport, never exceptions from subtitle parsing/rendering.
    internal open class DownloadFailure(cause: IOException) : IOException(cause.message, cause) {
        val httpStatus: Int? = generateSequence<Throwable>(cause) { it.cause?.takeUnless { next -> next === it } }
            .take(16).filterIsInstance<HttpFailure>().firstOrNull()?.status
    }
    internal fun downloadFailure(error: Throwable): DownloadFailure? =
        generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
            .take(16).filterIsInstance<DownloadFailure>().firstOrNull()

    private fun failureDetail(error: IOException): String =
        if (error is HttpFailure) "status=${error.status}" else "type=${error.javaClass.simpleName}"
    private fun retryTrace(id: String, stage: String, detail: String) {
        android.util.Log.i("ElevateSubReferer", "$stage track=$id $detail")
    }
    private fun retryEnabled() = CloudStreamApp.context?.let {
        ElevateFeaturePrefs.enabled(it, ElevateFeature.CUSTOM_SUBTITLE_RENDERER)
    } == true

    // Share only identical in-flight HTTP requests, not completed downloads.
    private data class DownloadKey(
        val client: OkHttpClient, val url: String, val headers: Map<String, List<String>>, val max: Int,
        val referers: List<String>
    )
    private class Download(val task: Deferred<ByteArray>, var users: Int = 0)
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = mutableMapOf<DownloadKey, Download>()

    internal suspend fun readBytes(url: String, headers: Map<String, String>, max: Int,
                                   sourceReferer: String? = null,
                                   trace: AnissiaTrace? = null): ByteArray {
        if (ElevateSubtitleCacheHook.isLocal(url)) {
            val ctx = CloudStreamApp.context ?: error("Subtitle context unavailable")
            val file = ElevateSubtitleCacheHook.resolveAliasFile(ctx, url) ?: error("Subtitle cache expired")
            check(file.length() <= max) { "Subtitle exceeds limit" }
            return withContext(Dispatchers.IO) { file.readBytes() }
        }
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
        val client = noCacheClient()
        // The original provider headers always win on the initial request. A
        // supplied playback page is only a candidate, not proof of provenance.
        val page = sourceReferer?.toHttpUrlOrNull()?.newBuilder()
            ?.username("")?.password("")?.query(null)?.fragment(null)?.build()?.toString()
        val origin = request.url.newBuilder().username("").password("")
            .encodedPath("/").query(null).fragment(null).build().toString()
        val initial = request.header("Referer")?.toHttpUrlOrNull()?.toString()
        val referers = if (retryEnabled()) listOfNotNull(page, origin).distinct().filter { it != initial }
            else emptyList()
        val key = DownloadKey(client, request.url.toString(), request.headers.names().associate {
            it.lowercase(Locale.ROOT) to request.headers.values(it)
        }, max, referers)
        val download = synchronized(downloads) {
            downloads.getOrPut(key) {
                Download(downloadScope.async(start = CoroutineStart.LAZY) {
                    fetchWithReferers(request, referers,
                        { fetchBytes(client, it, max, trace) }, { it.size.toLong() })
                })
            }.also { it.users++ }
        }
        try {
            return download.task.await()
        } finally {
            val unused = synchronized(downloads) {
                if (--download.users == 0) {
                    if (downloads[key] === download) downloads.remove(key)
                    true
                } else false
            }
            if (unused) download.task.cancel()
        }
    }

    /** Archive-only streaming transport. Keep the same host client, headers, 403-only
     * Referer retry and cancellation rules as ordinary subtitle requests. The caller owns
     * the private temporary file, including cleanup on cancellation. */
    internal suspend fun readToFile(url: String, headers: Map<String, String>,
        target: java.io.File, max: Long, reserveBytes: Long, sourceReferer: String?,
        trace: AnissiaTrace? = null): Long {
        val requestUrl = subtitleRequestUrl(url)
        require(requestUrl.startsWith("https://", true) || requestUrl.startsWith("http://", true))
        val request = Request.Builder().url(requestUrl).cacheControl(cacheControl).apply {
            app.defaultHeaders.forEach { (name, value) -> header(name, value) }
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        val client = noCacheClient()
        val page = sourceReferer?.toHttpUrlOrNull()?.newBuilder()
            ?.username("")?.password("")?.query(null)?.fragment(null)?.build()?.toString()
        val origin = request.url.newBuilder().username("").password("")
            .encodedPath("/").query(null).fragment(null).build().toString()
        val initial = request.header("Referer")?.toHttpUrlOrNull()?.toString()
        val referers = if (retryEnabled()) listOfNotNull(page, origin).distinct().filter { it != initial }
            else emptyList()
        return fetchWithReferers(request, referers,
            { fetchFile(client, it, target, max, reserveBytes, trace) }, { it })
    }

    private suspend fun <T> fetchWithReferers(request: Request,
        referers: List<String>, download: suspend (Request) -> T,
        length: (T) -> Long): T {
        val id = SubtitleDiagnostics.key(request.url.toString())
        var failure: IOException
        try {
            return try {
                download(request)
            } catch (_: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                download(request)
            }
        } catch (e: HttpFailure) {
            currentCoroutineContext().ensureActive()
            retryTrace(id, "INITIAL_HTTP", failureDetail(e))
            if (e.status != 403) throw DownloadFailure(e)
            failure = e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            retryTrace(id, "INITIAL_FAILED", failureDetail(e))
            throw DownloadFailure(e)
        }
        if (!retryEnabled() || referers.isEmpty()) {
            retryTrace(id, "SKIPPED", "reason=${if (!retryEnabled()) "disabled" else "no_candidates"}")
            throw DownloadFailure(failure)
        }

        for ((index, referer) in referers.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!retryEnabled()) {
                retryTrace(id, "SKIPPED", "reason=disabled")
                break
            }
            val started = android.os.SystemClock.elapsedRealtime()
            retryTrace(id, "ATTEMPT", "attempt=${index + 1}/${referers.size}")
            try {
                val bytes = download(request.newBuilder().header("Referer", referer).build())
                retryTrace(id, "SUCCESS", "attempt=${index + 1} bytes=${length(bytes)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
                return bytes
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                failure = e
                retryTrace(id, "FAILED", "attempt=${index + 1} ${failureDetail(e)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - started}")
            }
        }
        retryTrace(id, "EXHAUSTED", failureDetail(failure))
        throw DownloadFailure(failure)
    }

    private suspend fun fetchBytes(client: OkHttpClient, request: Request, max: Int, trace: AnissiaTrace?): ByteArray =
        suspendCancellableCoroutine { continuation ->
            trace?.event("DOWNLOAD_ATTEMPT", "host=${request.url.host} referer=${request.header("Referer") != null}")
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    trace?.failure("DOWNLOAD_ERROR", e)
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            trace?.event("DOWNLOAD_HTTP", "mode=direct status=${response.code} host=${response.request.url.host} redirected=${response.priorResponse != null} bytes=${response.body?.contentLength()}")
                            if (!response.isSuccessful) throw HttpFailure(response.code)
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

    private suspend fun fetchFile(client: OkHttpClient, request: Request, target: java.io.File,
        max: Long, reserveBytes: Long, trace: AnissiaTrace?): Long =
        suspendCancellableCoroutine { continuation ->
            trace?.event("DOWNLOAD_ATTEMPT", "host=${request.url.host} referer=${request.header("Referer") != null}")
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    trace?.failure("DOWNLOAD_ERROR", e)
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val bytes = response.use {
                            trace?.event("DOWNLOAD_HTTP", "mode=direct status=${response.code} host=${response.request.url.host} redirected=${response.priorResponse != null} bytes=${response.body?.contentLength()}")
                            if (!response.isSuccessful) throw HttpFailure(response.code)
                            val body = response.body ?: throw IOException("Empty subtitle response")
                            if (max <= 0L || body.contentLength() > max) throw IOException("Subtitle storage budget exhausted")
                            if (!continuation.isActive) throw IOException("Cancelled")
                            var total = 0L
                            body.byteStream().use { stream ->
                                target.outputStream().use { out ->
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        if (!continuation.isActive) throw IOException("Cancelled")
                                        val count = stream.read(buffer)
                                        if (count < 0) break
                                        if (count > max - total || target.parentFile!!.usableSpace < reserveBytes + count)
                                            throw IOException("Subtitle storage budget exhausted")
                                        out.write(buffer, 0, count)
                                        total += count
                                    }
                                }
                            }
                            total
                        }
                        continuation.resume(bytes)
                    } catch (e: Exception) {
                        target.delete()
                        continuation.resumeWithException(e)
                    }
                }
            })
        }

    suspend fun refresh(entry: Entry, sourceReferer: String? = null): Prepared = withContext(Dispatchers.IO) {
        val bytes = readBytes(entry.originalUrl, entry.headers, MAX_SUB_BYTES, sourceReferer)
        check(bytes.isNotEmpty()) { "Empty subtitle" }
        val decoded = decode(bytes, entry.embedded, entry.ttml)
        decoded.copy(sourceBytes = bytes.takeIf { it.size <= 1024 * 1024 }, sourceEntry = entry)
    }

    suspend fun fromTranslation(fileUrl: String, encodingSensitive: Boolean = true): Prepared = withContext(Dispatchers.IO) {
        val bytes = readBytes(fileUrl, emptyMap(), MAX_SUB_BYTES)
        val ttml = Uri.parse(fileUrl).lastPathSegment?.substringAfterLast('.')?.lowercase(Locale.ROOT) in
            setOf("ttml", "xml")
        decode(bytes, ttmlHint = ttml, encodingSensitive = encodingSensitive)
            .copy(sourceEntry = Entry(fileUrl, emptyMap(), false, ttml))
    }

    suspend fun reparse(prepared: Prepared, sourceReferer: String? = null): Prepared? {
        val entry = prepared.sourceEntry ?: return null
        // Preserve the original sourceBytes contract. A translated display file
        // must not become the original-language input of a later Gemini request.
        val bytes = prepared.sourceBytes ?: readBytes(entry.originalUrl, entry.headers, MAX_SUB_BYTES, sourceReferer)
        return decode(bytes, entry.embedded, entry.ttml, encodingSensitive = prepared.encodingPolicy != null)
            .copy(sourceBytes = prepared.sourceBytes, sourceEntry = entry, analysisOnly = prepared.analysisOnly)
    }

    suspend fun preview(text: String): Prepared = withContext(Dispatchers.Default) {
        decode(text.toByteArray(Charsets.UTF_8), utf8 = true)
    }

    // CloudStream added an optional libass argument without retaining the old JVM
    // constructor. Resolve the installed host ABI once, independent of the build stubs.
    private val decoderConstructor by lazy {
        val decoderClass = CustomDecoder::class.java
        try {
            decoderClass.getConstructor(Format::class.java)
        } catch (_: NoSuchMethodException) {
            val assSupportClass = Class.forName(
                "com.lagradost.cloudstream3.ui.player.LibassSubtitleSupport",
                false,
                decoderClass.classLoader
            )
            decoderClass.getConstructor(Format::class.java, assSupportClass)
        }
    }

    private fun createDecoder(format: Format): CustomDecoder {
        val constructor = decoderConstructor
        // The Elevate overlay needs cue callbacks, not native libass rendering.
        return if (constructor.parameterTypes.size == 1) constructor.newInstance(format)
        else constructor.newInstance(format, null)
    }

    private suspend fun decode(input: ByteArray, utf8: Boolean = false, ttmlHint: Boolean = false,
                               encodingSensitive: Boolean = !utf8): Prepared = try {
        val bytes = if (ElevateSami.enabled) withContext(Dispatchers.Default) { ElevateSami.convert(input) ?: input } else input
        val preview = bytes.copyOfRange(0, minOf(bytes.size, 256)).toString(Charsets.UTF_8)
        check(!preview.contains("<html", true)) { "Unexpected HTML" }
        val detected = SubtitleFormat.playbackMime(bytes)
        val type = if (ttmlHint && detected == MimeTypes.APPLICATION_SUBRIP) MimeTypes.APPLICATION_TTML else detected
        val isAss = type == MimeTypes.TEXT_SSA
        val isTtml = type == MimeTypes.APPLICATION_TTML
        var prepared: Prepared
        do {
            prepared = withContext(Dispatchers.Default) {
                val encoding = if (encodingSensitive && !isTtml) currentEncodingPolicy() else null
                val script = if (isAss && ElevateLibassOverlay.available()) {
                    if (utf8) bytes else CloudStreamApp.context?.let { context ->
                        runCatching { ElevateSubtitleTranslation.readSourceText(context, bytes, false)
                            .toByteArray(Charsets.UTF_8).let { if (it.contentEquals(bytes)) bytes else it } }.getOrNull()
                    } ?: bytes
                } else null
                val fix = AssDrawingFix.enabled
                // TTML is XML: the host CustomDecoder rewrites the entire document
                // for text case/caption settings, which can corrupt XML tags and
                // embedded images. Use its same Media3 parser on original bytes.
                val decoder = if (isTtml) null else createDecoder(Format.Builder().setSampleMimeType(type).build())
                val parser: SubtitleParser = decoder ?: TtmlParser()
                val parsed = ArrayList<TimedCues>()
                val displayBytes = if (isAss && fix)
                    AssDrawingFilter.filter(bytes, 0, bytes.size) ?: bytes else bytes
                parser.parse(displayBytes, 0, displayBytes.size, SubtitleParser.OutputOptions.allCues()) { output ->
                    // CustomDecoder records unshifted timing before invoking this callback.
                    // Keep Media3's styled cues, without changing its global subtitle offset.
                    val timing = decoder?.currentSubtitleCues?.lastOrNull()
                    val start = if (isTtml) output.startTimeUs / 1000 else timing?.startTimeMs
                    val duration = if (isTtml) output.durationUs / 1000 else timing?.durationMs
                    if (start != null && duration != null && duration > 0 && (!isTtml || (start >= 0 && duration <= Long.MAX_VALUE - start)) &&
                        output.cues.any { !it.text.isNullOrBlank() || (isTtml && it.bitmap != null) }) {
                        parsed.add(TimedCues(start, if (isTtml) start + duration else timing!!.endTimeMs, output.cues.toList()))
                    }
                }
                ensureActive()
                val cues = parsed.sortedBy { it.startTimeMs }
                val timeline = SubtitleTimeline(
                    cues.map { it.startTimeMs }.toLongArray(), cues.map { it.endTimeMs }.toLongArray()
                )
                Prepared(cues, timeline, isAss, mimeType = type, drawingFixEnabled = fix,
                    assScript = script, encodingPolicy = encoding)
            }
        } while (!prepared.matchesDecodingPolicy())
        check(prepared.cues.isNotEmpty()) { "No valid subtitle cues" }
        prepared
    } catch (e: LinkageError) {
        // Existing caller fallbacks handle ordinary decode failures, not JVM linkage errors.
        throw IllegalStateException("Incompatible CloudStream subtitle decoder", e)
    }
}

/** Only active for the selected subtitle after an explicit successful refresh. */
@OptIn(UnstableApi::class)
internal class ElevateSubtitleOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var fragment: GeneratorPlayer? = null
    private var mediaPlayer: Player? = null
    private var original: SubtitleView? = null
    private var originalOutput: View? = null
    private var originalOutputAlpha = 1f
    private var overlay: SubtitleView? = null
    private var nativeAss: ElevateLibassOverlay? = null
    private var nativeMode = false
    private var liveMime: String? = null
    private var physicalAss = false
    private var lastPrepared: ElevateSubtitleLoader.Prepared? = null
    private var host: FragmentActivity? = null
    private var targetUrl: String? = null
    private var firstCueLogged = false
    private var firstCueCallback: ((Int, Boolean) -> Unit)? = null
    private var previewAllowed: (() -> Boolean)? = null
    private fun outputAllowed(candidate: GeneratorPlayer, url: String?) =
        previewAllowed?.invoke() ?: (candidate.player.getCurrentPreferredSubtitle()?.url == url)
    private var cues: List<ElevateSubtitleLoader.TimedCues> = emptyList()
    private var timeline: SubtitleTimeline? = null
    private var preserveAssLayout = false
    private var preserveTtmlLayout = false
    private var rendered: List<Int>? = null
    private var lastOffset = Long.MIN_VALUE
    private val tick = Runnable { synchronize() }
    private val pipListener = Consumer<PictureInPictureModeChangedInfo> { applyAppearance() }
    private val styleListener: (SaveCaptionStyle) -> Unit = {
        original?.post { if (fragment != null) { applyAppearance(); rendered = null; synchronize() } }
    }

    fun onPlayerEvent(cuesChanged: Boolean = true) {
        if (fragment != null) {
            ensureOutputVisible()
            synchronize(cuesChanged)
        }
    }

    fun onSubtitleOffsetChanged() {
        if (fragment == null) return
        // Core setSubtitleOffset() resets TextRenderer's position and native cues.
        // Retain the refreshed layer above the native output without reloading it.
        ensureOutputVisible()
        rendered = null
        synchronize()
    }

    private fun ensureOutputVisible() {
        val native = original ?: return
        val view = overlay
        val output = native.getChildAt(0)
        val repaired = output != null && output !== view && output.alpha != 0f
        if (repaired) output?.alpha = 0f
        if (view != null) {
            if (view.parent === native && native.indexOfChild(view) != native.childCount - 1)
                view.bringToFront()
            if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
            if (view.alpha != 1f) view.alpha = 1f
        }
        // Native libass is a different view and keeps the physical track selected.
        if (!physicalAss) nativeAss?.ensure()
    }

    fun usesTimeline(candidate: GeneratorPlayer, url: String, expected: SubtitleTimeline): Boolean =
        isAttached(candidate, url) && timeline === expected

    fun isAttached(candidate: GeneratorPlayer, url: String): Boolean =
        fragment === candidate && candidate.playerView?.player === mediaPlayer &&
            targetUrl == url && ((nativeMode && nativeAss != null) ||
                (overlay != null && overlay?.parent === original) || physicalAss)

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
               prepared: ElevateSubtitleLoader.Prepared,
               allowed: (() -> Boolean)? = null,
               onFirstCue: ((Int, Boolean) -> Unit)? = null) {
        val player = candidate.playerView?.player
        val native = candidate.subView
        val nativeOutput = native?.getChildAt(0)
        val selectedUrl = candidate.player.getCurrentPreferredSubtitle()?.url
        if (player == null || native == null || nativeOutput == null ||
            !(allowed?.invoke() ?: (selectedUrl == subtitleUrl))) return
        if (fragment === candidate && mediaPlayer === player && original === native &&
            targetUrl == subtitleUrl && isAttached(candidate, subtitleUrl)) {
            previewAllowed = allowed
            if (onFirstCue != null) firstCueCallback = onFirstCue
            if (liveMime == null) {
                if (lastPrepared !== prepared) configureOutput(prepared)
                return
            }
        }

        detach()
        val support = ElevateLibassOverlay.support(candidate.player)
        val bridge = support?.let { ElevateLibassOverlay.open(it, player) }
        // If the native host changed its ABI, do not draw a competing overlay.
        // The controller's existing late-external failure path can use native reload.
        if (support != null && bridge == null) return
        fragment = candidate
        mediaPlayer = player
        original = native
        originalOutput = nativeOutput
        originalOutputAlpha = nativeOutput.alpha
        firstCueLogged = false
        firstCueCallback = onFirstCue
        targetUrl = subtitleUrl
        previewAllowed = allowed
        nativeAss = bridge
        nativeOutput.alpha = 0f
        host = candidate.activity as? FragmentActivity
        host?.addOnPictureInPictureModeChangedListener(pipListener)
        SubtitlesFragment.applyStyleEvent += styleListener
        configureOutput(prepared)
        Unit
    }

    /** Media3 remains the streaming decoder/timeline source; Elevate owns the visible Cue view.
     * Physical ASS already has a separate libass output, so keep that single engine visible. */
    fun attachLive(candidate: GeneratorPlayer, subtitleUrl: String, mime: String, usePhysicalAss: Boolean,
                   cuesChanged: Boolean): Boolean {
        val player = candidate.playerView?.player ?: return false
        val native = candidate.subView ?: return false
        val output = native.getChildAt(0) ?: return false
        if (candidate.player.getCurrentPreferredSubtitle()?.url != subtitleUrl) return false
        if (fragment === candidate && mediaPlayer === player && original === native &&
            targetUrl == subtitleUrl && liveMime == mime && physicalAss == usePhysicalAss &&
            isAttached(candidate, subtitleUrl)) return true
        detach()
        val support = ElevateLibassOverlay.support(candidate.player)
        val bridge = if (usePhysicalAss) null else support?.let { ElevateLibassOverlay.open(it, player) }
        if (support != null && bridge == null && !usePhysicalAss) return false
        fragment = candidate
        mediaPlayer = player
        original = native
        originalOutput = output
        originalOutputAlpha = output.alpha
        targetUrl = subtitleUrl
        liveMime = mime
        physicalAss = usePhysicalAss
        nativeAss = bridge
        output.alpha = 0f
        host = candidate.activity as? FragmentActivity
        host?.addOnPictureInPictureModeChangedListener(pipListener)
        SubtitlesFragment.applyStyleEvent += styleListener
        if (!physicalAss) {
            bridge?.suppress()
            showCueView()
        }
        ensureOutputVisible()
        synchronize(cuesChanged)
        return isAttached(candidate, subtitleUrl)
    }

    fun usesLive(candidate: GeneratorPlayer, url: String): Boolean =
        liveMime != null && isAttached(candidate, url)

    private fun configureOutput(prepared: ElevateSubtitleLoader.Prepared) {
        liveMime = null
        physicalAss = false
        lastPrepared = prepared
        cues = prepared.cues
        timeline = prepared.timeline
        preserveAssLayout = prepared.preserveAssLayout
        preserveTtmlLayout = prepared.mimeType == MimeTypes.APPLICATION_TTML
        rendered = null
        val bridge = nativeAss
        val script = prepared.assScript
        if (bridge != null && script != null) {
            nativeMode = true
            // There must be only one visible renderer. Keep the host SubtitleView
            // suppressed but never create an extra cue overlay for native ASS.
            removeCueView()
            bridge.show(script, current = {
                val current = fragment
                current != null && current.playerView?.player === mediaPlayer &&
                    outputAllowed(current, targetUrl) && lastPrepared === prepared && nativeMode
            }) {
                if (lastPrepared === prepared && nativeMode && fragment != null) {
                    // Native parse/ABI failure: preserve existing no-reload cue fallback,
                    // while the old native layer stays suppressed.
                    nativeMode = false
                    bridge.suppress()
                    showCueView()
                    synchronize()
                }
            }
        } else {
            nativeMode = false
            bridge?.suppress()
            showCueView()
        }
        ensureOutputVisible()
        synchronize()
    }

    private fun removeCueView() {
        val view = overlay ?: return
        (view.parent as? FrameLayout)?.removeView(view)
        overlay = null
    }

    private fun showCueView() {
        val native = original ?: return
        if (overlay == null) {
            overlay = SubtitleView(native.context).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                native.addView(this, FrameLayout.LayoutParams(-1, -1))
            }
        }
        applyAppearance()
    }

    private fun applyAppearance() {
        val view = overlay ?: return
        val saved = SubtitlesFragment.getCurrentSavedStyle()
        SubtitlesFragment.setSubtitleViewStyle(view, saved, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && host?.isInPictureInPictureMode == true &&
            ElevateFeaturePrefs.enabled(view.context, ElevateFeature.PIP_SUBTITLES)) {
            view.setPadding(view.paddingLeft, 0, view.paddingRight, view.paddingBottom)
            view.translationY = 0f
            view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.5f)
            view.setBottomPaddingFraction(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION)
        } else {
            // Parent subView already applies subtitle elevation and control avoidance.
            view.translationY = 0f
        }
    }

    private fun Cue.Builder.applyOverlayStyle(style: SaveCaptionStyle) =
        SrtLayoutFix.styleCue(this, lastPrepared?.mimeType == MimeTypes.APPLICATION_SUBRIP, style)

    private fun synchronize(cuesChanged: Boolean = true) {
        main.removeCallbacks(tick)
        val candidate = fragment ?: return
        val player = mediaPlayer ?: return
        if (candidate.playerView?.player !== player ||
            !outputAllowed(candidate, targetUrl)) {
            detach()
            return
        }
        liveMime?.let { mime ->
            if (!physicalAss && cuesChanged) {
                val style = SubtitlesFragment.getCurrentSavedStyle()
                // Preserve bitmap bounds and native streaming layout; only apply the SRT whitespace rule to text.
                val decoded = player.currentCues.cues
                val visible = if (mime == MimeTypes.APPLICATION_SUBRIP)
                    SrtLayoutFix.nativeCues(decoded, style) ?: decoded
                else decoded
                overlay?.setCues(visible)
            }
            return
        }
        val offset = candidate.player.getSubtitleOffset()
        val offsetChanged = lastOffset != offset
        lastOffset = offset
        val time = player.currentPosition + offset
        if (nativeMode) {
            nativeAss?.ensure()
            // The native time renderer already applies the host manual offset.
            // While paused or on explicit offset edits, force a render at that same time.
            if (offsetChanged || !player.isPlaying) nativeAss?.renderAt(time)
            return
        }
        val view = overlay ?: return
        val indexes = timeline?.activeAt(time) ?: emptyList()
        if (indexes != rendered) {
            val style = SubtitlesFragment.getCurrentSavedStyle()
            val active = indexes.flatMap { index -> cues[index].cues }
            val visible = if (!preserveAssLayout && !preserveTtmlLayout && active.size > 1 &&
                active.all { !it.text.isNullOrBlank() && it.bitmap == null }) {
                // SRT has no ASS layout coordinates: stack overlapping dialogue in one cue.
                val text = SpannableStringBuilder()
                active.forEachIndexed { index, cue ->
                    if (index > 0) text.append('\n')
                    text.append(cue.text)
                }
                listOf(active.first().buildUpon().setText(text)
                    .applyOverlayStyle(style).build())
            } else {
                active.map { cue ->
                    // Apply the existing caption style only to TTML text; XML
                    // markup and image cues must never be rewritten.
                    if (preserveTtmlLayout && cue.bitmap != null) cue else
                    (if (preserveTtmlLayout) cue.buildUpon().applyStyle(style)
                     else cue.buildUpon().applyOverlayStyle(style)).apply {
                        if (preserveAssLayout || preserveTtmlLayout) {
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
            if (visible.isNotEmpty()) {
                val callback = firstCueCallback
                firstCueCallback = null
                callback?.invoke(visible.size, view.isShown)
            }
            if (!firstCueLogged && visible.isNotEmpty()) {
                firstCueLogged = true
                AnissiaTrace.track(targetUrl)?.event("PLAYER_FIRST_CUE", "id=${SubtitleDiagnostics.key(targetUrl)} position=${player.currentPosition} count=${visible.size} shown=${view.isShown}")
            }
            rendered = indexes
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
        if (original != null) SubtitlesFragment.applyStyleEvent -= styleListener
        val view = overlay
        if (view != null || nativeMode) Unit
        // Clear native cues before restoring alpha only while the previous track is still
        // selected. Same-track refresh/style/sync and already-switched tracks
        // must keep their current native cues.
        if (clearPreviousCues && original != null &&
            fragment?.player?.getCurrentPreferredSubtitle()?.url == targetUrl) {
            original?.setCues(emptyList())
        }
        nativeAss?.close()
        nativeAss = null
        nativeMode = false
        liveMime = null
        physicalAss = false
        lastPrepared = null
        removeCueView()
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
        firstCueCallback = null
        previewAllowed = null
        cues = emptyList()
        timeline = null
        preserveAssLayout = false
        preserveTtmlLayout = false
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

