package com.hsp1020.elevate

import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.widget.ProgressBar
import android.webkit.CookieManager
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import android.os.Build
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.MotionEvent
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebViewRenderProcess
import android.webkit.WebViewRenderProcessClient
import android.webkit.SslErrorHandler
import android.net.http.SslError
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.OutputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException

/** Match a registered post, not an entire host. Tistory's mobile path is the same post. */
internal fun anissiaCreatorPageKey(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val url = try { java.net.URI(raw) } catch (_: java.net.URISyntaxException) { return null }
    val scheme = url.scheme?.lowercase(Locale.ROOT)
    if ((scheme != "http" && scheme != "https") || url.rawUserInfo != null) return null
    val host = url.host?.lowercase(Locale.ROOT) ?: return null
    val defaultPort = if (scheme == "https") 443 else 80
    val port = url.port.takeUnless { it < 0 || it == defaultPort }
    val path = url.rawPath.orEmpty().trimEnd('/').ifEmpty { "/" }
    val post = if (path.startsWith("/m/")) path.removePrefix("/m/") else path.removePrefix("/")
    val tistoryPost = host.endsWith(".tistory.com") &&
        ((post.isNotEmpty() && post.all { it in '0'..'9' }) ||
            (post.startsWith("entry/") && post.length > 6))
    val authority = host + (port?.let { ":$it" } ?: "")
    return if (tistoryPost) "$authority/$post"
    else authority + path + (url.rawQuery?.let { "?$it" } ?: "")
}

/** One picker trace, shared by concurrent search and download jobs. Never log URL paths,
 * query strings, cookies, subtitle bodies, exception messages or raw JS console messages. */
internal class AnissiaTrace private constructor(private val id: String, private val start: Long, private val flow: String) {
    constructor() : this(java.util.UUID.randomUUID().toString().take(8), SystemClock.elapsedRealtime(), "picker")
    fun child(name: String) = AnissiaTrace(id, start, "$flow/$name")
    fun event(name: String, detail: String = "") {
        Log.i("ElevateAnissia", "$name trace=$id flow=$flow elapsedMs=${SystemClock.elapsedRealtime() - start} $detail")
    }
    fun failure(name: String, error: Throwable, detail: String = "") {
        val chain = generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
            .take(5).joinToString("/") { it.javaClass.simpleName }
        val frame = error.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}:${it.lineNumber}" }
        event(name, "$detail type=$chain frame=$frame")
    }
    companion object {
        // Retain only opaque track IDs, never player, context, URL or subtitle objects.
        private val tracks = object : LinkedHashMap<String, AnissiaTrace>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AnissiaTrace>?) = size > 128
        }
        fun bind(url: String, trace: AnissiaTrace) {
            val id = SubtitleDiagnostics.key(url)
            synchronized(tracks) { tracks[id] = trace }
            trace.event("TRACK_READY", "id=$id")
        }
        fun track(url: String?) = synchronized(tracks) { tracks[SubtitleDiagnostics.key(url)] }

        // Correlate titles across automatic and manual searches without recording search text.
        fun titleKey(value: String?): String {
            if (value == null) return "missing"
            val scripts = buildString {
                if (value.any { it in '가'..'힣' }) append("KO")
                if (value.any { it in 'ぁ'..'ヿ' }) append("Kana")
                if (value.any { it in '一'..'鿿' }) append("Han")
                if (value.any { it in 'a'..'z' || it in 'A'..'Z' }) append("Latin")
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .take(6).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            return "${value.length}/$scripts/$hash"
        }

        private val hostPattern = Regex("[a-zA-Z0-9.:-]{1,253}")
        fun host(url: String?): String = runCatching { Uri.parse(url.orEmpty()).host }
            .getOrNull()?.takeIf { it.matches(hostPattern) } ?: "-"
    }
}

internal fun anissiaImportLabel(context: Context): String =
    "${context.getString(R.string.player_load_subtitles_online)} (Anissia)"

/** Use exactly the work-title component of the player's metadata presentation. */
internal fun anissiaRequest(vm: PlayerGeneratorViewModel,
    presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
    metadata: LoadResponse? = vm.state.generatorState?.response, context: Context? = null,
    trace: AnissiaTrace? = null): ElevateAnissiaSearch.Request? {
    val state = vm.state.generatorState
    return anissiaRequest(state?.meta as? ResultEpisode, state?.meta as? ExtractorUri,
        metadata, state?.response?.let(presentation), context, trace, vm.state.instance, state?.id)
}

/** Shared by player, downloaded media and the native result/download generator. */
internal fun anissiaRequest(episode: ResultEpisode?, offline: ExtractorUri?,
    metadata: LoadResponse?, shown: ElevateMetadataSwap.PlayerPresentation?, context: Context?,
    trace: AnissiaTrace? = null, instance: Int? = null, mediaId: Int? = episode?.id
): ElevateAnissiaSearch.Request? {
    val header = context?.let { ctx -> offline?.parentId?.let {
        ctx.getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, it.toString())
    } }
    val saved = context?.let { ctx -> offline?.let { ElevateOfflineMedia.identity(ctx, it) } }
    val titleIdentity = context?.let { ElevateOfflineMedia.titleIdentity(it, offline?.parentId) }
    val display = shown?.title?.takeIf(String::isNotBlank)
    val title = listOfNotNull(display, episode?.headerName, offline?.headerName, metadata?.name, header?.name)
        .firstOrNull(String::isNotBlank)
    trace?.let {
        val source = when {
            display != null -> "presentation"
            episode?.headerName != null -> "episode"
            offline?.headerName != null -> "offline"
            metadata?.name != null -> "metadata"
            else -> "none"
        }
        it.event("TITLE_INPUT", "instance=$instance id=$mediaId source=$source page=${SubtitleDiagnostics.key(metadata?.url)} " +
            "selected=${AnissiaTrace.titleKey(title)} response=${metadata != null} " +
            "snapshot=${shown != null} locale=${shown?.locale} provider=${shown?.provider} " +
            "display=${AnissiaTrace.titleKey(shown?.title)} episode=${AnissiaTrace.titleKey(episode?.headerName)} " +
            "offline=${AnissiaTrace.titleKey(offline?.headerName)} metadata=${AnissiaTrace.titleKey(metadata?.name)} " +
            "original=${AnissiaTrace.titleKey(shown?.sync?.get("metadata_swap_original_title"))}")
    }
    if (title.isNullOrBlank()) return null
    val row = episode?.let { shown?.present(it) ?: it }
    val type = row?.tvType ?: offline?.tvType ?: metadata?.type ?: header?.type
    val movie = type?.isMovieType() == true
    val sync = metadata?.syncData.orEmpty() + shown?.sync.orEmpty()
    val ids = ElevateMediaIdentity.collect(metadata, episodeData = episode?.data, extraSync = shown?.sync,
        urls = listOfNotNull(header?.url)).merge(saved?.let {
        ElevateMediaIdentity.Ids(it.imdb, it.tmdb, it.mal, it.anilist, it.kitsu, it.simkl, it.original,
            it.imdbSeason, it.imdbEpisode)
    } ?: ElevateMediaIdentity.Ids()).merge(titleIdentity?.let {
        ElevateMediaIdentity.Ids(it.imdb, it.tmdb, it.mal, it.anilist, it.kitsu, it.simkl, it.original)
    } ?: ElevateMediaIdentity.Ids())
    val season = if (movie) null else row?.season ?: offline?.season
    val number = if (movie) null else row?.episode ?: offline?.episode
    val sourceSeason = ids.imdbSeason ?: season
    val cachedAnissia = if (offline != null && header != null && context != null && mediaId != null)
        ElevateSubtitleCacheHook.hasAnissiaBinding(context, header.apiName to mediaId) else false
    if (!ElevateMediaIdentity.anime(metadata, row, ids, sync, extraType = offline?.tvType ?: header?.type,
            cachedAnime = (context?.let { ElevateOfflineMedia.anime(it, offline?.parentId) } == true ||
                saved?.anime == true || titleIdentity?.anime == true || cachedAnissia).takeIf { it },
            extraTags = shown?.genres, traceFeature = "ANISSIA",
            cachedSourceAnime = {
                !movie && ElevateAnimeIdResolver.cachedSourceKitsuEpisode(ids.imdb, sourceSeason,
                    ids.imdbEpisode ?: number, sync["metadata_kitsu_imdb_episodes"])
            })) return null
    fun year(value: String?) = value?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2100 }
    val seasonYear = sourceSeason?.let { sn ->
        runCatching { org.json.JSONObject(sync["metadata_season_years"].orEmpty()).optInt(sn.toString()) }
            .getOrNull()?.takeIf { it in 1800..2100 }
    }
    val firstYear = sourceSeason?.let { sn ->
        year(ElevateEpisodeMapping.sourceEpisodeStatuses(sync)[sn to 1]?.date)
            ?: ElevateMediaIdentity.episodes(metadata).filter { (it.season ?: 1) == sn && it.episode == 1 }
                .mapNotNull { ep -> ep.date?.let { date ->
                    java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                        timeInMillis = date
                    }.get(java.util.Calendar.YEAR).takeIf { it in 1800..2100 }
                } }.distinct().singleOrNull()
    }
    val mapping = ElevateMediaIdentity.seasonMapping(sync, ids, sourceSeason)
    return ElevateAnissiaSearch.Request(title, season, number, seasonYear ?: firstYear, ids.tmdb, movie,
        ids = ids, mapping = mapping, sourceSeason = sourceSeason,
        preferredTitles = listOfNotNull(display, shown?.sync?.get("metadata_swap_original_title")),
        fallbackYear = metadata?.year?.takeIf { movie || sourceSeason == 1 },
        yearSource = if (seasonYear != null) "SEASON_METADATA" else if (firstYear != null) "SEASON_E1" else null)

}

private const val ANISSIA_CACHE_DIRECTORY = "elevate-anissia"

internal fun isAnissiaDownloadedSubtitle(context: Context, subtitle: SubtitleData): Boolean {
    if (ElevateSubtitleCacheHook.isAnissia(subtitle.url)) return true
    if (subtitle.origin != SubtitleOrigin.DOWNLOADED_FILE) return false
    val uri = Uri.parse(subtitle.url)
    val path = uri.path ?: return false
    return uri.scheme == "file" && File(path).parentFile == File(context.cacheDir, ANISSIA_CACHE_DIRECTORY)
}

internal fun freshAnissiaFile(context: Context, name: String): File? {
    if (name.isBlank() || File(name).name != name || name.startsWith(".") ||
        name.substringAfterLast('.').lowercase(Locale.ROOT) !in setOf("srt", "ssa", "ass", "vtt", "smi", "sami")) return null
    val directory = File(context.cacheDir, ANISSIA_CACHE_DIRECTORY)
    val file = File(directory, name)
    return runCatching { file.takeIf {
        it.isFile && it.length() > 0 && it.length() <= 40L * 1024 * 1024 &&
            it.canonicalFile.parentFile == directory.canonicalFile &&
            System.currentTimeMillis() - it.lastModified() in 0 until ElevateSubtitleTranslation.CACHE_TTL_MS
    } }.getOrNull()
}

internal fun anissiaOnline(context: Context): Boolean = runCatching {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return@runCatching false
    if (Build.VERSION.SDK_INT >= 23) {
        manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } else {
        @Suppress("DEPRECATION")
        manager.activeNetworkInfo?.isConnected == true
    }
}.getOrDefault(false)

internal fun importNativeSubtitles(fragment: GeneratorPlayer, rows: List<SubtitleData>) {
    AnissiaTrace.track(rows.first().url)?.event("PLAYER_NATIVE_IMPORT", "reload=true count=${rows.size}")
    GeneratorPlayer::class.java.getDeclaredMethod("addAndSelectSubtitles", Array<SubtitleData>::class.java)
        .apply { isAccessible = true }.invoke(fragment, rows.toTypedArray() as Any)
}

/** Read validated Info-ZIP Unicode Path fields; payloads are still read by ZipFile. */
internal object AnissiaZipNames {
    data class Name(val value: String, val size: Long, val crc: Long)

    fun read(bytes: ByteArray, entryCount: Int): Map<Int, Name> =
        read(bytes.size.toLong(), entryCount) { pos, length ->
            bytes.copyOfRange(pos.toInt(), pos.toInt() + length)
        }

    fun read(file: File, entryCount: Int): Map<Int, Name> =
        RandomAccessFile(file, "r").use { stream ->
            read(stream.length(), entryCount) { pos, length ->
                ByteArray(length).also { stream.seek(pos); stream.readFully(it) }
            }
        }

    private fun read(size: Long, entryCount: Int, chunk: (Long, Int) -> ByteArray): Map<Int, Name> {
        if (size < 22) return emptyMap()
        val tailLength = minOf(size, 65557L).toInt()
        val tail = ByteBuffer.wrap(chunk(size - tailLength, tailLength)).order(ByteOrder.LITTLE_ENDIAN)
        fun u16(b: ByteBuffer, i: Int) = b.getShort(i).toInt() and 0xffff
        fun u32(b: ByteBuffer, i: Int) = b.getInt(i).toLong() and 0xffffffffL
        val end = (tailLength - 22 downTo 0).firstOrNull { i ->
            u32(tail,i) == 0x06054b50L && i + 22 + u16(tail,i+20) == tailLength
        } ?: return emptyMap()
        // ZIP64/multidisk retain the platform names, as before.
        if (u16(tail,end+4) != 0 || u16(tail,end+6) != 0 ||
            u16(tail,end+8) != entryCount || u16(tail,end+10) != entryCount) return emptyMap()
        var position = u32(tail,end+16)
        val limit = position + u32(tail,end+12)
        if (limit > size - tailLength + end) return emptyMap()
        val names = mutableMapOf<Int, Name>()
        for (index in 0 until entryCount) {
            if (position + 46 > limit) return emptyMap()
            val header = ByteBuffer.wrap(chunk(position,46)).order(ByteOrder.LITTLE_ENDIAN)
            if (u32(header,0) != 0x02014b50L) return emptyMap()
            val nameLength = u16(header,28)
            val extraLength = u16(header,30)
            val next = position + 46 + nameLength + extraLength + u16(header,32)
            if (next > limit) return emptyMap()
            val data = chunk(position+46,nameLength+extraLength)
            val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            var extra = nameLength
            while (extra + 4 <= data.size) {
                val id = u16(b,extra)
                val length = u16(b,extra+2)
                val at = extra + 4
                if (at + length > data.size) break
                if (id == 0x7075 && length > 5 && data[at] == 1.toByte() &&
                    CRC32().apply { update(data,0,nameLength) }.value == u32(b,at+1)) {
                    val name = try {
                        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data,at+5,length-5)).toString()
                    } catch (_: CharacterCodingException) { null }
                    if (!name.isNullOrBlank() && name.none(Char::isISOControl))
                        names[index] = Name(name,u32(header,24),u32(header,16))
                    break
                }
                extra = at + length
            }
            position = next
        }
        return names
    }
}

/** Only downloaded, validated subtitle payloads are given to the native player. */
private object AnissiaFiles {
    private const val TTL = ElevateSubtitleTranslation.CACHE_TTL_MS

    fun supportsSubtitleExtension(ext: String): Boolean = when (ext) {
        "ass", "ssa", "srt", "vtt", "smi", "sami" -> true
        else -> false
    }

    fun supportsArchiveExtension(ext: String) = ext in setOf("zip", "7z", "rar")
    private class SizeLimit : IOException("Insufficient storage or memory for subtitle")
    private fun heapAvailable(): Long = Runtime.getRuntime().let {
        (it.maxMemory() - it.totalMemory() + it.freeMemory()).coerceAtLeast(0L)
    }
    private fun entryLimit(): Int = (heapAvailable()/16).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    private fun reserve(folder: File) = folder.usableSpace / 10
    private fun budget(folder: File) = (folder.usableSpace - reserve(folder)).coerceAtLeast(0L)
    private suspend fun copyDownload(input: InputStream, file: File, maximum: Long, reserved: Long): Long {
        var size = 0L
        val buffer = ByteArray(8192)
        file.outputStream().use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n > maximum-size || file.parentFile!!.usableSpace < reserved+n) throw SizeLimit()
                out.write(buffer,0,n); size += n
            }
        }
        return size
    }
    private fun digest(file: File): String = file.inputStream().use { input ->
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            md.update(buffer,0,n)
        }
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private suspend fun bounded(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            if (n > limit - out.size()) throw SizeLimit()
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun textSubtitle(bytes: ByteArray): Pair<String, ByteArray>? {
        val text = ElevateSami.decodeText(bytes) ?: return null
        if (text.trimStart().startsWith("<SAMI", true)) {
            return ElevateSami.toSrt(text)?.let { "srt" to it }
        }
        val mime = ElevateSubtitleTranslation.subtitleMime(text.toByteArray(Charsets.UTF_8))
        val ext = when {
            mime == "text/x-ssa" && text.contains("[Events]", true) &&
                text.contains("Dialogue:", true) -> "ass"
            mime == "text/vtt" && text.trimStart().startsWith("WEBVTT", true) -> "vtt"
            Regex("""(?m)\d{1,2}:\d{2}:\d{2}[,.]\d{3}\s*-->\s*\d{1,2}:\d{2}:\d{2}[,.]\d{3}""")
                .containsMatchIn(text) -> "srt"
            else -> return null
        }
        return ext to text.toByteArray(Charsets.UTF_8)
    }

    class RejectedArchive(
        val notice: String = "No valid subtitles in this ZIP",
        val reason: String = "no_unique_valid_subtitle"
    ) : Exception()

    private fun archiveKind(file: File): String? {
        val bytes = ByteArray(8)
        val n = file.inputStream().use { it.read(bytes) }
        fun matches(vararg magic: Int) = n >= magic.size && magic.indices.all { (bytes[it].toInt() and 255) == magic[it] }
        return when {
            matches(0x50,0x4b) -> "zip"
            matches(0x37,0x7a,0xbc,0xaf,0x27,0x1c) -> "7z"
            matches(0x52,0x61,0x72,0x21,0x1a,0x07,0x00) ||
                matches(0x52,0x61,0x72,0x21,0x1a,0x07,0x01,0x00) -> "rar"
            else -> null
        }
    }

    data class Entry(val name: String, val content: Pair<String, File>,
        val evidence: List<AnissiaEpisodeEvidence.Span>) {
        val singleEpisode get() = evidence.singleOrNull()?.takeUnless { it.multiple }
    }
    data class Bundle(val entries: List<Entry>, val archive: Boolean, val creator: String, val source: String)
    data class Pending(val bundle: Bundle, val entry: Entry)

    private fun safePath(path: String): String? {
        val value = path.replace('\\','/')
        if (value.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(value) ||
            value.any(Char::isISOControl) || value.split('/').any { it == ".." }) return null
        return value.takeIf { it.isNotBlank() }
    }

    private fun stage(ctx: Context, content: Pair<String, ByteArray>): Pair<String, File> {
        val folder = dir(ctx)
        val file = File(folder, "payload-${digest(content.second)}.${content.first}")
        synchronized(this) { write(file, content.second) }
        return content.first to file
    }

    private suspend fun unpack(
        file: File, ctx: Context, request: ElevateAnissiaSearch.Request, creator: String,
        source: String, filename: String, trace: AnissiaTrace
    ): Bundle? {
        val kind = archiveKind(file)
        val parent = safePath(filename)?.substringBeforeLast('/', "").orEmpty()
        fun entry(path: String, content: Pair<String, ByteArray>) = Entry(
            path.substringAfterLast('/').substringAfterLast('\\'), stage(ctx, content),
            AnissiaEpisodeEvidence.fileSpans(path))
        trace.event("SUBTITLE_EXTRACT_START", "bytes=${file.length()} season=${request.season} episode=${request.episode} archive=$kind")
        if (kind == null) {
            val parsed = file.inputStream().use { bounded(it, entryLimit()) }
            return textSubtitle(parsed)?.let { content ->
                Bundle(listOf(entry(filename, content)), false, creator, source)
            }.also { trace.event("SUBTITLE_EXTRACT_RESULT", "archive=false valid=${it != null}") }
        }
        val candidates = mutableListOf<Entry>()
        val names = HashSet<String>()
        val context = currentCoroutineContext()
        val maxExpanded = budget(dir(ctx))
        val maxMetadata = heapAvailable()/8
        var metadata = 0L
        var expanded = 0L
        var count = 0
        fun validate(path: String, size: Long, directory: Boolean, solid: Boolean = false): String? {
            context.ensureActive()
            count++
            metadata += path.length.toLong()*2 + 256
            if (metadata > maxMetadata) throw SizeLimit()
            if (solid && !directory) {
                if (size < 0L || size > maxExpanded-expanded) throw SizeLimit()
                expanded += size
            }
            val normalized = safePath(path) ?: throw RejectedArchive("Unsafe path in subtitle archive", "unsafe_path")
            if (directory || !supportsSubtitleExtension(normalized.substringAfterLast('.', "").lowercase(Locale.ROOT))) return null
            if (!names.add(normalized)) throw RejectedArchive("Duplicate subtitle filename in archive", "duplicate_entry")
            if (size < 0L || size > entryLimit() || (!solid && size > maxExpanded-expanded)) throw SizeLimit()
            return if (parent.isEmpty()) normalized else "$parent/$normalized"
        }
        fun accept(path: String, payload: ByteArray, expected: Long, crc: Long? = null, solid: Boolean = false) {
            if (expected != payload.size.toLong() || (crc != null && CRC32().apply { update(payload) }.value != crc))
                throw RejectedArchive("A subtitle entry is damaged", "entry_integrity")
            if (!solid) expanded += payload.size
            textSubtitle(payload)?.let { subtitle ->
                val parsed = entry(path, subtitle)
                trace.event("ZIP_ENTRY_VALID", "index=$count evidence=${parsed.evidence.take(6)} bytes=${payload.size} output=${subtitle.first}")
                candidates += parsed
            } ?: trace.event("ZIP_ENTRY_SKIP", "index=$count reason=invalid_subtitle")
        }
        try {
            when (kind) {
                "zip" -> {
                    val reader = try { ZipFile(file) } catch (e: ZipException) {
                        if (Build.VERSION.SDK_INT < 24) throw e
                        try { ZipFile(file, java.nio.charset.Charset.forName("MS949")) }
                        catch (_: Exception) { ZipFile(file, Charsets.ISO_8859_1) }
                    }
                    reader.use { zip ->
                        if (zip.size().toLong()*256 > maxMetadata) throw SizeLimit()
                        val unicodeNames = AnissiaZipNames.read(file, zip.size())
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val item = entries.nextElement()
                            val ext = item.name.substringAfterLast('.', "")
                            val path = unicodeNames[count]?.takeIf {
                                it.crc == item.crc && it.size == item.size &&
                                    it.value.substringAfterLast('.', "").equals(ext, true)
                            }?.value ?: item.name
                            trace.event("ZIP_ENTRY", "index=${count+1} key=${AnissiaTrace.titleKey(path)} unicode=${path != item.name} directory=${item.isDirectory} size=${item.size} compressed=${item.compressedSize}")
                            val safe = validate(path,item.size,item.isDirectory) ?: continue
                            val payload = zip.getInputStream(item).use { bounded(it, minOf(entryLimit().toLong(), maxExpanded-expanded).toInt()) }
                            accept(safe,payload,item.size,item.crc)
                        }
                    }
                }
                "7z" -> {
                    if (Build.VERSION.SDK_INT < 26) throw RejectedArchive("7z requires Android 8 or newer", "android_version")
                    SevenZFile.builder().setFile(file).setMaxMemoryLimitKb((heapAvailable()/4096).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).get().use { archive ->
                        while (true) {
                            val item = archive.nextEntry ?: break
                            val safe = validate(item.name,item.size,item.isDirectory,true) ?: continue
                            if (item.isAntiItem || !item.hasStream()) continue
                            val input = object : InputStream() {
                                override fun read(): Int = archive.read()
                                override fun read(b: ByteArray, off: Int, len: Int): Int = archive.read(b,off,len)
                            }
                            val payload = bounded(input, entryLimit())
                            accept(safe,payload,item.size,item.crcValue.takeIf { item.hasCrc },true)
                        }
                    }
                }
                "rar" -> {
                    if (Build.VERSION.SDK_INT < 26) throw RejectedArchive("RAR requires Android 8 or newer", "android_version")
                    Archive(file, ArchiveOptions.builder().maxDictionarySize(heapAvailable()/4).build()).use { archive ->
                        for (item in archive.fileHeaders) {
                            val safe = validate(item.fileName,item.fullUnpackSize,item.isDirectory,true) ?: continue
                            if (item.isEncrypted || item.isSplitBefore || item.isSplitAfter || item.isUnpSizeUnknown)
                                throw RejectedArchive("Encrypted or split RAR is not supported", "unsupported_entry")
                            val out = ByteArrayOutputStream()
                            val limit = entryLimit()
                            archive.extractFile(item, object : OutputStream() {
                                override fun write(b: Int) { context.ensureActive(); if (out.size() >= limit) throw SizeLimit(); out.write(b) }
                                override fun write(b: ByteArray, off: Int, len: Int) {
                                    context.ensureActive()
                                    if (len > limit-out.size()) throw SizeLimit()
                                    out.write(b,off,len)
                                }
                            })
                            accept(safe,out.toByteArray(),item.fullUnpackSize,solid=true)
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: RejectedArchive) { throw e }
        catch (_: SizeLimit) { throw RejectedArchive("Subtitle archive exceeds available resources", "resource_limit") }
        catch (e: Exception) {
            context.ensureActive()
            trace.failure("ZIP_READ_FAILED", e)
            throw RejectedArchive("Could not read the subtitle archive", "unreadable_archive")
        }
        trace.event("SUBTITLE_ARCHIVE", "kind=$kind entries=$count expanded=$expanded candidates=${candidates.size}")
        if (candidates.isEmpty()) throw RejectedArchive("No valid subtitles in this archive")
        return Bundle(candidates, true, creator, source)
    }

    private fun episodeMatches(entry: Entry, request: ElevateAnissiaSearch.Request): Boolean =
        AnissiaEpisodeEvidence.single(entry.evidence, request.episode, request.season)

    private fun selectAutomatic(bundle: Bundle, request: ElevateAnissiaSearch.Request,
        hit: ElevateAnissiaSearch.Hit, sourceNames: List<String>, trace: AnissiaTrace): Entry {
        val episode = request.episode
        val matches = bundle.entries.filter { entry ->
            episode == null || episodeMatches(entry, request) ||
                (entry.evidence.isEmpty() && bundle.entries.size == 1 &&
                    (!bundle.archive || hit.verifiedPageEpisode == episode))
        }
        val selected = if (matches.size <= 1) matches.firstOrNull() else
            matches[AnissiaSubtitleVariant.preferredIndex(matches.map { it.name }, sourceNames)]
        if (bundle.archive) trace.event("ZIP_SELECT", "matched=${matches.size} selected=${AnissiaTrace.titleKey(selected?.name)}")
        return selected ?: throw RejectedArchive(
            if (bundle.entries.any { it.evidence.isNotEmpty() }) "No subtitles for episode $episode in this ZIP"
            else "Could not verify an episode in this ZIP", "episode_not_verified")
    }

    private suspend fun indexBundle(ctx: Context, bundle: Bundle, selected: Entry, selectedFile: File,
        request: ElevateAnissiaSearch.Request, trace: AnissiaTrace) {
        val episode = request.episode ?: return
        if (request.movie) return
        // The chosen file belongs to the current episode by verification or explicit manual choice.
        // Only a verified current episode unlocks adding other entries under their own episodes.
        val includeBundle = bundle.archive && episodeMatches(selected, request)
        val folder = dir(ctx)
        var saved = 0
        val entries = if (includeBundle) bundle.entries else listOf(selected)
        try {
            val seen = HashSet<String>()
            for ((order, entry) in entries.withIndex()) {
                currentCoroutineContext().ensureActive()
                val span = entry.singleEpisode
                val target = if (entry === selected) episode else span?.first?.takeIf {
                    it > 0 && (span.season == null || span.season == request.season)
                } ?: continue
                val hash = digest(entry.content.second)
                val key = episodePrefix(request, target) + hash
                if (!seen.add(key) && entry !== selected) continue
                val file = if (entry === selected) selectedFile else entry.content.second
                synchronized(this) {
                    if (entry !== selected) file.setLastModified(System.currentTimeMillis())
                    val info = org.json.JSONObject().put("creator", bundle.creator)
                        .put("label", entry.name).put("source", bundle.source)
                        .put("zipOrder", if (includeBundle) order else -1)
                    info.put("file", file.name)
                    if (span != null) info.put("detectedEpisode", span.first)
                    val marker = File(folder, "$key.json")
                    write(marker, info.toString().toByteArray(Charsets.UTF_8))
                    marker.setLastModified(file.lastModified())
                }
                trace.event("ZIP_CACHE_ENTRY", "episode=$target bytes=${entry.content.second.length()} key=${AnissiaTrace.titleKey(entry.name)}")
                saved++
            }
            trace.event("ZIP_CACHE_STORE", "episode=$episode saved=$saved")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { trace.failure("ZIP_CACHE_FAILED", e) }
    }

    fun manualChoices(bundle: Bundle): List<Choice> =
        bundle.entries.map { Choice(it.name, bundle.creator, pending = Pending(bundle, it)) }

    fun manualNotice(pending: Pending, request: ElevateAnissiaSearch.Request): String? {
        val episode = request.episode ?: return null
        if (episodeMatches(pending.entry, request)) return null
        val span = pending.entry.singleEpisode ?: return "Episode could not be verified."
        val detected = span.season?.let { "S${it}E${span.first}" } ?: "E${span.first}"
        return "Filename indicates $detected. You’re watching E$episode."
    }

    suspend fun prepareManual(ctx: Context, pending: Pending): Pair<SubtitleData, File> =
        withContext(Dispatchers.IO) {
            val content = pending.entry.content
            val file = File(dir(ctx), "manual-${digest(content.second)}.${content.first}")
            synchronized(this@AnissiaFiles) { write(file, content.second) }
            track(file, pending.bundle.creator, pending.entry.singleEpisode?.first) to file
        }

    suspend fun cacheManual(ctx: Context, pending: Pending, file: File,
        request: ElevateAnissiaSearch.Request, trace: AnissiaTrace) =
        withContext(Dispatchers.IO + NonCancellable) { indexBundle(ctx, pending.bundle, pending.entry, file, request, trace) }

    private fun dir(ctx: Context) = File(ctx.cacheDir, ANISSIA_CACHE_DIRECTORY).apply { mkdirs() }
    private fun cacheKey(hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request): String =
        digest(listOf(request.title, request.season, request.episode, hit.creator, hit.page, hit.label)
            .joinToString("|").toByteArray(Charsets.UTF_8))
    private fun track(file: File, creator: String, episode: Int? = null) = SubtitleData(
        "Korean", "Anissia · $creator" + (episode?.let { " (E$it)" } ?: ""),
        Uri.fromFile(file).toString(), SubtitleOrigin.DOWNLOADED_FILE,
        ElevateSubtitleTranslation.subtitleMime(file), emptyMap(), "ko"
    )

    private fun cached(ctx: Context, key: String): File? =
        dir(ctx).listFiles()?.firstOrNull {
            it.name.substringBeforeLast('.') == key && fresh(it)
        }

    private fun episodePrefix(request: ElevateAnissiaSearch.Request, episode: Int): String {
        val ids = request.ids
        val identity = org.json.JSONArray().put(request.title).put(request.tmdb).put(ids.imdb)
            .put(ids.anilist).put(ids.mal).put(request.season).put(request.sourceSeason)
            .put(request.year ?: request.fallbackYear).put(episode)
        return digest(identity.toString().toByteArray(Charsets.UTF_8)) + "-"
    }

    data class Choice(val label: String, val creator: String,
        val hit: ElevateAnissiaSearch.Hit? = null, val file: File? = null, val source: String = "", val hash: String = "",
        val pending: Pending? = null, val detectedEpisode: Int? = null, val zipOrder: Int = -1)

    private fun fresh(file: File) = file.isFile && System.currentTimeMillis() - file.lastModified() in 0 until TTL

    suspend fun episodeChoices(ctx: Context, request: ElevateAnissiaSearch.Request): List<Choice> =
        withContext(Dispatchers.IO) {
            val episode = request.episode ?: return@withContext emptyList<Choice>()
            val prefix = episodePrefix(request, episode)
            val folder = dir(ctx)
            folder.listFiles().orEmpty().mapNotNull { marker ->
                if (!marker.name.startsWith(prefix) || !marker.name.endsWith(".json") || !fresh(marker))
                    return@mapNotNull null
                runCatching {
                    val info = org.json.JSONObject(marker.readText())
                    // Original ZIP markers point at a sibling with the same basename.
                    val name = info.optString("file", marker.name.removeSuffix(".json"))
                    if (File(name).name != name) return@mapNotNull null
                    val file = File(folder, name)
                    if (!fresh(file)) return@mapNotNull null
                    val hash = marker.name.removePrefix(prefix).substringBefore('.')
                    if (info.has("file") && (digest(file) != hash))
                        return@mapNotNull null
                    Choice(info.getString("label"), info.getString("creator"), file = file,
                        source = info.optString("source"), hash = hash,
                        detectedEpisode = info.optInt("detectedEpisode").takeIf { it > 0 },
                        zipOrder = info.optInt("zipOrder", -1))
                }.getOrNull()
            }.distinctBy { it.hash }.sortedBy { it.label }
        }

    suspend fun cachedChoiceTrack(choice: Choice): SubtitleData? = withContext(Dispatchers.IO) {
        choice.file?.takeIf(::fresh)?.let { track(it, choice.creator, choice.detectedEpisode) }
    }

    private fun write(file: File, bytes: ByteArray) {
        if (!file.isFile || file.length() != bytes.size.toLong() || digest(file) != digest(bytes)) {
            val tmp = File.createTempFile("anissia_", ".tmp", file.parentFile)
            try {
                if (tmp.parentFile!!.usableSpace - reserve(tmp.parentFile!!) < bytes.size) throw SizeLimit()
                tmp.writeBytes(bytes)
                check(tmp.renameTo(file)) { "Cannot save subtitle" }
            } finally { tmp.delete() }
        }
        file.setLastModified(System.currentTimeMillis())
    }

    private fun write(file: File, source: File) {
        if (file == source) return
        if (!file.isFile || file.length() != source.length() || digest(file) != digest(source)) {
            val tmp = File.createTempFile("anissia_", ".tmp", file.parentFile)
            try {
                if (source.length() > budget(tmp.parentFile!!)) throw SizeLimit()
                source.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(tmp.length() == source.length() && digest(tmp) == digest(source) && tmp.renameTo(file)) {
                    "Cannot save subtitle"
                }
            } finally { tmp.delete() }
        }
        file.setLastModified(System.currentTimeMillis())
    }

    private fun store(ctx: Context, content: Pair<String, File>, key: String, creator: String,
        request: ElevateAnissiaSearch.Request, hit: ElevateAnissiaSearch.Hit?, trace: AnissiaTrace,
        indexEpisode: Boolean = true, displayEpisode: Int? = null): SubtitleData {
        val folder = dir(ctx)
        val file = File(folder, "$key.${content.first}")
        synchronized(this) {
            write(file, content.second)
            val cutoff = System.currentTimeMillis() - TTL
            folder.listFiles()?.filter { it != file && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
        if (indexEpisode) indexFile(file, digest(content.second), request, creator, hit, trace)
        return track(file, creator, displayEpisode)
    }

    private fun sourceKey(hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request) =
        hit.url?.let { digest(it.toByteArray()) } ?: cacheKey(hit, request)

    private fun indexFile(file: File, hash: String, request: ElevateAnissiaSearch.Request,
        creator: String, hit: ElevateAnissiaSearch.Hit?, trace: AnissiaTrace): Choice {
        val label = hit?.label?.removeSuffix(" · Website") ?: request.title
        val source = hit?.let { sourceKey(it, request) }.orEmpty()
        val choice = Choice(label, creator, file = file, source = source, hash = hash)
        val episode = request.episode ?: return choice
        if (request.movie) return choice
        // Link the validated payload without copying it or extending its seven-day TTL.
        val marker = File(file.parentFile, episodePrefix(request, episode) + hash + ".json")
        runCatching {
            val info = org.json.JSONObject().put("file", file.name).put("creator", creator)
                .put("source", source).put("label", label)
            synchronized(this) {
                write(marker, info.toString().toByteArray())
                marker.setLastModified(file.lastModified())
            }
        }.onFailure { trace.failure("EPISODE_INDEX_FAILED", it) }
        return choice
    }

    suspend fun resolveChoices(ctx: Context, request: ElevateAnissiaSearch.Request,
        hits: List<ElevateAnissiaSearch.Hit>, local: List<Choice>, trace: AnissiaTrace): List<Choice> =
        withContext(Dispatchers.IO) {
            val known = local.mapTo(hashSetOf()) { it.hash }
            val sources = local.mapTo(hashSetOf()) { it.source }
            hits.mapNotNull { hit ->
                currentCoroutineContext().ensureActive()
                if (sourceKey(hit, request) in sources) return@mapNotNull null
                val file = cached(ctx, cacheKey(hit, request))
                    ?: hit.previousWebsite?.let { cached(ctx, cacheKey(it, request)) }
                trace.event("CACHE_LOOKUP", "hit=${file != null} browser=${hit.browser} link=${SubtitleDiagnostics.key(hit.url)}")
                if (file == null) return@mapNotNull Choice(hit.label, hit.creator, hit = hit)
                val hash = runCatching { digest(file) }.getOrNull()
                    ?: return@mapNotNull Choice(hit.label, hit.creator, hit = hit)
                if (!known.add(hash)) return@mapNotNull null
                indexFile(file, hash, request, hit.creator, hit, trace)
            }.sortedBy { it.file == null }
        }

    private suspend fun downloadDirect(ctx: Context, hit: ElevateAnissiaSearch.Hit,
        request: ElevateAnissiaSearch.Request, trace: AnissiaTrace): Bundle? = withContext(Dispatchers.IO) {
        val url = hit.url ?: run { trace.event("DOWNLOAD_RESULT", "mode=direct reason=missing_url"); return@withContext null }
        val folder = dir(ctx)
        val source = sourceKey(hit, request)
        synchronized(this@AnissiaFiles) {
            val cutoff = System.currentTimeMillis()-TTL
            folder.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        }
        if (hit.winPng) {
            val entries = mutableListOf<Entry>()
            AnissiaWinPng.collect(ctx, hit.page, { trace.event("WINPNG_AUTO", it) }) { file ->
                withContext(Dispatchers.IO) {
                    try {
                        unpack(file.file, ctx, request, hit.creator, source, file.name, trace)
                            ?.entries?.let { entries.addAll(it) }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { trace.failure("WINPNG_FILE_FAILED", e) }
                }
            }
            return@withContext entries.takeIf { it.isNotEmpty() }?.let {
                Bundle(it.distinctBy { entry -> Triple(entry.name, entry.content.second.name, entry.evidence) },
                    true, hit.creator, source)
            }
        }
        suspend fun fetch(address: String, filename: String): Bundle? {
            val uri = Uri.parse(address)
            val resolved = if (uri.host == "drive.google.com" && uri.pathSegments.firstOrNull() == "file" &&
                uri.pathSegments.getOrNull(1) == "d") uri.pathSegments.getOrNull(2)?.let {
                Uri.parse("https://drive.google.com/uc").buildUpon().appendQueryParameter("export", "download")
                    .appendQueryParameter("id", it).apply {
                        uri.getQueryParameter("resourcekey")?.let { key -> appendQueryParameter("resourcekey", key) }
                    }.build().toString()
            } ?: address else address
            trace.event("DOWNLOAD_START", "mode=direct link=${SubtitleDiagnostics.key(address)} resolved=${SubtitleDiagnostics.key(resolved)} host=${AnissiaTrace.host(resolved)}")
            val temp = File.createTempFile("anissia_download_", ".tmp", folder)
            try {
                val reserved = reserve(folder)
                val payload = ElevateSubtitleLoader.readToFile(resolved, mapOf("Referer" to hit.page),
                    temp, (folder.usableSpace-reserved).coerceAtLeast(0L), reserved, hit.page, trace)
                trace.event("DOWNLOAD_RESULT", "mode=direct bytes=$payload")
                return unpack(temp, ctx, request, hit.creator, source, filename, trace)
            } finally { temp.delete() }
        }
        if (hit.driveFiles.isNotEmpty()) {
            val entries = mutableListOf<Entry>()
            for (item in hit.driveFiles) {
                currentCoroutineContext().ensureActive()
                try {
                    fetch(item.url,item.name)?.entries?.let { entries.addAll(it) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { trace.failure("DRIVE_FILE_FAILED", e) }
            }
            return@withContext entries.takeIf { it.isNotEmpty() }?.let {
                Bundle(it.distinctBy { (name, content, evidence) -> Triple(name, content.second.name, evidence) },
                    true, hit.creator, source)
            }
        }
        val filename = Uri.parse(url).lastPathSegment?.takeIf {
            val ext = it.substringAfterLast('.', "").lowercase(Locale.ROOT)
            supportsSubtitleExtension(ext) || supportsArchiveExtension(ext)
        } ?: hit.label
        fetch(url,filename)
    }

    suspend fun browserDownloadedFile(ctx: Context, file: File, filename: String, creator: String,
        request: ElevateAnissiaSearch.Request, hit: ElevateAnissiaSearch.Hit?, trace: AnissiaTrace): Bundle? =
        withContext(Dispatchers.IO) {
            unpack(file, ctx, request, creator, hit?.let { sourceKey(it, request) }
                ?: digest(filename.toByteArray()), filename, trace)
        }

    suspend fun directManual(ctx: Context, hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request,
        trace: AnissiaTrace): Bundle? = downloadDirect(ctx, hit, request, trace)

    private suspend fun directAutomatic(ctx: Context, hit: ElevateAnissiaSearch.Hit, request: ElevateAnissiaSearch.Request,
        trace: AnissiaTrace, currentSourceNames: suspend () -> List<String>): SubtitleData? = withContext(Dispatchers.IO) {
        val key = cacheKey(hit, request)
        cached(ctx, key)?.let { trace.event("CACHE_LOOKUP", "hit=true browser=false"); return@withContext track(it, hit.creator) }
        trace.event("CACHE_LOOKUP", "hit=false browser=false")
        val bundle = downloadDirect(ctx, hit, request, trace) ?: return@withContext null
        val sourceNames = if (bundle.entries.size > 1) currentSourceNames().ifEmpty { request.sourceNames } else emptyList()
        val selected = selectAutomatic(bundle, request, hit, sourceNames, trace)
        val subtitle = store(ctx, selected.content, key, hit.creator, request, hit, trace,
            indexEpisode = false, displayEpisode = selected.singleEpisode?.first)
        val file = File(dir(ctx), "$key.${selected.content.first}")
        indexBundle(ctx, bundle, selected, file, request, trace)
        trace.event("CACHE_STORE", "format=${selected.content.first} bytes=${selected.content.second.length()}")
        subtitle
    }

    suspend fun automatic(ctx: Context, request: ElevateAnissiaSearch.Request, online: Boolean,
        trace: AnissiaTrace, updatedRequest: suspend () -> ElevateAnissiaSearch.Request?,
        currentSourceNames: suspend () -> List<String>,
        publish: suspend (List<SubtitleData>) -> Unit) = withContext(Dispatchers.IO) {
        val seen = hashSetOf<String>()
        val sources = hashSetOf<String>()
        val indexed = episodeChoices(ctx, request)
        val bundles = indexed.filter { it.zipOrder >= 0 && it.source.isNotEmpty() }.groupBy { it.source }
        val sourceNames = if (bundles.values.any { it.size > 1 }) currentSourceNames().ifEmpty { request.sourceNames } else emptyList()
        val preferred = bundles.mapValues { (_, choices) ->
            val ordered = choices.sortedBy { it.zipOrder }
            ordered[AnissiaSubtitleVariant.preferredIndex(ordered.map { it.label }, sourceNames)]
        }
        val local = indexed.filter { it.zipOrder < 0 || preferred[it.source]?.file == it.file }.mapNotNull { choice ->
            val sub = cachedChoiceTrack(choice) ?: return@mapNotNull null
            sources.add(choice.source)
            seen.add(choice.hash)
            sub
        }
        trace.event("AUTO_CACHE", "hits=${local.size} online=$online")
        if (local.isNotEmpty()) publish(local)
        if (!online) return@withContext

        val hits = ElevateAnissiaSearch.searchAutomatic(request, trace, updatedRequest)
        for (choice in resolveChoices(ctx, request, hits, indexed, trace)) {
            currentCoroutineContext().ensureActive()
            if (!ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)) break
            val hit = choice.hit
            if (hit == null) {
                val sub = cachedChoiceTrack(choice) ?: continue
                if (seen.add(choice.hash)) publish(listOf(sub))
                continue
            }
            val url = hit.url
            val reason = when {
                hit.browser -> "browser"
                url == null -> "no_url"
                !sources.add(digest(url.toByteArray())) -> "already_cached"
                else -> "direct"
            }
            trace.event("AUTO_LINK", "link=${SubtitleDiagnostics.key(url)} decision=$reason")
            if (reason != "direct") continue
            try {
                // Never show a dialog or fall back to a browser during discovery.
                val sub = directAutomatic(ctx, hit, request, trace, currentSourceNames) ?: continue
                val path = Uri.parse(sub.url).path ?: continue
                val hash = File(path).inputStream().use { stream ->
                    val md = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(8192)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = stream.read(buffer)
                        if (count < 0) break
                        md.update(buffer, 0, count)
                    }
                    md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                }
                if (seen.add(hash)) publish(listOf(sub)) else trace.event("AUTO_SKIP", "reason=duplicate_content")
            } catch (e: CancellationException) { throw e }
            catch (e: RejectedArchive) { trace.event("AUTO_SKIP", "reason=archive_requires_review detail=${e.reason}") }
            catch (e: Exception) { trace.failure("AUTO_DOWNLOAD_FAILED", e) }
        }
    }

    /** Download initiated by the user's normal interaction with a loaded website.
     * Cookies are read separately per redirect origin, never copied across hosts. */
    suspend fun browser(ctx: Context, url: String, agent: String, creator: String,
        request: ElevateAnissiaSearch.Request, hit: ElevateAnissiaSearch.Hit?, trace: AnissiaTrace,
        cookieManager: CookieManager, filename: String): Bundle? =
        withContext(Dispatchers.IO) {
            var next = ElevateAnissiaSearch.webUrl(url) ?: run { trace.event("DOWNLOAD_RESULT", "mode=browser reason=invalid_url"); return@withContext null }
            repeat(6) { hop ->
                trace.event("DOWNLOAD_REQUEST", "hop=$hop host=${AnissiaTrace.host(next)}")
                currentCoroutineContext().ensureActive()
                val conn = URL(next).openConnection() as HttpURLConnection
                try {
                    conn.connectTimeout = 10000
                    conn.readTimeout = 20000
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("User-Agent", agent)
                    cookieManager.getCookie(next)?.takeIf { it.isNotBlank() }?.let {
                        conn.setRequestProperty("Cookie", it)
                    }
                    val code = conn.responseCode
                    trace.event("DOWNLOAD_HTTP", "hop=$hop status=$code bytes=${conn.contentLength} host=${AnissiaTrace.host(next)}")
                    conn.headerFields.entries.firstOrNull { it.key?.equals("Set-Cookie", true) == true }
                        ?.value?.forEach { cookieManager.setCookie(next, it) }
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location") ?: run { trace.event("DOWNLOAD_RESULT", "reason=missing_location"); return@withContext null }
                        val target = URI(next).resolve(location).toString()
                        next = ElevateAnissiaSearch.webUrl(target) ?: run { trace.event("DOWNLOAD_RESULT", "reason=invalid_redirect"); return@withContext null }
                    } else {
                        if (code !in 200..299) { trace.event("DOWNLOAD_RESULT", "reason=http status=$code"); return@withContext null }
                        val folder = dir(ctx)
                        val temp = File.createTempFile("anissia_download_", ".tmp", folder)
                        try {
                            val reserved = reserve(folder)
                            val maximum = (folder.usableSpace-reserved).coerceAtLeast(0L)
                            if (conn.contentLength.toLong() > maximum) throw SizeLimit()
                            val size = conn.inputStream.use { copyDownload(it,temp,maximum,reserved) }
                            trace.event("DOWNLOAD_RESULT", "mode=browser bytes=$size")
                            return@withContext unpack(temp, ctx, request, creator,
                                hit?.let { sourceKey(it, request) } ?: digest(url.toByteArray()), filename, trace)
                        } catch (_: SizeLimit) {
                            trace.event("DOWNLOAD_RESULT", "reason=resource_limit")
                            throw RejectedArchive("Subtitle download exceeds available storage", "download_limit")
                        } finally { temp.delete() }
                    }
                } finally { conn.disconnect() }
            }
            trace.event("DOWNLOAD_RESULT", "reason=redirect_limit")
            null
        }
}

internal suspend fun loadAutomaticAnissia(ctx: Context, request: ElevateAnissiaSearch.Request,
    online: Boolean, trace: AnissiaTrace, updatedRequest: suspend () -> ElevateAnissiaSearch.Request?,
    currentSourceNames: suspend () -> List<String> = { request.sourceNames },
    mediaKey: Pair<String, Int>? = null,
    publish: suspend (List<SubtitleData>) -> Unit) {
    val seen = hashSetOf<String>()
    suspend fun emit(rows: List<SubtitleData>) {
        if (!ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)) return
        val available = withContext(Dispatchers.IO) {
            rows.map { row -> mediaKey?.let { ElevateSubtitleCacheHook.bindAnissia(ctx, it, row) } ?: row }
        }.filter { seen.add(it.url) }
        if (available.isNotEmpty()) publish(available)
    }
    // Same confirmed episode bindings survive locale changes and source mirrors.
    mediaKey?.let { key -> emit(withContext(Dispatchers.IO) {
        ElevateSubtitleCacheHook.registeredAnissia(ctx, key)
    }) }
    AnissiaFiles.automatic(ctx, request, online, trace, updatedRequest, currentSourceNames, ::emit)
}

/** The result downloader and player share the same validated files and search engine. */
internal object AnissiaDownloadLookup {
    // Only bridge a fresh generator result to its immediately following native popup.
    // Do not permanently cache a failed search or suppress a later explicit attempt.
    private val completed = LinkedHashMap<Pair<String, Int>, Long>()
    @Synchronized fun recentlyCompleted(key: Pair<String, Int>): Boolean =
        completed.remove(key)?.let { SystemClock.elapsedRealtime() - it in 0..5000 } == true

    suspend fun load(ctx: Context, key: Pair<String, Int>, request: ElevateAnissiaSearch.Request,
        trace: AnissiaTrace, updated: suspend () -> ElevateAnissiaSearch.Request? = { null },
        publish: suspend (List<SubtitleData>) -> Unit = {}
    ): List<SubtitleData> {
        if (!ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)) return emptyList()
        if (!request.movie && request.episode == null) return emptyList()
        val existing = withContext(Dispatchers.IO) { ElevateSubtitleCacheHook.registeredAnissia(ctx, key) }
        if (existing.isNotEmpty()) { publish(existing); return existing }
        val result = LinkedHashMap<String, SubtitleData>()
        loadAutomaticAnissia(ctx, request, anissiaOnline(ctx), trace, updated,
            mediaKey = key) { rows ->
            val fresh = rows.filter { result.putIfAbsent(it.url, it) == null }
            if (fresh.isNotEmpty()) publish(fresh)
        }
        synchronized(this) {
            completed[key] = SystemClock.elapsedRealtime()
            if (completed.size > 64) completed.remove(completed.keys.first())
        }
        return result.values.toList()
    }
}

internal class ElevateAnissiaPicker(
    private val fragment: GeneratorPlayer,
    private val request: ElevateAnissiaSearch.Request,
    private val trace: AnissiaTrace,
    private val stillCurrent: () -> Boolean,
    private val applySubtitle: (SubtitleData) -> Boolean
) {
    private val ctx = fragment.requireContext()
    private val owner = fragment.viewLifecycleOwner
    private val scope = owner.lifecycleScope
    private var dialog: Dialog? = null
    private var browser: Dialog? = null
    private var searchJob: Job? = null
    private var applyJob: Job? = null
    private var browserJob: Job? = null
    private var disposed = false
    private var serial = 0
    private var webSerial = 0
    private val webCreators = HashMap<String, String?>()

    private fun rememberWebCreator(url: String, creator: String) {
        if (creator.isBlank() || creator.equals("Anissia", true) || creator.equals("Unknown", true)) return
        val key = anissiaCreatorPageKey(url) ?: return
        if (!webCreators.containsKey(key)) webCreators[key] = creator
        else if (webCreators[key] != creator) webCreators[key] = null
    }

    private val observer = LifecycleEventObserver { _, event ->
        trace.event("WEB_LIFECYCLE", "event=$event searchShown=${dialog?.isShowing} browserShown=${browser?.isShowing}")
        if (event == Lifecycle.Event.ON_DESTROY) close()
    }

    private fun active() = !disposed && fragment.isAdded && stillCurrent() &&
        ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)
    fun close() {
        if (disposed) return
        trace.event("PICKER_CLOSE", "searchActive=${searchJob?.isActive} applyActive=${applyJob?.isActive} downloadActive=${browserJob?.isActive}")
        disposed = true
        serial++
        searchJob?.cancel(); applyJob?.cancel(); browserJob?.cancel()
        webCreators.clear()
        browser?.dismiss(); browser = null
        dialog?.dismiss(); dialog = null
        owner.lifecycle.removeObserver(observer)
    }
    private fun toast(message: String = ctx.getString(R.string.no_subtitles)) {
        if (active()) showToast(message, Toast.LENGTH_SHORT)
    }
    private fun finish(subtitle: SubtitleData, verified: Boolean = true): Boolean {
        if (!active()) { trace.event("SUBTITLE_APPLY_ABORT", "reason=inactive"); close(); return false }
        val key = if (verified) ElevateSubtitleCacheHook.mediaKey(ctx,
            ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]) else null
        val previous = key?.let { ElevateSubtitleCacheHook.registeredAnissia(ctx, it).map { row -> row.url }.toSet() }.orEmpty()
        val published = key?.let { ElevateSubtitleCacheHook.bindAnissia(ctx, it, subtitle) } ?: subtitle
        val newBinding = key != null && ElevateSubtitleCacheHook.isAnissia(published.url) && published.url !in previous
        AnissiaTrace.bind(published.url, trace)
        trace.event("SUBTITLE_APPLY_START", "id=${SubtitleDiagnostics.key(published.url)} format=${published.mimeType}")
        close()
        try {
            val applied = applySubtitle(published)
            if (!applied && newBinding && key != null) ElevateSubtitleCacheHook.unbindAnissia(ctx, key, published.url)
            trace.event(if (applied) "SUBTITLE_APPLIED" else "SUBTITLE_APPLY_FAILED", "selectionCallbackReturned=$applied")
            return applied
        } catch (e: Exception) {
            if (newBinding && key != null) ElevateSubtitleCacheHook.unbindAnissia(ctx, key, published.url)
            trace.failure("SUBTITLE_APPLY_FAILED", e)
            throw e
        }
    }

    fun open() {
        if (!active()) { trace.event("PICKER_ABORT", "reason=inactive"); return }
        trace.event("PICKER_OPEN", "season=${request.season} episode=${request.episode}")
        // Inflate the actual CloudStream layout/rows; no replacement of its online provider registry.
        var manualTarget: View? = null
        val picker = object : Dialog(ctx, R.style.DialogFullscreenPlayer) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val target = manualTarget
                val bounds = android.graphics.Rect()
                val monitor = target != null && event.actionMasked in setOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL) &&
                    target.getGlobalVisibleRect(bounds) && bounds.contains(event.rawX.toInt(), event.rawY.toInt())
                if (monitor) trace.event("MANUAL_DISPATCH", "action=${event.actionMasked} enabled=${target?.isEnabled}")
                return super.dispatchTouchEvent(event).also { if (monitor) trace.event("MANUAL_DISPATCH_RESULT", "action=${event.actionMasked} consumed=$it") }
            }
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                val monitor = manualTarget?.hasFocus() == true && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE)
                if (monitor) trace.event("MANUAL_KEY_DISPATCH", "key=${event.keyCode} action=${event.action}")
                return super.dispatchKeyEvent(event).also { if (monitor) trace.event("MANUAL_KEY_DISPATCH_RESULT", "consumed=$it") }
            }
        }
        val root = LayoutInflater.from(picker.context).inflate(R.layout.dialog_online_subtitles, null, false)
        picker.setContentView(root)
        fixSystemBarsPadding(root)
        val search = root.findViewById<SearchView>(R.id.subtitles_search)
        val list = root.findViewById<ListView>(R.id.subtitle_adapter)
        val loading = root.findViewById<View>(R.id.search_loading_bar)
        val apply = root.findViewById<MaterialButton>(R.id.apply_btt)
        val cancel = root.findViewById<MaterialButton>(R.id.cancel_btt)
        val yearButton = root.findViewById<MaterialButton>(R.id.year_btt)
        val filter = root.findViewById<View>(R.id.search_filter)
        val footer = root.findViewById<LinearLayout>(R.id.apply_btt_holder)
        // Inflate the host's actual Apply button, retaining its XML style, theme, padding,
        // font, text colors, background, min size and layout params.
        val buttonTemplate = LayoutInflater.from(picker.context)
            .inflate(R.layout.dialog_online_subtitles, null, false)
        val manual = buttonTemplate.findViewById<MaterialButton>(R.id.apply_btt)
        val manualParams = LinearLayout.LayoutParams(apply.layoutParams as LinearLayout.LayoutParams)
        (manual.parent as ViewGroup).removeView(manual)
        manual.id = View.generateViewId()
        manual.text = "Manual Search"
        footer.addView(manual, 0, manualParams)
        manualTarget = manual
        val korean = fromTagToLanguageName("ko", getCurrentLocale(ctx).replace('_', '-')) ?: "Korean"
        var selected: AnissiaFiles.Choice? = null
        // Metadata year remains a soft matching hint, never a default user filter.
        var year: Int? = null
        var explicitYear = false
        val adapter = object : ArrayAdapter<AnissiaFiles.Choice>(picker.context,
            R.layout.sort_bottom_single_choice_double_text) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView ?: LayoutInflater.from(picker.context).inflate(
                    R.layout.sort_bottom_single_choice_double_text, parent, false)
                val item = getItem(position)
                v.findViewById<TextView>(R.id.main_text)?.text = if (item?.file != null) "${ctx.getString(R.string.pref_category_cache)} · ${item.label}" else item?.label.orEmpty()
                v.findViewById<TextView>(R.id.secondary_text)?.text = when {
                    item == null -> ""
                    item.pending != null -> {
                        val episode = item.pending.entry.singleEpisode?.first
                        val label = episode?.let { " (E$it)" }.orEmpty()
                        val notice = AnissiaFiles.manualNotice(item.pending, request)
                        "Anissia · ${item.creator}$label" + (notice?.let { "\n$it" } ?: "")
                    }
                    else -> "$korean · ${item.creator}"
                }
                v.findViewById<android.widget.ImageView>(R.id.drawable_end)?.setImageDrawable(null)
                return v
            }
        }
        list.adapter = adapter
        list.choiceMode = AbsListView.CHOICE_MODE_SINGLE
        list.setOnItemClickListener { _, _, position, _ ->
            selected = adapter.getItem(position)
            trace.event("SEARCH_SELECT", "position=$position browser=${selected?.hit?.browser}")
            selected?.pending?.let { AnissiaFiles.manualNotice(it, request) }?.let { toast(it) }
        }
        fun setBusy(busy: Boolean) {
            loading.visibility = if (busy) View.VISIBLE else View.GONE
            apply.isEnabled = !busy
        }
        fun showImports(bundle: AnissiaFiles.Bundle) {
            // One bounded pending archive. Keep the existing picker visible and require an explicit selection.
            selected = null
            list.clearChoices()
            adapter.setNotifyOnChange(false)
            for (i in adapter.count - 1 downTo 0) {
                adapter.getItem(i)?.takeIf { it.pending != null }?.let(adapter::remove)
            }
            val rows = AnissiaFiles.manualChoices(bundle)
            adapter.insert(rows.first(), 0)
            rows.drop(1).forEachIndexed { index, row -> adapter.insert(row, index + 1) }
            adapter.notifyDataSetChanged()
            list.setSelection(0)
            setBusy(false)
            trace.event("MANUAL_CANDIDATES", "count=${rows.size} archive=${bundle.archive}")
            if (rows.size == 1) rows.single().pending?.let { AnissiaFiles.manualNotice(it, request) }?.let(::toast)
        }
        fun runSearch(value: String) {
            if (!active()) { trace.event("SEARCH_ABORT", "reason=inactive"); return }
            val id = ++serial
            trace.event("SEARCH_START", "serial=$id queryLength=${value.length}")
            searchJob?.cancel()
            applyJob?.cancel()
            webCreators.clear()
            selected = null
            list.clearChoices()
            adapter.clear()
            setBusy(true)
            searchJob = scope.launch {
                try {
                    val local = if (!explicitYear && value == request.title) AnissiaFiles.episodeChoices(ctx, request) else emptyList()
                    if (!explicitYear && value == request.title) {
                        if (id != serial || !active()) return@launch
                        trace.event("EPISODE_CACHE_LOOKUP", "episode=${request.episode} hits=${local.size}")
                        if (local.isNotEmpty()) {
                            adapter.addAll(local)
                            setBusy(false)
                        }
                    }
                    val hits = ElevateAnissiaSearch.search(
                        request.copy(year = if (explicitYear) year else request.year, explicitYear = explicitYear),
                        value, trace.child("search-$id")) { creators ->
                        withContext(Dispatchers.Main.immediate) {
                            if (id == serial && active())
                                creators.forEach { (url, name) -> rememberWebCreator(url, name) }
                        }
                    }
                    val rows = AnissiaFiles.resolveChoices(ctx, request, hits, local, trace)
                    if (id != serial || !active()) { trace.event("SEARCH_ABORT", "serial=$id reason=stale_or_inactive"); return@launch }
                    hits.forEach { rememberWebCreator(it.page, it.creator) }
                    adapter.addAll(rows)
                    trace.event("SEARCH_COMPLETE", "serial=$id hits=${hits.size} browser=${hits.count { it.browser }}")
                } catch (e: CancellationException) { trace.event("SEARCH_CANCEL", "serial=$id"); throw e }
                catch (e: Exception) {
                    trace.failure("SEARCH_FAILED", e, "serial=$id")
                    if (adapter.count == 0 && id == serial) toast()
                } finally {
                    if (id == serial && active() && applyJob?.isActive != true) setBusy(false)
                }
            }
        }
        search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextChange(newText: String?) = true
            override fun onQueryTextSubmit(query: String?): Boolean {
                query?.let(::runSearch)
                return true
            }
        })
        fun updateYear() { yearButton.text = year?.toString() ?: ctx.getString(R.string.none) }
        updateYear()
        yearButton.setOnClickListener {
            val thisYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
            val years = (thisYear downTo 1900).toList()
            val labels = (listOf(ctx.getString(R.string.none)) + years.map(Int::toString)).toTypedArray()
            androidx.appcompat.app.AlertDialog.Builder(picker.context)
                .setTitle(R.string.year)
                .setSingleChoiceItems(labels, year?.let { years.indexOf(it) + 1 } ?: 0) { d, which ->
                    year = years.getOrNull(which - 1)
                    explicitYear = true
                    updateYear(); d.dismiss(); runSearch(search.query.toString())
                }.show()
        }
        filter.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(picker.context)
                .setTitle(R.string.subs_subtitle_languages).setSingleChoiceItems(arrayOf(korean), 0) { d, _ -> d.dismiss() }
                .show()
        }
        cancel.setOnClickListener { close() }
        manual.setOnTouchListener { v, event ->
            if (event.actionMasked in setOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL))
                trace.event("MANUAL_TOUCH", "action=${event.actionMasked} enabled=${v.isEnabled} clickable=${v.isClickable}")
            false
        }
        manual.setOnKeyListener { _, key, event ->
            if (key in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE))
                trace.event("MANUAL_KEY", "key=$key action=${event.action}")
            false
        }
        manual.setOnClickListener {
            trace.event("MANUAL_SEARCH_CLICK", "disposed=$disposed added=${fragment.isAdded} searchShown=${dialog?.isShowing} browserShown=${browser?.isShowing}")
            applyJob?.cancel()
            val q = search.query.toString().ifBlank { request.title }
            openWeb(ElevateAnissiaSearch.manualUrl(q), null, ::showImports)
        }
        apply.setOnClickListener {
            trace.event("APPLY_CLICK", "selected=${selected != null} active=${active()} busy=${applyJob?.isActive}")
            val choice = selected ?: run { trace.event("APPLY_ABORT", "reason=no_selection"); return@setOnClickListener }
            if (!active() || applyJob?.isActive == true) { trace.event("APPLY_ABORT", "reason=inactive_or_busy"); return@setOnClickListener }
            setBusy(true)
            val id = serial
            val hit = choice.hit
            applyJob = scope.launch {
                try {
                    val pending = choice.pending
                    if (pending != null) {
                        val (subtitle, file) = AnissiaFiles.prepareManual(ctx, pending)
                        if (active() && id == serial && finish(subtitle, AnissiaFiles.manualNotice(pending, request) == null))
                            AnissiaFiles.cacheManual(ctx, pending, file, request, trace)
                        return@launch
                    }
                    if (hit == null) {
                        val local = AnissiaFiles.cachedChoiceTrack(choice)
                        if (active() && id == serial) {
                            if (local != null) finish(local) else toast()
                        }
                        return@launch
                    }
                    val bundle = if (hit.browser) null else AnissiaFiles.directManual(ctx, hit, request, trace)
                    if (!active() || id != serial) { trace.event("APPLY_ABORT", "reason=stale_or_inactive"); return@launch }
                    if (bundle != null) showImports(bundle)
                    else { trace.event("APPLY_WEB_FALLBACK", "browserHit=${hit.browser}"); openWeb(hit.page, hit, ::showImports) }
                } catch (e: CancellationException) { trace.event("APPLY_CANCEL", "serial=$id"); throw e }
                catch (e: AnissiaFiles.RejectedArchive) {
                    trace.event("APPLY_ARCHIVE_REJECTED", "reason=${e.reason}")
                    if (active() && id == serial) toast(e.notice)
                }
                catch (e: Exception) {
                    trace.failure("APPLY_FAILED", e)
                    // A direct link may need the site's ordinary download flow.
                    if (active() && id == serial) {
                        if (hit != null) openWeb(hit.page, hit, ::showImports) else toast()
                    }
                } finally { if (active() && id == serial) setBusy(false) }
            }
        }
        dialog = picker
        picker.setOnDismissListener { close() }
        owner.lifecycle.addObserver(observer)
        picker.show()
        manual.post { trace.event("MANUAL_READY", "shown=${manual.isShown} enabled=${manual.isEnabled} clickable=${manual.isClickable} focusable=${manual.isFocusable} size=${manual.width}x${manual.height}") }
        search.setQuery(request.title, false)
        runSearch(request.title)
    }

    private fun openWeb(address: String, hit: ElevateAnissiaSearch.Hit?, onDownload: (AnissiaFiles.Bundle) -> Unit) {
        val session = ++webSerial
        trace.event("WEB_REQUEST_ENTER", "web=$session manual=${hit == null}")
        fun webEvent(name: String, detail: String = "") = trace.event(name, "web=$session $detail")
        webEvent("WEB_REQUEST", "manual=${hit == null} disposed=$disposed added=${fragment.isAdded} lifecycle=${owner.lifecycle.currentState} current=${stillCurrent()} enabled=${ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)} browserShown=${browser?.isShowing}")
        if (!active() || browser?.isShowing == true) {
            webEvent("WEB_ABORT", "reason=inactive_or_existing_browser")
            return
        }
        val url = ElevateAnissiaSearch.webUrl(address) ?: run {
            webEvent("WEB_ABORT", "reason=invalid_url"); toast(); return
        }
        var stage = "DIALOG_CREATE"
        var createdWindow: Dialog? = null
        var createdWeb: WebView? = null
        var cleaned = false
        var diagnosticJob: Job? = null
        var initialTimeoutJob: Job? = null
        var initialLoad: Runnable? = null
        var mainWatch: Job? = null
        val loadPhase = AtomicInteger(0) // 0 posted, 1 entered, 2 returned, 3 aborted
        val resourceCount = AtomicInteger()
        val resourceErrors = AtomicInteger()
        val documentRequests = AtomicInteger()
        var pageStarts = 0
        var pageFinishes = 0
        var pageVisible = 0
        var consoleErrors = 0
        var lastProgress = -1
        var retryRequested = false
        var rendererGone = false
        var visibleCreatorPage: String? = null
        var lastWebGesture = 0L
        fun cleanup() {
            if (cleaned) return
            cleaned = true
            diagnosticJob?.cancel()
            initialTimeoutJob?.cancel()
            mainWatch?.cancel()
            webEvent("WEB_CLEANUP", "requests=${resourceCount.get()} documents=${documentRequests.get()} errors=${resourceErrors.get()} starts=$pageStarts visible=$pageVisible finishes=$pageFinishes progress=$lastProgress consoleErrors=$consoleErrors")
            browserJob?.cancel(); browserJob = null
            if (browser === createdWindow) browser = null
            createdWeb?.let { web ->
                initialLoad?.let(web::removeCallbacks)
                if (!rendererGone) {
                    runCatching { web.stopLoading() }.onFailure { trace.failure("WEB_CLEANUP_FAILED", it, "web=$session step=stop") }
                }
                runCatching { (web.parent as? ViewGroup)?.removeView(web) }.onFailure { trace.failure("WEB_CLEANUP_FAILED", it, "web=$session step=detach") }
                runCatching { web.destroy() }.onFailure { trace.failure("WEB_CLEANUP_FAILED", it, "web=$session step=destroy") }
            }
        }
        try {
            webEvent("WEB_STAGE", "stage=$stage")
            val window = object : Dialog(fragment.requireActivity(), R.style.DialogFullscreenPlayer) {
                var navigateBack: (() -> Boolean)? = null

                // The platform Dialog routes both its system callback and legacy Back here.
                @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                override fun onBackPressed() {
                    if (navigateBack?.invoke() != true) super.onBackPressed()
                }
            }
            createdWindow = window
            stage = "WEBVIEW_CREATE"
            webEvent("WEB_STAGE", "stage=$stage")
            val activity = fragment.requireActivity()
            val initialWeb = WebView(activity)
            createdWeb = initialWeb
            var profileCookies: CookieManager? = null
            fun useDefaultAfterProfileFailure(error: Throwable): WebView {
                webEvent("WEB_PROFILE", "mode=default reason=${error.javaClass.simpleName}")
                profileCookies = null
                // Never keep a partly configured profile with the default cookie jar.
                // This replacement is only on the exceptional path and before attachment.
                initialWeb.destroy()
                createdWeb = null
                return WebView(activity).also { createdWeb = it }
            }
            val web = try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    val name = "ElevateAnissia"
                    WebViewCompat.setProfile(initialWeb, name)
                    val profile = WebViewCompat.getProfile(initialWeb)
                    check(profile.name == name)
                    profileCookies = profile.cookieManager
                    webEvent("WEB_PROFILE", "mode=isolated")
                } else webEvent("WEB_PROFILE", "mode=default reason=unsupported")
                initialWeb
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                useDefaultAfterProfileFailure(e)
            } catch (e: LinkageError) {
                useDefaultAfterProfileFailure(e)
            }
            val browserCookies = profileCookies ?: CookieManager.getInstance()
            webEvent("WEB_INIT", "webview_created sdk=${Build.VERSION.SDK_INT} mainThread=${android.os.Looper.myLooper() == android.os.Looper.getMainLooper()}")
            if (Build.VERSION.SDK_INT >= 26) runCatching {
                WebView.getCurrentWebViewPackage()?.let { webEvent("WEB_PROVIDER", "package=${it.packageName} version=${it.versionName}") }
            }.onFailure { trace.failure("WEB_PROVIDER_FAILED", it, "web=$session") }
            web.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    webEvent("WEB_ATTACH", "attached=true")
                    initialLoad?.let(web::post)
                }
                override fun onViewDetachedFromWindow(v: View) {
                    webEvent("WEB_ATTACH", "attached=false")
                    initialLoad?.let(web::removeCallbacks)
                }
            })
            web.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right-left != oldRight-oldLeft || bottom-top != oldBottom-oldTop)
                    webEvent("WEB_LAYOUT", "size=${right-left}x${bottom-top}")
            }
            stage = "LAYOUT_CONFIG"
            webEvent("WEB_STAGE", "stage=$stage")
            val progress = ProgressBar(window.context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
            }
            val status = TextView(window.context).apply {
                setText(R.string.loading)
                gravity = android.view.Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundColor(android.graphics.Color.BLACK)
            }
            val view = LinearLayout(window.context).apply {
                orientation = LinearLayout.VERTICAL
                // Loading and retry UI overlays the browser instead of resizing its viewport.
                addView(FrameLayout(window.context).apply {
                    addView(web, FrameLayout.LayoutParams(-1, -1))
                    addView(LinearLayout(window.context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(progress, LinearLayout.LayoutParams(-1, -2))
                        addView(status, LinearLayout.LayoutParams(-1, -2))
                    }, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
                }, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(MaterialButton(ContextThemeWrapper(window.context, R.style.BlackButton)).apply {
                    setText(R.string.sort_cancel)
                    setOnClickListener { window.dismiss() }
                }, LinearLayout.LayoutParams(-1, -2))
            }
            window.setContentView(view)
            fixSystemBarsPadding(view)
            stage = "SETTINGS"
            webEvent("WEB_STAGE", "stage=$stage")
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            browserCookies.setAcceptThirdPartyCookies(web, true)
            runCatching { webEvent("WEB_CONFIG", "js=${web.settings.javaScriptEnabled} dom=${web.settings.domStorageEnabled} blockNetwork=${web.settings.blockNetworkLoads} cacheMode=${web.settings.cacheMode} images=${web.settings.loadsImagesAutomatically} cookies=${browserCookies.acceptCookie()} thirdParty=${browserCookies.acceptThirdPartyCookies(web)}") }.onFailure { trace.failure("WEB_CONFIG_DIAG_FAILED", it, "web=$session") }
            fun networkState() {
                runCatching {
                    val manager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val caps = if (Build.VERSION.SDK_INT >= 23) manager?.let { it.getNetworkCapabilities(it.activeNetwork) } else null
                    webEvent("WEB_NETWORK_STATE", "connected=${manager?.activeNetworkInfo?.isConnected} internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} vpn=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)} wifi=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)} cellular=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)} proxy=${if (Build.VERSION.SDK_INT >= 23) manager?.defaultProxy != null else null}")
                }.onFailure { trace.failure("WEB_NETWORK_STATE_FAILED", it, "web=$session") }
            }
            networkState()
            var pageFailed = false
            var expectedClient: WebViewClient? = null
            var expectedChrome: WebChromeClient? = null
            var visualAck = false
            var navigation = 0
            var initialCommitted = false
            fun actualPage(address: String?) = address?.let { ElevateAnissiaSearch.webUrl(it) } != null
            var scriptAck = false
            var lastDraw = 0L
            val drawObserver = android.view.ViewTreeObserver.OnDrawListener {
                lastDraw = SystemClock.elapsedRealtime()
            }
            web.viewTreeObserver.addOnDrawListener(drawObserver)
            fun rendererId() = if (Build.VERSION.SDK_INT >= 29)
                web.webViewRenderProcess?.let { System.identityHashCode(it) } else null

            // Only the initial, uncommitted load is safe to offer again. Never replay
            // later form submissions, redirects or downloads on a timer.
            fun stalled() = !cleaned && window.isShowing && browser === window && active() &&
                loadPhase.get() == 2 && !initialCommitted && !pageFailed && browserJob?.isActive != true

            fun clearRetry() {
                status.setOnClickListener(null)
                status.isFocusable = false
                status.isClickable = false
            }

            fun offerRetry(reason: String) {
                if (!stalled()) return
                webEvent("WEB_INITIAL_STALL", "reason=$reason documents=${documentRequests.get()} visualAck=$visualAck lifecycle=${owner.lifecycle.currentState}")
                status.setText(R.string.reload_error)
                status.visibility = View.VISIBLE
                progress.visibility = View.GONE
                status.isFocusable = true
                status.setOnClickListener {
                    if (stalled() && active() && owner.lifecycle.currentState == Lifecycle.State.RESUMED) {
                        webEvent("WEB_RETRY", "action=recreate")
                        retryRequested = true
                        window.dismiss()
                    }
                }
            }

            fun watchNavigation() {
                if (cleaned) return
                diagnosticJob?.cancel()
                mainWatch?.cancel()
                val nav = ++navigation
                visualAck = false
                scriptAck = false
                val startedAt = SystemClock.elapsedRealtime()
                val lastTick = java.util.concurrent.atomic.AtomicLong(startedAt)
                mainWatch = scope.launch(Dispatchers.Default) {
                    // Independent of the UI looper: distinguish no page callbacks from a stalled UI watchdog.
                    for (wait in listOf(7000L, 8000L, 15000L, 20000L, 15000L)) {
                        delay(wait)
                        val gap = SystemClock.elapsedRealtime() - lastTick.get()
                        if (gap > 6000L && lastTick.get() == startedAt) {
                            val stack = android.os.Looper.getMainLooper().thread.stackTrace.take(8)
                                .joinToString("/") { "${it.className}.${it.methodName}" }
                            webEvent("WEB_UI_STACK", "nav=$nav gapMs=$gap stack=$stack")
                        }
                        if (gap > 25000L || (gap > 6000L && lastTick.get() == startedAt))
                            webEvent("WEB_MAIN_STALL", "lastStateGapMs=$gap")
                    }
                }
                val finishedBefore = pageFinishes
                diagnosticJob = scope.launch {
                    var previous = 0L
                    for (at in listOf(2000L, 5000L, 10000L, 20000L, 40000L, 60000L)) {
                        delay(at - previous); previous = at
                        if (cleaned || !window.isShowing) break
                        if (!active()) { window.dismiss(); break }
                        lastTick.set(SystemClock.elapsedRealtime())
                        runCatching {
                            val now = SystemClock.elapsedRealtime()
                            webEvent("WEB_PIPELINE", "nav=$nav elapsed=${now-startedAt} lateMs=${now-startedAt-at} renderer=${rendererId()} scriptAck=$scriptAck visualAck=$visualAck drawAgeMs=${if (lastDraw == 0L) -1L else now-lastDraw} hardware=${web.isHardwareAccelerated} lifecycle=${owner.lifecycle.currentState}")
                            webEvent("WEB_STATE", "afterMs=$at host=${AnissiaTrace.host(web.url)} originalHost=${AnissiaTrace.host(web.originalUrl)} progress=${web.progress} attached=${web.isAttachedToWindow} shown=${web.isShown} focused=${web.hasWindowFocus()} size=${web.width}x${web.height} contentHeight=${web.contentHeight} requests=${resourceCount.get()} documents=${documentRequests.get()} errors=${resourceErrors.get()} starts=$pageStarts visible=$pageVisible finishes=$pageFinishes clientSame=${if (Build.VERSION.SDK_INT >= 26) web.webViewClient === expectedClient else null} chromeSame=${if (Build.VERSION.SDK_INT >= 26) web.webChromeClient === expectedChrome else null}")
                        }.onFailure { trace.failure("WEB_STATE_FAILED", it, "web=$session") }
                        // A visual fence tests the current frame (possibly still blank),
                        // independently of whether the network delivered the document.
                        if (at == 5000L && pageVisible == 0 && pageFinishes == 0 && !pageFailed) runCatching {
                            val sent = SystemClock.elapsedRealtime()
                            webEvent("WEB_SCRIPT_PROBE", "nav=$nav progress=$lastProgress")
                            // Report only document milestones, never page content or addresses.
                            web.evaluateJavascript("[(document.URL==='about:blank'),document.readyState,!!document.body,performance.timing.responseStart>0,performance.timing.responseEnd>0]") { raw ->
                                if (cleaned) return@evaluateJavascript
                                val safe = raw?.takeIf { it.matches(Regex("""\[(true|false),"(loading|interactive|complete)",(true|false),(true|false),(true|false)\]""")) }
                                if (navigation == nav) scriptAck = safe != null
                                webEvent("WEB_SCRIPT_ACK", "nav=$nav ms=${SystemClock.elapsedRealtime()-sent} blankReadyBodyResponseStartEnd=${safe ?: "unknown"}")
                            }
                        }.onFailure { trace.failure("WEB_SCRIPT_FAILED", it, "web=$session nav=$nav") }
                        if (at == 5000L && pageVisible == 0 && pageFinishes == 0 && !pageFailed && Build.VERSION.SDK_INT >= 23) runCatching {
                            val sent = SystemClock.elapsedRealtime()
                            webEvent("WEB_VISUAL_PROBE", "nav=$nav renderer=${rendererId()}")
                            web.postVisualStateCallback(sent, object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) {
                                    if (cleaned) return
                                    if (nav == navigation) visualAck = true
                                    webEvent("WEB_VISUAL_ACK", "nav=$nav ms=${SystemClock.elapsedRealtime() - requestId} starts=$pageStarts")
                                }
                            })
                        }.onFailure { trace.failure("WEB_VISUAL_PROBE_FAILED", it, "web=$session") }
                        if (pageFinishes > finishedBefore && web.progress == 100) { mainWatch?.cancel(); break }
                    }
                    mainWatch?.cancel()
                }
            }
            fun pageError(reason: String) {
                if (cleaned || !active() || !window.isShowing) return
                initialTimeoutJob?.cancel()
                clearRetry()
                pageFailed = true
                progress.visibility = View.GONE
                status.visibility = View.VISIBLE
                status.text = reason
                status.isFocusable = true
                status.setOnClickListener {
                    if (!cleaned && active() && browser === window && window.isShowing) {
                        webEvent("WEB_RELOAD")
                        if (!initialCommitted) {
                            retryRequested = true
                            window.dismiss()
                        } else {
                            clearRetry()
                            watchNavigation()
                            web.reload()
                        }
                    }
                }
                webEvent("WEB_ERROR", reason)
            }
            val chrome = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    if (newProgress != lastProgress) { lastProgress = newProgress; webEvent("WEB_PROGRESS", "progress=$newProgress host=${AnissiaTrace.host(view.url)}") }
                    if (!pageFailed && newProgress > 10 && status.isClickable && view.contentHeight > 0) {
                        clearRetry()
                        status.setText(R.string.loading)
                    }
                    progress.progress = newProgress
                    progress.visibility = if (!pageFailed && newProgress < 100) View.VISIBLE else View.GONE
                }
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR || consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.WARNING) {
                        val count = ++consoleErrors
                        // Source host/line and level only: JS may print credentials or tokens.
                        if (count <= 20) {
                            val msg = consoleMessage.message().orEmpty()
                            val category = when {
                                msg.contains("Content Security Policy", true) -> "csp"
                                msg.contains("CORS", true) -> "cors"
                                msg.contains("ERR_", true) -> "network"
                                msg.contains("turnstile", true) -> "turnstile"
                                msg.contains("TypeError", true) -> "type_error"
                                msg.contains("ReferenceError", true) -> "reference_error"
                                msg.contains("SyntaxError", true) -> "syntax_error"
                                else -> "other"
                            }
                            webEvent("WEB_CONSOLE_ERROR", "level=${consoleMessage.messageLevel()} category=$category host=${AnissiaTrace.host(consoleMessage.sourceId())} line=${consoleMessage.lineNumber()} length=${msg.length}")
                        }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
            expectedChrome = chrome
            web.webChromeClient = chrome
            val client = object : WebViewClient() {
                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    val blocked = ElevateAnissiaSearch.webUrl(url) == null
                    webEvent("WEB_NAVIGATION", "legacy=true host=${AnissiaTrace.host(url)} blocked=$blocked")
                    if (!blocked) watchNavigation()
                    return blocked
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val blocked = request.isForMainFrame && ElevateAnissiaSearch.webUrl(request.url.toString()) == null
                    if (request.isForMainFrame || blocked) webEvent("WEB_NAVIGATION", "host=${AnissiaTrace.host(request.url.toString())} main=${request.isForMainFrame} redirect=${if (Build.VERSION.SDK_INT >= 24) request.isRedirect else null} blocked=$blocked")
                    if (request.isForMainFrame && !blocked) watchNavigation()
                    return blocked
                }
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val count = resourceCount.incrementAndGet()
                    if (request.isForMainFrame) documentRequests.incrementAndGet()
                    if (request.isForMainFrame || count <= 12) webEvent("WEB_RESOURCE_REQUEST", "count=$count main=${request.isForMainFrame} host=${AnissiaTrace.host(request.url.toString())}")
                    val before = SystemClock.elapsedRealtime()
                    return super.shouldInterceptRequest(view, request).also {
                        if (request.isForMainFrame) webEvent("WEB_INTERCEPT_RETURN", "defaultNetwork=${it == null} ms=${SystemClock.elapsedRealtime()-before} tid=${android.os.Process.myTid()}")
                    }
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    if (cleaned || !active() || !actualPage(url)) return
                    pageStarts++
                    visibleCreatorPage = null
                    lastWebGesture = 0L
                    watchNavigation()
                    pageFailed = false
                    clearRetry()
                    status.setText(R.string.loading)
                    status.visibility = View.VISIBLE
                    progress.visibility = View.VISIBLE
                    webEvent("WEB_START", "host=${AnissiaTrace.host(url)} starts=$pageStarts")
                }
                override fun onPageCommitVisible(view: WebView, url: String?) {
                    if (cleaned || !active() || !actualPage(url)) return
                    if (!pageFailed) {
                        initialCommitted = true
                        initialTimeoutJob?.cancel()
                        clearRetry()
                        status.visibility = View.GONE
                    }
                    if (!pageFailed) visibleCreatorPage = anissiaCreatorPageKey(url)
                    pageVisible++
                    webEvent("WEB_VISIBLE", "host=${AnissiaTrace.host(url)}")
                }
                override fun onPageFinished(view: WebView, url: String?) {
                    if (cleaned || !active() || !actualPage(url)) return
                    if (!pageFailed) {
                        initialCommitted = true
                        initialTimeoutJob?.cancel()
                        clearRetry()
                        status.visibility = View.GONE
                    }
                    if (!pageFailed && url == view.url) visibleCreatorPage = anissiaCreatorPageKey(url)
                    pageFinishes++
                    webEvent("WEB_FINISH", "host=${AnissiaTrace.host(url)} progress=${view.progress} contentHeight=${view.contentHeight}")
                }
                @Suppress("DEPRECATION")
                override fun onReceivedError(view: WebView, errorCode: Int, description: String?, failingUrl: String?) {
                    if (Build.VERSION.SDK_INT < 23) {
                        webEvent("WEB_RESOURCE_ERROR", "legacy=true host=${AnissiaTrace.host(failingUrl)} code=$errorCode")
                        pageError("WebView error $errorCode")
                    }
                    super.onReceivedError(view, errorCode, description, failingUrl)
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    val count = resourceErrors.incrementAndGet()
                    if (request.isForMainFrame || count <= 20) webEvent("WEB_RESOURCE_ERROR", "main=${request.isForMainFrame} host=${AnissiaTrace.host(request.url.toString())} code=${error.errorCode} count=$count")
                    if (request.isForMainFrame) pageError("WebView error ${error.errorCode}")
                }
                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    val count = resourceErrors.incrementAndGet()
                    if (request.isForMainFrame || count <= 20) webEvent("WEB_HTTP_ERROR", "main=${request.isForMainFrame} host=${AnissiaTrace.host(request.url.toString())} status=${errorResponse.statusCode} count=$count")
                    if (request.isForMainFrame) pageError("HTTP ${errorResponse.statusCode}")
                }
                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                    webEvent("WEB_SSL_ERROR", "host=${AnissiaTrace.host(error.url)} primary=${error.primaryError}")
                    super.onReceivedSslError(view, handler, error)
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    webEvent("WEB_RENDER_GONE", "crashed=${detail.didCrash()} priority=${detail.rendererPriorityAtExit()}")
                    rendererGone = true
                    retryRequested = false
                    cleanup()
                    window.dismiss()
                    return true
                }
            }
            expectedClient = client
            web.webViewClient = client
            if (Build.VERSION.SDK_INT >= 29) runCatching {
                web.setWebViewRenderProcessClient(object : WebViewRenderProcessClient() {
                    override fun onRenderProcessUnresponsive(view: WebView, renderer: WebViewRenderProcess?) {
                        if (cleaned) return
                        webEvent("WEB_RENDER_UNRESPONSIVE", "host=${AnissiaTrace.host(view.url)} renderer=${renderer?.let { System.identityHashCode(it) }} visualAck=$visualAck")
                        offerRetry("unresponsive")
                    }
                    override fun onRenderProcessResponsive(view: WebView, renderer: WebViewRenderProcess?) {
                        if (cleaned) return
                        webEvent("WEB_RENDER_RESPONSIVE", "host=${AnissiaTrace.host(view.url)} renderer=${renderer?.let { System.identityHashCode(it) }} visualAck=$visualAck")
                    }
                })
            }.onFailure { trace.failure("WEB_RENDER_OBSERVER_FAILED", it, "web=$session") }
            webEvent("WEB_CLIENT_READY")
            stage = "DOWNLOAD_LISTENER"
            webEvent("WEB_STAGE", "stage=$stage")
            web.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) lastWebGesture = SystemClock.elapsedRealtime()
                false
            }
            web.setOnKeyListener { _, code, event ->
                if (event.action == KeyEvent.ACTION_UP &&
                    code in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER))
                    lastWebGesture = SystemClock.elapsedRealtime()
                false
            }
            web.setDownloadListener { downloadUrl, userAgent, disposition, mime, _ ->
                if (cleaned || !window.isShowing) return@setDownloadListener
                webEvent("WEB_DOWNLOAD", "active=${active()} busy=${browserJob?.isActive} host=${AnissiaTrace.host(downloadUrl)}")
                if (!active() || browserJob?.isActive == true) { webEvent("DOWNLOAD_ABORT", "reason=inactive_or_busy"); return@setDownloadListener }
                val fileName = URLUtil.guessFileName(downloadUrl, disposition, mime)
                val ext = fileName.substringAfterLast('.').lowercase(Locale.ROOT)
                val blob = downloadUrl.startsWith("blob:")
                // A downloaded item must be a subtitle or supported archive. Blob downloads
                // are separately validated against the public WinPNG viewer and page context.
                if (!blob && !AnissiaFiles.supportsArchiveExtension(ext) && !AnissiaFiles.supportsSubtitleExtension(ext) &&
                    mime?.substringBefore(';') !in setOf("application/zip", "application/x-7z-compressed",
                        "application/vnd.rar", "application/x-rar-compressed", "application/octet-stream", "text/plain")) {
                    webEvent("DOWNLOAD_ABORT", "reason=unsupported_type"); toast(); return@setDownloadListener
                }
                val agent = userAgent ?: web.settings.userAgentString
                val pageKey = visibleCreatorPage.takeUnless { pageFailed }
                val verifiedHit = hit?.takeIf { pageKey != null && anissiaCreatorPageKey(it.page) == pageKey }
                val creator = if (pageKey != null && webCreators.containsKey(pageKey)) webCreators[pageKey]
                    else verifiedHit?.creator?.takeUnless { it.isBlank() || it.equals("Anissia", true) }
                webEvent("WEB_CREATOR", "matched=${creator != null}")
                val currentRenderUrl = web.url
                browserJob = scope.launch {
                    try {
                        val bundle = if (blob) {
                            val now = SystemClock.elapsedRealtime()
                            if (lastWebGesture <= 0L || now - lastWebGesture > 10_000L ||
                                currentRenderUrl == null || pageKey == null ||
                                pageKey != anissiaCreatorPageKey(currentRenderUrl) ||
                                (verifiedHit == null && !webCreators.containsKey(pageKey))) {
                                webEvent("WINPNG_BLOB", "rejected=gesture_or_page")
                                null
                            } else {
                                val fallback = fileName.takeIf { it.endsWith(".zip", true) &&
                                    disposition?.let { d -> Regex("""(?i)\bfilename\*?\s*=""").containsMatchIn(d) } == true }
                                val downloaded = AnissiaWinPng.download(ctx, web, downloadUrl, currentRenderUrl, fallback,
                                    { !cleaned && active() && window.isShowing && !pageFailed },
                                    { webEvent("WINPNG_BLOB", it) })
                                try {
                                    downloaded?.let {
                                        val sourceHit = verifiedHit ?: ElevateAnissiaSearch.Hit(it.name,
                                            creator ?: "Unknown", currentRenderUrl, null, true)
                                        AnissiaFiles.browserDownloadedFile(ctx, it.file, it.name, creator ?: "Unknown",
                                            request, sourceHit, trace.child("web-$session-winpng"))
                                    }
                                } finally { downloaded?.file?.delete() }
                            }
                        } else AnissiaFiles.browser(ctx, downloadUrl, agent,
                            creator ?: "Unknown", request, verifiedHit, trace.child("web-$session-download"),
                            browserCookies, fileName)
                        if (!active() || !window.isShowing) { webEvent("DOWNLOAD_ABORT", "reason=inactive_or_closed"); return@launch }
                        if (bundle != null) {
                            onDownload(bundle)
                            window.dismiss()
                        } else { webEvent("DOWNLOAD_RESULT", "subtitle=false"); toast() }
                    } catch (e: CancellationException) { webEvent("DOWNLOAD_CANCEL"); throw e }
                    catch (e: AnissiaFiles.RejectedArchive) {
                        webEvent("DOWNLOAD_REJECTED", "reason=${e.reason}")
                        if (window.isShowing) toast(e.notice)
                    }
                    catch (e: Exception) { trace.failure("DOWNLOAD_FAILED", e, "web=$session"); toast() }
                }
            }
            window.navigateBack = {
                if (cleaned || rendererGone) {
                    false
                } else if (web.canGoBack()) {
                    webEvent("WEB_BACK"); watchNavigation(); web.goBack(); true
                } else {
                    webEvent("WEB_BACK_CLOSE", "reason=no_history"); false
                }
            }
            browser = window
            window.setOnDismissListener {
                if (!cleaned && web.viewTreeObserver.isAlive) web.viewTreeObserver.removeOnDrawListener(drawObserver)
                webEvent("WEB_DISMISS", "active=${active()}")
                cleanup()
                if (retryRequested && active() && browser == null &&
                    owner.lifecycle.currentState == Lifecycle.State.RESUMED) openWeb(url, hit, onDownload)
            }
            // Post once the view is attached. Renderer probes must never gate navigation.
            val load = Runnable {
                if (cleaned || browser !== window || !window.isShowing || !web.isAttachedToWindow || !active())
                    return@Runnable
                if (!loadPhase.compareAndSet(0, 1)) return@Runnable
                try {
                    webEvent("WEB_LOAD", "host=${AnissiaTrace.host(url)}")
                    watchNavigation()
                    initialTimeoutJob = scope.launch {
                        delay(8_000L)
                        if (!active()) { if (window.isShowing) window.dismiss(); return@launch }
                        if (pageStarts == 0 && documentRequests.get() == 0) offerRetry("no_request")
                        delay(12_000L)
                        if (!active()) { if (window.isShowing) window.dismiss(); return@launch }
                        if (stalled()) { networkState(); offerRetry("timeout") }
                    }
                    web.loadUrl(url)
                    loadPhase.set(2)
                    webEvent("WEB_LOAD_RETURN", "progress=${web.progress} host=${AnissiaTrace.host(web.url)}")
                    val focused = web.requestFocus()
                    webEvent("WEB_FOCUS", "requested=$focused hasFocus=${web.hasFocus()}")
                } catch (e: Exception) {
                    loadPhase.set(3)
                    trace.failure("WEB_OPEN_FAILED", e, "web=$session stage=LOAD_URL")
                    pageError(ctx.getString(R.string.reload_error))
                }
            }
            initialLoad = load
            // Keep the existing picker under the modal so neither handoff reveals playback.
            stage = "SHOW_DIALOG"
            webEvent("WEB_STAGE", "stage=$stage")
            window.show()
            webEvent("WEB_SHOW", "showing=${window.isShowing}")
            window.window?.apply {
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            }
            webEvent("WEB_OPEN", "host=${AnissiaTrace.host(url)}")
            stage = "POST_LOAD"
            webEvent("WEB_STAGE", "stage=$stage")
            if (web.isAttachedToWindow) web.post(load)
        } catch (e: Exception) {
            trace.failure("WEB_OPEN_FAILED", e, "web=$session stage=$stage")
            runCatching { createdWindow?.dismiss() }
            cleanup()
            if (active()) toast()
        }
    }
}

