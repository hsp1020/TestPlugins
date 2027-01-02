package com.hsp1020

import android.content.Context
import android.content.SharedPreferences
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.exc.InvalidNullException
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.TrailerData
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.ui.player.Torrent
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.runAllAsync
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Protocol
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.lang.ref.WeakReference
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

inline fun <T> runSuspendCatching(block: () -> T): Result<T> {
    return try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c 
    } catch (t: Throwable) { 
        Result.failure(t)
    }
}


private val stremioRuntimePattern = Regex("""(?i)^(?:(\d+)\s*h(?:ours?|rs?)?\s*)?(?:(\d+)\s*m(?:in(?:utes?)?)?\s*)?$""")

private fun stremioRuntimeMinutes(runtime: String?): Int? {
    val value = runtime?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    value.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
    val parts = stremioRuntimePattern.matchEntire(value) ?: return null
    if (parts.groupValues[1].isEmpty() && parts.groupValues[2].isEmpty()) return null
    val hours = parts.groupValues[1].ifEmpty { "0" }.toIntOrNull() ?: return null
    val minutes = parts.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
    val total = hours.toLong() * 60L + minutes
    return total.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
}

// Share only overlapping work. Each request family owns its keys and response policy.
internal fun <T> CoroutineScope.sharedRequest(
    flights: MutableMap<String, Deferred<T>>, key: String,
    load: suspend () -> T
): Deferred<T> {
    val task = synchronized(flights) {
        val current = flights[key]
        current ?: async(start = CoroutineStart.LAZY) { load() }.also { pending ->
            flights[key] = pending
            pending.invokeOnCompletion {
                synchronized(flights) { if (flights[key] === pending) flights.remove(key) }
            }
        }
    }
    task.start()
    return task
}

private fun String.querySuffix(): String =
    substringAfter("?", "").takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()

private fun String.cleanBaseUrl(): String {
    return this.substringBefore("?").replace("/manifest.json", "").trimEnd('/')
}

private inline fun <T> lruSet(maxSize: Int): MutableSet<T> {
    return Collections.synchronizedSet(Collections.newSetFromMap(object : java.util.LinkedHashMap<T, Boolean>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<T, Boolean>): Boolean {
            val evicted = size > maxSize
            return evicted
        }
    }))
}

private inline fun <K, V> lruCacheMap(maxSize: Int): MutableMap<K, V> {
    return Collections.synchronizedMap(object : java.util.LinkedHashMap<K, V>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean {
            val evicted = size > maxSize
            return evicted
        }
    })
}

private fun canonicalDetailType(type: String?): String? = when (type?.lowercase()) {
    "movie" -> "movie"
    "series", "tv" -> "series"
    null -> null
    else -> type.lowercase()
}

private fun httpTtl(
    directives: List<String>, age: Long, expires: String?, date: String?, limit: Long
): Long? {
    val maxAge = directives.firstOrNull { it.startsWith("max-age=") }
        ?.substringAfter('=')?.trim('"', ' ')?.toLongOrNull()
    if (maxAge != null) return (maxAge.coerceAtLeast(0L) - age).coerceIn(0L, limit / 1000L) * 1000L
    if (expires.isNullOrBlank()) return null
    val format = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
    fun parse(value: String?) = runCatching { format.parse(value.orEmpty())?.time }.getOrNull()
    val end = parse(expires) ?: return null
    val start = parse(date) ?: System.currentTimeMillis()
    val lifetime = (end - start).coerceAtLeast(0L)
    return (lifetime - age.coerceAtMost(lifetime / 1000L + 1) * 1000L).coerceIn(0L, limit)
}

internal data class StremioManifestCachePolicy(val ttlMs: Long, val noStore: Boolean)

internal fun stremioManifestCachePolicy(
    headers: Iterable<Pair<String, String>>
): StremioManifestCachePolicy {
    fun header(name: String): String? = headers
        .firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    val directives = header("Cache-Control").orEmpty().lowercase(java.util.Locale.ROOT)
        .split(',').map { it.trim() }
    val noStore = "no-store" in directives
    if (noStore || "no-cache" in directives) return StremioManifestCachePolicy(0L, noStore)
    val age = header("Age")?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    val ttl = httpTtl(directives, age, header("Expires"), header("Date"), 72L * 3600_000L)
        ?: 3_600_000L
    return StremioManifestCachePolicy(ttl, false)
}

internal fun <T> stremioCacheMemoryRead(
    cached: Pair<T, Long>?, ttlMs: Long
): Pair<T, Long>? {
    if (cached == null) {
        return null
    }
    val age = System.currentTimeMillis() - cached.second
    val valid = age >= 0L && age < ttlMs
    return cached.takeIf { valid }
}

private object MetadataDiskCache {
    private const val TTL_MS = 24L * 60 * 60 * 1000
    private const val SEASON_TTL_MS = 12L * 60 * 60 * 1000
    private const val MAX_BYTES = 50L * 1024 * 1024
    private const val MAX_ENTRY_BYTES = 2L * 1024 * 1024
    private const val MAX_RAW_BYTES = 2 * 1024 * 1024
    private const val ANIME_EMPTY_TTL_MS = 15L * 60 * 1000
    private val entryLimits = mapOf("detail" to 700, "season" to 300, "find" to 5000,
        "anime" to 5000, "missing_anime" to 1000, "missing_find" to 1000, "meta" to 200, "kitsuapi" to 1000)
    private val lock = Any()
    private val quotaScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var quotaRunning = false
    private val changedDuringQuota = HashSet<File>()
    private var quotaChecked = false
    private var cleanedOldTemps = false
    private var writesSinceQuotaCheck = 0
    private var lastQuotaCheckAtMs = 0L
    private const val QUOTA_CHECK_WRITES = 16
    private const val QUOTA_CHECK_MS = 30_000L

    data class Entry(val json: String, val timestamp: Long, val ttlMs: Long)

    private fun directory(): File? = CloudStreamApp.context?.filesDir
        ?.let { File(it, "stremioc-metadata-v1").apply { mkdirs() }.takeIf { dir -> dir.isDirectory } }

    private fun target(dir: File, kind: String, key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest("${kind}:${key}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(dir, "${kind}_${hash}.gz")
    }

    suspend fun invalidate(kind: String, key: String) = withContext(Dispatchers.IO) {
        val dir = directory() ?: return@withContext
        val file = target(dir, kind, key)
        synchronized(lock) { if (quotaRunning) changedDuringQuota.add(file); file.delete() }
    }

    suspend fun read(kind: String, key: String): Pair<String, Long>? =
        readWithTtl(kind, key)?.let { it.json to it.timestamp }

    suspend fun readWithTtl(kind: String, key: String): Entry? = withContext(Dispatchers.IO) {
        // Writers publish complete files using atomic rename. Reading a completed
        // file does not need the writer's global eviction/quota monitor.
        val file = directory()?.let { target(it, kind, key) } ?: return@withContext null
        if (!file.isFile || file.length() > MAX_ENTRY_BYTES) return@withContext null
        try {
            val body = GZIPInputStream(file.inputStream()).bufferedReader(Charsets.UTF_8).use { reader ->
                val text = StringBuilder()
                val chunk = CharArray(8192)
                while (true) {
                    val size = reader.read(chunk)
                    if (size < 0) break
                    if (text.length + size > MAX_RAW_BYTES + 64) return@use null
                    text.append(chunk, 0, size)
                }
                text.toString()
            } ?: return@withContext null
            val stamp = body.substringBefore('\n').toLongOrNull()
            val now = System.currentTimeMillis()
            val firstNewline = body.indexOf('\n')
            val hasStoredTtl = kind == "meta" || kind == "kitsuapi"
            val secondNewline = if (hasStoredTtl && firstNewline >= 0)
                body.indexOf('\n', firstNewline + 1) else -1
            val ttl = when (kind) {
                "season" -> SEASON_TTL_MS
                "missing_anime", "missing_find" -> ANIME_EMPTY_TTL_MS
                "meta", "kitsuapi" -> if (secondNewline > firstNewline)
                    body.substring(firstNewline + 1, secondNewline).toLongOrNull() ?: 0L else 0L
                else -> TTL_MS
            }
            if (stamp == null || stamp > now || ttl <= 0L ||
                now - stamp >= ttl || firstNewline < 0 ||
                (hasStoredTtl && secondNewline < 0)) {
                // Never delete here. A concurrent writer might have replaced this
                // filename while the old inode was being read.
                null
            } else {
                file.setLastModified(now)
                val json = body.substring(if (hasStoredTtl) secondNewline + 1
                    else firstNewline + 1)
                if (json.toByteArray(Charsets.UTF_8).size > MAX_RAW_BYTES) null
                else Entry(json, stamp, ttl)
            }
        } catch (_: Exception) {
            // An eviction racing this read is a cache miss, never a playback error.
            null

        }
    }

    suspend fun write(kind: String, key: String, json: String, ttlMs: Long = TTL_MS,
        at: Long = System.currentTimeMillis()) {
        if ((kind == "meta" || kind == "kitsuapi") && ttlMs <= 0L) {
            return
        }
        val rawBytes = json.toByteArray(Charsets.UTF_8).size
        if (json.contains("data:image/", ignoreCase = true) || rawBytes > MAX_RAW_BYTES) {
            return
        }
        withContext(Dispatchers.IO) {
            val dir = directory() ?: run {
                return@withContext
            }

            val temp = try { File.createTempFile("stremioc_${kind}_", ".tmp", dir) } catch (error: Exception) {
                return@withContext
            }
            try {
                GZIPOutputStream(temp.outputStream()).bufferedWriter(Charsets.UTF_8).use {
                    it.write(at.toString())
                    it.newLine()
                    if (kind == "meta" || kind == "kitsuapi") {
                        it.write(ttlMs.toString())
                        it.newLine()
                    }
                    it.write(json)
                }
                if (temp.length() > MAX_ENTRY_BYTES) {
                    return@withContext
                }
                val file = target(dir, kind, key)
                synchronized(lock) {
                    val destination = file
                    val renamed = temp.renameTo(destination)
                    if (renamed) {
                        if (quotaRunning) changedDuringQuota.add(destination)
                        writesSinceQuotaCheck++
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (!quotaRunning && (!quotaChecked || writesSinceQuotaCheck >= QUOTA_CHECK_WRITES ||
                                now - lastQuotaCheckAtMs >= QUOTA_CHECK_MS)) {
                            quotaRunning = true
                            writesSinceQuotaCheck = 0
                            changedDuringQuota.clear()
                            quotaScope.launch { pruneQuota(dir) }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                temp.delete()
            }
        }
    }

    private fun pruneQuota(dir: File) {
        try {
            val cleanTemps = synchronized(lock) {
                if (cleanedOldTemps) false else { cleanedOldTemps = true; true }
            }
            if (cleanTemps) {
                val cutoff = System.currentTimeMillis() - 10L * 60 * 1000
                dir.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") &&
                    it.lastModified() < cutoff }?.forEach { it.delete() }
            }
            data class Snapshot(val file: File, val bytes: Long, val touched: Long)
            val files = dir.listFiles() ?: throw java.io.IOException("Cache directory listing failed")
            val entries = files.filter { it.isFile && it.name.endsWith(".gz") }
                .map { Snapshot(it, it.length(), it.lastModified()) }
            var total = entries.sumOf { it.bytes }
            val removed = HashSet<File>()
            fun evict(entry: Snapshot) {
                val deleted = synchronized(lock) {
                    entry.file !in changedDuringQuota && entry.file.lastModified() == entry.touched &&
                        entry.file.length() == entry.bytes && entry.file.delete()
                }
                if (deleted) { removed.add(entry.file); total -= entry.bytes }
            }
            for ((kind, group) in entries.groupBy { it.file.name.substringBeforeLast('_') }) {
                val limit = entryLimits[kind] ?: continue
                if (group.size > limit) group.sortedByDescending { it.touched }.drop(limit).forEach(::evict)
            }
            if (total > MAX_BYTES) {
                for (entry in entries.sortedBy { it.touched }) {
                    if (total <= MAX_BYTES) break
                    if (entry.file !in removed) evict(entry)
                }
            }
        } catch (_: Exception) {
            // Cache maintenance is best effort; a subsequent write retries.
        }
        synchronized(lock) {
            // An attempted pass is throttled even if a concurrent write changed its snapshot.
            // Keep writes accumulated during the pass for the next normal quota trigger.
            quotaChecked = true
            lastQuotaCheckAtMs = android.os.SystemClock.elapsedRealtime()
            changedDuringQuota.clear()
            quotaRunning = false
        }
    }
}


private fun declaredStreamType(value: String?): ExtractorLinkType? =
    when (value?.trim()?.lowercase(java.util.Locale.ROOT)) {
        "hls", "m3u8" -> ExtractorLinkType.M3U8
        "dash", "mpd" -> ExtractorLinkType.DASH
        else -> null
    }

private fun responseStreamType(headers: JsonNode?): ExtractorLinkType? {
    val mime = headers?.takeIf { it.isObject }?.fields()?.asSequence()
        ?.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
        ?.value.textOrNull()?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
    return when (mime) {
        "application/vnd.apple.mpegurl", "application/mpegurl", "application/x-mpegurl",
        "audio/mpegurl", "audio/x-mpegurl", "application/m3u8" -> ExtractorLinkType.M3U8
        "application/dash+xml", "video/vnd.mpeg.dash.mpd" -> ExtractorLinkType.DASH
        "video/mp4", "application/mp4", "video/x-m4v", "video/webm", "audio/webm",
        "video/x-matroska", "audio/x-matroska", "video/mkv", "audio/mkv" -> ExtractorLinkType.VIDEO
        else -> null
    }
}

private val streamTechnicalToken = Regex(
    """(?:[0-9]{3,4}p(?:\s+adaptive)?|[248]k|sd|hd|fhd|uhd|h\.?26[45]|hevc|avc|av1|vp9|[0-9]+(?:\.[0-9]+)?\s*(?:mbps|kbps))""",
    RegexOption.IGNORE_CASE
)

// A format field in a delimited technical line is evidence, not an arbitrary title substring.
private fun technicalStreamType(vararg labels: String?): ExtractorLinkType? {
    val types = labels.asSequence().filterNotNull().flatMap { it.lineSequence() }.flatMap { line ->
        val fields = line.split('•', '|', '·').map { it.trim() }
        if (fields.size < 2 || fields.none { streamTechnicalToken.matches(it) }) emptySequence()
        else fields.asSequence().mapNotNull(::declaredStreamType)
    }.distinct().toList()
    return types.singleOrNull()
}

private fun streamLinkType(
    url: String, declaredType: String?, responseHeaders: JsonNode?,
    name: String?, title: String?, description: String?
): ExtractorLinkType {
    val lowerUrl = url.lowercase(java.util.Locale.ROOT)
    if (lowerUrl.startsWith("magnet:")) return ExtractorLinkType.MAGNET
    val path = lowerUrl.substringBefore('?').substringBefore('#')
    if (path.endsWith(".torrent")) return ExtractorLinkType.TORRENT
    return declaredStreamType(declaredType)
        ?: responseStreamType(responseHeaders)
        ?: when {
            lowerUrl.contains("m3u8") || lowerUrl.contains("playlist") ||
                name?.contains("m3u8", true) == true ||
                title?.contains("m3u8", true) == true -> ExtractorLinkType.M3U8
            lowerUrl.contains(".mpd") -> ExtractorLinkType.DASH
            lowerUrl.contains(".torrent") -> ExtractorLinkType.TORRENT
            else -> when (path.substringAfterLast('/').substringAfterLast('.', "")) {
                "mp4", "m4v", "mkv", "webm", "ts", "mts", "m2ts", "mov", "avi", "flv", "mpg", "mpeg" ->
                    ExtractorLinkType.VIDEO
                else -> technicalStreamType(name, title, description) ?: ExtractorLinkType.VIDEO
            }
        }
}

private fun JsonNode?.textOrNull(): String? {
    if (this == null || this.isNull || this.isMissingNode) return null
    return try { this.asText().takeIf { it.isNotBlank() && it != "null" } } catch (e: Exception) { null }
}

private fun JsonNode?.intOrNull(): Int? {
    if (this == null || this.isNull || this.isMissingNode) return null
    return try { this.asInt() } catch (e: Exception) { null }
}

private fun tmdbLogoLanguages(): String {
    val preferred = StremioTmdb.language().substringBefore('-').lowercase()
    return listOf(preferred, "en").distinct().joinToString(",")
}

private class NoNativeTrailerPreview : AbstractMutableList<TrailerData>() {
    override val size: Int get() = 0
    override fun get(index: Int): TrailerData = throw IndexOutOfBoundsException()
    override fun add(index: Int, element: TrailerData) = Unit
    override fun set(index: Int, element: TrailerData): TrailerData = throw IndexOutOfBoundsException()
    override fun removeAt(index: Int): TrailerData = throw IndexOutOfBoundsException()
}

open class StremioC(
    override var mainUrl: String,
    override var name: String,
    internal val addonId: Long? = null,
    private val searchCatalogId: String? = null,
    private val searchCatalogType: String? = null,
    private val showHome: Boolean = true,
    private val disableSearch: Boolean = false,
    private val searchResultProvider: StremioC? = null
) : MainAPI() {
    override val supportedTypes get() = if (mainUrl.isNotBlank() && isAddonEnabled()) {
        setOf(TvType.Movie, TvType.TvSeries, TvType.Others, TvType.Live, TvType.Anime)
    } else {
        emptySet()
    }

    override val supportedSyncNames: Set<SyncIdName>
        get() = if (mainUrl.isBlank() && libraryMetadataBase() != null) {
            setOf(SyncIdName.MyAnimeList, SyncIdName.Kitsu, SyncIdName.Anilist, SyncIdName.Simkl)
        } else emptySet()

    private fun libraryMetadataBase(): String? = getSyncSettings().libraryUrl
        .trim().takeIf { it.isNotBlank() }?.cleanBaseUrl()

    private fun libraryItemId(url: String, host: String, vararg sections: String): String? =
        runCatching {
            val uri = URI(if (url.startsWith("https://") || url.startsWith("http://")) url else "https://$url")
            val parts = uri.path.split('/').filter { it.isNotBlank() }
            if (uri.host?.lowercase()?.removePrefix("www.") != host || parts.firstOrNull() !in sections) {
                null
            } else {
                parts.getOrNull(1)?.takeIf { id ->
                    id.all(Char::isDigit) && id.toLongOrNull()?.let { it > 0L } == true
                }
            }
        }.getOrNull()

    private fun simklMetaUrl(base: String, type: String, ids: JsonNode?): String? {
        val imdbId = ids?.get("imdb").textOrNull()?.takeIf { IMDB_ID_REGEX.matches(it) }
        val tmdbId = ids?.get("tmdb").textOrNull()?.takeIf {
            it.all(Char::isDigit) && it.toLongOrNull()?.let { n -> n > 0L } == true
        }
        val id = imdbId ?: tmdbId?.let { "tmdb:$it" } ?: return null
        return "$base/meta/$type/${id.urlEncodeLocal()}.json"
    }

    private suspend fun simklLibraryMetaUrl(url: String, base: String): String? {
        val simklId = libraryItemId(url, "simkl.com", "tv", "movies", "anime") ?: return null
        val cached = AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }
            ?.authData()?.let { getKey<JsonNode>(SimklApi.SIMKL_CACHED_LIST, it.user.id.toString()) }
        for ((section, type) in listOf("movies" to "movie", "shows" to "series", "anime" to "series")) {
            val item = cached?.get(section)?.firstOrNull {
                val content = if (section == "movies") it.get("movie") else it.get("show")
                content?.get("ids")?.get("simkl")?.asText() == simklId
            } ?: continue
            val ids = (if (section == "movies") item.get("movie") else item.get("show"))?.get("ids")
            if (section != "anime") {
                simklMetaUrl(base, type, ids)?.let { return it }
                continue
            }

            val animeType = item.get("anime_type").textOrNull()
                ?: item.get("show")?.get("anime_type").textOrNull()
            val detail = if (animeType == null)
                runSuspendCatching { publicSimklDetail("anime", simklId) }.getOrNull() else null
            val resolvedType = when ((animeType ?: detail?.get("anime_type").textOrNull())?.lowercase()) {
                "movie" -> "movie"
                "tv", "ova", "ona", "special", "music video" -> "series"
                else -> continue
            }
            (simklMetaUrl(base, resolvedType, ids)
                ?: simklMetaUrl(base, resolvedType, detail?.get("ids")))?.let { return it }
        }

        // CloudStream can use /tv/ for anime; validate the actual public detail.
        val hint = android.net.Uri.parse(url).pathSegments.firstOrNull()
        val routes = when (hint) {
            "movies" -> listOf("movies", "anime")
            "anime" -> listOf("anime", "tv", "movies")
            else -> listOf("tv", "anime", "movies")
        }
        val resolved = routes.firstNotNullOfOrNull { route ->
            runSuspendCatching { publicSimklDetail(route, simklId) }.getOrNull()?.let { route to it }
        } ?: return null
        val (endpoint, detail) = resolved
        val type = if (endpoint == "anime") {
            when (detail.get("anime_type").textOrNull()?.lowercase()) {
                "movie" -> "movie"
                "tv", "ova", "ona", "special", "music video" -> "series"
                else -> return null
            }
        } else if (endpoint == "movies") "movie" else "series"
        return simklMetaUrl(base, type, detail.get("ids"))
    }

    private fun animeLibraryType(format: String?): String? = when (format?.trim()?.lowercase()) {
        "movie" -> "movie"
        "tv", "tv_short", "ona", "ova", "special", "music" -> "series"
        else -> null
    }

    private suspend fun animeLibraryMetaType(name: SyncIdName, itemId: String): String? {
        val auth = AccountManager.syncApis.firstOrNull { it.syncIdName == name }?.authData()
        val cachedType = run { when (name) {
            SyncIdName.MyAnimeList -> auth?.let {
                getKey<JsonNode>("mal_cached_list", it.user.id.toString())
            }?.firstOrNull { it.get("node")?.get("id")?.asText() == itemId }
                ?.get("node")?.get("media_type").textOrNull()
            SyncIdName.Anilist -> auth?.let {
                getKey<JsonNode>("anilist_cached_list", it.user.id.toString())
            }?.firstNotNullOfOrNull { group ->
                group.get("entries")?.firstOrNull {
                    it.get("media")?.get("id")?.asText() == itemId
                }?.get("media")?.get("format").textOrNull()
            }

            else -> null
        } }
        animeLibraryType(cachedType)?.let { return it }

        val remoteType = runSuspendCatching {
            run { when (name) {
                SyncIdName.MyAnimeList -> {
                    val token = auth?.token?.accessToken ?: return@run null
                    val item = parseJson<JsonNode>(customSession.get(
                        "https://api.myanimelist.net/v2/anime/$itemId",
                        params = mapOf("fields" to "media_type"),
                        headers = mapOf("Authorization" to "Bearer $token"),
                        timeout = 10L
                    ).text)
                    item.takeIf { it.get("id")?.asText() == itemId }
                        ?.get("media_type").textOrNull()
                }
                SyncIdName.Anilist -> {
                    val query = "query { Media(id: $itemId, type: ANIME) { id format } }"
                    val data = parseJson<JsonNode>(customSession.post(
                        "https://graphql.anilist.co/",
                        json = mapOf("query" to query),
                        timeout = 10L
                    ).text).get("data")?.get("Media")
                    data?.takeIf { it.get("id")?.asText() == itemId }
                        ?.get("format").textOrNull()
                }
                SyncIdName.Kitsu -> {
                    val data = parseJson<JsonNode>(customSession.get(
                        "https://kitsu.app/api/edge/anime/$itemId",
                        params = mapOf("fields[anime]" to "subtype"),
                        timeout = 10L
                    ).text).get("data")
                    data?.takeIf { it.get("id")?.asText() == itemId }
                        ?.get("attributes")?.get("subtype").textOrNull()
                }
                else -> null
            } }
        }.getOrNull()
        return animeLibraryType(remoteType)
    }

    override suspend fun getLoadUrl(name: SyncIdName, id: String): String? {
        val resolved = getLoadUrlInternal(name, id)

        if (mainUrl.isBlank() && resolved != null) {
            val canonical = when (name) {
                SyncIdName.MyAnimeList -> libraryItemId(id, "myanimelist.net", "anime")
                    ?.let { "https://myanimelist.net/anime/$it/" }
                SyncIdName.Anilist -> libraryItemId(id, "anilist.co", "anime")
                    ?.let { "https://anilist.co/anime/$it/" }
                SyncIdName.Kitsu -> libraryItemId(id, "kitsu.app", "anime")
                    ?.let { "https://kitsu.app/anime/$it/" }
                else -> null
            }
            if (canonical != null) {
                synchronized(libraryOriginalUrlsByMeta) {
                    libraryOriginalUrlsByMeta.getOrPut(resolved) { LinkedHashSet() }.apply {
                        add(id)
                        add(canonical)
                        add(canonical.dropLast(1))
                    }
                }
            }
        }
        return resolved
    }

    private suspend fun getLoadUrlInternal(name: SyncIdName, id: String): String? {
        if (mainUrl.isNotBlank()) return null
        val base = libraryMetadataBase() ?: return null
        if (name == SyncIdName.Simkl) return simklLibraryMetaUrl(id, base)
        val (directId, itemId) = when (name) {
            SyncIdName.MyAnimeList -> libraryItemId(id, "myanimelist.net", "anime")?.let { "mal:$it" to it }
            SyncIdName.Kitsu -> libraryItemId(id, "kitsu.app", "anime")?.let { "kitsu:$it" to it }
            SyncIdName.Anilist -> libraryItemId(id, "anilist.co", "anime")?.let { "anilist:$it" to it }
            else -> null
        } ?: return null
        val type = animeLibraryMetaType(name, itemId) ?: return null
        return "$base/meta/$type/${directId.urlEncodeLocal()}.json"
    }

    override val hasMainPage get() = showHome && mainUrl.isNotBlank() && isAddonEnabled()

    private fun isAddonEnabled() = isCatalogAddonEnabled(mainUrl, addonId)

    internal fun primeManifest(manifest: Manifest, ttlMs: Long = MANIFEST_CACHE_TTL_MS) {
        cachedManifest = manifest
        lastManifestUrl = stremioManifestUrl(mainUrl)
        lastCacheTime = System.currentTimeMillis()
        manifestCacheTtlMs = ttlMs
    }

    private var cachedManifest: Manifest? = null
    private var lastManifestUrl: String = ""
    private var lastCacheTime: Long = 0
    private var manifestCacheTtlMs: Long = MANIFEST_CACHE_TTL_MS

    override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor? =
    VixSrcExtractor.getVideoInterceptor(extractorLink)

    private data class PreparedMainPageManifest(
        val manifestUrl: String,
        val rawSignature: String,
        val manifest: Manifest,
    )
    private data class PreparedMainPageData(
        val manifestUrl: String,
        val rawSignature: String,
        val data: List<MainPageData>,
    )
    @Volatile private var preparedMainPageManifest: PreparedMainPageManifest? = null
    @Volatile private var preparedMainPageData: PreparedMainPageData? = null

    private val mainPageManifestParseLock = Any()

    private val pageMutex = Mutex()
    private class PageFlight(
        val scope: CoroutineScope,
        val deferred: Deferred<HomePageResponse>,
        var waiters: Int = 0
    )
    private val activePageRequests = mutableMapOf<String, PageFlight>()

    private val manifestMutex = Mutex()

    private fun getCineStreamProvider(): MainAPI? {
        if (getKey<Boolean>("ProviderCineStream") == false) return null
        cachedCineStreamProvider?.let { return it }

        synchronized(StremioC::class.java) {
            cachedCineStreamProvider?.let { return it }

            val provider = getSafeAllProviders().find { it !is StremioC && it.name.equals("CineStream", true) }
                ?: loadProviderDynamically("megix", "com.megix.CineStreamProvider")

            if (provider != null) cachedCineStreamProvider = provider
            return provider
        }
    }

    private fun isStreamPlayApiEnabled(apiName: String): Boolean {
        val context = CloudStreamApp.context ?: return true
        val enabled = context.getSharedPreferences("StreamPlay", Context.MODE_PRIVATE)
            .getStringSet("enabled_plugins_saved", null)
        return enabled == null || apiName in enabled
    }

    private fun getStreamPlayProvider(): MainAPI? {
        if (!isStreamPlayApiEnabled("StreamPlay")) return null
        if (cachedStreamPlayProvider != null) return cachedStreamPlayProvider

        synchronized(StremioC::class.java) {
            if (cachedStreamPlayProvider != null) return cachedStreamPlayProvider

            val provider = getSafeAllProviders().find { it.name.equals("StreamPlay", true) }
                ?: loadProviderDynamically(
                    "phisher", "com.phisher98.StreamPlay", "StreamPlay"
                )

            if (provider != null) cachedStreamPlayProvider = provider
            return provider
        }
    }

    private fun getStreamPlayAnimeProvider(): MainAPI? {
        if (!isStreamPlayApiEnabled("StreamPlay-Anime")) return null
        getSafeAllProviders().find { it.name.equals("StreamPlay-Anime", true) }?.let { return it }
        return loadProviderDynamically("phisher", "com.phisher98.StreamPlayAnime")
    }

    fun getUnifiedMetaUrl(type: String, id: String): String =
        "${mainUrl.cleanBaseUrl()}/meta/$type/${id.urlEncodeLocal()}.json"

    fun getTargetApiName(): String {
        val (_, syncMap, _) = getSyncSettings()
        val currentCleanUrl = mainUrl.cleanBaseUrl().lowercase()
        val isSyncEnabled = syncMap[currentCleanUrl] ?: false

        return if (isSyncEnabled) "StremioC" else searchResultProvider?.name ?: name
    }

    companion object {
        private val animePrefixes = setOf("kitsu", "mal", "anilist")
        private const val tmdbAPI = "https://api.themoviedb.org/3"
        private const val STREAM_REQUEST_TIMEOUT_SECONDS = 120L
        private const val SUBTITLE_REQUEST_TIMEOUT_SECONDS = 60L
        private const val TRANSPARENT_PIXEL = "https://upload.wikimedia.org/wikipedia/commons/c/ca/1x1.png"
        private var noActorImage = TRANSPARENT_PIXEL

        internal fun initializeActorImage(context: Context, pluginResources: android.content.res.Resources?) {
            val res = pluginResources ?: return
            val id = res.getIdentifier("no_image", "drawable", BuildConfig.LIBRARY_PACKAGE_NAME)
            if (id == 0) return
            runCatching {
                val file = File(context.cacheDir, "stremioc_no_image.jpg")
                res.openRawResource(id).use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                noActorImage = android.net.Uri.fromFile(file).toString()
            }
        }


        // Public recommendations are independent of the user's account.
        private data class SimklSuggestion(
            val type: String, val id: String, val tmdbId: Int?, val name: String,
            val poster: String?, val rank: Int, val keys: Set<String>
        )
        // Null means a failed request, distinct from a successful empty recommendation list.
        private data class SimklSuggestionCache(val entries: List<SimklSuggestion>?, val at: Long)
        private val simklSuggestionCache = lruCacheMap<String, SimklSuggestionCache>(160)
        private val simklSuggestionFlights = mutableMapOf<String, Deferred<List<SimklSuggestion>>>()
        // A separate supervisor prevents the parent detail load from joining background requests.
        private val simklSuggestionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val simklSuggestionSemaphore = Semaphore(3)
        internal data class RecommendationUpdate(
            val url: String, val entry: String?, val cards: List<SearchResponse>
        )
        internal val recommendationUpdates = androidx.lifecycle.MutableLiveData<RecommendationUpdate>()
        private val recentRecommendations = lruCacheMap<Pair<String, String?>, List<SearchResponse>>(100)
        internal fun latestRecommendationFor(url: String, entry: String?): RecommendationUpdate? =
            recentRecommendations[url to entry]?.let { RecommendationUpdate(url, entry, it) }
        private fun publishRecommendations(url: String, entry: String?, cards: List<SearchResponse>) {
            recentRecommendations[url to entry] = cards
            recommendationUpdates.postValue(RecommendationUpdate(url, entry, cards))
        }
        private data class RelationMetadata(val poster: String?, val mal: String?, val kitsu: String?, val name: String?)
        private val relationMetadataCache = lruCacheMap<String, RelationMetadata>(200)
        private val relationMetadataSemaphore = Semaphore(3)
        private fun cachedRelationMetadata(url: String): RelationMetadata? = relationMetadataCache[url]
        private suspend fun loadRelationMetadata(url: String) = relationMetadataSemaphore.withPermit {
            if (relationMetadataCache.containsKey(url)) return@withPermit
            val artwork = withTimeoutOrNull(5_000L) {
                runSuspendCatching {
                    val json = parseJson<JsonNode>(fetchAddonMetaText(url))
                    val meta = json.get("meta") ?: json
                    fun id(key: String) = meta.get(key)?.asText()?.trim()?.takeIf { it.isNotBlank() }
                    RelationMetadata(
                        id("poster")?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
                        id("_malId") ?: id("mal_id"), id("_kitsuId"),
                        (meta.get("name").textOrNull() ?: meta.get("title").textOrNull())
                            ?.trim()?.takeIf { it.isNotEmpty() && SimklAnimeCatalog.entryId(it) == null }
                    )
                }.getOrNull()
            }
            if (artwork != null) relationMetadataCache[url] = artwork
        }
        private const val SIMKL_RECOMMENDATION_TTL_MS = 24L * 60 * 60 * 1000
        private const val SIMKL_RECOMMENDATION_EMPTY_TTL_MS = 15L * 60 * 1000
        private const val SIMKL_RECOMMENDATION_ERROR_TTL_MS = 30_000L
        private suspend fun publicSimklDetail(route: String, id: String): JsonNode? {
            val key = SimklAnimeCatalog.clientId()
            val response = customSession.get("https://api.simkl.com/$route/$id",
                params = key?.let { mapOf("client_id" to it) } ?: emptyMap(),
                headers = key?.let { mapOf("simkl-api-key" to it) } ?: emptyMap(), timeout = 5L)
            val detail = response.okhttpResponse.use {
                if (response.code == 404) return null
                if (response.code != 200) error("SIMKL_HTTP_${response.code}")
                parseJson<JsonNode>(response.text)
            }
            val kind = detail.get("type").textOrNull()
            val valid = when (route) {
                "movies" -> kind in setOf("movie", "movies")
                "tv" -> kind in setOf("show", "tv")
                "anime" -> kind == "anime"
                else -> false
            }
            return detail.takeIf { valid && it.get("ids")?.get("simkl")?.asText() == id }
        }

        private fun recommendationKeysMatch(left: Set<String>, right: Set<String>): Boolean {
            fun local(keys: Set<String>) = keys.filter { it.substringBefore(':') in
                setOf("mal", "kitsu", "anilist") && ':' in it }
            val a = local(left)
            val b = local(right)
            // A consolidated SIMKL ID can also cover distinct local anime cours.
            if (a.isNotEmpty() && b.isNotEmpty()) return a.any { it in b }
            val sa = left.filter { it.startsWith("simkl:") }
            val sb = right.filter { it.startsWith("simkl:") }
            if (sa.isNotEmpty() && sb.isNotEmpty()) return sa.any { it in sb }
            return left.any { it in right }
        }

        private fun simklSuggestionsFromDetail(text: String): List<SimklSuggestion> {
            val detail = parseJson<JsonNode>(text)
            val rows = buildList<JsonNode> {
                detail.get("users_recommendations")?.takeIf { it.isArray }?.take(30)?.let { addAll(it) }
                detail.get("similar")?.takeIf { it.isArray }?.take(30)?.let { addAll(it) }
            }
            return rows.mapIndexedNotNull { index, row ->
                val ids = row.get("ids") ?: return@mapIndexedNotNull null
                val tmdb = ids.get("tmdb")?.asInt(0)?.takeIf { it > 0 }
                val mal = ids.get("mal")?.asInt(0)?.takeIf { it > 0 }
                val kitsu = ids.get("kitsu")?.asInt(0)?.takeIf { it > 0 }
                val imdb = ids.get("imdb")?.asText()?.takeIf { IMDB_ID_REGEX.matches(it) }
                val originalType = row.get("type")?.asText()?.lowercase()
                val isAnime = originalType == "anime"
                val movie = originalType == "movie" || originalType == "movies" ||
                    (isAnime && row.get("anime_type")?.asText()?.equals("movie", true) == true)
                val type = if (movie) "movie" else "series"
                val anilist = ids.get("anilist")?.asInt(0)?.takeIf { it > 0 }
                val id = if (isAnime && mal != null) "mal:$mal"
                    else if (isAnime && kitsu != null) "kitsu:$kitsu"
                    else if (isAnime && anilist != null) "anilist:$anilist"
                    else tmdb?.let { "tmdb:$it" }
                        ?: imdb ?: mal?.let { "mal:$it" }
                        ?: kitsu?.let { "kitsu:$it" } ?: return@mapIndexedNotNull null
                val title = listOf("en_title", "title", "name")
                    .firstNotNullOfOrNull { row.get(it).textOrNull()?.trim()?.takeIf(String::isNotBlank) }
                    ?: return@mapIndexedNotNull null
                val art = row.get("poster")?.asText()?.trim()
                    ?.takeIf { it.matches(Regex("[A-Za-z0-9_/-]{1,160}")) }
                    ?.let { "https://wsrv.nl/?url=https://simkl.in/posters/" + it + "_m.webp" }
                val keys = buildSet {
                    add(id)
                    imdb?.let(::add)
                    for (kind in listOf("tmdb", "mal", "kitsu", "anilist", "simkl", "tvdb")) {
                        ids.get(kind)?.asText()?.toLongOrNull()?.takeIf { it > 0 }?.let {
                            add("$kind:$it")
                        }
                    }
                }
                SimklSuggestion(type, id, tmdb, title, art, index, keys)
            }
        }

        private suspend fun loadSimklSuggestions(
            type: String, tmdbId: String?, imdbId: String?, malId: Int?,
            seed: Pair<String, String>?, key: String
        ): List<SimklSuggestion>? = simklSuggestionSemaphore.withPermit {
            val disk = MetadataDiskCache.read("simkl_recs", key)
            if (disk != null && System.currentTimeMillis() >= disk.second &&
                System.currentTimeMillis() - disk.second < SIMKL_RECOMMENDATION_TTL_MS) {
                val cached = runCatching { simklSuggestionsFromDetail(disk.first) }.getOrNull()
                if (!cached.isNullOrEmpty()) return@withPermit cached
            }

            fun compatible(route: String, detail: JsonNode): Boolean =
                (route == "movies" || (route == "anime" &&
                    detail.get("anime_type")?.asText()?.equals("movie", true) == true)) == (type == "movie")

            var failed = false
            suspend fun detail(route: String, id: String): JsonNode? = try {
                publicSimklDetail(route, id)?.takeIf { compatible(route, it) }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { failed = true; null }

            var selected = seed?.let { detail(it.first, it.second) }
            if (selected == null) {
                val lookups = listOfNotNull(
                    malId?.takeIf { it > 0 }?.let { "mal" to it.toString() },
                    imdbId?.takeIf { IMDB_ID_REGEX.matches(it) }?.let { "imdb" to it },
                    tmdbId?.toIntOrNull()?.takeIf { it > 0 }?.let { "tmdb" to it.toString() }
                )
                for ((field, value) in lookups) {
                    try {
                        val params = mapOf("to" to "simkl", field to value) +
                            if (field == "mal") emptyMap() else mapOf("type" to
                                if (type == "movie") "movie" else "show")
                        val response = customSession.get("https://api.simkl.com/redirect",
                            params = params, timeout = 4L, allowRedirects = false)
                        // Redirect lookups use headers only. Release the body before
                        // any continue, break, or follow-up detail request.
                        val uri = response.okhttpResponse.use {
                            (response.headers["Location"] ?: response.headers["location"])?.let(android.net.Uri::parse)
                        }
                        if (response.code !in 300..399 || uri?.host?.lowercase() !in
                            setOf("simkl.com", "www.simkl.com")) {
                            failed = true
                            if (response.code in setOf(401, 403, 429)) break
                            continue
                        }
                        val path = uri?.pathSegments.orEmpty()
                        val route = path.getOrNull(0) ?: continue
                        if (route !in (if (type == "movie") setOf("movies", "anime") else setOf("tv", "anime")))
                            continue
                        val id = path.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: continue
                        val candidate = detail(route, id) ?: continue
                        // Never substitute an explicitly different external ID.
                        val claim = candidate.get("ids")?.get(field).textOrNull()
                        if (claim != null && claim != value) continue
                        selected = candidate
                        break
                    } catch (e: CancellationException) { throw e }
                      catch (_: Exception) { failed = true }
                }
            }
            val body = selected?.toString() ?: return@withPermit if (failed) null else emptyList()
            val result = simklSuggestionsFromDetail(body)
            if (result.isNotEmpty()) simklSuggestionScope.launch {
                try { MetadataDiskCache.write("simkl_recs", key, body) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {}
            }
            result
        }

        private fun requestSimklSuggestions(
            type: String, tmdbId: String?, imdbId: String?, malId: Int?,
            seed: Pair<String, String>? = null
        ): Deferred<List<SimklSuggestion>>? {
            if (seed == null && tmdbId?.toIntOrNull()?.let { it > 0 } != true &&
                imdbId?.let { IMDB_ID_REGEX.matches(it) } != true &&
                malId?.let { it > 0 } != true) return null
            val key = listOf(type, tmdbId.orEmpty(), imdbId.orEmpty(), malId?.toString().orEmpty())
                .joinToString("|") + (seed?.let { "|${it.first}:${it.second}" } ?: "")
            val cached = simklSuggestionCache[key]
            val now = System.currentTimeMillis()
            if (cached != null && now >= cached.at &&
                now - cached.at < when {
                    cached.entries == null -> SIMKL_RECOMMENDATION_ERROR_TTL_MS
                    cached.entries.isEmpty() -> SIMKL_RECOMMENDATION_EMPTY_TTL_MS
                    else -> SIMKL_RECOMMENDATION_TTL_MS
                }) {
                return CompletableDeferred(cached.entries.orEmpty())
            }
            return simklSuggestionScope.sharedRequest(simklSuggestionFlights, key) {
                val result = try {
                    withTimeoutOrNull(6500L) {
                        loadSimklSuggestions(type, tmdbId, imdbId, malId, seed, key)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                // Failed requests use a brief passive cooldown, not the 15-minute empty-result TTL.
                simklSuggestionCache[key] = SimklSuggestionCache(result, System.currentTimeMillis())
                result.orEmpty()
            }
        }

        private val IMDB_ID_REGEX = "tt[0-9]+".toRegex()
        private val JSON_ID_EXTRACT_REGEX = "\"id\":\"([^\"]+)\"".toRegex()

        private const val MANIFEST_CACHE_TTL_MS = 3_600_000L

        private val settingsCache = ConcurrentHashMap<String, Pair<Boolean, Long>>()

        private data class StreamSubtitleAddon(val name: String, val url: String)
        private data class SyncSettings(
            val libraryUrl: String,
            val syncMap: Map<String, Boolean>,
            val progressSyncMap: Map<String, Boolean>,
            val streamsAddonMap: Map<String, Boolean>,
            val subtitlesAddonMap: Map<String, Boolean>,
            val streamSubtitleUrls: List<StreamSubtitleAddon>,
            val disabledCatalogUrls: Set<String> = emptySet(),
            val catalogEnabledIds: Map<Long, Boolean> = emptyMap(),
            val catalogAddons: List<StreamSubtitleAddon> = emptyList(),
            val cineStreamIntegrationMap: Map<String, Boolean> = emptyMap(),
            val streamPlayIntegrationMap: Map<String, Boolean> = emptyMap(),
            val vixSrcIntegrationMap: Map<String, Boolean> = emptyMap(),
            val declaredNames: Map<String, String> = emptyMap()
        )
        @Volatile private var cachedSyncSettings: SyncSettings? = null
        @Volatile private var cachedSyncSettingsTime: Long = 0
        private const val SYNC_SETTINGS_TTL = 3000L

        fun invalidateSyncSettingsCache() = synchronized(StremioC::class.java) {
            cachedSyncSettings = null
            cachedSyncSettingsTime = 0L
            settingsCache.clear()
        }

        internal fun isCatalogAddonEnabled(url: String, id: Long? = null): Boolean {
            val settings = getSyncSettings()
            return id?.let { settings.catalogEnabledIds[it] }
                ?: (url.isBlank() || stremioManifestUrl(url) !in settings.disabledCatalogUrls)
        }

        /** Expose only the catalog's metadata setting; Elevate owns its swap source and requests. */
    private fun isMetadataSwapAllowed(catalogUrl: String?): Boolean {
        val catalog = catalogUrl?.takeIf { it.isNotBlank() }?.cleanBaseUrl()?.lowercase()
        if (catalog == null) {
            return false
        }
        val settings = getSyncSettings()
        val stored = settings.syncMap[catalog]
        return stored == true
    }

        /** Encode the catalog's progress permission into returned metadata. */
    private fun isWatchProgressAllowed(catalogUrl: String?): Boolean {
        val catalog = catalogUrl?.takeIf { it.isNotBlank() }?.cleanBaseUrl()?.lowercase() ?: return false
        val settings = getSyncSettings()
        settings.progressSyncMap[catalog]?.let { return it }
        // For a unified metadata URL without a clear origin, respect every
        // enabled catalog's explicit OFF; never guess a source.
        if (settings.libraryUrl.isBlank() ||
            catalog != settings.libraryUrl.cleanBaseUrl().lowercase()) return false
        val candidates = settings.progressSyncMap.filterKeys { settings.syncMap[it] == true }
        return candidates.isNotEmpty() && candidates.values.all { it }
    }

    private fun getSyncSettings(): SyncSettings {
            val now = System.currentTimeMillis()
            val cached = cachedSyncSettings
            if (cached != null && (now - cachedSyncSettingsTime) < SYNC_SETTINGS_TTL) {
                return cached
            }
            synchronized(StremioC::class.java) {
                val doubleCached = cachedSyncSettings
                if (doubleCached != null && (now - cachedSyncSettingsTime) < SYNC_SETTINGS_TTL) {
                    return doubleCached
                }
                val context = CloudStreamApp.context ?: return SyncSettings("", emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyList())
                val prefs = context.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
                val json = prefs.getString("stremio_saved_links", null)
                var libraryUrl = ""
                val map = mutableMapOf<String, Boolean>()
                val progressMap = mutableMapOf<String, Boolean>()
                val streamsMap = mutableMapOf<String, Boolean>()
                val subtitlesMap = mutableMapOf<String, Boolean>()
                val catalogEnabled = mutableMapOf<String, Boolean>()
                val catalogEnabledIds = mutableMapOf<Long, Boolean>()
                val catalogAddons = mutableListOf<StreamSubtitleAddon>()
                val declaredNames = mutableMapOf<String, String>()
                val cineIntegrationMap = mutableMapOf<String, Boolean>()
                val streamPlayIntegrationMap = mutableMapOf<String, Boolean>()
                val vixSrcIntegrationMap = mutableMapOf<String, Boolean>()
                if (json != null) {
                    try {
                        val arr = org.json.JSONArray(json)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val item = SettingsRepository.decodeLink(obj)
                            val rawLink = item.link
                            val enabled = item.enabled
                            if (libraryUrl.isBlank() && enabled && rawLink.isNotBlank()) libraryUrl = rawLink
                            if (obj.has("id")) catalogEnabledIds[obj.optLong("id")] = enabled
                            if (rawLink.isNotBlank()) {
                                val key = stremioManifestUrl(rawLink)
                                catalogEnabled[key] = catalogEnabled[key] == true || enabled
                                val label = item.name.trim()
                                if (label.isNotEmpty() && !label.equals("StremioC", true))
                                    declaredNames.getOrPut(key) { label }
                            }
                            if (!enabled) continue
                            if (rawLink.isNotBlank()) catalogAddons.add(
                                StreamSubtitleAddon(item.name.trim(), rawLink)
                            )
                            val link = rawLink.cleanBaseUrl().lowercase()
                            if (link.isNotBlank()) {
                                map[link] = item.isSyncEnabled
                                progressMap[link] = item.isProgressSyncEnabled
                                streamsMap[link] = item.isStreamsAddonEnabled
                                subtitlesMap[link] = item.isSubtitlesAddonEnabled
                                item.isCineStreamIntegrationEnabled?.let { cineIntegrationMap[link] = it }
                                item.isStreamPlayIntegrationEnabled?.let { streamPlayIntegrationMap[link] = it }
                                item.isVixSrcIntegrationEnabled?.let { vixSrcIntegrationMap[link] = it }
                            }
                        }
                    } catch (e: Exception) {
                    }
                }
                val extraUrls = runCatching {
                    val arr = org.json.JSONArray(prefs.getString("stream_subtitle_addon_urls", "[]"))
                    (0 until arr.length()).mapNotNull { i ->
                        when (val entry = arr.opt(i)) {
                            is org.json.JSONObject -> if (entry.optBoolean("enabled", true))
                                StreamSubtitleAddon(entry.optString("name").trim(), entry.optString("url").trim()) else null
                            is String -> StreamSubtitleAddon("", entry.trim()) 
                            else -> null
                        }?.takeIf { it.url.isNotBlank() }
                    }
                }.onFailure { error ->
                }.getOrDefault(emptyList()).distinctBy { stremioManifestUrl(it.url) }
                val result = SyncSettings(libraryUrl, map, progressMap, streamsMap, subtitlesMap, extraUrls,
                    catalogEnabled.filterValues { !it }.keys.toSet(), catalogEnabledIds, catalogAddons,
                    cineIntegrationMap, streamPlayIntegrationMap, vixSrcIntegrationMap, declaredNames)
                cachedSyncSettings = result
                cachedSyncSettingsTime = System.currentTimeMillis()
                return result
            }
        }

        val networkSemaphore = Semaphore(10)

        // Bound only the expensive extractor callback / integrated provider
        // invocations. Metadata and link discovery remain concurrent so the
        // first playable result is not delayed by unrelated network lookups.
        private val streamCallbackLimiter = Semaphore(8)
        private val integratedSourceLimiter = Semaphore(4)

        private suspend fun <T> withStreamCallback(
            @Suppress("UNUSED_PARAMETER") category: String,
            work: suspend () -> T
        ): T = streamCallbackLimiter.withPermit { work() }

        private suspend fun <T> withIntegratedSource(
            @Suppress("UNUSED_PARAMETER") label: String,
            work: suspend () -> T
        ): T = integratedSourceLimiter.withPermit { work() }

        const val HOME_FOREGROUND_CONCURRENCY = 16
        const val HOME_FOREGROUND_PER_HOST_CONCURRENCY = 16
        private val homeForegroundSemaphore = Semaphore(HOME_FOREGROUND_CONCURRENCY)
        private const val HOME_RESULTS_REUSE_MS = 60_000L
        private data class CachedHomeResult(val result: Pair<List<SearchResponse>, Int>, val savedAt: Long)
        private val recentHomeResults = object : LinkedHashMap<String, CachedHomeResult>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedHomeResult>?): Boolean =
                size > 24
        }

        private class CatalogHttpException(val statusCode: Int) :
            IllegalStateException("Catalog HTTP $statusCode")

        @Volatile private var cachedCineStreamProvider: MainAPI? = null
        @Volatile private var cachedStreamPlayProvider: MainAPI? = null

        @Volatile private var cachedClassLoaderRef: WeakReference<ClassLoader>? = null


        private val libraryOriginalUrlsByMeta = lruCacheMap<String, MutableSet<String>>(200)
        internal val animeAudioByUrl = lruCacheMap<String, Boolean>(200)
        // Distinguish an episode-based result awaiting native season selection
        // from a movie, which has no native seasonSelections event.
        internal val episodeBasedByUrl = lruCacheMap<String, Boolean>(200)
        // IMDb mapping identity and the last native season used for season-zero specials.
        internal val seasonalAnimeByUrl = lruCacheMap<String, Pair<String?, Int?>>(200)

        private val subtitleManifestFlights = mutableMapOf<String, Deferred<String?>>()

        internal val seasonEpisodeCountsByUrl = lruCacheMap<String, Map<Int, Int>>(200)
        internal val subtitleOrderByUrl = Collections.synchronizedMap(lruCacheMap<String, Int>(1200))
        internal val subtitleDetailByUrl = Collections.synchronizedMap(lruCacheMap<String, String>(2400))
        internal val subtitleSourceByUrl = Collections.synchronizedMap(lruCacheMap<String, String>(2400))
        // Download-only metadata; preserve normal source labels and bound memory usage.
        internal val streamFilenameByLink = Collections.synchronizedMap(lruCacheMap<String, String>(256))
        // Optional playback identity for consumers. Keep ordinary link names/headers unchanged.
        internal val streamIdentityByLink = Collections.synchronizedMap(lruCacheMap<String, Map<String, String>>(2048))

        private data class AddonMetaEntry(val bytes: ByteArray, val at: Long, val ttlMs: Long)
        private val addonMetaCache = LinkedHashMap<String, AddonMetaEntry>(48, 0.75f, true)
        private var addonMetaCacheBytes = 0L
        private const val ADDON_META_RAM_LIMIT = 12L * 1024 * 1024
        private const val ADDON_META_RAM_ENTRIES = 48
        private const val ADDON_META_MAX_RAW = 2 * 1024 * 1024
        private const val ADDON_META_MOVIE_TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val ADDON_META_SERIES_TTL_MS = 12L * 60 * 60 * 1000
        private const val ADDON_META_MAX_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private val addonMetaScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val addonMetaFlights = mutableMapOf<String, Deferred<String>>()
        private val metadataTextFlights = mutableMapOf<String, Deferred<String>>()
        private val animeHttpFlights = mutableMapOf<String, Deferred<String>>()

        private suspend fun fetchSharedMetadataText(url: String): String {
            val task = addonMetaScope.sharedRequest(metadataTextFlights, url) {
                val response = customSession.get(url)
                response.okhttpResponse.use {
                    if (url.contains("/find/") && response.code != 200)
                        throw IllegalStateException("TMDB find HTTP ${response.code}")
                    response.text
                }
            }
            return task.await()
        }

        private suspend fun fetchSharedAnimeText(url: String): String {
            val task = addonMetaScope.sharedRequest(animeHttpFlights, url) {
                val response = aioAnimeSession.get(url, headers = mapOf(
                    "Cache-Control" to "no-cache, no-store",
                    "Pragma" to "no-cache"
                ))
                val text = response.text
                if (url.contains("/api/v1/anime?")) {
                    if (response.code !in 200..299) throw IllegalStateException("AIO HTTP ${response.code}")
                } else if (url.startsWith("https://anime-kitsu.strem.fun/")) {
                    val notFound = response.code in setOf(200, 404) &&
                        runCatching { parseJson<JsonNode>(text).get("err")?.asText() == "not found" }.getOrDefault(false)
                    if (response.code != 200 && !notFound)
                        throw IllegalStateException("Kitsu HTTP ${response.code}")
                }
                text
            }
            return task.await()
        }

        private fun cacheAddonMetaInRam(url: String, text: String, ttlMs: Long, stamp: Long = System.currentTimeMillis()) {
                val bytes = text.toByteArray(Charsets.UTF_8)
            if (ttlMs <= 0L || bytes.size > ADDON_META_MAX_RAW) {
                return
            }
            synchronized(addonMetaCache) {
                addonMetaCache.remove(url)?.let { addonMetaCacheBytes -= it.bytes.size.toLong() }
                addonMetaCache[url] = AddonMetaEntry(bytes, stamp, ttlMs)
                addonMetaCacheBytes += bytes.size.toLong()
                val cursor = addonMetaCache.entries.iterator()
                while ((addonMetaCache.size > ADDON_META_RAM_ENTRIES ||
                        addonMetaCacheBytes > ADDON_META_RAM_LIMIT) && cursor.hasNext()) {
                    val removed = cursor.next()
                    addonMetaCacheBytes -= removed.value.bytes.size.toLong()
                    cursor.remove()
                }
            }
        }

        private fun invalidateAddonMetaInRam(key: String) {
            synchronized(addonMetaCache) {
                addonMetaCache.remove(key)?.let { addonMetaCacheBytes -= it.bytes.size.toLong() }
            }
        }

        private fun cachedAddonMetaInRam(url: String): String? {
                    val bytes = synchronized(addonMetaCache) {
                val held = addonMetaCache[url]
                if (held != null && System.currentTimeMillis() - held.at < held.ttlMs) {
                    held.bytes
                } else {
                    addonMetaCache.remove(url)?.let { addonMetaCacheBytes -= it.bytes.size.toLong() }
                    null
                }
            }
            return bytes?.let { String(it, Charsets.UTF_8) }
        }

        private fun containsTransientMetaLinks(root: JsonNode): Boolean {
            val meta = root.get("meta") ?: root
            if (meta.get("streams")?.size()?.let { it > 0 } == true ||
                meta.get("url")?.asText()?.isNotBlank() == true) return true
            val videos = meta.get("videos") ?: return false
            return videos.any { video ->
                listOf("streams", "sources", "stream").any { key ->
                    video.get(key)?.let { it.isObject || it.isArray && it.size() > 0 } == true
                } || video.get("url")?.asText()?.isNotBlank() == true
            }
        }

        private fun addonMetaTtlMs(
            url: String, cacheControl: String?, age: String?, expires: String?,
            date: String?, root: JsonNode
        ): Long {
            val policy = cacheControl.orEmpty().lowercase(java.util.Locale.ROOT)
            val directives = policy.split(',').map { it.trim() }
            if (directives.any {
                it == "no-store" || it == "no-cache" || it == "private" ||
                    it == "max-age=0" || it == "s-maxage=0"
            }) return 0L
            val ageSeconds = age?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            httpTtl(directives, ageSeconds, expires, date, ADDON_META_MAX_TTL_MS)?.let { return it }
            val addonSeconds = root.get("cacheMaxAge")?.takeIf { it.isNumber }?.asLong()
            if (addonSeconds != null) {
                return (addonSeconds - ageSeconds)
                    .coerceIn(0L, ADDON_META_MAX_TTL_MS / 1000L) * 1000L
            }
            return if (url.contains("/meta/movie/", ignoreCase = true))
                ADDON_META_MOVIE_TTL_MS else ADDON_META_SERIES_TTL_MS
        }

        private fun addonMetaRejectReason(url: String, root: JsonNode): String? {
            if (root.get("success")?.asBoolean() == false) return "server_success_false"
            val meta = root.get("meta") ?: root
            if (!meta.isObject) return "meta_not_object"
            val entry = runCatching { parseJson<CatalogEntry>(meta.toString()) }.getOrNull()
                ?: return "meta_parse_failed"
            val returnedId = entry.id?.trim()?.takeIf { it.isNotEmpty() }
                ?: return "missing_response_id"
            val returnedType = canonicalDetailType(entry.type)
                ?: return "missing_response_type"
            val encodedId = url.substringBefore('?').substringAfterLast('/')
                .removeSuffix(".json")
            val expectedId = runCatching {
                URLDecoder.decode(encodedId, "UTF-8")
            }.getOrDefault(encodedId)
            val expectedType = canonicalDetailType(
                url.substringAfter("/meta/").substringBefore('/')
            )
            if (returnedType != expectedType) {
                return "type_mismatch expected=$expectedType actual=$returnedType"
            }

            val expectedAnime = expectedId.startsWith("kitsu:") ||
                expectedId.startsWith("mal:") || expectedId.startsWith("anilist:")
            val mappedExternal = (returnedId.startsWith("tt") &&
                IMDB_ID_REGEX.matches(returnedId)) ||
                (returnedId.startsWith("tmdb:") &&
                    returnedId.removePrefix("tmdb:").toIntOrNull()?.let { it > 0 } == true)
            if (returnedId != expectedId && !(expectedAnime && mappedExternal &&
                    !entry.name.isNullOrBlank())) {
                return "id_mismatch"
            }
            return null
        }

        private fun isAddonMetaUrl(url: String): Boolean {
            val path = url.substringBefore('?')
            return (path.startsWith("https://") || path.startsWith("http://")) &&
                path.contains("/meta/") && path.endsWith(".json", ignoreCase = true)
        }

        private fun addonMetaStorageKey(url: String): String {
            val context = CloudStreamApp.context
            val language = StremioTmdb.language()
            val addonBase = url.substringBefore("/meta/")
            val version = context
                ?.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
                ?.getString("manifest_version_" + stremioCatalogKey(addonBase), "").orEmpty()

            return "$language|$version|$url"
        }

        internal fun saveManifest(
            prefs: SharedPreferences, url: String, raw: String, policy: StremioManifestCachePolicy,
            version: String?, now: Long = System.currentTimeMillis()
        ) {
            val key = stremioCatalogKey(url)
            val previous = prefs.getString("manifest_version_$key", null)
            if (previous != null && version != null && previous != version) {
                invalidateAddonVersionCache(stremioManifestUrl(url))
            }
            prefs.edit().apply {
                putBoolean("manifest_no_store_$key", policy.noStore)
                if (policy.noStore) {
                    remove(key)
                    remove("manifest_saved_at_$key")
                    remove("manifest_ttl_ms_$key")
                } else {
                    putString(key, raw)
                    putLong("manifest_saved_at_$key", now)
                    putLong("manifest_ttl_ms_$key", policy.ttlMs)
                }
                if (version != null) putString("manifest_version_$key", version)
            }.apply()
        }

        private fun invalidateAddonVersionCache(manifestUrl: String) {
            val prefix = manifestUrl.substringBefore("/manifest.json") + "/meta/"
            synchronized(addonMetaCache) {
                val entries = addonMetaCache.entries.iterator()
                while (entries.hasNext()) {
                    val entry = entries.next()
                    if (entry.key.contains("|$prefix")) {
                        addonMetaCacheBytes -= entry.value.bytes.size.toLong()
                        entries.remove()
                    }
                }
            }
        }

        private suspend fun fetchAddonMetaText(url: String, forceRefresh: Boolean = false): String {
            if (!isAddonMetaUrl(url)) {
                return customSession.get(url, headers = if (forceRefresh)
                    mapOf("Cache-Control" to "no-cache") else emptyMap()).text
            }
            val storageKey = addonMetaStorageKey(url)
            // The catalog's own Metadata Sync switch controls its original meta cache.
            val skipCache = isMetadataSwapAllowed(url.substringBefore("/meta/"))
            if (skipCache) {
                invalidateAddonMetaInRam(storageKey)
                MetadataDiskCache.invalidate("meta", storageKey)
            }
            val previous = if (forceRefresh && !skipCache) {
                cachedAddonMetaInRam(storageKey)
                    ?: MetadataDiskCache.read("meta", storageKey)?.first
            } else null
            if (!forceRefresh && !skipCache) {
                cachedAddonMetaInRam(storageKey)?.let {
                    return it
                }
                MetadataDiskCache.readWithTtl("meta", storageKey)?.let {
                    cacheAddonMetaInRam(storageKey, it.json, it.ttlMs, it.timestamp)
                    return it.json
                }
            }
            val flightKey = (if (skipCache) "uncached|" else if (forceRefresh) "force|" else "normal|") + storageKey
            val flight = addonMetaScope.sharedRequest(addonMetaFlights, flightKey) {
                val response = customSession.get(url, headers = if (forceRefresh)
                    mapOf("Cache-Control" to "no-cache") else emptyMap())
                val body = response.okhttpResponse.use {
                    if (response.code !in 200..299)
                        throw IllegalStateException("Stremio meta HTTP " + response.code)
                    response.text
                }
                if (skipCache || isMetadataSwapAllowed(url.substringBefore("/meta/"))) {
                    // The caller still parses the metadata once for the LoadResponse.
                    // Avoid a second JSON tree and validation allocation just for caching.
                    return@sharedRequest body
                }
                val root = parseJson<JsonNode>(body)
                fun header(name: String): String? = response.headers
                    .firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
                val policy = header("Cache-Control")
                val vary = header("Vary")
                val ttlMs = addonMetaTtlMs(
                    url, policy, header("Age"), header("Expires"), header("Date"), root
                )

                val safeVary = vary.orEmpty().split(',').all {
                    it.trim().isEmpty() || it.trim().equals("Accept-Encoding", true)
                }
                val rejectReason = addonMetaRejectReason(url, root)
                val valid = rejectReason == null
                val transient = containsTransientMetaLinks(root)
                val image = body.contains("data:image/", ignoreCase = true)
                val cacheable = !isMetadataSwapAllowed(url.substringBefore("/meta/")) &&
                    valid && ttlMs > 0L && safeVary && !transient && !image
                if (cacheable) {
                    cacheAddonMetaInRam(storageKey, body, ttlMs)
                    addonMetaScope.launch {
                        if (!isMetadataSwapAllowed(url.substringBefore("/meta/")))
                            MetadataDiskCache.write("meta", storageKey, body, ttlMs)
                    }
                }
                body
            }
            return try {
                flight.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (forceRefresh && previous != null) {
                    previous
                } else throw error
            }
        }
        internal val genreCatalogsByUrl = lruCacheMap<String, Map<String, CatalogShortcutTarget>>(200)
        private val tmdbDetailsCache = lruCacheMap<String, Pair<TmdbDetailResponse, Long>>(200)
        private val tmdbOriginLogoCache = lruCacheMap<String, Pair<TmdbImages, Long>>(100)
        private val tmdbCreditsCache = lruCacheMap<String, Pair<TmdbCreditsResponse, Long>>(100)
        private val tmdbSeasonCache = lruCacheMap<String, Pair<TmdbSeasonDetail, Long>>(300)
        private val tmdbFindCache = lruCacheMap<String, Pair<Pair<String, String>?, Long>>(5000)
        private val animeMappingCache = lruCacheMap<String, Pair<AnimeSeasonMapping, Long>>(5000)
        private val kitsuApiEpisodeCache = lruCacheMap<String, Pair<Map<Int, Int>, Long>>(100)
        private val kitsuApiImdbEpisodeCache = lruCacheMap<String, Pair<Map<Pair<Int, Int>, KitsuApiImdbEpisode>, Long>>(40)
        private val animeNoMappingCache = lruCacheMap<String, Long>(1000)
        private val detailLoadHints = lruCacheMap<String, DetailUrlHint>(2000)
        private const val METADATA_CACHE_TTL = 24 * 60 * 60 * 1000L
        private const val MISSING_MAPPING_TTL = 15 * 60 * 1000L

        private const val SEASON_CACHE_TTL = 12 * 60 * 60 * 1000L

        val catalogSentIds = ConcurrentHashMap<String, MutableSet<String>>()
        val catalogSkipState = ConcurrentHashMap<String, Int>()

        private val catalogHomeCursors = ConcurrentHashMap<String, ConcurrentHashMap<String, Int>>()
        private val catalogGenerations = ConcurrentHashMap<String, Long>()

        private val aioAnimeSession by lazy {
            val base = app.baseClient
            val client = base.newBuilder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectTimeout(1_500, TimeUnit.MILLISECONDS)
                .readTimeout(2_500, TimeUnit.MILLISECONDS)
                .cache(null)
                .build()
            Requests(client).apply {
                responseParser = app.responseParser
                defaultHeaders = app.defaultHeaders
            }
        }

        val customSession by lazy {
            val base = app.baseClient
            val newClient = base.newBuilder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .dispatcher(Dispatcher().apply {
                    maxRequests = 70
                    maxRequestsPerHost = 40
                })
                .connectionPool(ConnectionPool(45, 15, TimeUnit.SECONDS))
                .build()

            Requests(newClient).apply {
                this.responseParser = app.responseParser
                this.defaultHeaders = app.defaultHeaders
            }
        }

        private val homeForegroundClient by lazy {
            app.baseClient.newBuilder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .cache(null)
                .dispatcher(Dispatcher().apply {
                    maxRequests = HOME_FOREGROUND_CONCURRENCY
                    maxRequestsPerHost = HOME_FOREGROUND_PER_HOST_CONCURRENCY
                })
                .connectionPool(ConnectionPool(HOME_FOREGROUND_CONCURRENCY, 60, TimeUnit.SECONDS))
                .build()
        }
        private val homeHostBackoff = ConcurrentHashMap<String, Long>()
        private val homeJsonFlights = mutableMapOf<String, Deferred<HomeCatalogResponse>>()

        private suspend fun fetchHomeJson(url: String): HomeCatalogResponse =
            addonMetaScope.sharedRequest(homeJsonFlights, url) { fetchHomeJsonUnshared(url) }.await()

        private suspend fun fetchHomeJsonUnshared(url: String): HomeCatalogResponse {
            currentCoroutineContext().ensureActive()
            val host = url.toHttpUrlOrNull()?.host ?: throw IllegalArgumentException("Invalid catalog URL")
            val now = System.currentTimeMillis()
            val until = homeHostBackoff[host] ?: 0L
            if (until > now) throw IllegalStateException("Catalog server rate limited; retry later")

            val request = okhttp3.Request.Builder()
                .url(url)
                .apply { app.defaultHeaders.forEach { (name, value) -> header(name, value) } }
                .build()
            return suspendCancellableCoroutine { continuation ->
                val call = homeForegroundClient.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (continuation.isActive) continuation.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val outcome = runCatching {
                            response.use { res ->
                                if (res.code == 429) {
                                    val raw = res.header("Retry-After")
                                    val delayMs = raw?.toLongOrNull()?.coerceIn(0L, 86400L)?.times(1000L)
                                        ?: runCatching {
                                            java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                                                .parse(raw ?: "")?.time?.minus(System.currentTimeMillis())
                                        }.getOrNull()?.coerceIn(0L, 86400000L) ?: 10000L
                                    synchronized(homeHostBackoff) {
                                        homeHostBackoff[host] = maxOf(
                                            homeHostBackoff[host] ?: 0L,
                                            System.currentTimeMillis() + delayMs
                                        )
                                    }
                                    throw CatalogHttpException(429)
                                }
                                if (!res.isSuccessful) throw CatalogHttpException(res.code)
                                val body = res.body ?: throw IllegalStateException("Empty catalog response body")
                                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                                if (charset == Charsets.UTF_8) {
                                    com.lagradost.cloudstream3.mapper.readValue(
                                        body.byteStream(), HomeCatalogResponse::class.java)
                                } else {
                                    parseJson<HomeCatalogResponse>(body.string())
                                }
                            }
                        }
                        if (continuation.isActive) continuation.resumeWith(outcome)
                    }
                })
            }
        }

        fun loadProviderDynamically(
            pluginKeyword: String,
            className: String,
            preferencesFile: String? = null
        ): MainAPI? {
            fun instantiate(clazz: Class<*>): MainAPI? {
                val context = CloudStreamApp.context
                if (preferencesFile != null && context != null) {
                    val prefs = context.getSharedPreferences(preferencesFile, Context.MODE_PRIVATE)
                    try {
                        return clazz.getConstructor(SharedPreferences::class.java)
                            .newInstance(prefs) as? MainAPI
                    } catch (_: NoSuchMethodException) {

                    }
                }
                return clazz.newInstance() as? MainAPI
            }
            val loader = cachedClassLoaderRef?.get()
            if (loader != null) {
                try {
                    val clazz = loader.loadClass(className)
                    return instantiate(clazz)
                } catch (e: Exception) {}
            }
            return findPluginLoader(pluginKeyword) { candidate ->
                val provider = try {
                    instantiate(candidate.loadClass(className))
                } catch (_: ClassNotFoundException) { null }
                if (provider != null) cachedClassLoaderRef = WeakReference(candidate)
                provider
            }
        }

        internal fun <T : Any> findPluginLoader(vararg keywords: String, use: (ClassLoader) -> T?): T? {
            try {
                val manager = Class.forName("com.lagradost.cloudstream3.plugins.PluginManager")
                val instance = manager.getField("INSTANCE").get(null)
                for (field in manager.declaredFields) {
                    val items = when (val value = runCatching {
                        field.isAccessible = true
                        field.get(instance)
                    }.getOrNull()) {
                        is Map<*, *> -> value.values
                        is Collection<*> -> value
                        is Array<*> -> value.asList()
                        else -> continue
                    }
                    for (plugin in items) {
                        val type = plugin?.javaClass ?: continue
                        if (keywords.none { type.name.contains(it, true) }) continue
                        use(type.classLoader ?: continue)?.let { return it }
                    }
                }
            } catch (_: Exception) {}
            return null
        }

        fun isIntegrationEnabled(prefKey: String, default: Boolean = true): Boolean {
            val now = System.currentTimeMillis()
            val cached = settingsCache[prefKey]
            if (cached != null && (now - cached.second) < 60000L) {
                return cached.first
            }
            val context = CloudStreamApp.context ?: return default
            val possibleNames = listOf("StremioC", "StremioC_preferences", "stremio_preferences", "com.hsp1020_preferences", context.packageName + "_preferences")

            var isEnabled = default
            for (name in possibleNames) {
                val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
                if (prefs.contains(prefKey)) {
                    isEnabled = prefs.getBoolean(prefKey, true)
                    break
                }
            }

            settingsCache[prefKey] = Pair(isEnabled, now)
            return isEnabled
        }

    }

    private fun SearchResponse.extractPureId(): String {
        return try {
            JSON_ID_EXTRACT_REGEX.find(this.url)?.groupValues?.get(1) ?: this.url
        } catch (e: Exception) {
            this.url
        }
    }

    private data class DetailUrlHint(
        val type: String,
        val id: String,
        val tmdbId: String? = null
    )

    private data class SpeculativeTmdbChain(
        val sourceImdbId: String?,
        val tmdbId: String,
        val mediaType: String,
        val viaFind: Boolean,
        val detail: TmdbDetailResponse?
    ) {
        fun matchesDirect(id: String, type: String): Boolean = tmdbId == id && mediaType == type
        fun matchesFind(imdbId: String?): Boolean = viaFind && !imdbId.isNullOrBlank() && sourceImdbId == imdbId
        fun asFindResult(): Pair<String, String>? = if (viaFind) tmdbId to mediaType else null
    }

    /** Only Stremio movies and series have corresponding TMDB detail endpoints. */
    private fun detailMediaType(type: String?): String? = when (type?.lowercase()) {
        "movie" -> "movie"
        "series" -> "tv"
        else -> null
    }

    private fun isLibraryAnimeId(id: String?): Boolean =
        id != null && ':' in id && id.substringBefore(':') in animePrefixes

    private fun parentMediaId(id: String): String =
        if (isLibraryAnimeId(id) || id.startsWith("tmdb:"))
            id.substringBefore(':') + ":" + id.substringAfter(':').substringBefore(':')
        else id.substringBefore(':')

    private fun isTmdbEligibleId(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        if (IMDB_ID_REGEX.matches(id)) return true
        val kind = id.substringBefore(':')
        if (kind != "tmdb" && kind !in animePrefixes) return false
        return id.substringAfter(':', "").substringBefore(':').toIntOrNull()?.let { it > 0 } == true
    }

    private fun cachedFindMatches(
        imdbId: String?,
        tmdbId: String?,
        mediaType: String
    ): Boolean {
        if (imdbId.isNullOrBlank() || tmdbId.isNullOrBlank()) return false
        val cached = stremioCacheMemoryRead(tmdbFindCache["${imdbId}|${mediaType}"], METADATA_CACHE_TTL)
            ?: stremioCacheMemoryRead(tmdbFindCache[imdbId], METADATA_CACHE_TTL)
            ?: return false
        return cached.first?.first == tmdbId && cached.first?.second == mediaType
    }

    private fun parseDetailUrlHint(url: String): DetailUrlHint? {
        if (url.startsWith("{")) return null
        return runCatching {
            val rawPath = URI(url).rawPath ?: return@runCatching null
            val segments = rawPath.split('/').filter { it.isNotBlank() }
            val metaIndex = segments.indexOfLast { it.equals("meta", ignoreCase = true) }
            if (metaIndex < 0 || metaIndex + 2 >= segments.size) return@runCatching null

            val rawType = segments[metaIndex + 1]
            val rawId = segments[metaIndex + 2].removeSuffix(".json")
            val decodedType = URLDecoder.decode(rawType, "UTF-8")
            val decodedId = URLDecoder.decode(rawId, "UTF-8")
            if (decodedType.isBlank() || decodedId.isBlank()) null else DetailUrlHint(decodedType, decodedId)
        }.getOrNull()
    }

    private suspend fun resolveAnimeIdForLoad(id: String): AnimeSeasonMapping? {
        val kind = id.substringBefore(':')
        val value = id.substringAfter(':', "").substringBefore(':').toIntOrNull()
            ?.takeIf { it > 0 } ?: return null
        if (kind !in animePrefixes) return null
        return fetchAnimeSeasonMapping(LoadData(
            id = "$kind:$value",
            originalAnimeId = "$kind:$value",
            isAnime = true
        ))
    }

    private suspend fun fetchTmdbFindForLoad(
        imdbId: String, mediaType: String?
    ): Pair<String, String>? {
        if (mediaType != null && mediaType != "movie" && mediaType != "tv") return null
        val cacheKey = "${imdbId}|${mediaType ?: "any"}"
        val fromRam = tmdbFindCache[cacheKey]?.let {
            stremioCacheMemoryRead(it, if (it.first == null) MISSING_MAPPING_TTL else METADATA_CACHE_TTL)
        }
        if (fromRam?.first == null && fromRam != null) {
            return null
        }
        val cachedFind = fromRam ?: MetadataDiskCache.read("find", cacheKey)?.let { (encoded, stamp) ->
            val parts = encoded.split('|')
            if (parts.size == 2 && parts[0].toIntOrNull() != null && parts[1] in listOf("tv", "movie")) {
                Pair(Pair(parts[0], parts[1]), stamp).also {
                    tmdbFindCache[cacheKey] = it
                }
            } else null
        }
        if (cachedFind == null) MetadataDiskCache.read("missing_find", cacheKey)?.takeIf { it.first == "null" }?.let {
            tmdbFindCache[cacheKey] = null to it.second
            return null
        }
        val result: Pair<String, String>? = if (cachedFind != null) {
            cachedFind.first
        } else {
            var noMapping = false
            val fetchedFind = runSuspendCatching {
                val text = run {
                    fetchSharedMetadataText(buildTmdbUrl("/find/$imdbId", "external_source" to "imdb_id"))
                }
                val root = parseJson<JsonNode>(text)
                fun emptyArray(field: String) = root.get(field)?.let { it.isArray && it.size() == 0 } == true
                noMapping = when (mediaType) {
                    "movie" -> emptyArray("movie_results")
                    "tv" -> emptyArray("tv_results")
                    else -> emptyArray("movie_results") && emptyArray("tv_results")
                }
                val findRes = if (text.isNotBlank()) parseJson<TmdbFindResponse>(text) else null
                when (mediaType) {
                    "movie" -> findRes?.movie_results?.firstOrNull()?.id
                        ?.let { it.toString() to "movie" }
                    "tv" -> findRes?.tv_results?.firstOrNull()?.id
                        ?.let { it.toString() to "tv" }
                    else -> findRes?.movie_results?.firstOrNull()?.id
                        ?.let { it.toString() to "movie" }
                        ?: findRes?.tv_results?.firstOrNull()?.id
                            ?.let { it.toString() to "tv" }
                }
            }.getOrNull()
            if (fetchedFind != null) {
                tmdbFindCache[cacheKey] = Pair(fetchedFind, System.currentTimeMillis())
                MetadataDiskCache.write("find", cacheKey, "${fetchedFind.first}|${fetchedFind.second}")
            } else if (noMapping) {
                tmdbFindCache[cacheKey] = null to System.currentTimeMillis()
                MetadataDiskCache.write("missing_find", cacheKey, "null")
            }
            fetchedFind
        }
        return result
    }

    private suspend fun fetchTmdbDetailForLoad(
        tmdbId: String,
        mediaType: String
    ): TmdbDetailResponse? = runSuspendCatching {
        tmdbDetail(tmdbId, mediaType, mediaType == "movie")
    }.getOrNull()

    private suspend fun tmdbDetail(
        tmdbId: String, mediaType: String, isMovie: Boolean
    ): TmdbDetailResponse? {
        val detailAppend = if (isMovie) {
            "release_dates,images,videos,external_ids,recommendations,translations"
        } else {
            "content_ratings,images,videos,external_ids,recommendations,translations"
        }
        val videoLanguages = if (mediaType == "tv") arrayOf(
            "include_video_language" to tmdbTrailerLanguages().joinToString(",")
        ) else emptyArray()
        val detailUrl = buildTmdbUrl("/$mediaType/$tmdbId",
            "append_to_response" to detailAppend, "include_image_language" to tmdbLogoLanguages(),
            *videoLanguages)
        val fromRam = stremioCacheMemoryRead(tmdbDetailsCache[detailUrl], METADATA_CACHE_TTL)
        val cached = fromRam ?: MetadataDiskCache.read("detail", detailUrl)?.let { (json, stamp) ->
            runCatching { parseJson<TmdbDetailResponse>(json) }.getOrNull()?.let { value ->
                Pair(value, stamp).also {
                    tmdbDetailsCache[detailUrl] = it
                }
            }
        }
        cached?.let { return it.first }
        val text = fetchSharedMetadataText(detailUrl)
        if (text.isBlank()) return null
        val fetched = parseJson<TmdbDetailResponse>(text)
        tmdbDetailsCache[detailUrl] = fetched to System.currentTimeMillis()
        MetadataDiskCache.write("detail", detailUrl, text)
        return fetched
    }

    private fun rememberDetailLoadHint(url: String, type: String, id: String, tmdbId: String?) {
        if (url.isBlank() || id.isBlank()) return
        val normalizedTmdbId = tmdbId?.removePrefix("tmdb:")?.takeIf { it.isNotBlank() }
        detailLoadHints[url] = DetailUrlHint(type = type, id = id, tmdbId = normalizedTmdbId)
    }

    private fun buildTmdbUrl(endpoint: String, vararg params: Pair<String, String>): String {
        val builder = "$tmdbAPI$endpoint".toHttpUrlOrNull()?.newBuilder() ?: return ""
        val tmdbKey = StremioTmdb.apiKey
        if (tmdbKey.isBlank()) return ""
        builder.addQueryParameter("api_key", tmdbKey)
        builder.addQueryParameter("language", StremioTmdb.language())
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build().toString()
    }

    private fun extractImdbId(url: String?): String? {
        if (url.isNullOrBlank() || !url.contains("tt")) return null
        return runSuspendCatching { IMDB_ID_REGEX.find(url)?.value }.getOrNull()
    }

    private fun buildStremioId(type: String?, id: String?, season: Int?, episode: Int?): String? {
        if (type == "series" && season != null && episode != null) {
            return when {
                isLibraryAnimeId(id) -> {
                    val parts = id!!.split(":")
                    val baseId = if (parts.size >= 2) "${parts[0]}:${parts[1]}" else id
                    "$baseId:$episode"
                }
                // The playback ID can already contain the provider's original IMDb S/E.
                id?.split(':')?.let { parts ->
                    parts.size == 3 && IMDB_ID_REGEX.matches(parts[0]) &&
                        parts[1].toIntOrNull()?.let { it >= 0 } == true &&
                        parts[2].toIntOrNull()?.let { it > 0 } == true
                } == true -> id
                id?.endsWith(":$season:$episode") == true -> id
                else -> "$id:$season:$episode"
            }
        }
        return id
    }

    private fun baseUrl(): String {
        return mainUrl.fixSourceUrl().cleanBaseUrl()
    }

    private fun buildUrl(path: String): String {
        return "${baseUrl()}$path${mainUrl.querySuffix()}"
    }

    private fun getActorUrl(link: String?): String? {
        if (link == null) return null
        return if (link.startsWith("/")) "https://image.tmdb.org/t/p/w300$link" else link
    }

    private suspend fun fetchTmdbCredits(mediaType: String, tmdbId: String): MediaCredits? {
        val url = buildTmdbUrl("/$mediaType/$tmdbId/credits")
        if (url.isBlank()) return null
        val cached = stremioCacheMemoryRead(tmdbCreditsCache[url], METADATA_CACHE_TTL)
        val credits = cached?.first ?: withTimeoutOrNull(12_000L) {
            runSuspendCatching {
                val text = fetchSharedMetadataText(url)
                if (text.isBlank()) null else parseJson<TmdbCreditsResponse>(text).also {
                    tmdbCreditsCache[url] = Pair(it, System.currentTimeMillis())
                }
            }.getOrNull()
        } ?: return null

        fun person(row: TmdbCreditPerson) = CreditPerson(
            name = row.name, character = row.character,
            photo = getActorUrl(row.profilePath), tmdbId = row.id, originalName = row.originalName
        )
        return MediaCredits(
            cast = credits.cast.orEmpty().map(::person),
            directors = credits.crew.orEmpty()
                .filter { it.job.equals("Director", ignoreCase = true) }.map(::person),
            writers = credits.crew.orEmpty()
                .filter { person ->
                    person.job?.let { it.contains("writer", ignoreCase = true) || it.contains("screenplay", ignoreCase = true) } == true
                }
                .map(::person)
        )
    }

    private suspend fun getManifest(): Manifest? = manifestMutex.withLock {
        if (!isAddonEnabled()) return@withLock null
        fetchManifestLocked()
    }

    private suspend fun fetchManifestLocked(): Manifest? {
        val currentUrl = stremioManifestUrl(mainUrl)
        val now = System.currentTimeMillis()
        val isExpired = now - lastCacheTime !in 0L until manifestCacheTtlMs

        if (cachedManifest != null && lastManifestUrl == currentUrl && !isExpired && !cachedManifest?.catalogs.isNullOrEmpty()) {
            return cachedManifest
        }
        val manifestResponse = runSuspendCatching {
            customSession.get(currentUrl, timeout = 20L)
        }.getOrNull()
        val resText = manifestResponse?.takeIf { it.code in 200..299 }?.text

        if (!resText.isNullOrBlank()) {
            try {
                val parsed = parseJson<Manifest>(resText)
                if (parsed?.catalogs?.isNotEmpty() == true) {
                    val cachePolicy = stremioManifestCachePolicy(
                        manifestResponse?.headers?.toList().orEmpty())
                    manifestCacheTtlMs = cachePolicy.ttlMs
                    val context = CloudStreamApp.context
                    val stored = context?.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
                    val newVersion = runCatching {
                        parseJson<JsonNode>(resText).get("version")?.asText()?.trim()
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                    cachedManifest = parsed
                    preparedMainPageManifest = PreparedMainPageManifest(currentUrl, resText.toUniqueKey(), parsed)
                    lastManifestUrl = currentUrl
                    lastCacheTime = now
                    if (stored != null) saveManifest(stored, currentUrl, resText, cachePolicy, newVersion, now)
                    return parsed
                }
            } catch (e: Exception) {
            }
        }

        if (manifestCacheTtlMs > 0L && lastManifestUrl == currentUrl &&
            now - lastCacheTime <= 72L * 60 * 60 * 1000) {
            return cachedManifest
        }
        val saved = CloudStreamApp.context
            ?.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
            ?: return null
        val key = stremioCatalogKey(mainUrl)
        val raw = stremioReadManifest(saved, mainUrl) ?: return null
        val savedAt = saved.getLong("manifest_saved_at_" + key, 0L)

        val effectiveAt = if (savedAt > 0L) savedAt else now.also {
            saved.edit().putLong("manifest_saved_at_" + key, it).apply()
        }
        if (effectiveAt > now || now - effectiveAt > 72L * 60 * 60 * 1000) return null
        return runCatching { parseJson<Manifest>(raw) }.getOrNull()
            ?.takeIf { it.catalogs.isNotEmpty() }
            ?.also {
                cachedManifest = it
                lastManifestUrl = currentUrl
                lastCacheTime = effectiveAt
            }
    }

    private fun parseMainPageManifestSingleFlight(
        raw: String,
        currentUrl: String,
        signature: String,
    ): Manifest? {
        preparedMainPageManifest?.let { existing ->
            if (existing.manifestUrl == currentUrl && existing.rawSignature == signature) {
                return existing.manifest
            }
        }

        return synchronized(mainPageManifestParseLock) {
            val joined = preparedMainPageManifest
            if (joined != null && joined.manifestUrl == currentUrl && joined.rawSignature == signature) {
                joined.manifest
            } else {
                val parsed: Manifest? = runCatching { parseJson<Manifest>(raw) }.getOrNull()
                if (parsed != null && parsed.catalogs.isNotEmpty()) {
                    preparedMainPageManifest = PreparedMainPageManifest(currentUrl, signature, parsed)
                    preparedMainPageData = null
                    parsed
                } else {
                    null
                }
            }
        }
    }

    private fun buildMainPageData(prefs: SharedPreferences, diskCache: String?): List<MainPageData> {
        val currentUrl = stremioManifestUrl(mainUrl)
        val uniqueKey = stremioCatalogKey(mainUrl)
        val rawCatalogs = if (!diskCache.isNullOrBlank()) {
            val parsed = parseMainPageManifestSingleFlight(
                diskCache,
                currentUrl,
                diskCache.toUniqueKey()
            )
            parsed?.catalogs ?: cachedManifest?.catalogs.orEmpty()
        } else {
            cachedManifest?.catalogs.orEmpty()
        }

        if (rawCatalogs.isEmpty()) return emptyList()

        val flatTabs = mutableListOf<FlatTab>()
        rawCatalogs.forEach { catalog ->
            if (catalog.type.equals("collection", true) || !catalog.homeSelectable()) return@forEach
            val catalogId = catalog.id ?: ""
            val catalogType = catalog.type ?: "movie"
            val presentation = stremioCatalogPresentation(prefs, uniqueKey, catalog)
            val extras = listOfNotNull(
                catalog.homeGenre()?.let { "genre=${it.urlEncodeLocal()}" },
                if (catalog.supportsExtra("skip")) "skip=###" else null
            ).joinToString("&")

            flatTabs.add(FlatTab(
                key = "${catalogId}_${catalogType}_default",
                displayName = presentation.label,
                urlPath = "/catalog/${catalogType.urlEncodeLocal()}/${catalogId.urlEncodeLocal()}" +
                    (if (extras.isNotEmpty()) "/$extras" else "") + ".json"
            ))
        }

        val orderKey = "catalog_order_$uniqueKey"
        val legacyKey = currentUrl.toLegacyUniqueKey()
        val orderJson = prefs.getString(orderKey, null)
            ?: prefs.getString("catalog_order_$legacyKey", null)
        val orderedKeys = mutableListOf<String>()
        if (orderJson != null) {
            try {
                val arr = org.json.JSONArray(orderJson)
                for (i in 0 until arr.length()) orderedKeys.add(arr.getString(i))
            } catch (e: Exception) {}
        }

        val rank = orderedKeys.withIndex().associate { it.value to it.index }
        val sortedTabs = flatTabs.sortedBy { rank[it.key] ?: Int.MAX_VALUE }
        val enabledTabs = buildList<Pair<String, String>> {
            sortedTabs.forEach { tab ->
                val tabKey = "tab_enabled_${uniqueKey}_${tab.key}"
                val isEnabled = if (prefs.contains(tabKey)) prefs.getBoolean(tabKey, true)
                    else prefs.getBoolean("tab_enabled_${legacyKey}_${tab.key}", true)

                if (isEnabled && prefs.getBoolean("tab_home_${uniqueKey}_${tab.key}", true))
                    add(tab.urlPath to tab.displayName)
            }
        }
        return mainPageOf(*enabledTabs.toTypedArray())
    }

    override val mainPage: List<MainPageData>
        get() {
            if (!showHome || !isAddonEnabled()) return emptyList()
            val context = CloudStreamApp.context ?: return emptyList()
            val manifestPrefs = context.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
            val prefs = context.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
            val currentUrl = stremioManifestUrl(mainUrl)
            migrateStremioCatalogSettings(prefs, mainUrl)
            val raw = stremioReadManifest(manifestPrefs, mainUrl)
            if (!raw.isNullOrBlank()) {
                val addonKey = stremioCatalogKey(mainUrl)
                val homeSettings = prefs.all.filterKeys {
                    it == "catalog_order_$addonKey" || it.startsWith("tab_enabled_${addonKey}_") ||
                        it.startsWith("tab_home_${addonKey}_") ||
                        it.startsWith("tab_name_${addonKey}_") || it.startsWith("tab_type_${addonKey}_")
                }.toSortedMap()
                val signature = (raw + homeSettings.toString()).toUniqueKey()
                preparedMainPageData?.let { prepared ->
                    if (prepared.manifestUrl == currentUrl && prepared.rawSignature == signature) {
                        return prepared.data
                    }
                }
                val built = buildMainPageData(prefs, raw)
                if (built.isNotEmpty()) {
                    preparedMainPageData = PreparedMainPageData(currentUrl, signature, built)
                }
                return built
            }
            return buildMainPageData(prefs, raw)
        }

    private fun getCatalogStateKey(request: MainPageRequest): String {
        return "$mainUrl|${request.data}"
    }
    private fun homeStateKey(target: CatalogShortcutTarget): String? {
        val path = "/catalog/${target.type.urlEncodeLocal()}/${target.catalogId.urlEncodeLocal()}"
        val tab = mainPage.firstOrNull {
            it.data.startsWith("$path/") || it.data.startsWith("$path.json")
        } ?: return null
        return "$mainUrl|${tab.data}"
    }

    internal fun homeCursorFor(target: CatalogShortcutTarget, visible: List<SearchResponse>): Int? {
        if (visible.isEmpty()) {
            return null
        }
        val stateKey = homeStateKey(target) ?: return null
        val offsets = catalogHomeCursors[stateKey]
        if (offsets == null) {
            return null
        }
        var last = -1
        for (item in visible) {
            val next = offsets[item.url]
            if (next == null) {
                return null
            }
            if (next < last) {
                return null
            }
            last = next
        }
        if (last <= 0) {
            return null
        }
        return last
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (!isAddonEnabled()) return newHomePageResponse(
            listOf(HomePageList(request.name, emptyList<SearchResponse>())), hasNext = false)
        return try {
            executeMainPage(page, request).also {
            }
        } catch (e: CancellationException) {

            throw e
        } catch (t: Throwable) {
            newHomePageResponse(listOf(HomePageList(request.name, emptyList<SearchResponse>())), hasNext = false)
        }
    }

    private suspend fun executeMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val stateKey = getCatalogStateKey(request)
        val (catalogType, catalogId) = stremioCatalogRoute(request.data)
        val cardType = stremioCatalogCardType(catalogType, catalogTypeOverride(catalogId, catalogType))
        // The paging state remains keyed by the original path. Do not join an
        // in-flight request that would return the old row label or card class.
        val key = "$stateKey|page=$page|$cardType|${request.name}"
        var owner = false

        val flight = pageMutex.withLock {
            val existing = activePageRequests[key]
            if (existing != null) {
                existing.waiters++
                existing
            } else {
                owner = true
                val generation = if (page <= 1) {
                    catalogSentIds.remove(stateKey)
                    catalogSkipState.remove(stateKey)
                    catalogHomeCursors.remove(stateKey)
                    ((catalogGenerations[stateKey] ?: 0L) + 1L).also { catalogGenerations[stateKey] = it }
                } else catalogGenerations[stateKey] ?: 0L
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val deferred = scope.async(start = CoroutineStart.LAZY) {
                    fetchTabCatalogData(request, page, generation, catalogType, cardType)
                }
                PageFlight(scope, deferred, 1).also { activePageRequests[key] = it }
            }
        }

        try {
            val response = flight.deferred.await()
            return if (!owner && page > 1) newHomePageResponse(emptyList(), hasNext = true) else response
        } finally {
            withContext(NonCancellable) {
                pageMutex.withLock {
                    flight.waiters--
                    if (flight.waiters == 0) {
                        if (activePageRequests[key] === flight) activePageRequests.remove(key)
                        flight.scope.cancel()
                    }
                }
            }
        }
    }

    private suspend fun fetchTabCatalogData(
        request: MainPageRequest,
        page: Int,
        generation: Long,
        catalogType: String,
        cardType: TvType
    ): HomePageResponse {
        val stateKey = getCatalogStateKey(request)

        if ((catalogGenerations[stateKey] ?: 0L) != generation) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        if (page > 1 && !catalogSkipState.containsKey(stateKey)) {
            fetchTabCatalogData(request, 1, generation, catalogType, cardType)
        }

        if ((catalogGenerations[stateKey] ?: 0L) != generation) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        val currentSkip = catalogSkipState[stateKey] ?: 0
        val targetPath = request.data.replace("###", currentSkip.toString())
        val resultPair = fetchCatalogItems(targetPath, catalogType, cardType = cardType)

        if ((catalogGenerations[stateKey] ?: 0L) != generation) {
            return newHomePageResponse(emptyList(), hasNext = false)
        }

        return pageMutex.withLock {
            if ((catalogGenerations[stateKey] ?: 0L) != generation) {
                return@withLock newHomePageResponse(emptyList(), hasNext = false)
            }

            catalogSkipState[stateKey] = currentSkip + resultPair.second

            var seenForThisCatalog = catalogSentIds[stateKey]
            if (seenForThisCatalog == null) {
                synchronized(catalogSentIds) {
                    seenForThisCatalog = catalogSentIds.getOrPut(stateKey) { lruSet(500) }
                }
            }

            val filteredItems = resultPair.first.filter { item ->
                seenForThisCatalog!!.add(item.extractPureId())
            }
            val cursors = catalogHomeCursors.getOrPut(stateKey) { ConcurrentHashMap() }

            val nextSkip = currentSkip + resultPair.second
            filteredItems.forEach { cursors[it.url] = nextSkip }

            newHomePageResponse(
                listOf(HomePageList(request.name, filteredItems)),
                hasNext = request.data.contains("###") && resultPair.second > 0
            )
        }
    }

    private fun catalogTypeOverride(id: String, originalType: String): String? =
        CloudStreamApp.context?.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
            ?.let { stremioCatalogOverride(it, stremioCatalogKey(mainUrl), "${id}_${originalType}_default", "type") }

    private suspend fun fetchCatalogItems(
        path: String, fallbackType: String = "movie", origin: String = "home",
        cardType: TvType = stremioCatalogCardType(fallbackType, null)
    ): Pair<List<SearchResponse>, Int> {
        val cacheKey = "$mainUrl|$fallbackType|$cardType|$path"
        synchronized(recentHomeResults) {
            recentHomeResults[cacheKey]?.takeIf {
                System.currentTimeMillis() - it.savedAt in 0L..HOME_RESULTS_REUSE_MS
            }?.result
        }?.let {
            return it
        }
        return homeForegroundSemaphore.withPermit {
            val metas = fetchHomeJson(buildUrl(path)).metas
                ?: throw IllegalStateException("Catalog response is missing metas")
            val items = metas.mapNotNull { meta ->
                val type = meta.type ?: fallbackType
                if (type.equals("collection", true)) return@mapNotNull null
                val id = meta.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = meta.name?.takeIf { it.isNotBlank() }
                    ?: "[${type.replaceFirstChar { it.uppercase() }}] $id"
                val metaUrl = getUnifiedMetaUrl(type, id)
                rememberDetailLoadHint(metaUrl, type, id, meta.moviedb_id?.toString() ?: meta.tmdbIdExt)
                catalogCard(title, metaUrl, meta.poster, cardType)
            }
            val result = items to metas.size
            if (items.isNotEmpty() && items.size <= 100) {
                synchronized(recentHomeResults) {
                    recentHomeResults[cacheKey] = CachedHomeResult(result, System.currentTimeMillis())
                }
            }
            result
        }
    }

    internal fun catalogCard(title: String, url: String, poster: String?, type: TvType): SearchResponse =
        when (type) {
            TvType.Live -> newLiveSearchResponse(title, url, type) { posterUrl = poster }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, url, type) { posterUrl = poster }
            TvType.Anime -> newAnimeSearchResponse(title, url, type) { posterUrl = poster }
            else -> newMovieSearchResponse(title, url, type) { posterUrl = poster }
        }

    internal suspend fun browseManifest(): Manifest? {
        if (!isAddonEnabled()) return null
        val prefs = CloudStreamApp.context?.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
        val raw = prefs?.let { stremioReadManifest(it, mainUrl) }
        return if (!raw.isNullOrBlank()) {
            parseMainPageManifestSingleFlight(raw, stremioManifestUrl(mainUrl), raw.toUniqueKey())
        } else getManifest()
    }

    private val collectionExportMutex = Mutex()
    @Volatile private var collectionExportEpoch = 0
    private var collectionExportSnapshot: Pair<Int, CollectionExport>? = null

    internal fun invalidateCollectionExport() {
        collectionExportEpoch++
    }

    private suspend fun collectionExport(): CollectionExport = collectionExportMutex.withLock {
        val epoch = collectionExportEpoch
        collectionExportSnapshot?.takeIf { it.first == epoch }?.let { return@withLock it.second }
        val result = try {
            val response = customSession.get(buildUrl("/aiometadata-collections.json"), timeout = 5L)
            response.okhttpResponse.use {
                if (response.code in 200..299) CollectionExport.parse(response.text) else CollectionExport.EMPTY
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { CollectionExport.EMPTY }
        collectionExportSnapshot = epoch to result
        result
    }

    internal suspend fun browseCollectionFolders(catalog: Catalog, genre: String?, offset: Int = 0): Pair<List<StremioCollectionFolder>, Int> {
        if (!isAddonEnabled()) return emptyList<StremioCollectionFolder>() to 0
        require(catalog.type.equals("collection", true))
        val (metas, export) = coroutineScope {
            val settings = async { if (catalog.id?.startsWith("aiom.collection.") == true) collectionExport() else CollectionExport.EMPTY }
            val metas = homeForegroundSemaphore.withPermit {
                fetchHomeJson(buildUrl(catalog.browsePath(genre, offset))).metas
                    ?: throw IllegalStateException("Collection response is missing metas")
            }
            metas to settings.await()
        }
        return metas.mapNotNull { meta ->
            if (!(meta.type ?: catalog.type).equals("collection", true)) return@mapNotNull null
            val id = meta.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            export.apply(StremioCollectionFolder(id, meta.name?.takeIf { it.isNotBlank() } ?: id,
                meta.poster ?: meta.landscapePoster, meta.posterShape ?: "poster",
                hideTitle = meta.hideTitle == true, emoji = meta.coverEmoji,
                backdrop = meta.background, logo = meta.logo,
                presentation = CollectionPresentation(backdrop = catalog.background ?: catalog.poster)))
        }.distinctBy { it.id } to metas.size
    }

    internal suspend fun refreshCollectionPresentation(folders: List<StremioCollectionFolder>): List<StremioCollectionFolder> =
        if (folders.any { it.id.startsWith("aiom.collection:") }) {
            val export = collectionExport()
            folders.map(export::apply)
        } else folders

    internal suspend fun browseCollectionDetail(id: String): StremioCollectionFolder {
        require(isAddonEnabled()) { "Addon disabled" }
        val raw = fetchAddonMetaText(buildUrl("/meta/collection/${id.urlEncodeLocal()}.json"), forceRefresh = true)
        val folder = parseStremioCollectionMeta(raw, id)
        return if (id.startsWith("aiom.collection:")) collectionExport().apply(folder) else folder
    }

    internal suspend fun browseCatalogs(): List<Catalog> {
        if (!isAddonEnabled()) return emptyList()
        return browseManifest()?.catalogs?.filter { !it.id.isNullOrBlank() && !it.type.isNullOrBlank() }
            ?: throw IllegalStateException("No cached or available manifest")
    }

    internal suspend fun browsePage(catalog: Catalog, genre: String?, offset: Int): Pair<List<SearchResponse>, Int> =
        if (!isAddonEnabled()) emptyList<SearchResponse>() to 0
        else requireNotNull(catalog.type).let { originalType ->
            fetchCatalogItems(catalog.browsePath(genre, offset), originalType, "browser",
                stremioCatalogCardType(originalType, catalogTypeOverride(catalog.id.orEmpty(), originalType)))
        }

    override suspend fun search(query: String): List<SearchResponse>? {
        if (disableSearch) return emptyList()
        if (!isAddonEnabled()) return emptyList()
        mainUrl = mainUrl.fixSourceUrl()
        val manifest = getManifest()

        val context = CloudStreamApp.context
        val prefs = context?.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
        val currentUrl = stremioManifestUrl(mainUrl)
        val uniqueKey = stremioCatalogKey(mainUrl)
        val legacyKey = currentUrl.toLegacyUniqueKey()
        if (prefs != null) migrateStremioCatalogSettings(prefs, mainUrl)

        val supportedCatalogs = manifest?.catalogs?.filter { catalog ->
            if (catalog.type.equals("collection", true) || !catalog.supportsSearch()) return@filter false
            if (searchCatalogId != null &&
                (catalog.id != searchCatalogId || catalog.type != searchCatalogType)) return@filter false
            if (prefs == null) return@filter true

            val catalogId = catalog.id ?: return@filter false
            val catalogType = catalog.type ?: "movie"
            val tabKey = "tab_enabled_${uniqueKey}_${catalogId}_${catalogType}_default"
            if (prefs.contains(tabKey)) {
                prefs.getBoolean(tabKey, true)
            } else {
                prefs.getBoolean("tab_enabled_${legacyKey}_${catalogId}_${catalogType}_default", true)
            }
        } ?: emptyList()

        val searchResults = coroutineScope {
            supportedCatalogs.map { catalog ->
                async(Dispatchers.IO) {
                    try { catalog.search(query, this@StremioC, searchResultProvider ?: this@StremioC) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                }
            }.awaitAll().flatten()
        }

        val seenIds = mutableSetOf<String>()
        return searchResults.filter { item ->
            val extractedId = item.extractPureId()
            if (seenIds.contains(extractedId)) false else { seenIds.add(extractedId); true }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        require(parseDetailUrlHint(url)?.type?.equals("collection", true) != true) {
            "Collection folders must be opened in the catalog browser."
        }
        val requested = url.toHttpUrlOrNull()
        val forceRefresh = requested?.queryParameter("__stremioc_refresh") == "1"
        val effectiveUrl = if (forceRefresh) requested!!.newBuilder()
            .removeAllQueryParameters("__stremioc_refresh").build().toString() else url
        return loadInternal(effectiveUrl, forceRefresh)
    }

    private suspend fun loadInternal(url: String, forceRefresh: Boolean = false): LoadResponse = coroutineScope {
        if (!isAddonEnabled()) throw IllegalStateException("This addon is disabled.")
        if (mainUrl.isBlank()) {
            // Library recommendation cards carry their source addon in LoadData, not in the registered API.
            if (url.startsWith("{")) {
                val origin = runCatching { parseJson<LoadData>(url) }.getOrNull()
                    ?.addonUrl?.cleanBaseUrl()?.takeIf { it.toHttpUrlOrNull() != null }
                if (origin != null) {
                    return@coroutineScope StremioC(origin, name).loadInternal(url, forceRefresh).also {
                        it.syncData["metadata_swap_allowed"] = "true"
                    }
                }
            }
            val libraryService = when {
                libraryItemId(url, "myanimelist.net", "anime") != null -> SyncIdName.MyAnimeList
                libraryItemId(url, "kitsu.app", "anime") != null -> SyncIdName.Kitsu
                libraryItemId(url, "anilist.co", "anime") != null -> SyncIdName.Anilist
                libraryItemId(url, "simkl.com", "tv", "movies", "anime") != null -> SyncIdName.Simkl
                else -> null
            }
            if (libraryService != null) {
                val base = libraryMetadataBase()
                    ?: throw IllegalStateException("Configure a metadata addon before opening a library item.")
                val metaUrl = run {
                    getLoadUrl(libraryService, url)
                } ?: throw IllegalStateException("Unable to resolve the library item with the configured addon.")
                return@coroutineScope run {
                    StremioC(base, name).load(metaUrl).also { response ->
                        response.syncData["metadata_swap_allowed"] = "true"
                        for (source in listOf(metaUrl, response.url)) {
                            animeAudioByUrl[source]?.let { animeAudioByUrl[url] = it }
                            episodeBasedByUrl[source]?.let { episodeBasedByUrl[url] = it }
                            seasonalAnimeByUrl[source]?.let { seasonalAnimeByUrl[url] = it }
            seasonEpisodeCountsByUrl[source]?.let { seasonEpisodeCountsByUrl[url] = it }
                            genreCatalogsByUrl[source]?.let { genreCatalogsByUrl[url] = it }
                        }
                    }
                }
            }
        }

        if (mainUrl.isBlank() && (url.startsWith("https://") || url.startsWith("http://"))) {
            val origin = url.substringBefore("/meta/", "").takeIf { it.isNotBlank() }
            if (origin != null) {
                val delegatedUrl = if (forceRefresh) url.toHttpUrlOrNull()?.newBuilder()
                    ?.addQueryParameter("__stremioc_refresh", "1")?.build()?.toString() ?: url else url
                return@coroutineScope StremioC(origin, name).load(delegatedUrl).also {
                    it.syncData["metadata_swap_allowed"] = "true"
                }
            }
        }
        suspend fun fetchSecondaryMeta(metaUrl: String, expectedId: String): CatalogEntry? =
            run {
                runSuspendCatching {
                    val text = run { fetchAddonMetaText(metaUrl, forceRefresh) }
                    val response = run {
                        if (text.isNotBlank()) parseJson<CatalogResponse>(text) else null
                    }
                    response?.meta ?: response?.metas?.firstOrNull { it.id == expectedId }
                        ?: response?.metas?.firstOrNull()
                }.getOrNull()
            }

        val parsedUrlHint = parseDetailUrlHint(url)
        val requestedAnimeId = parsedUrlHint?.id?.takeIf { isLibraryAnimeId(it) }
        val rememberedHint = detailLoadHints[url]?.takeIf { cached ->
            parsedUrlHint != null &&
                cached.id == parsedUrlHint.id &&
                canonicalDetailType(cached.type) == canonicalDetailType(parsedUrlHint.type)
        }
        val urlHint = rememberedHint ?: parsedUrlHint

        val hintedMetaUrl = urlHint?.let { getUnifiedMetaUrl(it.type, it.id) }
            ?.takeUnless { it == url }
        val hintedMetaDeferred = hintedMetaUrl?.let { metaUrl ->
            async(Dispatchers.IO) { run { fetchSecondaryMeta(metaUrl, urlHint!!.id) } }
        }
        val hintMediaType = detailMediaType(urlHint?.type)
        val hintedAnimeId = urlHint?.id?.takeIf { isLibraryAnimeId(it) }
        val speculativeAnimeDeferred: Deferred<AnimeSeasonMapping?>? = hintedAnimeId?.let { id ->
            async(Dispatchers.IO) { run { resolveAnimeIdForLoad(id) } }
        }

        val speculativeTmdbDeferred: Deferred<SpeculativeTmdbChain?>? = when {
            hintMediaType == null -> null
            !urlHint?.tmdbId.isNullOrBlank() -> {
                val hintedTmdbId = urlHint?.tmdbId ?: ""
                async(Dispatchers.IO) {
                    val mediaType = hintMediaType ?: return@async null
                    val detail = run { fetchTmdbDetailForLoad(hintedTmdbId, mediaType) }
                    SpeculativeTmdbChain(urlHint?.id?.takeIf { it.startsWith("tt") }, hintedTmdbId, mediaType, false, detail)
                }
            }

            urlHint?.id?.startsWith("tmdb:") == true -> {
                val tmdbId = urlHint.id.removePrefix("tmdb:")
                async(Dispatchers.IO) {
                    val mediaType = hintMediaType ?: return@async null
                    val detail = run { fetchTmdbDetailForLoad(tmdbId, mediaType) }
                    SpeculativeTmdbChain(null, tmdbId, mediaType, false, detail)
                }
            }
            speculativeAnimeDeferred != null -> async(Dispatchers.IO) {
                val mediaType = hintMediaType ?: return@async null
                val resolved = run { speculativeAnimeDeferred.await() } ?: return@async null
                val tmdbId = resolved.tmdbId?.toString()
                if (!tmdbId.isNullOrBlank()) {
                    val detail = fetchTmdbDetailForLoad(tmdbId, mediaType)
                    SpeculativeTmdbChain(resolved.imdbId, tmdbId, mediaType, false, detail)
                } else if (!resolved.imdbId.isNullOrBlank()) {
                    val find = fetchTmdbFindForLoad(resolved.imdbId, mediaType) ?: return@async null
                    val detail = fetchTmdbDetailForLoad(find.first, find.second)
                    SpeculativeTmdbChain(resolved.imdbId, find.first, find.second, true, detail)
                } else {
                    null
                }
            }
            else -> null
        }

        var initialMetaFromResponse: CatalogEntry? = null
        val res: CatalogEntry = if (url.startsWith("{")) {
            run { parseJson<CatalogEntry>(url) }
        } else {
            val responseText = fetchAddonMetaText(url, forceRefresh)
            try {
                run {
                    val rootNode = parseJson<JsonNode>(responseText)
                    val metaNode = if (rootNode.has("meta")) rootNode.get("meta") else rootNode
                    val parsedEntry = parseJson<CatalogEntry>(metaNode.toString())
                        ?: throw IllegalStateException("Failed to bind JSON to CatalogEntry")
                    if (rootNode.has("meta") && metaNode.isObject) {
                        initialMetaFromResponse = parsedEntry
                    }
                    parsedEntry
                }
            } catch (e: Exception) {
                throw IllegalStateException("Metadata not found or parsing failed: $url", e)
            }
        }
        val hintMatchesAuthoritative = urlHint != null &&
            urlHint.id == res.id &&
            canonicalDetailType(urlHint.type) == canonicalDetailType(res.type)

        if (!hintMatchesAuthoritative && urlHint != null) {

            if (requestedAnimeId == null) speculativeTmdbDeferred?.cancel()

            if (hintedAnimeId != requestedAnimeId) speculativeAnimeDeferred?.cancel()

        }

        val normalizedId = try { normalizeId(res.id ?: "") } catch (e: Exception) { res.id ?: "" }
        val encodedId = normalizedId.urlEncodeLocal()

        val authoritativeMetaUrl = getUnifiedMetaUrl(res.type ?: "movie", res.id ?: "")
        val reuseHintedMeta = hintMatchesAuthoritative && hintedMetaUrl == authoritativeMetaUrl
        if (!reuseHintedMeta) hintedMetaDeferred?.cancel()
        val addonDeferred: Deferred<CatalogEntry?>? = when {

            authoritativeMetaUrl == url && (initialMetaFromResponse != null || !res.id.isNullOrBlank()) -> null
            reuseHintedMeta && hintedMetaDeferred != null -> hintedMetaDeferred
            else -> async(Dispatchers.IO) {
                fetchSecondaryMeta(authoritativeMetaUrl, res.id ?: "")
            }
        }

        val originalMappingId = requestedAnimeId ?: res.id?.takeIf { isLibraryAnimeId(it) }
        var fetchedAniListId: Int? = null
        var fetchedMalId: Int? = null
        var fetchedKitsuId: String? = null
        var resolvedImdbId: String? = null
        var resolvedTmdbId: String? = null
        var resolvedTmdbMediaType: String? = null
        var requestedMapping: AnimeSeasonMapping? = null

        if (originalMappingId != null) {
            val candidate = run {
                if (hintedAnimeId == originalMappingId && speculativeAnimeDeferred != null) {
                    speculativeAnimeDeferred.await()
                } else {
                    resolveAnimeIdForLoad(originalMappingId)
                }
            }
            val resolved = candidate?.takeIf { mapping ->
                when {
                    res.id == originalMappingId -> true
                    res.id?.let { IMDB_ID_REGEX.matches(it) } == true -> mapping.imdbId == res.id
                    res.id?.startsWith("tmdb:") == true -> mapping.tmdbId?.toString() == res.id?.removePrefix("tmdb:")
                    else -> false
                }
            }
            if (resolved != null) {
                requestedMapping = resolved
                resolvedImdbId = resolved.imdbId
                resolvedTmdbId = resolved.tmdbId?.toString()
                resolvedTmdbMediaType = resolved.tmdbMediaType
                fetchedAniListId = resolved.aniListId
                fetchedMalId = resolved.malId
                fetchedKitsuId = resolved.kitsuId
            }
        }

        val tmdbIdFromRes = res.moviedb_id?.toString() ?: res.tmdbIdExt
        val directTmdbFromRes = when {
            !resolvedTmdbId.isNullOrBlank() -> resolvedTmdbId
            res.id?.startsWith("tmdb:") == true -> res.id.removePrefix("tmdb:")
            !tmdbIdFromRes.isNullOrBlank() -> tmdbIdFromRes
            else -> null
        }
        val authoritativeMediaType = detailMediaType(res.type)
        if (authoritativeMediaType == null) speculativeTmdbDeferred?.cancel()

        var acceptedTmdbSpec: SpeculativeTmdbChain? = null

        if (authoritativeMediaType != null &&
            (hintMatchesAuthoritative || (originalMappingId != null && !resolvedTmdbId.isNullOrBlank())) &&
            speculativeTmdbDeferred != null) {
            val hintedImdb = resolvedImdbId ?: urlHint?.id?.takeIf { it.startsWith("tt") }
            val authoritativeHint = !urlHint?.tmdbId.isNullOrBlank() &&
                directTmdbFromRes != null && urlHint?.tmdbId == directTmdbFromRes &&
                hintMediaType == authoritativeMediaType
            val reuseFind = urlHint?.tmdbId.isNullOrBlank() &&
                cachedFindMatches(hintedImdb, directTmdbFromRes, authoritativeMediaType)

            if (directTmdbFromRes == null || authoritativeHint || reuseFind || speculativeTmdbDeferred.isCompleted) {
                run { speculativeTmdbDeferred.await() }?.let { spec ->
                    val valid = directTmdbFromRes?.let { spec.matchesDirect(it, authoritativeMediaType) }
                        ?: spec.matchesFind(hintedImdb)
                    if (valid) acceptedTmdbSpec = spec
                }
            } else {
                speculativeTmdbDeferred.cancel()
            }
        }

        val validatedFindResult = acceptedTmdbSpec?.asFindResult()
            ?.takeIf { it.second == authoritativeMediaType }
        val validatedFindImdbId = acceptedTmdbSpec?.takeIf {
            it.viaFind && it.mediaType == authoritativeMediaType
        }?.sourceImdbId
        val targetTmdbId = if (authoritativeMediaType != null)
            directTmdbFromRes ?: validatedFindResult?.first else null
        val targetTmdbMediaType = authoritativeMediaType
        val speculativeTmdbDetail = acceptedTmdbSpec?.takeIf {
            targetTmdbId != null && targetTmdbMediaType != null &&
                it.matchesDirect(targetTmdbId, targetTmdbMediaType)
        }?.detail

        val normalTmdbDeferred: Deferred<TmdbDetailResponse?>? = if (
            targetTmdbId != null && targetTmdbMediaType != null && speculativeTmdbDetail == null
        ) {
            async(Dispatchers.IO) {
                run {
                    fetchTmdbDetailForLoad(targetTmdbId, targetTmdbMediaType)
                }
            }
        } else {
            null
        }

        val preFetchedTmdbDetail = speculativeTmdbDetail ?: normalTmdbDeferred?.await()

        val collectionDeferred: Deferred<List<TmdbMedia>>? = if (targetTmdbMediaType == "movie") {
            preFetchedTmdbDetail?.belongs_to_collection?.id?.let { collectionId ->
                async(Dispatchers.IO) {
                    runSuspendCatching {
                        val text = run {
                            fetchSharedMetadataText(buildTmdbUrl("/collection/$collectionId"))
                        }
                        if (text.isNotBlank()) parseJson<TmdbCollectionDetail>(text).parts
                            ?: emptyList() else emptyList()
                    }.getOrDefault(emptyList())
                }
            }
        } else null

        var finalProcessedId = res.id
        val imdbId = resolvedImdbId ?: preFetchedTmdbDetail?.external_ids?.imdb_id
        if (!imdbId.isNullOrBlank() && (imdbId.startsWith("tt") || isLibraryAnimeId(imdbId))) {
            finalProcessedId = imdbId
        }

        val resolvedIdHolder = arrayOf<String?>(null, null)

        val loadRes = res.toLoadResponse(
            provider = this@StremioC,
            imdbId = finalProcessedId,
            addonDeferred = addonDeferred,
            preFetchedDetail = preFetchedTmdbDetail,
            preFetchedDetailTmdbId = targetTmdbId,
            preFetchedDetailMediaType = targetTmdbMediaType,
            preFetchedCollection = collectionDeferred,
            preFetchedFind = validatedFindResult,
            preFetchedFindImdbId = validatedFindImdbId,
            fetchedAniListId = fetchedAniListId,
            fetchedMalId = fetchedMalId,
            fetchedKitsuId = fetchedKitsuId,
            resolvedTmdbId = resolvedTmdbId,
            resolvedTmdbMediaType = resolvedTmdbMediaType,
            resolvedIdHolder = resolvedIdHolder,
            requestedAnimeId = requestedAnimeId,
            requestedEntryId = parsedUrlHint?.id ?: res.id,
            requestedEntryType = parsedUrlHint?.type ?: res.type,
            requestedMapping = requestedMapping
        )

        if (url != loadRes.url) {
            animeAudioByUrl[loadRes.url]?.let { animeAudioByUrl[url] = it }
            seasonEpisodeCountsByUrl[loadRes.url]?.let { seasonEpisodeCountsByUrl[url] = it }
            genreCatalogsByUrl[loadRes.url]?.let { genreCatalogsByUrl[url] = it }
        }

        val libraryOrigins = synchronized(libraryOriginalUrlsByMeta) {
            libraryOriginalUrlsByMeta[url]?.toList().orEmpty()
        }
        for (originalUrl in libraryOrigins) {
            animeAudioByUrl[url]?.let { animeAudioByUrl[originalUrl] = it }
            seasonEpisodeCountsByUrl[url]?.let { seasonEpisodeCountsByUrl[originalUrl] = it }
            genreCatalogsByUrl[url]?.let { genreCatalogsByUrl[originalUrl] = it }
        }
        collectionDeferred?.cancel()
        return@coroutineScope loadRes
    }

    private fun parseImdbStreamTuple(raw: String?): Triple<String, Int, Int>? {
        val parts = raw?.split(':') ?: return null
        if (parts.size != 3 || !IMDB_ID_REGEX.matches(parts[0]) ||
            parts.drop(1).any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return null
        val season = parts[1].toIntOrNull() ?: return null
        val episode = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Triple(parts[0], season, episode)
    }

    private fun trustedImdbStreamTuple(loadData: LoadData): Triple<String, Int, Int>? {
        parseImdbStreamTuple(loadData.id)?.let { return it }
        val stored = parseImdbStreamTuple(loadData.streamImdbEpisodeId) ?: return null
        // Old generic rows could synthesize this field from an episode tconst.
        return stored.takeIf { it.first == loadData.seriesImdbParent }
    }

    private fun isOriginalImdbEpisode(loadData: LoadData): Boolean =
        loadData.originalAnimeId == null && trustedImdbStreamTuple(loadData) != null

    private fun originalImdbSeason(loadData: LoadData): Int? = trustedImdbStreamTuple(loadData)?.second


    // A nonstandard catalogue may use a file list as its playback UI even for a movie.
    // The verified title identity and its type must travel together.
    private fun verifiedNonstandardMediaType(loadData: LoadData, targetType: String): String? {
        if (canonicalDetailType(targetType) in setOf("movie", "series")) return null
        val id = loadData.tmdbId?.takeIf { it > 0 } ?: return null
        if (id != loadData.verifiedStreamTmdbId) return null
        return when (loadData.metadataTmdbType) {
            "movie" -> "movie".takeIf {
                parseImdbStreamTuple(loadData.id) == null &&
                    loadData.episodeImdbId == null
            }
            else -> null
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        if (!isAddonEnabled()) {
            return false
        }
        val loadData = try { parseJson<LoadData>(data) } catch (e: Exception) {
            null
        } ?: run {
            return false
        }
        if (loadData.type.equals("collection", true)) return false

        val legacyPrimaryId = if (loadData.id?.startsWith("tmdb:") == true && !loadData.imdbId.isNullOrBlank()) {
            loadData.imdbId
        } else {
            loadData.id ?: ""
        }

        val primaryId = loadData.originalAnimeId ?: legacyPrimaryId
        val globalId = if (!loadData.imdbId.isNullOrBlank()) loadData.imdbId else legacyPrimaryId
        val targetType = loadData.type ?: if ((loadData.season ?: 0) > 0 || (loadData.episode ?: 0) > 0) "series" else "movie"

        val verifiedMediaType = verifiedNonstandardMediaType(loadData, targetType)
        val actualIsMovie = verifiedMediaType?.let { it == "movie" }
            ?: (targetType == "movie" || (loadData.season == null && loadData.episode == null))

        val integrationImdbId = if (actualIsMovie) listOf(loadData.imdbId, globalId, loadData.id)
            .firstNotNullOfOrNull { candidate ->
                candidate?.substringBefore(':')?.takeIf { IMDB_ID_REGEX.matches(it) }
            } else trustedImdbStreamTuple(loadData)?.first
                ?: loadData.seriesImdbParent?.takeIf { IMDB_ID_REGEX.matches(it) }
        val integrationTargetType = verifiedMediaType ?: if (targetType == "movie" || targetType == "series") {
            targetType
        } else if (integrationImdbId != null) {
            if (actualIsMovie) "movie" else "series"
        } else {
            targetType
        }

        val originalImdbEpisode = verifiedMediaType != "movie" && isOriginalImdbEpisode(loadData)
        val globalSeason = if (actualIsMovie) null else if (originalImdbEpisode) originalImdbSeason(loadData)
            else loadData.imdbSeason?.takeIf { it >= 0 } ?: loadData.season?.takeIf { it >= 0 } ?: 1
        val globalEpisode = if (actualIsMovie) null else if (originalImdbEpisode) trustedImdbStreamTuple(loadData)?.third
            else loadData.imdbEpisode?.takeIf { it > 0 } ?: loadData.episode?.takeIf { it > 0 } ?: 1


        val seenLinks = Collections.synchronizedSet(mutableSetOf<Triple<String, String, Map<String, String>>>())

        val seenStremioSubtitles = Collections.synchronizedSet(mutableSetOf<String>())
        fun emitUniqueSubtitle(sub: SubtitleFile) {
            if (sub.url.isBlank() || sub.lang.trim().let {
                    it.isBlank() || it.equals("und", true)
                }) return
            if (seenStremioSubtitles.add(sub.url)) subtitleCallback(sub)
        }
        val currentMainUrl = loadData.addonUrl?.takeIf { it.isNotBlank() } ?: mainUrl
        val integrationAddons = getIntegrationStremioAddons(currentMainUrl)
        val stremioSourceNames = Collections.synchronizedSet(mutableSetOf<String>()).apply {
            name.trim().takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
            integrationAddons.forEach { addon ->
                addon.name.trim().takeIf { it.isNotEmpty() }?.let { add(it.lowercase()) }
            }
        }
        val wrappedCallback: (ExtractorLink) -> Unit = { link ->
            val sourceKey = link.source
                .removeSuffix("🧲")
                .removeSuffix(" Magnet")
                .trim()
                .lowercase()
            if (sourceKey in stremioSourceNames) {
                link.quality = Qualities.Unknown.value
            }
            if (seenLinks.add(Triple(link.url, link.referer, link.headers.toMap()))) {
                callback(link)
            }
        }

        val cleanBaseUrl = currentMainUrl.fixSourceUrl().cleanBaseUrl()
        val querySuffix = currentMainUrl.querySuffix()

        val syncSettings = getSyncSettings()
        val libraryUrl = syncSettings.libraryUrl
        val currentCleanUrl = currentMainUrl.cleanBaseUrl().lowercase()
        val currentManifest = stremioManifestUrl(currentMainUrl)

        val savedStreamsAddon = syncSettings.streamsAddonMap[currentCleanUrl]
        val savedSubtitlesAddon = syncSettings.subtitlesAddonMap[currentCleanUrl]
        val libraryAddonDefault = savedStreamsAddon == null && savedSubtitlesAddon == null && mainUrl.isBlank() &&
            libraryUrl.isNotBlank() && currentCleanUrl == libraryUrl.cleanBaseUrl().lowercase() &&
            currentManifest !in syncSettings.disabledCatalogUrls
        val streamsAddonEnabled = savedStreamsAddon ?: libraryAddonDefault
        val subtitlesAddonEnabled = savedSubtitlesAddon ?: libraryAddonDefault
        val extraUrls = if (streamsAddonEnabled || subtitlesAddonEnabled) {
            syncSettings.streamSubtitleUrls.filter { addon ->
                val parsed = addon.url.toHttpUrlOrNull()
                parsed != null && (parsed.scheme == "http" || parsed.scheme == "https")
            }.filterNot { stremioManifestUrl(it.url) == currentManifest }
        } else emptyList()
        val stremioAddons = (syncSettings.catalogAddons + syncSettings.streamSubtitleUrls)
            .distinctBy { stremioManifestUrl(it.url) }
        val ranks = listOf(
            stremioAddons.map { it.name to stremioManifestUrl(it.url) },
            integrationAddons.filter { it.fromCineStream }.map { it.name to stremioManifestUrl(it.url) },
            integrationAddons.filterNot { it.fromCineStream }.map { it.name to stremioManifestUrl(it.url) }
        )
        fun rankSubtitle(sub: SubtitleFile, group: Int, addonUrl: String? = null) {
            if (sub.url.isBlank()) return
            // Retain details from direct integration callbacks as well as Stremio API responses.
            val originalDetail = sub.lang.substringAfter(" · ", "").trim()
            if (originalDetail.isNotEmpty()) synchronized(subtitleDetailByUrl) {
                if (subtitleDetailByUrl[sub.url] == null) subtitleDetailByUrl[sub.url] = originalDetail
            }
            val source = subtitleSourceByUrl[sub.url] ?: sub.lang.substringAfterLast(" — ", "").trim()
            val manifest = addonUrl?.let(::stremioManifestUrl)
            val index = ranks.getOrNull(group).orEmpty().indexOfFirst { (addonName, url) ->
                if (manifest != null) manifest == url
                else addonName.isNotBlank() && addonName.equals(source, true)
            }
            val priority = when {
                group == 0 && index >= 0 -> 1_000 + index
                group == 1 && index >= 0 -> 10_000 + index
                group == 2 && index >= 0 -> 20_000 + index
                else -> 30_000
            }
            synchronized(subtitleOrderByUrl) {
                val previous = subtitleOrderByUrl[sub.url]
                if (previous == null || priority < previous) subtitleOrderByUrl[sub.url] = priority
            }
        }

        fun emitRanked(sub: SubtitleFile, addonUrl: String?, group: Int) {
            rankSubtitle(sub, group, addonUrl)
            emitUniqueSubtitle(sub)
        }
        fun subtitleFrom(addonUrl: String?, group: Int = 0): (SubtitleFile) -> Unit =
            { sub -> emitRanked(sub, addonUrl, group) }

        val requestedSubtitleUrls = Collections.synchronizedSet(mutableSetOf<String>())

        suspend fun animeSubtitleRequestType(addonUrl: String): String? {
            val manifestUrl = stremioManifestUrl(addonUrl)
            return addonMetaScope.sharedRequest(subtitleManifestFlights, manifestUrl) {
                val prefs = CloudStreamApp.context
                    ?.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
                val raw = prefs?.let { stremioReadManifest(it, addonUrl, requireFresh = true) }
                val cached = raw?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                    ?.takeIf { it.optJSONArray("resources") != null || it.optJSONArray("catalogs") != null }
                val manifest = cached ?: runSuspendCatching {
                    val response = customSession.get(manifestUrl, timeout = 5L)
                    val text = response.okhttpResponse.use {
                        if (response.code !in 200..299) return@runSuspendCatching null
                        response.text
                    }
                    val parsed = org.json.JSONObject(text)
                    if (parsed.optJSONArray("resources") == null && parsed.optJSONArray("catalogs") == null)
                        return@runSuspendCatching null
                    val policy = stremioManifestCachePolicy(response.headers.toList())
                    if (prefs != null) {
                        saveManifest(prefs, manifestUrl, text, policy, parsed.optString("version").takeIf { it.isNotBlank() })
                    }
                    parsed
                }.getOrNull() ?: return@sharedRequest null
                val types = manifest.optJSONArray("types") ?: return@sharedRequest null
                val resources = manifest.optJSONArray("resources")
                val supportsAnime = (0 until types.length()).any {
                    types.optString(it).equals("anime", true)
                }
                val supportsSubtitles = resources != null && (0 until resources.length()).any {
                    val entry = resources.opt(it)
                    entry == "subtitles" || (entry as? org.json.JSONObject)?.optString("name") == "subtitles"
                }
                val prefixes = manifest.optJSONArray("idPrefixes")
                val supportsAniList = prefixes == null || (0 until prefixes.length()).any {
                    "anilist:".startsWith(prefixes.optString(it), true)
                }
                if (supportsAnime && supportsSubtitles && supportsAniList) {
                    if ((0 until types.length()).any { types.optString(it) == "series" })
                        "series" else "anime"
                } else null
            }.await()
        }

        suspend fun fetchStremioSubtitles(
            addonUrl: String,
            id: String?,
            season: Int?,
            episode: Int?,
            requestType: String = targetType,
            preferredName: String? = null,
            group: Int = 0
        ) {
            if (addonUrl.isBlank() || id.isNullOrBlank()) {
                return
            }

            val subId = buildStremioId(
                requestType,
                id,
                season,
                episode
            ) ?: id
            if (subId.isBlank()) {
                return
            }

            val cleanSubtitleBase = addonUrl.fixSourceUrl().cleanBaseUrl()
            if (cleanSubtitleBase.isBlank()) {
                return
            }

            val subtitleSuffix = addonUrl.querySuffix()
            val subtitleRequestUrl =
                "$cleanSubtitleBase/subtitles/$requestType/${subId.urlEncodeLocal()}.json$subtitleSuffix"

            if (!requestedSubtitleUrls.add(subtitleRequestUrl)) {
                return
            }
            runSuspendCatching {
                val response = customSession.get(subtitleRequestUrl, timeout = SUBTITLE_REQUEST_TIMEOUT_SECONDS)
                val text = response.text
                val res = if (text.isNotBlank()) parseJson<SubtitlesResponse>(text) else null
                val addonSource = preferredName?.takeIf { it.isNotBlank() }
                    ?: getActualStremioAddonName(addonUrl)
                    ?: name.takeIf { addonUrl == currentMainUrl && !it.equals("StremioC", true) }
                res?.subtitles?.forEach { sub ->
                    sub.toCloudStreamSubtitle(addonSource, preferredName)?.let { file ->
                        emitRanked(file, addonUrl, group)
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
            }

        }

        coroutineScope {
        val animeRouteDeferred = async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (!actualIsMovie) resolveAnimeEpisodeRoute(loadData) else null
        }
        // A local anime type and the external provider's series type can differ.
        val mediaByType = mutableMapOf<String, IntegrationData>()
        suspend fun mediaFor(type: String): IntegrationData {
            val route = animeRouteDeferred.await()
            return synchronized(mediaByType) {
                mediaByType.getOrPut(type) {
                    integrationData(loadData, type, globalId, globalSeason, globalEpisode, route?.mapping, route)
                }
            }
        }

        suspend fun fetchAniListSubtitles(
            addonUrl: String, preferredName: String? = null, group: Int = 0
        ) {
            if (actualIsMovie || !(loadData.isAnime || loadData.originalAnimeId != null ||
                    loadData.anilistId != null || loadData.malId != null || loadData.kitsuId != null ||
                    isLibraryAnimeId(loadData.id) || (loadData.isCartoon && loadData.isAsian))) return

            val route = animeRouteDeferred.await()
            val aniListId = route?.mapping?.aniListId
                ?: (loadData.originalAnimeId ?: loadData.id)?.takeIf { it.startsWith("anilist:") }
                    ?.substringAfter(':')?.substringBefore(':')?.toIntOrNull()
            val animeEpisode = route?.episode
            if (aniListId == null || animeEpisode == null) return
            val animeType = animeSubtitleRequestType(addonUrl) ?: return
            fetchStremioSubtitles(
                addonUrl, "anilist:$aniListId:$animeEpisode", null, null, animeType, preferredName, group
            )
        }

        suspend fun fetchAnimeAwareSubtitles(
            addonUrl: String, id: String?, season: Int?, episode: Int?,
            type: String = targetType, preferredName: String? = null
        ) = coroutineScope {
            launch { fetchStremioSubtitles(addonUrl, id, season, episode, type, preferredName) }
            launch { fetchAniListSubtitles(addonUrl, preferredName) }
        }

        suspend fun mappedAnimeStremioId(): String? {
            if (originalImdbEpisode) return null
            if (actualIsMovie || !(loadData.isAnime || loadData.originalAnimeId != null ||
                    loadData.kitsuId != null || isLibraryAnimeId(loadData.id) ||
                    loadData.malId != null || loadData.anilistId != null ||
                    (loadData.isCartoon && loadData.isAsian))) return null
            val (imdb, season, episode) = imdbEpisodeCoordinates(loadData, animeRouteDeferred.await()) ?: return null
            return "$imdb:$season:$episode"
        }
        suspend fun streamRequest(type: String, id: String, season: Int?, episode: Int?,
            addonUrl: String = currentMainUrl): Pair<String, String>? {
            val originalFirst = type != "movie" && type != "series" && id.isNotBlank()
            val mappedId = if (originalFirst) null else mappedAnimeStremioId()
            val imdbTuple = trustedImdbStreamTuple(loadData)
            val result = when {
                originalFirst -> type to id
                type == "series" && !isLibraryAnimeId(id) && imdbTuple != null ->
                    type to "${imdbTuple.first}:${imdbTuple.second}:${imdbTuple.third}"
                mappedId != null -> "series" to mappedId
                type == "series" && id.startsWith("tt") -> null
                isLibraryAnimeId(id) -> if (actualIsMovie) integrationImdbId?.let { "movie" to it } else {
                    val prefs = CloudStreamApp.context?.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
                    val raw = prefs?.let { stremioReadManifest(it, addonUrl, requireFresh = true) }
                    val prefixes = raw?.let { runCatching { org.json.JSONObject(it).optJSONArray("idPrefixes") }.getOrNull() }
                    val supports = prefixes != null && (0 until prefixes.length()).any {
                        val prefix = prefixes.optString(it)
                        prefix.isNotBlank() && id.startsWith(prefix, true)
                    }
                    if (supports && episode != null && episode > 0) type to buildStremioId(type, id, season, episode)!! else null
                }
                id.isBlank() -> null
                else -> type to (buildStremioId(type, id, season, episode) ?: id)
            }
            return result
        }
        // Keep stream callbacks in each addon's response order, regardless of preparation time.
        suspend fun emitOrderedAddonStreams(
            streams: List<Stream>?,
            source: String,
            subtitleHandler: (SubtitleFile) -> Unit,
            category: String,
            preferredName: String? = null,
            addonUrl: String? = null,
            emitLinks: Boolean = true,
            emitSubtitles: Boolean = true
        ): Int = coroutineScope {
            val extractorFlights = ExtractorFlightGroup()
            val jobs = streams.orEmpty().map { stream -> async(Dispatchers.IO) {
                val readyLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
                withStreamCallback(category) {
                    stream.runCallback(this@StremioC, source, subtitleHandler,
                        { readyLinks.add(it) }, preferredName, addonUrl, emitLinks, emitSubtitles,
                        extractorFlights)
                }
                readyLinks
            } }
            var emitted = 0
            jobs.forEach { job ->
                job.await().forEach { link ->
                    emitted++
                    wrappedCallback(link)
                }
            }
            emitted
        }

        // CineStream's user HTTPS/DEBRID loader does not forward stream.subtitles.
        // Mirror its exact payload route, but emit only subtitles, never duplicate links.
        val cineSubtitleRequests = Collections.synchronizedSet(mutableSetOf<String>())
        val cineSubtitleLimiter = Semaphore(4)
        suspend fun fetchCineInlineSubtitles(payload: Map<String, Any?>): Unit = coroutineScope {
            val imdb = (payload["imdb_id"] as? String)?.takeIf { IMDB_ID_REGEX.matches(it) }
                ?: return@coroutineScope
            val animeRoute = payload["isKitsu"] == true
            val season = payload[if (animeRoute) "imdbSeason" else "season"] as? Int
            val episode = payload[if (animeRoute) "imdbEpisode" else "episode"] as? Int
            if (!actualIsMovie && (season == null || episode == null)) return@coroutineScope
            val type = if (actualIsMovie) "movie" else "series"
            val id = if (actualIsMovie) imdb else "$imdb:$season:$episode"
            integrationAddons.filter { it.fromCineStream && it.cineInlineSubtitles }.map { addon ->
                async(Dispatchers.IO) {
                    cineSubtitleLimiter.withPermit {
                        val base = addon.url.fixSourceUrl().cleanBaseUrl()
                        if (base.isBlank()) return@withPermit
                        val suffix = addon.url.querySuffix()
                        val requestUrl = "$base/stream/$type/${id.urlEncodeLocal()}.json$suffix"
                        if (!cineSubtitleRequests.add(requestUrl)) {
                            return@withPermit
                        }
                        runSuspendCatching {
                            val rawResponse = customSession.get(requestUrl, timeout = SUBTITLE_REQUEST_TIMEOUT_SECONDS)
                            val response = parseStreams(rawResponse.text, rawResponse.code, "cine_inline", addon.url)
                            response?.streams.orEmpty().forEach { stream ->
                                if (stream.url == null && stream.infoHash == null &&
                                    stream.externalUrl == null && stream.ytId == null) return@forEach
                                stream.subtitles.forEach { sub ->
                                    sub.toCloudStreamSubtitle(addon.name, addon.name)?.let { file ->
                                        emitRanked(file, addon.url, 1)
                                    }
                                }
                            }
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                        }
                    }
                }
            }.awaitAll()
            Unit
        }

        runAllAsync(
            {

                loadData.embeddedStreams?.let { json ->
                    runSuspendCatching {
                        val streams = parseJson<List<Stream>>(json)
                        val namedStreams = streams.map { stream ->
                            if (stream.name == null && stream.title == null && stream.description == null)
                                stream.copy(title = loadData.embeddedStreamTitle) else stream
                        }
                        val count = emitOrderedAddonStreams(namedStreams, name,
                            subtitleFrom(currentMainUrl),
                            "embedded", addonUrl = currentMainUrl)
                    }
                }
            },
            {
                val request = streamRequest(targetType, primaryId, loadData.season, loadData.episode)
                if (cleanBaseUrl.isNotBlank() && request != null) {
                    suspend fun fetchMainStreams(route: Pair<String, String>): Int =
                        runSuspendCatching {
                            val streamRequestUrl = "$cleanBaseUrl/stream/${route.first}/${route.second.urlEncodeLocal()}.json$querySuffix"
                            val response = customSession.get(streamRequestUrl, headers = streamMetadataHeaders(currentMainUrl), timeout = STREAM_REQUEST_TIMEOUT_SECONDS)
                            val text = response.text
                            val res = parseStreams(text, response.code, "main", currentMainUrl)
                            val emitted = emitOrderedAddonStreams(res?.streams, name,
                                subtitleFrom(currentMainUrl),
                                "main", addonUrl = currentMainUrl)
                            emitted
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            android.util.Log.w("StremioC", "Addon stream request failed: ${error.javaClass.simpleName}")
                        }.getOrDefault(0)

                    val originalLinks = fetchMainStreams(request)
                    if (targetType != "movie" && targetType != "series" && originalLinks == 0) {
                        val fallbackRequest = if (actualIsMovie) {
                            integrationImdbId?.let { "movie" to it }
                        } else {
                            mappedAnimeStremioId()?.let { "series" to it }
                        }
                        if (fallbackRequest != null && fallbackRequest != request) {
                            fetchMainStreams(fallbackRequest)
                        }
                    }
                }
            },
            {

                val mappedId = mappedAnimeStremioId()
                if (mappedId != null) {
                    fetchAnimeAwareSubtitles(currentMainUrl, mappedId, null, null, "series")
                } else if (targetType == "series" && primaryId.startsWith("tt")) {
                    streamRequest(targetType, primaryId, loadData.season, loadData.episode)?.let { (type, id) ->
                        fetchAnimeAwareSubtitles(currentMainUrl, id, null, null, type)
                    }
                } else if (!isLibraryAnimeId(primaryId) || actualIsMovie) {
                    fetchAnimeAwareSubtitles(currentMainUrl, primaryId, loadData.season, loadData.episode)
                } else {
                    streamRequest(targetType, primaryId, loadData.season, loadData.episode)?.let { (type, id) ->
                        fetchStremioSubtitles(currentMainUrl, id, null, null, type)
                    }
                    fetchAniListSubtitles(currentMainUrl)
                }
            },
            {
                if (extraUrls.isNotEmpty()) coroutineScope {
                    val limiter = Semaphore(4)
                    val reqId = if (verifiedMediaType == "movie" && integrationImdbId != null)
                        integrationImdbId
                    else loadData.originalAnimeId ?: integrationImdbId ?: globalId.takeIf { it.isNotBlank() }
                    extraUrls.map { addon -> async(Dispatchers.IO) {
                        limiter.withPermit {
                            if (!reqId.isNullOrBlank()) {
                                val addonUrl = addon.url
                                val actualUrl = addonUrl.fixSourceUrl()
                                val base = actualUrl.cleanBaseUrl()
                                val suffix = actualUrl.querySuffix()
                                val verifiedMovieRoute = verifiedMediaType == "movie" && integrationImdbId != null
                                val season = if (verifiedMovieRoute) null else if (loadData.originalAnimeId != null || integrationImdbId == null) loadData.season else globalSeason
                                val episode = if (verifiedMovieRoute) null else if (loadData.originalAnimeId != null || integrationImdbId == null) loadData.episode else globalEpisode
                                val extraType = if (verifiedMovieRoute) "movie"
                                    else if (loadData.originalAnimeId != null || verifiedMediaType != null && integrationImdbId == null) targetType
                                    else integrationTargetType
                                val request = if (streamsAddonEnabled) streamRequest(extraType, reqId, season, episode, addonUrl) else null
                                val source = addon.name.takeIf { it.isNotBlank() }
                                    ?: getActualStremioAddonName(addonUrl)
                                    ?: base.toHttpUrlOrNull()?.host.orEmpty()
                                if (source.isNotBlank()) stremioSourceNames.add(source.lowercase())
                                runAllAsync({
                                    if (request != null && base.isNotBlank()) {
                                        suspend fun fetchExtraStreams(route: Pair<String, String>): Int = runSuspendCatching {
                                            val requestUrl = "$base/stream/${route.first}/${route.second.urlEncodeLocal()}.json$suffix"
                                            val response = customSession.get(requestUrl, headers = streamMetadataHeaders(addonUrl), timeout = STREAM_REQUEST_TIMEOUT_SECONDS)
                                            val text = response.text
                                            val streams = parseStreams(text, response.code, "extra", addonUrl)
                                            val emitted = emitOrderedAddonStreams(streams?.streams, source,
                                                subtitleFrom(addonUrl),
                                                "extra", addon.name, addonUrl, streamsAddonEnabled, subtitlesAddonEnabled)
                                            val resultCount = if (streamsAddonEnabled) emitted
                                                else streams?.streams?.count { it.subtitles.isNotEmpty() } ?: 0
                                            resultCount
                                        }.onFailure { error ->
                                            if (error is CancellationException) throw error
                                            android.util.Log.w("StremioC", "Addon stream request failed: ${error.javaClass.simpleName}")
                                        }.getOrDefault(0)
                                        val originalLinks = fetchExtraStreams(request)
                                        if (extraType != "movie" && extraType != "series" && originalLinks == 0) {
                                            val fallback = if (actualIsMovie) {
                                                integrationImdbId?.let { "movie" to it }
                                            } else {
                                                mappedAnimeStremioId()?.let { "series" to it }
                                            }
                                            if (fallback != null && fallback != request) {
                                                fetchExtraStreams(fallback)
                                            }
                                        }
                                    }
                                }, {
                                    if (subtitlesAddonEnabled) {
                                        val mappedId = mappedAnimeStremioId()
                                        if (mappedId != null) {
                                            fetchAnimeAwareSubtitles(addonUrl, mappedId, null, null, "series", addon.name)
                                        } else if (extraType == "series" && reqId.startsWith("tt")) {
                                            streamRequest(extraType, reqId, season, episode, addonUrl)?.let { (type, id) ->
                                                fetchAnimeAwareSubtitles(addonUrl, id, null, null, type, addon.name)
                                            }
                                        } else if (!isLibraryAnimeId(reqId) || actualIsMovie) {
                                            fetchAnimeAwareSubtitles(addonUrl, reqId, season, episode, extraType, addon.name)
                                        } else {
                                            streamRequest(extraType, reqId, season, episode, addonUrl)?.let { (type, id) ->
                                                fetchStremioSubtitles(addonUrl, id, null, null, type, addon.name)
                                            }
                                            fetchAniListSubtitles(addonUrl, addon.name)
                                        }
                                    }
                                })
                            }
                        }
                    } }.awaitAll()
                }
            },
            {
                if (!actualIsMovie) coroutineScope {
                    val limiter = Semaphore(4)
                    integrationAddons.filter { it.subtitleOnly }.map { addon -> async(Dispatchers.IO) {
                        limiter.withPermit {
                            fetchAniListSubtitles(
                                addon.url, addon.name, if (addon.fromCineStream) 1 else 2
                            )
                        }
                    } }.awaitAll()
                }
            },
            {
                invokeCineStream(loadData, integrationTargetType, ::mediaFor, isCasting, subtitleFrom(null, 1), wrappedCallback, ::fetchCineInlineSubtitles)
            },
            {
                val fallbackType = verifiedMediaType ?: targetType
                if (integrationAddons.isNotEmpty() && (fallbackType == "movie" || fallbackType == "series")) {
                    invokeTmdbStremioIntegrationFallback(
                        fallbackType, mediaFor(fallbackType), integrationAddons, ::emitRanked, wrappedCallback
                    )
                }
            },
            {
                invokeStreamPlay(loadData, integrationTargetType, ::mediaFor, isCasting, subtitleFrom(null, 2), wrappedCallback)
            },
            {
                if (isCatalogIntegrationEnabled("vixsrc_integration_enabled", currentMainUrl)) {
                    val vixType = verifiedMediaType ?: targetType
                    val media = mediaFor(vixType)
                    val useTmdb = media.tmdbId != null && (media.isMovie ||
                        media.tmdbSeason != null && media.tmdbEpisode != null)
                    VixSrcExtractor.invokeVixSrc(
                        if (useTmdb) media.tmdbId?.toString() else media.imdbId, vixType,
                        if (useTmdb) media.tmdbSeason else media.imdbSeason,
                        if (useTmdb) media.tmdbEpisode else media.imdbEpisode,
                        subtitleFrom(null, 3), wrappedCallback)
                }
            }
        )
        animeRouteDeferred.cancel()
        }
        return true
    }

    private data class TmdbEpisodeRange(val season: Int, val start: Int, val end: Int?)


    private data class TvdbEpisodeRange(val season: Int, val start: Int, val end: Int?, val offset: Int)
    private data class AnimeEpisodeRoute(
        val mapping: AnimeSeasonMapping?, val kitsuId: String?,
        val episode: Int?, val absolute: Int?, val via: String
    )
    private data class AnimeSeasonMapping(
        val kitsuId: String?, val malId: Int?, val aniListId: Int?, val tmdbId: Int?,
        val simklId: Int? = null, val tvdbId: Int? = null,
        val tmdbSeason: Int?, val tmdbEpisode: Int?, val title: String?,
        val imdbId: String?, val tvdbSeason: Int?, val imdbSeason: Int?,
        val traktSeason: Int?, val tmdbFromEpisode: Int? = null,
        val tmdbMediaType: String? = null,
        val tmdbRanges: List<TmdbEpisodeRange> = emptyList(),
        val tvdbFromEpisode: Int? = null,
        val tvdbRanges: List<TvdbEpisodeRange> = emptyList(),
        val tvdbAbsoluteOrder: Boolean? = null,
        val alternateImdbId: String? = null,
        val alternateImdbFromEpisode: Int? = null,
        val nonImdbEpisodes: List<Int> = emptyList(),
        val traktFromEpisode: Int? = null,
        val animeYear: Int? = null, val synonyms: List<String> = emptyList()
    )

    private suspend fun fetchKitsuApiAbsoluteEpisodes(rawId: String?): Map<Int, Int> {
        val id = rawId?.removePrefix("kitsu:")?.substringBefore(':')
            ?.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return emptyMap()
        kitsuApiEpisodeCache[id]?.let {
            stremioCacheMemoryRead(it, if (it.first.isEmpty()) MISSING_MAPPING_TTL else METADATA_CACHE_TTL)
                ?.first?.let { cached ->
                    return cached
                }
        }
        val disk = MetadataDiskCache.read("kitsuapi", id)?.takeIf { entry ->
            runCatching { parseJson<JsonNode>(entry.first).isObject }.getOrDefault(false)
        }
        var noMapping = false
        val episodes = runSuspendCatching {
            val text = disk?.first ?: fetchSharedAnimeText("https://anime-kitsu.strem.fun/meta/series/kitsu:" +
                id + ".json")
            val root = parseJson<JsonNode>(text)
            val videos = root.get("meta")?.get("videos")
            noMapping = root.get("err")?.asText() == "not found"
            if (videos == null || !videos.isArray) emptyMap() else
                videos.mapNotNull { video ->
                    val local = video.get("episode").intOrNull()?.takeIf { it > 0 }
                    val absolute = video.get("absoluteEpisode").intOrNull()?.takeIf { it > 0 }
                    if (local != null && absolute != null) local to absolute else null
                }.toMap()
        }.getOrNull()
        if (episodes != null && (episodes.isNotEmpty() || noMapping)) {
            kitsuApiEpisodeCache[id] = episodes to (disk?.second ?: System.currentTimeMillis())
            val body = if (episodes.isEmpty()) mapOf("err" to "not found").toJson()
                else mapOf("meta" to mapOf("videos" to episodes.map { (episode, absolute) ->
                        mapOf("episode" to episode, "absoluteEpisode" to absolute)
                    })).toJson()
            val ttl = if (episodes.isEmpty()) MISSING_MAPPING_TTL else METADATA_CACHE_TTL
            if (disk != null) {
                if (body != disk.first) MetadataDiskCache.write("kitsuapi", id, body, ttl, disk.second)
            } else {
                MetadataDiskCache.write("kitsuapi", id, body, ttl)
            }
        }
        return episodes.orEmpty()
    }

    private data class KitsuApiImdbEpisode(val absolute: Int?, val kitsuId: String?, val local: Int?,
        val identityAmbiguous: Boolean = false)

    /** Keep unambiguous absolute numbers and title-local identities independently. */
    private suspend fun fetchKitsuApiImdbEpisodes(imdbId: String?,
        requiredEpisode: Pair<Int, Int>? = null): Map<Pair<Int, Int>, KitsuApiImdbEpisode> {
        val imdb = imdbId?.takeIf { IMDB_ID_REGEX.matches(it) } ?: return emptyMap()
        fun usable(rows: Map<Pair<Int, Int>, KitsuApiImdbEpisode>): Boolean =
            requiredEpisode == null || rows[requiredEpisode]?.let { it.kitsuId != null && it.local != null } == true

        fun parseRows(root: JsonNode): Map<Pair<Int, Int>, KitsuApiImdbEpisode> {
            val videos = root.get("meta")?.get("videos")?.takeIf { it.isArray } ?: return emptyMap()
            return videos.mapNotNull { row ->
                val season = row.get("season").intOrNull()?.takeIf { it >= 0 }
                val episode = (row.get("episode").intOrNull()
                    ?: row.get("number").intOrNull())?.takeIf { it > 0 }
                val absolute = row.get("absoluteEpisode").intOrNull()?.takeIf { it > 0 }
                val kitsu = row.get("kitsu_id").textOrNull()?.takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true }
                val local = row.get("kitsuEpisode").intOrNull()?.takeIf { it > 0 }
                val ambiguous = row.get("identityAmbiguous")?.asBoolean() == true
                if (season != null && episode != null && (absolute != null || kitsu != null && local != null || ambiguous))
                    (season to episode) to KitsuApiImdbEpisode(absolute, kitsu, local, ambiguous) else null
            }.groupBy({ it.first }, { it.second }).mapNotNull { (coord, rows) ->
                val absolute = rows.mapNotNull { it.absolute }.distinct().singleOrNull()
                val identities = rows.mapNotNull { row ->
                    row.kitsuId?.let { id -> row.local?.let { id to it } }
                }.distinct()
                val ids = rows.mapNotNull { it.kitsuId }.distinct()
                val locals = rows.mapNotNull { it.local }.distinct()
                val ambiguous = rows.any { it.identityAmbiguous } || identities.size > 1 ||
                    identities.isEmpty() && (ids.size > 1 || locals.size > 1)
                val identity = identities.singleOrNull()?.takeUnless { ambiguous }
                // Preserve partial metadata without inventing a complete identity from separate rows.
                val kitsu = if (ambiguous) null else identity?.first ?: ids.singleOrNull()
                val local = if (ambiguous) null else identity?.second ?: locals.singleOrNull()?.takeIf { kitsu == null }
                if (absolute == null && identity == null && !ambiguous) null
                else coord to KitsuApiImdbEpisode(absolute, kitsu, local, ambiguous)
            }.toMap()
        }

        val memory = kitsuApiImdbEpisodeCache[imdb]?.let {
            stremioCacheMemoryRead(it, if (it.first.isEmpty()) MISSING_MAPPING_TTL else METADATA_CACHE_TTL)?.first
        }
        if (memory != null && usable(memory)) return memory
        // Old compact IMDb entries lost conflicting rows. Never use them for playback.
        val diskKey = "$imdb:verified-episodes"
        val disk = if (memory == null) MetadataDiskCache.read("kitsuapi", diskKey) else null
        val diskRoot = disk?.let { runCatching { parseJson<JsonNode>(it.first) }.getOrNull() }
        val cached = memory ?: diskRoot?.let(::parseRows)
        if (disk != null && cached != null &&
            (cached.isNotEmpty() || diskRoot?.get("err")?.asText() == "not found")) {
            kitsuApiImdbEpisodeCache[imdb] = cached to disk.second
            if (usable(cached)) return cached
        }
        // Playback may request a newly released episode absent from a still-valid cache.
        var noMapping = false
        val episodes = runSuspendCatching {
            val root = parseJson<JsonNode>(fetchSharedAnimeText("https://anime-kitsu.strem.fun/meta/series/$imdb.json"))
            noMapping = root.get("err")?.asText() == "not found"
            parseRows(root)
        }.getOrNull()
        if (episodes != null && (episodes.isNotEmpty() || noMapping)) {
            val stamp = System.currentTimeMillis()
            kitsuApiImdbEpisodeCache[imdb] = episodes to stamp
            val body = if (episodes.isEmpty()) mapOf("err" to "not found").toJson()
                else mapOf("meta" to mapOf("videos" to episodes.map { (se, value) ->
                    mapOf("season" to se.first, "episode" to se.second, "absoluteEpisode" to value.absolute,
                        "kitsu_id" to value.kitsuId, "kitsuEpisode" to value.local,
                        "identityAmbiguous" to value.identityAmbiguous)
                })).toJson()
            val ttl = if (episodes.isEmpty()) MISSING_MAPPING_TTL else METADATA_CACHE_TTL
            MetadataDiskCache.write("kitsuapi", diskKey, body, ttl, stamp)
        }
        return episodes ?: cached.orEmpty()
    }

    private suspend fun fetchAnimeSeasonMapping(
        loadData: LoadData, tvdbLookupId: Int? = null,
        relationLookup: SimklAnimeCatalog.EntryId? = null
    ): AnimeSeasonMapping? {
        // Only the relation-list fallback uses a title-level external-ID query.
        val relationField = when (relationLookup?.kind) {
            "tmdb" -> "themoviedbId"
            "tvdb" -> "thetvdbId"
            else -> null
        }
        if (relationLookup != null && relationField == null) return null
        val aniListLookupId = loadData.originalAnimeId?.takeIf { it.startsWith("anilist:") }
            ?.removePrefix("anilist:")?.substringBefore(':')?.toIntOrNull()?.takeIf { it > 0 }
            ?: loadData.anilistId?.takeIf { it > 0 }
            ?: loadData.id?.takeIf { it.startsWith("anilist:") }
                ?.removePrefix("anilist:")?.substringBefore(':')?.toIntOrNull()?.takeIf { it > 0 }
        val kitsuId = (loadData.originalAnimeId?.takeIf { it.startsWith("kitsu:") } ?: loadData.kitsuId
            ?: loadData.id?.takeIf { it.startsWith("kitsu:") })
            ?.removePrefix("kitsu:")?.substringBefore(':')
            ?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
        val imdbId = (loadData.imdbId ?: loadData.id)
            ?.substringBefore(':')?.takeIf { IMDB_ID_REGEX.matches(it) }
        if (!loadData.isAnime && kitsuId == null && loadData.malId == null &&
            loadData.anilistId == null && aniListLookupId == null && !(loadData.isCartoon && loadData.isAsian)) return null
        val byKitsu = loadData.originalAnimeId?.startsWith("kitsu:") == true && kitsuId != null
        val malLookupId = loadData.originalAnimeId?.takeIf { it.startsWith("mal:") }
            ?.removePrefix("mal:")?.substringBefore(':')?.toIntOrNull()?.takeIf { it > 0 }
            ?: loadData.malId?.takeIf { it > 0 }
            ?: loadData.id?.takeIf { it.startsWith("mal:") }
                ?.removePrefix("mal:")?.substringBefore(':')?.toIntOrNull()?.takeIf { it > 0 }
        val byMal = loadData.originalAnimeId?.startsWith("mal:") == true && malLookupId != null
        val byAniList = loadData.originalAnimeId?.startsWith("anilist:") == true && aniListLookupId != null
        val id = relationLookup?.value ?: when {
            byKitsu -> kitsuId
            byMal -> malLookupId.toString()
            byAniList -> aniListLookupId.toString()
            else -> imdbId ?: kitsuId ?: malLookupId?.toString() ?: aniListLookupId?.toString() ?: return null
        }
        val season = loadData.imdbSeason?.takeIf { it > 0 } ?: loadData.season?.takeIf { it > 0 }
        val episode = loadData.imdbEpisode?.takeIf { it > 0 } ?: loadData.episode?.takeIf { it > 0 }
        val query = when {
            relationLookup != null -> "idType=$relationField&idValue=${relationLookup.value}"
            tvdbLookupId != null -> "idType=thetvdbId&idValue=$tvdbLookupId" +
                (if (season != null) "&season=$season" else "") +
                (if (episode != null) "&episode=$episode" else "")
            byMal -> "idType=malId&idValue=$id"
            byAniList -> "idType=anilistId&idValue=$id"
            byKitsu || (id == kitsuId && imdbId == null) -> "idType=kitsuId&idValue=$id"
            imdbId == null && malLookupId != null -> "idType=malId&idValue=$id"
            imdbId == null && aniListLookupId != null -> "idType=anilistId&idValue=$id"
            else -> "idType=imdbId&idValue=$id" +
                (if (season != null) "&season=$season" else "") +
                (if (episode != null) "&episode=$episode" else "")
        }
        val memoryAnime = stremioCacheMemoryRead(animeMappingCache[query], METADATA_CACHE_TTL)
        val cachedAnime = memoryAnime ?: MetadataDiskCache.read("anime", query)?.let { (json, stamp) ->
            runCatching { parseJson<AnimeSeasonMapping>(json) }.getOrNull()?.let { value ->
                Pair(value, stamp).also {
                    animeMappingCache[query] = it
                }
            }
        }
        if (cachedAnime != null) {
            return cachedAnime.first
        }
        val noMappingStamp = animeNoMappingCache[query]
        if (noMappingStamp != null) {
            val age = System.currentTimeMillis() - noMappingStamp
            if (age >= 0L && age < 15L * 60 * 1000) {
                return null
            }
            animeNoMappingCache.remove(query)
        }
        MetadataDiskCache.read("missing_anime", query)?.takeIf { it.first == "null" }?.let {
            animeNoMappingCache[query] = it.second
            return null
        }
        val hosts = listOf(
            "aiostreams.elfhosted.com",
            "aiostreams.fortheweak.cloud",
            "aiostreamsfortheweebsstable.midnightignite.me",
            "aio.atbphosting.com",
            "aiostreams.stremio.ru",
            "aiostreams.viren070.me"
        )
        for (host in hosts) {
            var acceptedResponse = false
            var noMapping = false
            val outcome = runSuspendCatching {
            val response = run {
                fetchSharedAnimeText("https://$host/api/v1/anime?$query")
            }
            val root = run { parseJson<JsonNode>(response) }
            if (root.get("success")?.asBoolean() != true || root.get("detail").textOrNull() != "OK") {
                return@runSuspendCatching null
            }
            if (root.get("data")?.isNull == true) {
                noMapping = root.get("success")?.isBoolean == true &&
                    root.get("error")?.isNull == true
                return@runSuspendCatching null
            }
            val data = root.get("data") ?: run {
                return@runSuspendCatching null
            }
            val ids = data.get("mappings")?.takeIf {
                it.isObject && it.size() > 0
            } ?: run {
                return@runSuspendCatching null
            }
            acceptedResponse = true
            if (relationLookup != null &&
                ids.get(relationField!!).intOrNull()?.toString() != relationLookup.value)
                return@runSuspendCatching null
            val resolvedKitsu = ids.get("kitsuId").intOrNull()?.takeIf { it > 0 }?.toString()
            val resolvedImdb = ids.get("imdbId").textOrNull()
            if (byKitsu && resolvedKitsu != kitsuId) {
                return@runSuspendCatching null
            }
            if ((byMal || imdbId == null && kitsuId == null && malLookupId != null && !byAniList) &&
                ids.get("malId").intOrNull() != malLookupId) {
                return@runSuspendCatching null
            }
            if (byAniList && ids.get("anilistId").intOrNull() != aniListLookupId) {
                return@runSuspendCatching null
            }
            if (tvdbLookupId == null && query.startsWith("idType=imdbId&") && imdbId != null &&
                resolvedImdb != imdbId && data.get("imdb")?.get("id").textOrNull() != imdbId) {
                return@runSuspendCatching null
            }
            if (tvdbLookupId != null &&
                (ids.get("thetvdbId").intOrNull() != tvdbLookupId ||
                    data.get("tvdb")?.get("seasonNumber").intOrNull() != season)) {
                return@runSuspendCatching null
            }
            if (resolvedKitsu == null && ids.get("malId").intOrNull() == null &&
                ids.get("anilistId").intOrNull() == null) {
                return@runSuspendCatching null
            }

            val tvdbRanges = data.get("episodeMappings")?.takeIf { it.isArray }
                ?.mapNotNull { row ->
                    val tvdbSeason = row.get("tvdbSeason").intOrNull()?.takeIf { it > 0 }
                    val start = row.get("start").intOrNull()?.takeIf { it > 0 }
                    val end = row.get("end").intOrNull()
                    val offset = row.get("offset").intOrNull()
                    if (tvdbSeason != null && start != null && offset != null &&
                        (end == null || end >= start))
                        TvdbEpisodeRange(tvdbSeason, start, end, offset) else null
                }.orEmpty()
            val tmdbRanges = data.get("episodeMappings")?.takeIf { it.isArray }
                ?.mapNotNull { row ->
                    val target = row.get("tmdbSeason").intOrNull()?.takeIf { it > 0 }
                    val start = row.get("start").intOrNull()?.takeIf { it > 0 }
                    val end = row.get("end").intOrNull()
                    if (target != null && start != null && (end == null || end >= start))
                        TmdbEpisodeRange(target, start, end) else null
                }.orEmpty()
            val mappedSeason = if (tvdbLookupId != null) {
                data.get("tvdb")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 }
            } else {
                data.get("imdb")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 }
                    ?: data.get("tvdb")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 }
                    ?: data.get("trakt")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 }
                    ?: data.get("tmdb")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 }
            }
            val seasonMismatch = !byKitsu && !byMal && !byAniList &&
                season != null && season > 1 && mappedSeason != season
            val tmdb = data.get("tmdb")
            val first = tmdb?.get("fromEpisode").intOrNull()
                ?.takeIf { it > 0 && !seasonMismatch }
            val tmdbSeason = tmdb?.get("seasonNumber").intOrNull()
                ?.takeIf { it > 0 && !seasonMismatch }
            AnimeSeasonMapping(
                kitsuId = resolvedKitsu,
                malId = ids.get("malId").intOrNull()?.takeIf { it > 0 },
                aniListId = ids.get("anilistId").intOrNull()?.takeIf { it > 0 },
                tmdbId = ids.get("themoviedbId").intOrNull()?.takeIf { it > 0 },
                tmdbMediaType = when (data.get("type").textOrNull()?.uppercase()) {
                    "TV" -> "tv"
                    "MOVIE" -> "movie"
                    else -> null
                },
                simklId = ids.get("simklId").intOrNull()?.takeIf { it > 0 },
                tvdbId = ids.get("thetvdbId").intOrNull()?.takeIf { it > 0 },
                tmdbSeason = tmdbSeason,
                tmdbEpisode = null,
                title = data.get("title").textOrNull(),
                imdbId = resolvedImdb?.takeIf { IMDB_ID_REGEX.matches(it) },
                tvdbSeason = data.get("tvdb")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 },
                imdbSeason = data.get("imdb")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 },
                traktSeason = data.get("trakt")?.get("seasonNumber").intOrNull()?.takeIf { it > 0 },
                tmdbFromEpisode = first,
                tmdbRanges = tmdbRanges,
                tvdbFromEpisode = data.get("tvdb")?.get("fromEpisode").intOrNull()
                    ?.takeIf { it > 0 },
                tvdbRanges = tvdbRanges,
                tvdbAbsoluteOrder = data.get("tvdb")?.get("absoluteOrder")
                    ?.takeUnless { it.isNull }?.asBoolean(),
                alternateImdbId = data.get("imdb")?.get("id").textOrNull()
                    ?.takeIf { IMDB_ID_REGEX.matches(it) },
                alternateImdbFromEpisode = data.get("imdb")?.get("fromEpisode").intOrNull()
                    ?.takeIf { it > 0 },
                nonImdbEpisodes = data.get("imdb")?.get("nonImdbEpisodes")?.takeIf { it.isArray }
                    ?.mapNotNull { it.intOrNull()?.takeIf { n -> n > 0 } }?.distinct().orEmpty(),
                traktFromEpisode = data.get("trakt")?.get("fromEpisode").intOrNull()?.takeIf { it > 0 },
                animeYear = data.get("animeSeason")?.get("year").intOrNull()?.takeIf { it in 1800..2100 },
                synonyms = data.get("synonyms")?.takeIf { it.isArray }
                    ?.mapNotNull { it.textOrNull() }?.take(48).orEmpty()
            )
            }
            if (noMapping) {
                animeNoMappingCache[query] = System.currentTimeMillis()
                MetadataDiskCache.write("missing_anime", query, "null")
                return null
            }
            val mapping = outcome.getOrNull()
            if (acceptedResponse && mapping == null) {
                return null
            }
            if (mapping != null) {
                animeMappingCache[query] = mapping to System.currentTimeMillis()
                MetadataDiskCache.write("anime", query, mapping.toJson())
                return mapping
            }
        }
        return null
    }


    /** Resolve ambiguous IMDb seasons only after the regular TVDB fallback fails. */
    private suspend fun fetchKitsuApiFranchiseMeta(kitsuId: String): JsonNode? =
        runSuspendCatching {
            parseJson<JsonNode>(fetchSharedAnimeText(
                "https://anime-kitsu.strem.fun/meta/series/kitsu:$kitsuId.json"
            )).get("meta")
        }.getOrNull()?.takeIf {
            it.get("kitsu_id").textOrNull() == kitsuId ||
                it.get("id").textOrNull() == "kitsu:$kitsuId"
        }

    private suspend fun kitsuApiEpisodeExists(kitsuId: String, local: Int): Boolean =
        fetchKitsuApiFranchiseMeta(kitsuId)?.get("videos")?.takeIf { it.isArray }?.any { video ->
            (video.get("episode").intOrNull() ?: video.get("number").intOrNull()) == local &&
                video.get("id").textOrNull() == "kitsu:$kitsuId:$local"
        } == true

    private suspend fun resolveSimklFranchise(seed: AnimeSeasonMapping?, imdb: String,
        tvdb: Int?, season: Int, episode: Int): AnimeEpisodeRoute? {
        val hit = SimklAnimeCatalog.find(seed?.simklId?.toString(), tvdb?.toString(),
            season, episode) ?: return null
        val ids = hit.title.ids
        if (ids["imdb"] != imdb) return null
        val kitsu = ids["kitsu"] ?: return null
        val local = hit.row.local
        val meta = fetchKitsuApiFranchiseMeta(kitsu) ?: return null
        val video = meta.get("videos")?.filter { item ->
            (item.get("episode").intOrNull() ?: item.get("number").intOrNull()) == local &&
                (item.get("season").intOrNull() ?: 1) > 0 &&
                item.get("id").textOrNull() == "kitsu:$kitsu:$local"
        }?.singleOrNull() ?: return null
        fun matches(m: AnimeSeasonMapping): Boolean =
            m.kitsuId == kitsu && (m.simklId == null || m.simklId.toString() == hit.title.id) &&
                (m.tvdbId == null || m.tvdbId == tvdb) &&
                (m.imdbId == null || m.imdbId == imdb) &&
                (m.tmdbId == null || ids["tmdb"] == null || m.tmdbId.toString() == ids["tmdb"]) &&
                (m.malId == null || ids["mal"] == null || m.malId.toString() == ids["mal"]) &&
                (m.aniListId == null || ids["anilist"] == null || m.aniListId.toString() == ids["anilist"])
        val mapped = seed?.takeIf(::matches) ?: resolveAnimeIdForLoad("kitsu:$kitsu")
        if (mapped != null && !matches(mapped)) return null
        // Never synthesize IMDb/TMDB season or episode offsets from TVDB.
        val result = mapped?.copy(
            malId = mapped.malId ?: ids["mal"]?.toIntOrNull(),
            aniListId = mapped.aniListId ?: ids["anilist"]?.toIntOrNull(),
            simklId = hit.title.id.toIntOrNull(), tvdbId = tvdb
        ) ?: AnimeSeasonMapping(kitsuId = kitsu, malId = ids["mal"]?.toIntOrNull(),
            aniListId = ids["anilist"]?.toIntOrNull(), tmdbId = ids["tmdb"]?.toIntOrNull(),
            simklId = hit.title.id.toIntOrNull(), tvdbId = tvdb, tmdbSeason = null,
            tmdbEpisode = null, title = hit.title.name, imdbId = imdb, tvdbSeason = null,
            imdbSeason = null, traktSeason = null)
        return AnimeEpisodeRoute(result, kitsu, local,
            video.get("absoluteEpisode").intOrNull()?.takeIf { it > 0 }, "SIMKL_TVDB")
    }

    private suspend fun resolveKitsuApiFranchiseFallback(
        seedKitsuId: String?, tvdbId: Int?, seedTvdbSeason: Int?,
        season: Int, episode: Int
    ): AnimeEpisodeRoute? {
        val seed = seedKitsuId?.toIntOrNull()?.takeIf { it > 0 }?.toString() ?: return null
        val expectedTvdb = tvdbId?.takeIf { it > 0 } ?: return null
        val preferred = when {
            seedTvdbSeason != null && season > seedTvdbSeason -> "Sequel"
            seedTvdbSeason != null && season < seedTvdbSeason -> "Prequel"
            else -> null
        }
        val visited = mutableSetOf(seed)
        var frontier = listOf(seed)

        // Traverse both relation directions; use priority only for lookup order.
        // At each depth, never select a candidate before evaluating its siblings.
        for (depth in 0..3) {
            val links = mutableListOf<Pair<String, String>>()
            val matches = mutableListOf<AnimeEpisodeRoute>()
            for (id in frontier) {
                val meta = fetchKitsuApiFranchiseMeta(id) ?: continue
                if (depth > 0) {
                    val lookup = "kitsu:$id"
                    val mapping = fetchAnimeSeasonMapping(
                        LoadData(id = lookup, originalAnimeId = lookup, kitsuId = id, isAnime = true),
                    )
                    val local = mapping?.takeIf {
                        it.kitsuId == id && it.tvdbId == expectedTvdb &&
                            it.tvdbSeason == season && it.tvdbAbsoluteOrder == false
                    }?.let { info ->
                        val first = info.tvdbFromEpisode ?: 1
                        (episode - first + 1).takeIf { episode >= first && it > 0 }
                    }
                    val video = local?.let { number ->
                        meta.get("videos")?.takeIf { it.isArray }?.filter { item ->
                            (item.get("episode").intOrNull() ?: item.get("number").intOrNull()) == number &&
                                (item.get("season").intOrNull() ?: 1) > 0 &&
                                item.get("id").textOrNull() == "kitsu:$id:$number"
                        }?.singleOrNull()
                    }
                    if (video != null) matches.add(AnimeEpisodeRoute(
                        mapping, id, local, video.get("absoluteEpisode").intOrNull()?.takeIf { it > 0 },
                        "KITSU_API_FRANCHISE"
                    ))
                }
                if (depth == 3) continue
                meta.get("links")?.takeIf { it.isArray }?.forEach { link ->
                    if (link.get("category").textOrNull()?.equals("Franchise", true) != true)
                        return@forEach
                    val relation = when {
                        link.get("name").textOrNull()?.startsWith("Sequel:", true) == true -> "Sequel"
                        link.get("name").textOrNull()?.startsWith("Prequel:", true) == true -> "Prequel"
                        else -> return@forEach
                    }
                    val nextId = link.get("url").textOrNull()
                        ?.takeIf { it.startsWith("stremio:///detail/series/kitsu:") }
                        ?.removePrefix("stremio:///detail/series/kitsu:")
                        ?.toIntOrNull()?.takeIf { it > 0 }?.toString() ?: return@forEach
                    links.add(nextId to relation)
                }
            }
            if (matches.size > 1) {
                return null
            }
            if (matches.size == 1) {
                val found = matches.single()
                return found
            }
            if (depth == 3) break
            val next = mutableListOf<String>()
            val ordered = if (preferred == null) links else
                links.sortedBy { if (it.second == preferred) 0 else 1 }
            for ((id, _) in ordered) {
                if (id in visited) continue
                if (visited.size > 12) {
                    return null
                }
                visited.add(id)
                next.add(id)
            }
            if (next.isEmpty()) break
            frontier = next
        }
        return null
    }

    private suspend fun resolveAnimeEpisodeRoute(loadData: LoadData): AnimeEpisodeRoute? {
        if (!(loadData.isAnime || loadData.originalAnimeId != null || loadData.anilistId != null ||
                loadData.malId != null || loadData.kitsuId != null || isLibraryAnimeId(loadData.id) ||
                (loadData.isCartoon && loadData.isAsian)) || loadData.episode == null) return null
        val origin = loadData.originalAnimeId ?: loadData.id.orEmpty()
        val source = origin.substringBefore(':').takeIf { it in animePrefixes }
        val sourceId = source?.let { origin.substringAfter(':').substringBefore(':').toIntOrNull() }
            ?.takeIf { it > 0 }
        val originalImdb = isOriginalImdbEpisode(loadData)
        val season = (if (originalImdb) originalImdbSeason(loadData) else
            loadData.imdbSeason ?: loadData.season)?.takeIf { it >= 0 }
        val episode = (if (originalImdb) trustedImdbStreamTuple(loadData)?.third else
            loadData.imdbEpisode ?: loadData.episode)?.takeIf { it > 0 }
        val imdb = trustedImdbStreamTuple(loadData)?.first
            ?: loadData.seriesImdbParent?.takeIf(IMDB_ID_REGEX::matches)
        // The input MAL/Kitsu/AniList identity already uses its title-local episode.
        if (source != null && sourceId != null) {
            val id = "$source:$sourceId"
            val mapped = fetchAnimeSeasonMapping(loadData.copy(
                id = id, originalAnimeId = id, imdbId = null, isAnime = true))
            val valid = when (source) {
                "kitsu" -> mapped?.kitsuId == sourceId.toString()
                "mal" -> mapped?.malId == sourceId
                else -> mapped?.aniListId == sourceId
            }
            val route = AnimeEpisodeRoute(if (valid) mapped else null,
                if (source == "kitsu") sourceId.toString() else if (valid) mapped?.kitsuId else null,
                loadData.episode.takeIf { it > 0 }, loadData.absoluteEpisode, "ORIGINAL_$source")
            return route
        }
        val found = if (imdb != null && season != null && episode != null) {
            val key = season to episode
            fetchKitsuApiImdbEpisodes(imdb, key)[key]?.let { row ->
                row.kitsuId?.let { id -> row.local?.let { Triple(id, it, row.absolute) } }
            }
        } else null
        if (found != null) {
            val kitsu = found.first
            val local = found.second
            val lookup = "kitsu:$kitsu"
            val mapped = fetchAnimeSeasonMapping(LoadData(id = lookup, originalAnimeId = lookup,
                kitsuId = kitsu, season = 1, episode = local, isAnime = true))
            val valid = mapped?.kitsuId == kitsu
            if (season == 0 && !valid) {
                return AnimeEpisodeRoute(null, null, null, null, "SPECIAL_UNVERIFIED")
            }
            val route = AnimeEpisodeRoute(if (valid) mapped else null, kitsu, local,
                found.third, "KITSU_API_IMDB")
            return route
        }
        if (originalImdb && season == 0) {
            return AnimeEpisodeRoute(null, null, null, null, "SPECIAL_UNVERIFIED")
        }
        val mapped = fetchAnimeSeasonMapping(loadData)
        val converted = if (season != null && episode != null) mapped?.tvdbRanges
            ?.mapNotNull { range ->
                val absolute = episode.toLong() - range.offset.toLong()
                if (range.season == season && absolute >= range.start.toLong() &&
                    (range.end == null || absolute <= range.end.toLong()) &&
                    absolute in 1L..Int.MAX_VALUE.toLong())
                    range to absolute.toInt() else null
            }?.singleOrNull() else null
        val local = converted?.let { (_, absolute) ->
            val first = mapped?.tvdbFromEpisode
            if (first != null) (episode!! - first + 1).takeIf { it > 0 } else absolute
        }?.takeIf { number -> mapped?.kitsuId?.let { kitsuApiEpisodeExists(it, number) } == true }
        // The IMDb lookup can select the wrong cour, or return no indexed season.
        // Resolve that ambiguity by asking AIO for the same TVDB S/E, never by
        // translating IMDb S17 to an assumed AIO season number.
        if (local == null && imdb != null && season != null && episode != null) {
            val fallbackMapping = if (mapped?.tvdbId != null) mapped else fetchAnimeSeasonMapping(
                loadData.copy(season = null, episode = null, imdbSeason = null, imdbEpisode = null),
            )
            val tvdbId = mapped?.tvdbId ?: fallbackMapping?.tvdbId
            if (tvdbId != null) {
                val tvdb = fetchAnimeSeasonMapping(
                    loadData.copy(imdbSeason = season, imdbEpisode = episode),
                    tvdbLookupId = tvdbId
                )
                // Local episode numbering is safe only with explicit non-absolute TVDB order.
                val tvdbEpisode = if (tvdb?.tvdbSeason == season &&
                    tvdb.tvdbId == tvdbId && tvdb.tvdbAbsoluteOrder == false) {
                    (episode - (tvdb.tvdbFromEpisode ?: 1) + 1).takeIf { it > 0 }
                } else null
                val kitsuId = tvdb?.kitsuId
                if (tvdbEpisode != null && kitsuId != null && kitsuApiEpisodeExists(kitsuId, tvdbEpisode)) {
                    val lookup = "kitsu:$kitsuId"
                    val fromKitsu = fetchAnimeSeasonMapping(LoadData(
                        id = lookup, originalAnimeId = lookup, kitsuId = kitsuId,
                        season = 1, episode = tvdbEpisode, isAnime = true
                    ))
                    val matches = fromKitsu?.kitsuId == kitsuId &&
                        fromKitsu.tvdbId == tvdbId &&
                        fromKitsu.tvdbSeason == season &&
                        (fromKitsu.aniListId == null || tvdb.aniListId == null ||
                            fromKitsu.aniListId == tvdb.aniListId) &&
                        (fromKitsu.malId == null || tvdb.malId == null ||
                            fromKitsu.malId == tvdb.malId)
                    val selected = if (matches) fromKitsu!! else tvdb
                    val route = AnimeEpisodeRoute(selected, kitsuId, tvdbEpisode, null, "AIO_TVDB_LOOKUP")
                    return route
                }
            }
            if (season > 0) {
                val simkl = try { withTimeoutOrNull(4_000L) {
                    val simklSeed = listOfNotNull(mapped, fallbackMapping).firstOrNull {
                        it.simklId != null && it.tvdbId == tvdbId
                    } ?: fetchAnimeSeasonMapping(
                        loadData.copy(season = null, episode = null, imdbSeason = null, imdbEpisode = null)
                    )?.takeIf { it.simklId != null && (tvdbId == null || it.tvdbId == tvdbId) }
                    if (simklSeed != null) resolveSimklFranchise(
                        simklSeed, imdb, simklSeed.tvdbId, season, episode
                    ) else null
                } } catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
                if (simkl != null) return simkl
            }
            val franchise = withTimeoutOrNull(15000L) {
                resolveKitsuApiFranchiseFallback(
                    mapped?.kitsuId ?: fallbackMapping?.kitsuId, tvdbId,
                    mapped?.tvdbSeason ?: fallbackMapping?.tvdbSeason, season, episode
                )
            }
            if (franchise != null) {
                return franchise
            }
        }
        val verified = local != null
        val route = AnimeEpisodeRoute(if (verified) mapped else null,
            if (verified) mapped?.kitsuId else null,
            local, converted?.second, if (verified) "AIO_TVDB" else "UNVERIFIED")
        return route
    }

    private data class IntegrationData(
        val imdbId: String?,
        val tmdbId: Int?,
        val kitsuId: String?,
        val isAnime: Boolean,
        val isMovie: Boolean,
        val title: String,
        val season: Int?,
        val episode: Int?,
        val imdbSeason: Int?,
        val imdbEpisode: Int?,
        val year: Int?,
        val airedYear: Int?,
        val malId: Int?, val aniListId: Int?,
        val tmdbSeason: Int?, val tmdbEpisode: Int?,
        val hasSeasonMapping: Boolean,
        val originalImdbEpisode: Boolean,
        val animeEpisode: Int? = null,
        val animeVia: String? = null,
        val streamTmdbVerified: Boolean = false
    )

    // Coordinates already supplied by a provider must not receive a second offset.
    private fun imdbEpisodeCoordinates(loadData: LoadData, route: AnimeEpisodeRoute?): Triple<String, Int, Int>? {
        trustedImdbStreamTuple(loadData)?.let { return it }
        val explicitId = loadData.seriesImdbParent?.takeIf { IMDB_ID_REGEX.matches(it) }
        val explicitSeason = loadData.imdbSeason?.takeIf { it >= 0 }
        val explicitEpisode = loadData.imdbEpisode?.takeIf { it > 0 }
        if (explicitId != null && explicitSeason != null && explicitEpisode != null)
            return Triple(explicitId, explicitSeason, explicitEpisode)
        val mapped = route?.mapping ?: return null
        val local = route.episode?.takeIf { it > 0 } ?: return null
        val id = mapped.alternateImdbId ?: mapped.imdbId ?: return null
        val season = mapped.imdbSeason ?: mapped.tvdbSeason ?: mapped.traktSeason ?: mapped.tmdbSeason ?: return null
        if (local in mapped.nonImdbEpisodes) return null
        val episode = (mapped.alternateImdbFromEpisode ?: 1).toLong() + local - 1 -
            mapped.nonImdbEpisodes.count { it < local }
        return episode.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.let { Triple(id, season, it.toInt()) }
    }

    private fun integrationData(
        loadData: LoadData,
        targetType: String,
        globalId: String?,
        globalSeason: Int?,
        globalEpisode: Int?,
        mapping: AnimeSeasonMapping? = null,
        route: AnimeEpisodeRoute? = null
    ): IntegrationData {
        val verifiedMediaType = verifiedNonstandardMediaType(loadData, loadData.type ?: targetType)
        val verifiedMovie = verifiedMediaType == "movie"
        val originalImdbEpisode = !verifiedMovie && isOriginalImdbEpisode(loadData)
        val candidates = if (originalImdbEpisode)
            listOf(loadData.id, loadData.imdbId, globalId, mapping?.imdbId)
        else listOf(mapping?.imdbId, loadData.imdbId, globalId, loadData.id)
        val imdbCoordinates = if (verifiedMovie) null else imdbEpisodeCoordinates(loadData, route)
        val imdbId = imdbCoordinates?.first ?: if (verifiedMovie || targetType == "movie") candidates
            .firstNotNullOfOrNull { candidate ->
                candidate?.substringBefore(':')?.takeIf { IMDB_ID_REGEX.matches(it) }
            } else loadData.seriesImdbParent?.takeIf { IMDB_ID_REGEX.matches(it) }
        val savedTmdb = loadData.tmdbId != null && loadData.streamTmdbSeason != null &&
            loadData.streamTmdbEpisode != null
        val tmdbId = loadData.tmdbId?.takeIf { savedTmdb } ?: mapping?.tmdbId ?: loadData.tmdbId?.takeIf { it > 0 }
            ?: loadData.id?.takeIf { it.startsWith("tmdb:") }
                ?.removePrefix("tmdb:")?.substringBefore(':')?.toIntOrNull()?.takeIf { it > 0 }
        val kitsuId = (if (route != null) route.kitsuId?.takeIf { route.episode != null }
            else mapping?.kitsuId ?: loadData.kitsuId
                ?: loadData.originalAnimeId?.takeIf { it.startsWith("kitsu:") }
                ?: loadData.id?.takeIf { it.startsWith("kitsu:") }?.removePrefix("kitsu:"))
            ?.removePrefix("kitsu:")?.substringBefore(':')
            ?.takeIf { it.isNotBlank() && it.all { digit -> digit.isDigit() } }
        val isAnime = loadData.isAnime ||
            isLibraryAnimeId(loadData.id) || isLibraryAnimeId(loadData.originalAnimeId) ||
            kitsuId != null || loadData.anilistId != null || loadData.malId != null ||
            (loadData.isCartoon && loadData.isAsian)
        val isMovie = verifiedMediaType?.let { it == "movie" }
            ?: (targetType == "movie" || (loadData.season == null && loadData.episode == null))
        val sourceIsLocal = isLibraryAnimeId(loadData.originalAnimeId ?: loadData.id)
        val absolute = route?.absolute ?: loadData.absoluteEpisode
        val range = absolute?.let { n -> mapping?.tmdbRanges?.singleOrNull {
            n >= it.start && (it.end == null || n <= it.end)
        } }?.takeIf { absolute != route?.episode || !sourceIsLocal }
        val mappedTmdbSeason = range?.season ?: mapping?.tmdbSeason
        val mappedTmdbEpisode = if (range != null) absolute else route?.episode?.let { local ->
            mapping?.tmdbFromEpisode?.let { first ->
                (first.toLong() + local - 1).takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
            } ?: if (originalImdbEpisode && mappedTmdbSeason == originalImdbSeason(loadData)) loadData.episode
                else null
        }
        val explicitTmdb = loadData.id?.takeIf { it.startsWith("tmdb:") }?.split(':')
            ?.takeIf { it.size == 4 && it[1].toIntOrNull() == tmdbId }
        val tmdbSeason = if (verifiedMovie) null else if (savedTmdb) loadData.streamTmdbSeason else
            mappedTmdbSeason ?: explicitTmdb?.get(2)?.toIntOrNull()
                ?: if (!isAnime) globalSeason else null
        val tmdbEpisode = if (verifiedMovie) null else if (savedTmdb) loadData.streamTmdbEpisode else
            mappedTmdbEpisode ?: explicitTmdb?.get(3)?.toIntOrNull()
                ?: if (!isAnime) globalEpisode else null
        return IntegrationData(
            imdbId = imdbId,
            tmdbId = tmdbId,
            kitsuId = kitsuId,
            isAnime = isAnime,
            isMovie = isMovie,
            title = mapping?.title?.takeIf { it.isNotBlank() }
                ?: loadData.englishTitle?.takeIf { it.isNotBlank() }
                ?: loadData.title?.takeIf { it.isNotBlank() }
                ?: loadData.originalTitle?.takeIf { it.isNotBlank() }
                ?: loadData.id ?: "Unknown",
            season = if (isMovie) null else if (route?.episode != null) 1
                else if (originalImdbEpisode) originalImdbSeason(loadData)
                else if (mapping != null) 1 else loadData.season?.takeIf { it >= 0 } ?: globalSeason,
            episode = if (isMovie) null else route?.episode
                ?: loadData.episode?.takeIf { it > 0 } ?: globalEpisode,
            imdbSeason = if (isMovie) null else imdbCoordinates?.second
                ?: if (sourceIsLocal || mapping != null) null else loadData.imdbSeason?.takeIf { it >= 0 } ?: globalSeason,
            imdbEpisode = if (isMovie) null else imdbCoordinates?.third
                ?: if (sourceIsLocal || mapping != null) null else loadData.imdbEpisode?.takeIf { it > 0 } ?: globalEpisode,
            year = loadData.year,
            airedYear = loadData.airedYear,
            malId = if (route != null) {
                if (route.episode != null) route.mapping?.malId
                    ?: (loadData.originalAnimeId ?: loadData.id)?.takeIf { it.startsWith("mal:") }
                        ?.substringAfter(':')?.substringBefore(':')?.toIntOrNull()
                else null
            } else if (mapping != null) mapping.malId
                else if (loadData.originalAnimeId != null || (loadData.season ?: 1) > 1) null else loadData.malId,
            aniListId = if (route != null) {
                if (route.episode != null) route.mapping?.aniListId
                    ?: (loadData.originalAnimeId ?: loadData.id)?.takeIf { it.startsWith("anilist:") }
                        ?.substringAfter(':')?.substringBefore(':')?.toIntOrNull()
                else null
            } else if (mapping != null) mapping.aniListId
                else if (loadData.originalAnimeId != null || (loadData.season ?: 1) > 1) null else loadData.anilistId,
            tmdbSeason = tmdbSeason,
            tmdbEpisode = tmdbEpisode,
            hasSeasonMapping = mapping != null,
            originalImdbEpisode = originalImdbEpisode,
            animeEpisode = route?.episode,
            animeVia = route?.via,
            streamTmdbVerified = tmdbId != null && (savedTmdb ||
                tmdbId == loadData.verifiedStreamTmdbId ||
                tmdbId == mapping?.tmdbId && mappedTmdbSeason != null && mappedTmdbEpisode != null ||
                loadData.id?.takeIf { it.startsWith("tmdb:") }?.substringAfter(':')
                    ?.substringBefore(':')?.toIntOrNull() == tmdbId)
        )
    }

    private fun cinePayload(
        loadData: LoadData,
        targetType: String,
        media: IntegrationData,
        animeRoute: Boolean,
        japaneseTitle: Boolean = false,
        standardImdbRoute: Boolean = false
    ): Map<String, Any?> {
        val title = if (japaneseTitle) loadData.originalTitle?.takeIf { it.isNotBlank() }
            ?: media.title else media.title
        val tmdbRoute = !animeRoute && !standardImdbRoute &&
            media.tmdbId != null && media.tmdbSeason != null && media.tmdbEpisode != null
        val requestImdbId = if (tmdbRoute) null else media.imdbId
        val requestTmdbId = if (standardImdbRoute || animeRoute && media.animeEpisode != null &&
            (media.tmdbSeason != media.season || media.tmdbEpisode != media.episode)) null else media.tmdbId
        val originalYear = if (media.isAnime && (media.hasSeasonMapping || (media.season ?: 0) > 1))
            media.airedYear ?: media.year else media.year
        return mapOf(
            "title" to title,
            "id" to (requestImdbId ?: ""),
            "tmdbId" to requestTmdbId,
            "tvtype" to targetType,
            "year" to originalYear?.toString(),
            "season" to (if (tmdbRoute) media.tmdbSeason
                else if (standardImdbRoute) media.imdbSeason else media.season),
            "episode" to (if (tmdbRoute) media.tmdbEpisode
                else if (standardImdbRoute) media.imdbEpisode else media.episode),
            "firstAired" to loadData.firstAired,
            "isAnime" to media.isAnime,
            "isBollywood" to loadData.isBollywood,
            "isAsian" to loadData.isAsian,
            "isCartoon" to loadData.isCartoon,
            "imdb_id" to requestImdbId,
            "imdbSeason" to media.imdbSeason,
            "imdbEpisode" to media.imdbEpisode,
            "isKitsu" to animeRoute,
            "anilistId" to media.aniListId,
            "malId" to media.malId,
            "kitsuId" to media.kitsuId
        )
    }

    private fun streamPlayVerifiedTmdb(media: IntegrationData): Int? =
        media.tmdbId?.takeIf { media.streamTmdbVerified }

    private fun streamPlayPayload(
        loadData: LoadData,
        targetType: String,
        media: IntegrationData,
        generalAnimeRoute: Boolean = false,
        imdbOnlyRoute: Boolean = false
    ): Map<String, Any?> {

        val verifiedTmdb = streamPlayVerifiedTmdb(media)
        val tmdbRoute = generalAnimeRoute && !imdbOnlyRoute &&
            verifiedTmdb != null && media.tmdbSeason != null && media.tmdbEpisode != null
        val standardImdb = !media.isAnime && media.imdbId != null
        val season = if (imdbOnlyRoute) media.imdbSeason
            else if (tmdbRoute) media.tmdbSeason
            else if (standardImdb) media.imdbSeason ?: media.season else media.season
        val episode = if (imdbOnlyRoute) media.imdbEpisode
            else if (tmdbRoute) media.tmdbEpisode
            else if (standardImdb) media.imdbEpisode ?: media.episode else media.episode
        // StreamPlay's one episode field is shared by IMDb and anime providers.
        val requestImdbId = if (imdbOnlyRoute) media.imdbId
            else if (generalAnimeRoute || media.animeEpisode != null) null else media.imdbId
        val year = if (media.isAnime && (media.hasSeasonMapping || (media.season ?: 0) > 1))
            media.airedYear ?: media.year else media.year
        return mapOf(
            "id" to if (imdbOnlyRoute || (!generalAnimeRoute && media.animeEpisode != null))
                null else verifiedTmdb,
            "imdbId" to requestImdbId,
            "type" to targetType,
            "season" to season,
            "episode" to episode,
            "aniId" to media.aniListId?.toString(),
            "title" to media.title,
            "year" to year,
            "orgTitle" to loadData.originalTitle,
            "isAnime" to (media.isAnime && !generalAnimeRoute),
            "airedYear" to media.airedYear,
            "lastSeason" to (media.season?.takeIf { it > 1 } ?: 1),
            "jpTitle" to loadData.originalTitle,
            "date" to loadData.firstAired,
            "airedDate" to loadData.firstAired,
            "isAsian" to loadData.isAsian,
            "isBollywood" to loadData.isBollywood,
            "isCartoon" to loadData.isCartoon,
            "isMovie" to media.isMovie
        )
    }

    private data class IntegrationStremioAddon(
        val name: String,
        val url: String,
        val subtitleOnly: Boolean,
        val fromCineStream: Boolean,
        val cineInlineSubtitles: Boolean = false
    )

    private fun getActualStremioAddonName(addonUrl: String): String? {
        val context = CloudStreamApp.context ?: return null
        val manifestPrefs = context.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
        val manifestJson = manifestPrefs.getString(stremioCatalogKey(addonUrl), null)
        val manifestName = manifestJson?.let { raw ->
            runCatching { parseJson<JsonNode>(raw).get("name").textOrNull()?.trim() }.getOrNull()
        }
        if (!manifestName.isNullOrBlank() && !manifestName.equals("StremioC", true)) return manifestName

        return getSyncSettings().declaredNames[stremioManifestUrl(addonUrl)]
    }

    private fun isCatalogIntegrationEnabled(prefKey: String, catalogUrl: String?): Boolean {
        val url = catalogUrl?.takeIf { it.isNotBlank() } ?: mainUrl
        if (url.isBlank()) return isIntegrationEnabled(prefKey)
        val settings = getSyncSettings()
        val key = url.cleanBaseUrl().lowercase()
        val state = when (prefKey) {
            "cinestream_integration_enabled" -> settings.cineStreamIntegrationMap[key]
            "streamplay_integration_enabled" -> settings.streamPlayIntegrationMap[key]
            "vixsrc_integration_enabled" -> settings.vixSrcIntegrationMap[key]
            else -> null
        }
        return state ?: isIntegrationEnabled(prefKey)
    }

    private fun getIntegrationStremioAddons(catalogUrl: String): List<IntegrationStremioAddon> {
        val context = CloudStreamApp.context ?: return emptyList()
        val addons = linkedMapOf<Pair<String, Boolean>, IntegrationStremioAddon>()

        if (isCatalogIntegrationEnabled("cinestream_integration_enabled", catalogUrl) && getCineStreamProvider() != null) {
            getKey<String>("stremio_addons")
                ?.lineSequence()
                ?.filter { it.isNotBlank() }
                ?.map { it.split("|") }
                ?.filter { it.size >= 3 }
                ?.filter { parts ->
                    val key = "stremio_${parts[0].trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')}"
                    getKey<Boolean>(key) != false
                }
                ?.forEach { parts ->
                    val url = parts[1].trim().takeIf(String::isNotBlank) ?: return@forEach
                    val subtitleOnly = parts[2].equals("SUBTITLE", ignoreCase = true)
                    addons.putIfAbsent(
                        url to subtitleOnly,
                        IntegrationStremioAddon(parts[0].trim().ifBlank { url }, url, subtitleOnly, true,
                            parts[2].trim().uppercase() in setOf("HTTPS", "DEBRID"))
                    )
                }
        }

        if (isCatalogIntegrationEnabled("streamplay_integration_enabled", catalogUrl) && getStreamPlayProvider() != null) {
            val raw = context.getSharedPreferences("StreamPlay", Context.MODE_PRIVATE)
                .getString("streamplay_stremio_addon_saved_links", null)

            runCatching {
                val root = raw?.let { parseJson<JsonNode>(it) }
                if (root != null && root.isArray) {
                    root.forEach { item ->
                        val url = item.get("link").textOrNull()?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
                        val subtitleOnly = item.get("type").textOrNull()?.equals("SUBTITLE", ignoreCase = true) == true
                        val name = item.get("name").textOrNull()?.trim()?.takeIf { it.isNotBlank() } ?: url
                        addons.putIfAbsent(
                            url to subtitleOnly,
                            IntegrationStremioAddon(name, url, subtitleOnly, false)
                        )
                    }
                }
            }
        }

        return addons.values.filter { isCatalogAddonEnabled(it.url) }
    }

    private suspend fun invokeTmdbStremioIntegrationFallback(
        targetType: String,
        media: IntegrationData,
        addons: List<IntegrationStremioAddon>,
        emitRanked: (SubtitleFile, String?, Int) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!media.imdbId.isNullOrBlank() && (media.isMovie || media.imdbSeason != null && media.imdbEpisode != null)) {
            return
        }

        val tmdbId = media.tmdbId ?: run {
            return
        }
        val stremioId = if (targetType == "series") {
            val season = media.tmdbSeason ?: run {
                return
            }
            val episode = media.tmdbEpisode ?: run {
                return
            }
            "tmdb:$tmdbId:$season:$episode"
        } else {
            "tmdb:$tmdbId"
        }
        val encodedId = stremioId.urlEncodeLocal()

        supervisorScope {
            addons.map { addon ->
                async(Dispatchers.IO) {
                    runSuspendCatching {
                        val cleanBaseUrl = addon.url.fixSourceUrl().cleanBaseUrl()
                        if (cleanBaseUrl.isBlank()) return@runSuspendCatching

                        val querySuffix = addon.url.querySuffix()

                        if (addon.subtitleOnly) {
                            val requestUrl = "$cleanBaseUrl/subtitles/$targetType/${encodedId}.json$querySuffix"
                            val text = customSession.get(requestUrl, timeout = SUBTITLE_REQUEST_TIMEOUT_SECONDS).text
                            val res = if (text.isNotBlank()) parseJson<SubtitlesResponse>(text) else null
                            res?.subtitles?.forEachIndexed { position, sub ->
                                sub.toCloudStreamSubtitle(addon.name)?.let { subFile ->
                                    emitRanked(subFile, addon.url, if (addon.fromCineStream) 1 else 2)
                                }
                            }
                        } else {
                            val requestUrl = "$cleanBaseUrl/stream/$targetType/${encodedId}.json$querySuffix"
                            val response = customSession.get(requestUrl, headers = streamMetadataHeaders(addon.url), timeout = STREAM_REQUEST_TIMEOUT_SECONDS)
                            val text = response.text
                            val res = parseStreams(text, response.code, "integrated", addon.url)
                            res?.streams?.forEach { stream ->
                                stream.runCallback(
                                    this@StremioC,
                                    addon.name,
                                    { subFile -> emitRanked(subFile, addon.url, if (addon.fromCineStream) 1 else 2) },
                                    callback,
                                    addonUrl = addon.url
                                )
                            }
                        }
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                        android.util.Log.w("StremioC", "Addon stream request failed: ${error.javaClass.simpleName}")
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun invokeCineStream(
        loadData: LoadData,
        targetType: String,
        mediaFor: suspend (String) -> IntegrationData,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        inlineSubtitleLoader: suspend (Map<String, Any?>) -> Unit,
    ) {
        if (!isCatalogIntegrationEnabled("cinestream_integration_enabled", loadData.addonUrl)) {
            return
        }
        if (targetType != "movie" && targetType != "series") {
            return
        }

        try {
            val cineStreamProvider = getCineStreamProvider() ?: run {
                return
            }
            val media = mediaFor(targetType)
            val originalSpecial = media.originalImdbEpisode && media.imdbSeason == 0
            val linksFound = java.util.concurrent.atomic.AtomicInteger(0)
            val trackedCallback: (ExtractorLink) -> Unit = { link ->
                linksFound.incrementAndGet()
                callback(link)
            }
            suspend fun callCine(
                animeRoute: Boolean,
                japaneseTitle: Boolean = false,
                standardImdbRoute: Boolean = false
            ) {
                try {
                    val payload = cinePayload(loadData, targetType, media, animeRoute,
                        japaneseTitle, standardImdbRoute)
                    supervisorScope {
                        launch { inlineSubtitleLoader(payload) }
                        withIntegratedSource("cine") { cineStreamProvider.loadLinks(
                            payload.toJson(), isCasting, subtitleCallback, trackedCallback
                        ) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                }
            }

            if (media.isAnime) {

                withTimeoutOrNull(60000L) {
                    supervisorScope {
                        val anime = if (media.hasSeasonMapping || (!originalSpecial && loadData.originalAnimeId == null && (media.season ?: 1) <= 1))
                            async(Dispatchers.IO) { callCine(animeRoute = true) } else null
                        val standard = if (media.hasSeasonMapping && media.tmdbId != null &&
                            media.tmdbSeason != null && media.tmdbEpisode != null ||
                            !media.hasSeasonMapping && !originalSpecial && loadData.originalAnimeId == null && (media.season ?: 1) <= 1)
                            async(Dispatchers.IO) { callCine(animeRoute = false) } else null
                        val mappedImdb = if (
                            media.imdbId != null && media.imdbSeason != null && media.imdbEpisode != null &&
                            (media.hasSeasonMapping || originalSpecial ||
                                (loadData.originalAnimeId == null && (media.season ?: 1) > 1) ||
                                (media.tmdbId != null && (media.imdbSeason != media.season || media.imdbEpisode != media.episode)))
                        ) async(Dispatchers.IO) {
                            callCine(animeRoute = false, standardImdbRoute = true)
                        } else null
                        listOfNotNull(anime, standard, mappedImdb).awaitAll()
                    }
                }
                if (linksFound.get() == 0 && media.hasSeasonMapping &&
                    !loadData.originalTitle.isNullOrBlank() &&
                    !loadData.originalTitle.equals(media.title, ignoreCase = true)
                ) {
                    withTimeoutOrNull(15000L) {
                        callCine(animeRoute = true, japaneseTitle = true)
                    }
                }
            } else {
                withTimeoutOrNull(60000L) { callCine(animeRoute = false) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    private suspend fun invokeStreamPlay(
        loadData: LoadData,
        targetType: String,
        mediaFor: suspend (String) -> IntegrationData,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!isCatalogIntegrationEnabled("streamplay_integration_enabled", loadData.addonUrl)) {
            return
        }
        if (targetType != "movie" && targetType != "series") {
            return
        }

        try {
            val media = mediaFor(targetType)
            val originalSpecial = media.originalImdbEpisode && media.imdbSeason == 0
            val streamPlayProvider = getStreamPlayProvider()
            suspend fun callIntegratedProvider(provider: MainAPI,
                payload: Map<String, Any?>, source: String) {
                withIntegratedSource(source) {
                    provider.loadLinks(payload.toJson(), isCasting, subtitleCallback, callback)
                }
            }
            suspend fun callStreamPlay(payload: Map<String, Any?>) {
                val provider = streamPlayProvider ?: return
                callIntegratedProvider(provider, payload, "streamplay")
            }
            if (!media.isAnime) {
                val kitsu = loadData.streamKitsuId?.takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true }
                val local = loadData.streamKitsuEpisode?.takeIf { it > 0 }
                val eligible = targetType == "series" && !originalSpecial && kitsu != null && local != null &&
                    trustedImdbStreamTuple(loadData)?.second?.let { it > 0 } == true
                supervisorScope {
                    val supplemental = if (eligible && kitsu != null && local != null) async(Dispatchers.IO) {
                        try {
                            val animeProvider = getStreamPlayAnimeProvider() ?: return@async
                            val lookup = "kitsu:$kitsu"
                            val mapping = fetchAnimeSeasonMapping(LoadData(id = lookup, originalAnimeId = lookup,
                                kitsuId = kitsu, season = 1, episode = local, isAnime = true))
                            val accepted = mapping?.takeIf { it.kitsuId == kitsu && (it.malId ?: 0) > 0 }
                            if (accepted != null) withTimeoutOrNull(60000L) {
                                val payload = mapOf("type" to targetType, "season" to 1, "episode" to local,
                                    "aniId" to accepted.aniListId, "malId" to accepted.malId,
                                    "title" to (accepted.title ?: media.title), "year" to (media.airedYear ?: media.year),
                                    "orgTitle" to loadData.originalTitle, "jpTitle" to loadData.originalTitle,
                                    "isAnime" to true, "airedYear" to media.airedYear, "lastSeason" to 1,
                                    "date" to loadData.firstAired, "airedDate" to loadData.firstAired,
                                    "isAsian" to loadData.isAsian, "isBollywood" to loadData.isBollywood,
                                    "isCartoon" to loadData.isCartoon)
                                callIntegratedProvider(animeProvider, payload, "anime")
                            }
                        } catch (e: CancellationException) { throw e }
                          catch (e: Exception) {
                              android.util.Log.w("StremioC", "StreamPlay-Anime request failed: ${e.javaClass.simpleName}")
                          }
                    } else null
                    if (streamPlayProvider != null) withTimeoutOrNull(60000L) {
                        callStreamPlay(streamPlayPayload(loadData, targetType, media))
                    }
                    supplemental?.await()
                }
                return
            }

            supervisorScope {

                val dedicatedProvider = getStreamPlayAnimeProvider()
                val dedicatedEligible = media.hasSeasonMapping || (!originalSpecial && loadData.originalAnimeId == null && (media.season ?: 1) <= 1)
                val dedicatedAnime = dedicatedProvider?.takeIf { dedicatedEligible }?.let { animeProvider ->
                    async(Dispatchers.IO) {
                        try {
                            val animePayload = mapOf(
                                "imdbId" to media.imdbId?.takeIf { media.animeEpisode == null ||
                                    media.imdbSeason == 1 && media.imdbEpisode == media.animeEpisode },
                                "tmdbId" to streamPlayVerifiedTmdb(media)?.takeIf { media.animeEpisode == null ||
                                    media.tmdbSeason == 1 && media.tmdbEpisode == media.animeEpisode },
                                "type" to targetType,
                                "season" to (if (media.animeEpisode != null) 1 else media.season),
                                "episode" to media.episode,
                                "aniId" to media.aniListId,
                                "malId" to media.malId,
                                "title" to media.title,
                                "year" to (media.airedYear ?: media.year),
                                "orgTitle" to loadData.originalTitle,
                                "isAnime" to true,
                                "airedYear" to media.airedYear,
                                "lastSeason" to (media.season?.takeIf { it > 1 } ?: 1),
                                "jpTitle" to loadData.originalTitle,
                                "date" to loadData.firstAired,
                                "airedDate" to loadData.firstAired,
                                "isAsian" to loadData.isAsian,
                                "isBollywood" to loadData.isBollywood,
                                "isCartoon" to loadData.isCartoon
                            )
                            withTimeoutOrNull(60000L) {
                                callIntegratedProvider(animeProvider, animePayload, "anime")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                        }
                    }
                }
                if (streamPlayProvider != null) {
                    val animeEligible = media.animeEpisode != null ||
                        (!originalSpecial && loadData.originalAnimeId == null && (media.season ?: 1) <= 1)
                    val anime = async(Dispatchers.IO) {
                        try {
                            if (animeEligible) withTimeoutOrNull(60000L) {
                                callStreamPlay(streamPlayPayload(loadData, targetType, media))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                        }
                    }
                    val general = if (media.hasSeasonMapping && media.tmdbSeason != null && media.tmdbEpisode != null && streamPlayVerifiedTmdb(media) != null ||
                        !media.hasSeasonMapping && !originalSpecial && loadData.originalAnimeId == null && (media.season ?: 1) <= 1 &&
                        (media.imdbId != null || streamPlayVerifiedTmdb(media) != null)) {
                        async(Dispatchers.IO) {
                            try {
                                withTimeoutOrNull(60000L) {
                                    callStreamPlay(streamPlayPayload(
                                        loadData, targetType, media, generalAnimeRoute = true))
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                            }
                        }
                    } else null
                    val imdbGeneral = if (media.imdbId != null &&
                        media.imdbSeason != null && media.imdbEpisode != null &&
                        (media.hasSeasonMapping || originalSpecial ||
                            (loadData.originalAnimeId == null && (media.season ?: 1) > 1))) {
                        async(Dispatchers.IO) {
                            runSuspendCatching {
                                withTimeoutOrNull(60000L) {
                                    callStreamPlay(streamPlayPayload(loadData, targetType, media,
                                        generalAnimeRoute = true, imdbOnlyRoute = true))
                                }
                            }
                        }
                    } else null
                    anime.await()
                    general?.await()
                    imdbGeneral?.await()
                }
                dedicatedAnime?.await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
        }
    }

    data class LoadData(
        @JsonProperty("type") val type: String? = null, 
        @JsonProperty("id") val id: String? = null, 
        @JsonProperty("season") val season: Int? = null, 
        @JsonProperty("episode") val episode: Int? = null, 
        @JsonProperty("imdbId") val imdbId: String? = null, 
        @JsonProperty("year") val year: Int? = null, 
        @JsonProperty("title") val title: String? = null, 
        @JsonProperty("tmdbId") val tmdbId: Int? = null, 
        @JsonProperty("isAnime") val isAnime: Boolean = false,
        @JsonProperty("isBollywood") val isBollywood: Boolean = false,
        @JsonProperty("isAsian") val isAsian: Boolean = false,
        @JsonProperty("isCartoon") val isCartoon: Boolean = false,
        @JsonProperty("firstAired") val firstAired: String? = null,
        @JsonProperty("airedYear") val airedYear: Int? = null, 
        @JsonProperty("originalTitle") val originalTitle: String? = null, 
        @JsonProperty("englishTitle") val englishTitle: String? = null, 
        @JsonProperty("imdbSeason") val imdbSeason: Int? = null,
        @JsonProperty("imdbEpisode") val imdbEpisode: Int? = null,
        @JsonProperty("anilistId") val anilistId: Int? = null,
        @JsonProperty("malId") val malId: Int? = null,
        @JsonProperty("kitsuId") val kitsuId: String? = null,
        @JsonProperty("addonUrl") val addonUrl: String? = null,
        @JsonProperty("watchProgressAllowed") val watchProgressAllowed: Boolean? = null,
        @JsonProperty("watchProgressPreferKitsu") val watchProgressPreferKitsu: Boolean? = null,
        @JsonProperty("originalAnimeId") @JsonAlias("originalKitsuId") val originalAnimeId: String? = null, 
        @JsonProperty("embeddedStreams") val embeddedStreams: String? = null,
        @JsonProperty("embeddedStreamTitle") val embeddedStreamTitle: String? = null,
        @JsonProperty("streamImdbEpisodeId") val streamImdbEpisodeId: String? = null,
        @JsonProperty("seriesImdbParent") val seriesImdbParent: String? = null,
        @JsonProperty("verifiedStreamTmdbId") val verifiedStreamTmdbId: Int? = null,
        @JsonProperty("streamKitsuId") val streamKitsuId: String? = null,
        @JsonProperty("streamKitsuEpisode") val streamKitsuEpisode: Int? = null,
        @JsonProperty("episodeImdbId") val episodeImdbId: String? = null,
        @JsonProperty("streamTmdbSeason") val streamTmdbSeason: Int? = null,
        @JsonProperty("streamTmdbEpisode") val streamTmdbEpisode: Int? = null,
        @JsonProperty("absoluteEpisode") val absoluteEpisode: Int? = null,
        @JsonProperty("metadataTmdbType") val metadataTmdbType: String? = null
    )

    data class Manifest(val catalogs: List<Catalog>, val id: String? = null)

    data class Extra(
        @JsonProperty("name") val name: String?, 
        @JsonProperty("isRequired") val isRequired: Boolean? = false,
        @JsonProperty("options") val options: List<String>? = null,
        @JsonProperty("default") val defaultValue: String? = null
    )

    data class Catalog(
        @JsonProperty("name") var name: String? = null, 
        @JsonProperty("id") val id: String? = null, 
        @JsonProperty("type") val type: String? = null, 
        @JsonProperty("types") val parsedTypes: List<String>? = null, 
        @JsonProperty("extra") val extra: List<Extra>? = null, 
        @JsonProperty("extraSupported") val extraSupported: List<String>? = null,
        @JsonProperty("genres") val genres: List<String>? = null,
        @JsonProperty("extraRequired") val extraRequired: List<String>? = null,
        @JsonProperty("background") val background: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("showInHome") val showInHome: Boolean? = null
    ) {
        fun supportsExtra(name: String): Boolean = if (extra != null) {
            extra.any { it.name == name }
        } else extraSupported?.contains(name) == true || extraRequired?.contains(name) == true ||
            (name == "genre" && !genres.isNullOrEmpty())

        fun browseGenres(): List<String> = if (!supportsExtra("genre")) emptyList() else
            (extra?.find { it.name == "genre" }?.options?.takeIf { it.isNotEmpty() }
                ?: genres.orEmpty()).filter { it.isNotBlank() }.distinct()

        fun browseBlockReason(): String? {
            val required = extra.orEmpty().filter { it.isRequired == true }.mapNotNull { it.name } + extraRequired.orEmpty()
            val unsupported = required.filter { it != "genre" && it != "skip" }
            return when {
                "search" in unsupported -> "This catalog requires a search. Use the regular search screen."
                unsupported.isNotEmpty() -> "Required filters are not supported: ${unsupported.joinToString()}"
                requiresExtra("genre") && browseGenres().isEmpty() -> "This catalog requires a genre but provides no genre options."
                required.any { !supportsExtra(it) } -> "Inconsistent required filters in the manifest."
                else -> null
            }
        }

        internal fun browsePath(genre: String?, offset: Int): String {
            require(!id.isNullOrBlank() && !type.isNullOrBlank()) { "Invalid catalog" }
            require(offset >= 0 && (offset == 0 || supportsExtra("skip"))) { "Pagination is not supported" }
            require(browseBlockReason() == null) { browseBlockReason().orEmpty() }
            require(!requiresExtra("genre") || genre != null) { "Choose a genre" }
            require(genre == null || (supportsExtra("genre") && genre in browseGenres())) { "Invalid genre" }
            val extras = buildList {
                genre?.let { add("genre=${it.urlEncodeLocal()}") }
                if (supportsExtra("skip") && (offset > 0 || requiresExtra("skip"))) add("skip=$offset")
            }.joinToString("&")
            return "/catalog/${type.urlEncodeLocal()}/${id.urlEncodeLocal()}" +
                (if (extras.isEmpty()) "" else "/$extras") + ".json"
        }

        fun requiresExtra(name: String): Boolean =
            extra?.any { it.name == name && it.isRequired == true } == true ||
                extraRequired?.contains(name) == true

        fun homeGenre(): String? = if (requiresExtra("genre")) {
            val options = browseGenres()
            options.firstOrNull { it.equals("None", ignoreCase = true) }
                ?: options.firstOrNull { it.equals("All", ignoreCase = true) }
        } else null

        fun homeSelectable(): Boolean = supportsHome() && (!requiresExtra("skip") || supportsExtra("skip"))

        fun supportsHome(): Boolean {
            if (type.equals("collection", true)) return !id.isNullOrBlank() && browseBlockReason() == null
            if (showInHome == false) return false
            val required = extra.orEmpty().filter { it.isRequired == true }.mapNotNull { it.name } +
                extraRequired.orEmpty()
            return !id.isNullOrBlank() && required.all { it == "genre" || it == "skip" } &&
                (!requiresExtra("genre") || homeGenre() != null)
        }

        val activeTypes: List<String> get() = if (!parsedTypes.isNullOrEmpty()) parsedTypes else listOfNotNull(type)

        fun getGenresList(): List<String> {
            val list = mutableListOf<String>()
            genres?.let { list.addAll(it) }
            if (list.isEmpty()) {
                extra?.find { it.name == "genre" }?.options?.let { list.addAll(it) }
            }
            return list
        }

        fun supportsSearch(): Boolean = extra?.any { it.name == "search" } == true || extraSupported?.contains("search") == true

        private suspend fun fetchMetas(provider: StremioC, path: String): List<CatalogEntry> {
            return try {
                val text = StremioC.customSession.get(provider.buildUrl(path), timeout = 120L).text
                if (text.isNotBlank()) parseJson<CatalogResponse>(text).metas ?: emptyList() else emptyList()
            } catch (e: Throwable) { emptyList() }
        }

        suspend fun search(query: String, provider: StremioC, resultProvider: StremioC = provider): List<SearchResponse> {
            val originalType = type ?: "movie"
            val cardType = stremioCatalogCardType(originalType, provider.catalogTypeOverride(id.orEmpty(), originalType))
            val allMetasWithType = coroutineScope {
                activeTypes.map { type ->
                    async(Dispatchers.IO) {
                        val path = "/catalog/${type}/${id}/search=${query.urlEncodeLocal()}.json"
                        fetchMetas(provider, path).map { it to type }
                    }
                }.awaitAll().flatten()
            }
            return allMetasWithType.filterNot { (meta, type) -> (meta.type ?: type).equals("collection", true) }
                .distinctBy { it.first.id }.map { (meta, type) ->
                meta.toSearchResponse(resultProvider, typeName = type, cardType = cardType)
            }
        }

    }

    private data class HomeCatalogResponse(
        @JsonProperty("metas") val metas: List<HomeCatalogEntry>? = null
    )

    private data class HomeCatalogEntry(
        @JsonProperty("landscapePoster") val landscapePoster: String? = null,
        @JsonProperty("background") val background: String? = null,
        @JsonProperty("logo") val logo: String? = null,
        @JsonProperty("hideTitle") val hideTitle: Boolean? = null,
        @JsonProperty("coverEmoji") val coverEmoji: String? = null,
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("posterShape") val posterShape: String? = null,
        @JsonProperty("moviedb_id") val moviedb_id: Int? = null,
        @JsonProperty("_tmdbId") val tmdbIdExt: String? = null
    )

    private data class CatalogResponse(
        @JsonProperty("metas") val metas: List<CatalogEntry>?, 
        @JsonProperty("meta") val meta: CatalogEntry?
    )

    private data class Trailer(
        @JsonProperty("source") val source: String?,
        @JsonProperty("type") val type: String?,
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("iso_639_1") val isoLanguage: String? = null
    )

    private data class TrailerStream(
        @JsonProperty("ytId") val ytId: String?,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("iso_639_1") val isoLanguage: String? = null
    )

    private data class Link(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("category") val category: String? = null,
        @JsonProperty("url") val url: String? = null
    )
    private data class RelationSuggestion(val type: String, val id: String, val name: String, val url: String, val kind: String, val poster: String? = null, val keys: Set<String> = setOf(id), val resolveName: Boolean = false)

    // Preserve scoring inputs across initial and asynchronous refreshes.
    private data class RecommendationCandidate(
        val type: String, val id: String, val tmdbId: Int?, var name: String,
        var poster: String?, var fallbackPoster: String? = null,
        var collectionDate: String? = null, var collectionIndex: Int? = null,
        var tmdbRank: Int? = null, var simklRank: Int? = null,
        var sameOrigin: Boolean = false,
        var keys: Set<String> = setOf(id)
    ) {
        fun score(): Double =
            (if (simklRank != null) 2.0 else 0.0) +
            (if (tmdbRank != null) 1.7 else 0.0) +
            (if (sameOrigin) 0.5 else 0.0) +
            (simklRank?.let { (30 - it.coerceAtMost(30)) / 300.0 } ?: 0.0) +
            (tmdbRank?.let { (30 - it.coerceAtMost(30)) / 300.0 } ?: 0.0)
    }

    private data class FetchedTmdbData(
        val fetchedTitle: String?, val fetchedOverview: String?, val fetchedLogo: String?,
        val fetchedTrailers: List<TrailerChoice>, val fetchedRecommendations: List<RecommendationCandidate>?,
        val fetchedRuntime: Int?, val fetchedAgeRating: String?,
        val fetchedYear: Int?, val fetchedStatus: ShowStatus?, val episodeTmdbMeta: Map<String, TmdbEpisode>,
        val fetchedOriginCountry: List<String>?,
        val fetchedOriginalTitle: String?,
        val fetchedEnglishTitle: String?,
        val fetchedVoteAverage: Double? = null,
        val fetchedLogoFallback: Boolean = false,
        val fetchedGenreIds: List<Int> = emptyList(),
        val fetchedBackdrop: String? = null,
        val fetchedPoster: String? = null,
        val fetchedGenres: List<String> = emptyList(),
        val verifiedTmdbId: String? = null,
        val creators: List<TmdbCreditPerson>? = null,
        val episodeTmdbStamps: Map<Int, Long> = emptyMap(),
        val episodeTmdbLocale: String? = null
    )

    private data class ProviderArtInfo(
        @JsonProperty("logo") val logo: String? = null,
        @JsonProperty("originalLanguage") val originalLanguage: String? = null
    )

    private data class CreditPerson(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("character") val character: String? = null,
        @JsonProperty("photo") val photo: String? = null,
        @JsonProperty("tmdbId") val tmdbId: Int? = null,
        @JsonProperty("original_name") @JsonAlias("originalName") val originalName: String? = null
    )

    private data class MediaCredits(
        @JsonProperty("cast") val cast: List<CreditPerson>? = null,
        @JsonProperty("directors") val directors: List<CreditPerson>? = null,
        @JsonProperty("writers") val writers: List<CreditPerson>? = null,
        @JsonProperty("certificationLocal") val certificationLocal: String? = null,
        @JsonProperty("certifications") val certifications: Map<String, String>? = null
    )

    private data class ActorRow(val data: ActorData, val id: Int?, val crew: Boolean)

    private data class CatalogEntry(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("id") val id: String? = null, 
        @JsonProperty("year") val year: String? = null,
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("moviedb_id") val moviedb_id: Int? = null,
        @JsonProperty("_tmdbId") val tmdbIdExt: String? = null, 
        @JsonProperty("_malId") val malIdExt: String? = null,
        @JsonProperty("_kitsuId") val kitsuIdExt: String? = null,
        @JsonProperty("poster") val poster: String? = null, 
        @JsonProperty("background") val background: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("logo") val logo: String? = null,
        @JsonProperty("logoUrl") val logoUrl: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("overview") val overview: String? = null, 
        @JsonProperty("runtime") val runtime: String? = null,
        @JsonProperty("imdbRating") val imdbRating: String? = null,
        @JsonProperty("rating") val rating: String? = null,
        @JsonProperty("contentRating") val contentRating: String? = null,
        @JsonProperty("certification") val certification: String? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("original_language") val original_language: String? = null,
        @JsonProperty("_providerArt") val providerArt: ProviderArtInfo? = null,
        @JsonProperty("videos") val videos: List<Video>? = null,
        @JsonProperty("seasons") val seasons: JsonNode? = null,
        @JsonProperty("genre") val genre: List<String>? = null, 
        @JsonProperty("genres") val genres: List<String>? = null,
        @JsonProperty("cast") val cast: List<String>? = null, 
        @JsonProperty("app_extras") val appExtras: MediaCredits? = null,
        @JsonProperty("trailers") val trailersSources: List<Trailer>? = null,
        @JsonProperty("trailerStreams") val trailerStreams: List<TrailerStream>? = null, 
        @JsonProperty("links") val links: List<Link>? = null,
        @JsonProperty("imdb_id") val imdbIdExt: String? = null
    ) {

        private fun buildActorRows(credits: MediaCredits?): List<ActorRow> {
            if (credits == null) return emptyList()
            val crew = linkedMapOf<String, MutableList<Pair<String, CreditPerson>>>()
            fun collect(job: String, people: List<CreditPerson>?) {
                people.orEmpty().forEach { person ->
                    val name = creditPersonName(person.name, person.originalName) ?: return@forEach
                    val key = person.tmdbId?.takeIf { it > 0 }?.let { "id:$it" }
                        ?: "name:${name.trim().lowercase()}"
                    crew.getOrPut(key) { mutableListOf() }.add(job to person)
                }
            }
            collect("Director", credits.directors)
            collect("Writer", credits.writers)
            val crewRows = crew.values.mapNotNull { jobs ->
                val person = jobs.first().second
                val name = creditPersonName(person.name, person.originalName) ?: return@mapNotNull null
                val roles = jobs.map { it.first }.distinct()
                    .sortedBy { if (it == "Director") 0 else 1 }.joinToString(", ")
                val photo = jobs.firstNotNullOfOrNull { it.second.photo?.takeIf(String::isNotBlank) }
                    ?: noActorImage
                ActorRow(ActorData(Actor(name, photo), roleString = roles),
                    person.tmdbId?.takeIf { it > 0 }, true)
            }.sortedBy { row ->
                when (row.data.roleString) {
                    "Director, Writer" -> 1
                    "Director" -> 2
                    else -> 3
                }
            }
            val castRows = credits.cast.orEmpty().mapNotNull { person ->
                val name = creditPersonName(person.name, person.originalName) ?: return@mapNotNull null
                ActorRow(ActorData(Actor(name,
                    person.photo?.takeIf(String::isNotBlank) ?: noActorImage),
                    roleString = person.character),
                    person.tmdbId?.takeIf { it > 0 }, false)
            }
            return crewRows + castRows
        }

        fun toSearchResponse(
            provider: StremioC,
            typeName: String? = null,
            cardType: TvType? = null
        ): SearchResponse {
            val targetType = this.type ?: typeName ?: "movie"
            val metaUrl = provider.getUnifiedMetaUrl(targetType, this.id ?: "")
            provider.rememberDetailLoadHint(
                url = metaUrl,
                type = targetType,
                id = this.id ?: "",
                tmdbId = this.moviedb_id?.toString() ?: this.tmdbIdExt
            )

            val baseName = name?.takeIf { it.isNotBlank() }
                ?: title?.takeIf { it.isNotBlank() } ?: (id ?: "")

            val finalName = baseName

            return provider.catalogCard(finalName, metaUrl, poster, cardType ?: stremioCatalogCardType(targetType, null))
        }

        private fun relatedTitles(provider: StremioC, detail: CatalogEntry,
            sourceId: String?, sourceType: String): List<RelationSuggestion> =
            (detail.links.orEmpty() + links.orEmpty()).mapNotNull { link ->
                if (!link.category.equals("prequel", true) && !link.category.equals("sequel", true))
                    return@mapNotNull null
                val target = runCatching { android.net.Uri.parse(link.url ?: "") }.getOrNull()
                    ?: return@mapNotNull null
                val parts = target.pathSegments
                if (target.scheme != "stremio" || !target.host.isNullOrEmpty() || parts.size != 3 ||
                    parts[0] != "detail" || parts[1] !in listOf("movie", "series"))
                    return@mapNotNull null
                val id = parts[2]
                val parsed = SimklAnimeCatalog.entryId(id) ?: return@mapNotNull null
                val current = SimklAnimeCatalog.entryId(sourceId)
                if (parts[1] == sourceType && (id == this.id || id == detail.id ||
                    (current?.kind == parsed.kind && current?.value == parsed.value))) return@mapNotNull null
                RelationSuggestion(parts[1], id, link.name?.takeIf { it.isNotBlank() } ?: id,
                    provider.getUnifiedMetaUrl(parts[1], id),
                    if (link.category.equals("prequel", true)) "prequel" else "sequel")
            }.distinctBy { it.url }.sortedBy { if (it.kind == "prequel") 0 else 1 }

        private suspend fun expandRelations(provider: StremioC, current: List<RelationSuggestion>,
            source: SimklAnimeCatalog.EntryId, sourceType: String, seeds: List<AnimeSeasonMapping>,
            imdb: String?, animeId: String?): List<RelationSuggestion> {
            val existing = current.mapNotNull { row ->
                val id = SimklAnimeCatalog.entryId(row.id) ?: return@mapNotNull null
                if (id.kind == source.kind) row.type to id.value else null
            }.toSet()
            if (existing.isEmpty()) return current

            // Mappings are only a way to obtain a Simkl catalog ID. The original
            // entry namespace, not the mapping's preferred ID, governs the result.
            fun matches(mapping: AnimeSeasonMapping): Boolean {
                val value = when (source.kind) {
                    "kitsu" -> mapping.kitsuId
                    "mal" -> mapping.malId?.toString()
                    "anilist" -> mapping.aniListId?.toString()
                    "simkl" -> mapping.simklId?.toString()
                    "imdb" -> mapping.imdbId
                    "tmdb" -> mapping.tmdbId?.toString()
                    "tvdb" -> mapping.tvdbId?.toString()
                    else -> null
                }
                return value == source.value ||
                    (source.kind == "imdb" && mapping.alternateImdbId == source.value)
            }
            // The IMDb-form Kitsu catalog can prove a local title is part of a
            // Simkl consolidated title without substituting its tracker ID.
            suspend fun splitDetail(): Pair<SimklAnimeCatalog.Detail, String>? {
                if (source.kind !in animePrefixes || sourceType != "series" ||
                    imdb == null || !IMDB_ID_REGEX.matches(imdb)) return null
                val sourceKitsu = if (source.kind == "kitsuapi") source.value else
                    seeds.filter(::matches).filter { it.imdbId == null || it.imdbId == imdb ||
                        it.alternateImdbId == imdb }.mapNotNull { it.kitsuId }.distinct().singleOrNull()
                        ?: provider.resolveAnimeIdForLoad("${source.kind}:${source.value}")
                            ?.takeIf { matches(it) && (it.imdbId == null || it.imdbId == imdb ||
                                it.alternateImdbId == imdb) }?.kitsuId
                if (sourceKitsu == null) return null
                val identities = provider.fetchKitsuApiImdbEpisodes(imdb)
                val sourceRows = identities.filter { (coord, row) ->
                    coord.first > 0 && row.kitsuId == sourceKitsu && (row.local ?: 0) > 0
                }
                val first = sourceRows.filterValues { it.local == 1 }.keys.singleOrNull() ?: return null
                fun coord(mapping: AnimeSeasonMapping, key: Pair<Int, Int>): Pair<Int, Int>? {
                    if (mapping.imdbId != imdb || mapping.imdbSeason != key.first ||
                        mapping.tvdbAbsoluteOrder != false || mapping.tvdbRanges.isNotEmpty()) return null
                    val from = mapping.alternateImdbFromEpisode ?: return null
                    val start = mapping.tvdbFromEpisode ?: return null
                    val season = mapping.tvdbSeason ?: return null
                    if (key.second < from) return null
                    val episode = start.toLong() + key.second - from
                    return if (episode in 1L..Int.MAX_VALUE.toLong()) season to episode.toInt() else null
                }
                val request = LoadData(id = imdb, imdbId = imdb, imdbSeason = first.first,
                    imdbEpisode = first.second, isAnime = true)
                val exact = provider.fetchAnimeSeasonMapping(request)
                val mapping = if (exact?.simklId != null && coord(exact, first) != null) exact else {
                    val anchor = exact?.takeIf { coord(it, first) != null }
                        ?: provider.fetchAnimeSeasonMapping(request.copy(imdbEpisode = null))
                        ?: return null
                    val parent = anchor.tvdbId ?: return null
                    val target = coord(anchor, first) ?: return null
                    provider.fetchAnimeSeasonMapping(request.copy(imdbSeason = target.first,
                        imdbEpisode = target.second), tvdbLookupId = parent)?.takeIf {
                        it.simklId != null && coord(it, first) == target
                    } ?: return null
                }
                val parent = mapping.tvdbId?.toString() ?: return null
                val detail = SimklAnimeCatalog.detail(mapping.simklId?.toString()) ?: return null
                val root = detail.title
                if (root.ids["tvdb"] != parent || root.ids["imdb"] != imdb ||
                    root.mediaType != sourceType) return null
                val rootKitsu = root.ids["kitsu"]?.takeIf { it != sourceKitsu } ?: return null
                val rootRows = identities.filter { (key, row) ->
                    key.first > 0 && row.kitsuId == rootKitsu && (row.local ?: 0) > 0
                }
                if (rootRows.isEmpty()) return null
                val catalog = SimklAnimeCatalog.rows(root.id)?.groupBy { it.season to it.episode } ?: return null
                fun verified(keys: Set<Pair<Int, Int>>): Boolean = keys.all { key ->
                    val target = coord(mapping, key)
                    target != null && catalog[target.first to target.second]?.size == 1
                }
                if (!verified(sourceRows.keys) || !verified(rootRows.keys)) return null
                val cmp = compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second }
                val relation = when {
                    cmp.compare(rootRows.keys.maxWithOrNull(cmp)!!, sourceRows.keys.minWithOrNull(cmp)!!) < 0 -> "prequel"
                    cmp.compare(rootRows.keys.minWithOrNull(cmp)!!, sourceRows.keys.maxWithOrNull(cmp)!!) > 0 -> "sequel"
                    else -> return null
                }

                return detail to relation
            }

            val known = seeds.firstOrNull { it.simklId != null && matches(it) }
            val seedId = if (source.kind == "simkl") source.value else {
                val mapped = known ?: animeId?.let {
                    provider.resolveAnimeIdForLoad(it)?.takeIf { mapping ->
                        mapping.simklId != null && matches(mapping)
                    }
                } ?: imdb?.takeIf { IMDB_ID_REGEX.matches(it) }?.let {
                    provider.fetchAnimeSeasonMapping(LoadData(id = it, imdbId = it, isAnime = true))
                        ?.takeIf { mapping -> mapping.simklId != null && matches(mapping) }
                } ?: if (source.kind == "tmdb" || source.kind == "tvdb") {
                    provider.fetchAnimeSeasonMapping(LoadData(id = source.format(source.value, sourceType),
                        isAnime = true), relationLookup = source)?.takeIf { matches(it) }
                } else seeds.firstOrNull { it.simklId != null }
                mapped?.simklId?.toString()
            }
            val seedDetail = seedId?.let { SimklAnimeCatalog.detail(it) }
            val exactDetail = if (seedDetail == null) {
                null
            } else if (seedDetail.title.ids[source.kind] == source.value &&
                seedDetail.title.mediaType == sourceType) seedDetail else {
                val corrected = seedDetail.relations.filter {
                    it.ids[source.kind] == source.value && it.mediaType == sourceType
                }.singleOrNull()

                corrected?.let { SimklAnimeCatalog.detail(it.id) }
            }
            val split = if (exactDetail == null) splitDetail() else null
            val detail = exactDetail ?: split?.first ?: return current
            val rows = SimklAnimeCatalog.sequence(detail, source, sourceType, existing, split?.second)
                ?: return current
            val parent = detail.title.ids["tvdb"]
            // Only title-local IDs are sufficient to reuse a season mapping for a split cour.
            fun trackerIds(mapping: AnimeSeasonMapping): Map<String, String> = listOfNotNull(
                mapping.kitsuId?.let { "kitsu" to it },
                mapping.malId?.let { "mal" to it.toString() },
                mapping.aniListId?.let { "anilist" to it.toString() },
                mapping.simklId?.let { "simkl" to it.toString() }).toMap()
            val cachedParentMappings by lazy {
                synchronized(animeMappingCache) {
                    animeMappingCache.values.mapNotNull { cached ->
                        stremioCacheMemoryRead(cached, METADATA_CACHE_TTL)?.first
                            ?.takeIf { it.tvdbId?.toString() == parent }
                    }
                }
            }
            suspend fun seasonHint(ids: Map<String, String>, readDisk: Boolean): SimklAnimeCatalog.SeasonHint? {
                if (parent == null || ids.keys.none { it in setOf("kitsu", "mal", "anilist", "simkl") }) return null
                fun matchesTitle(mapping: AnimeSeasonMapping): Boolean {
                    val claims = trackerIds(mapping).filterKeys { it in ids }
                    return claims.isNotEmpty() && claims.all { (kind, value) -> ids[kind] == value }
                }
                fun hint(mapping: AnimeSeasonMapping): SimklAnimeCatalog.SeasonHint? {
                    if (!matchesTitle(mapping) || mapping.tvdbId?.toString() != parent) return null
                    val season = mapping.tvdbSeason?.takeIf { it > 0 } ?: return null
                    return SimklAnimeCatalog.SeasonHint(parent, season, mapping.tvdbFromEpisode)
                }
                val found = seeds.mapNotNull(::hint).toMutableList()
                val queries = listOf("kitsu" to "kitsuId", "mal" to "malId", "anilist" to "anilistId")
                    .mapNotNull { (kind, field) -> ids[kind]?.let { "idType=$field&idValue=$it" } }
                for (query in queries) {
                    val cached = stremioCacheMemoryRead(animeMappingCache[query], METADATA_CACHE_TTL)
                    cached?.first?.let(::hint)?.let(found::add)
                }
                if (found.isEmpty() && readDisk) found.addAll(cachedParentMappings.mapNotNull(::hint))
                if (found.isEmpty() && readDisk) for (query in queries) {
                    val cached = MetadataDiskCache.read("anime", query) ?: continue
                    val mapping = runCatching { parseJson<AnimeSeasonMapping>(cached.first) }.getOrNull() ?: continue
                    if (matchesTitle(mapping)) animeMappingCache[query] = mapping to cached.second
                    hint(mapping)?.let(found::add)
                    if (found.isNotEmpty()) break
                }
                val season = found.map { it.season }.distinct().singleOrNull() ?: return null
                return SimklAnimeCatalog.SeasonHint(parent, season,
                    found.mapNotNull { it.episode }.distinct().singleOrNull())
            }
            fun identity(item: RelationSuggestion): String {
                val id = SimklAnimeCatalog.entryId(item.id)
                return if (id == null) item.type + ":" + item.id
                    else "${item.type}:${id.kind}:${id.value}"
            }
            val merged = linkedMapOf<String, SimklAnimeCatalog.RelationOrder<RelationSuggestion>>()
            for (row in rows) {
                val value = row.ids.getValue(source.kind)
                val id = source.format(value, row.mediaType)
                val old = current.firstOrNull { item ->
                    val key = SimklAnimeCatalog.entryId(item.id)
                    key != null && item.type == row.mediaType && key.kind == source.kind && key.value == value
                }
                val card = old?.let { it.copy(kind = row.relation, poster = it.poster ?: row.poster,
                    keys = it.keys + row.keys + it.id) }
                    ?: RelationSuggestion(row.mediaType, id, row.name,
                        provider.getUnifiedMetaUrl(row.mediaType, id), row.relation, row.poster, row.keys + id,
                        resolveName = true)
                val hint = if (row.ids["tvdb"] == parent) seasonHint(row.ids, row.type != "tv") else null
                merged[identity(card)] = SimklAnimeCatalog.order(card, row.id, row, parent, row.relation, hint)
            }
            for (card in current) {
                val key = identity(card)
                if (key in merged) continue
                val parsed = SimklAnimeCatalog.entryId(card.id)
                val hint = parsed?.let { seasonHint(mapOf(it.kind to it.value), true) }
                merged[key] = SimklAnimeCatalog.order(card, card.id, null, parent, card.kind, hint)
            }
            val result = SimklAnimeCatalog.sortRelations(merged.values.toList()).distinctBy { it.url }

            return result
        }

        private fun mergeRecommendations(
            provider: StremioC, relations: List<RelationSuggestion>,
            original: List<RecommendationCandidate>?, simklRows: List<SimklSuggestion>,
            currentIdentity: Pair<String, Set<String>>
        ): List<SearchResponse> {

            // One ranking path for initial and asynchronous results: merge before scoring.
            val candidates = original.orEmpty().map { it.copy() }.toMutableList()
            simklRows.forEach { rec ->
                if (currentIdentity.first == rec.type &&
                    recommendationKeysMatch(currentIdentity.second, rec.keys)) return@forEach
                val matches = candidates.filter { it.type == rec.type &&
                    recommendationKeysMatch(it.keys, rec.keys) }
                val exact = matches.filter { candidate -> candidate.id == rec.id ||
                    candidate.keys.any { it in rec.keys &&
                        it.substringBefore(':') in setOf("mal", "kitsu", "anilist") } }
                val card = exact.singleOrNull() ?: matches.singleOrNull() ?: RecommendationCandidate(
                    rec.type, rec.id, rec.tmdbId, rec.name, rec.poster, keys = rec.keys
                ).also(candidates::add)
                card.keys = card.keys + rec.keys
                if (card.simklRank == null || rec.rank < card.simklRank!!) {
                    card.simklRank = rec.rank
                    card.fallbackPoster = rec.poster
                }
            }
            val ranked = candidates.sortedWith(
                compareByDescending<RecommendationCandidate> { it.collectionIndex != null }
                    .thenBy { it.collectionDate ?: "" }
                    .thenByDescending { it.score() }
                    .thenBy { it.collectionIndex ?: Int.MAX_VALUE }
                    .thenBy { it.simklRank ?: Int.MAX_VALUE }
                    .thenBy { it.tmdbRank ?: Int.MAX_VALUE }
            )
            val cards = ArrayList<SearchResponse>(50)
            val seen = HashSet<String>()
            val relationKeys = ArrayList<Pair<String, Set<String>>>()
            for (relation in relations) {
                val art = StremioC.cachedRelationMetadata(relation.url)
                relationKeys += relation.type to (relation.keys + listOfNotNull(
                    art?.mal?.let { "mal:$it" }, art?.kitsu?.let { "kitsu:$it" }))
                if (!seen.add(relation.type + ":" + relation.id)) {
                    continue
                }
                val name = if (relation.resolveName) art?.name ?: relation.name else relation.name
                cards += provider.newMovieSearchResponse(name, relation.url,
                    if (relation.type == "movie") TvType.AnimeMovie else TvType.Anime
                ) { posterUrl = art?.poster ?: relation.poster ?: TRANSPARENT_PIXEL }
            }
            var count = 0
            for (rec in ranked) {
                if (count >= 50) break
                if (relationKeys.any { it.first == rec.type &&
                        recommendationKeysMatch(it.second, rec.keys) }) continue
                if (!seen.add(rec.type + ":" + rec.id)) continue
                val data = LoadData(id = rec.id, type = rec.type, addonUrl = provider.mainUrl)
                cards += provider.newMovieSearchResponse(rec.name, data.toJson(),
                    if (rec.type == "movie") TvType.Movie else TvType.TvSeries
                ) { posterUrl = rec.poster ?: rec.fallbackPoster ?: TRANSPARENT_PIXEL }
                count++
            }
            return cards
        }

        private fun scheduleRecommendationRefresh(
            provider: StremioC, url: String, relations: List<RelationSuggestion>,
            original: List<RecommendationCandidate>?, simklJob: Deferred<List<SimklSuggestion>>?,
            currentIdentity: Pair<String, Set<String>>, entry: String?,
            expanded: Deferred<List<RelationSuggestion>>? = null
        ) {
            if (expanded != null) {
                StremioC.simklSuggestionScope.launch {
                    val selected = try { expanded.await() } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { relations }
                    val ready = simklJob?.isCompleted == true
                    val initial = if (ready) try { simklJob?.await().orEmpty() }
                        catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
                        else emptyList()
                    StremioC.publishRecommendations(url, entry,
                        mergeRecommendations(provider, selected, original, initial, currentIdentity))
                    scheduleRecommendationRefresh(provider, url, selected, original, simklJob, currentIdentity, entry)
                }
                return
            }
            if (simklJob != null) StremioC.simklSuggestionScope.launch {
                val rows = try { simklJob.await() } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                val cards = mergeRecommendations(provider, relations, original, rows, currentIdentity)
                StremioC.publishRecommendations(url, entry, cards)
            }
            // Simkl-only cards use their entry namespace’s metadata, even when a poster is already present.
            val missingMeta = relations.filter {
                (it.poster == null || it.resolveName) && StremioC.cachedRelationMetadata(it.url) == null
            }
            if (missingMeta.isNotEmpty()) {
                StremioC.simklSuggestionScope.launch {
                    missingMeta.map { relation -> async { StremioC.loadRelationMetadata(relation.url) } }.awaitAll()
                    val ready = simklJob?.isCompleted == true
                    val rows = if (ready) {
                        try { simklJob?.await().orEmpty() } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            emptyList()
                        }
                    } else emptyList()
                    val cards = mergeRecommendations(provider, relations, original, rows, currentIdentity)
                    StremioC.publishRecommendations(url, entry, cards)
                }
            }
        }

        private fun isSingleMovie(finalType: String?, finalVideos: List<Video>?): Boolean {
            return (finalType == "movie" && finalVideos?.size == 1 && finalVideos[0].seasonNumber == 1 && (finalVideos[0].episode == 1 || finalVideos[0].number == 1)) ||
                   (finalVideos?.size == 1 && (finalVideos[0].seasonNumber ?: 0) == 0 && (finalVideos[0].episode ?: finalVideos[0].number ?: 0) == 0)
        }

        private suspend fun fetchTmdbDetails(
            provider: StremioC, tmdbMediaType: String, tmdbIdStr: String, isMovie: Boolean, finalImdbId: String?,
            stremioType: String?, targetVideos: List<Video>?, preFetchedDetail: TmdbDetailResponse? = null,
            preFetchedCollection: Deferred<List<TmdbMedia>>? = null,
            addonLogoPreferred: Boolean = false,
            animeEpisodeSeasons: Map<Int, AnimeSeasonMapping> = emptyMap(),
            requestKitsuSeason: Boolean = false
        ): FetchedTmdbData {
            
            var fetchedRecommendations: List<RecommendationCandidate>? = null

            val detailRes = preFetchedDetail ?: provider.tmdbDetail(tmdbIdStr, tmdbMediaType, isMovie)

            if (detailRes == null) {
                
                return FetchedTmdbData(null, null, null, emptyList(), null, null, null, null, null, emptyMap(), emptyList(), null, null, null)
            }

            val episodeTmdbMeta = ConcurrentHashMap<String, TmdbEpisode>()
            val episodeTmdbStamps = ConcurrentHashMap<Int, Long>()

            val langCode = StremioTmdb.language()

            coroutineScope {
                val shouldFocusEpisodes = tmdbMediaType == "tv"
                val episodeDeferred = if (shouldFocusEpisodes) {
                    var requiredSeasons = targetVideos?.mapNotNull { it.seasonNumber }?.filter { it > 0 }?.distinct() ?: emptyList()
                    if (requiredSeasons.isEmpty()) {
                        val totalSeasons = detailRes.number_of_seasons ?: 1
                        requiredSeasons = if (totalSeasons > 0) (1..totalSeasons).toList() else listOf(1)
                    }
                    if (requestKitsuSeason) requiredSeasons = (requiredSeasons + 1).distinct()
                    if (animeEpisodeSeasons.isNotEmpty()) {
                        val count = detailRes.number_of_seasons ?: 0
                        requiredSeasons = requiredSeasons.flatMap { sourceSeason ->
                            val mapped = animeEpisodeSeasons[sourceSeason]
                            val preferred = mapped?.tmdbSeason ?: sourceSeason
                            if (count > 0 && preferred > count) listOf(1)
                            else if (mapped != null && mapped.tmdbFromEpisode == null &&
                                preferred != 1) listOf(preferred, 1)
                            else listOf(preferred)
                        }.distinct()
                        val absolutes = targetVideos.orEmpty().mapNotNull { it.absoluteEpisode }
                        requiredSeasons = (requiredSeasons +
                            animeEpisodeSeasons.values.flatMap { mapping ->
                                mapping.tmdbRanges.filter { range ->
                                    absolutes.any { it >= range.start && (range.end == null || it <= range.end) }
                                }.map { it.season }
                            }).distinct().filter { it > 0 && (count <= 0 || it <= count) }
                    }
                    val tmdbSeasonCount = detailRes.number_of_seasons ?: 0
                    if (stremioType != "movie" && stremioType != "series" &&
                        tmdbSeasonCount > 0 && requiredSeasons.any { it > tmdbSeasonCount } &&
                        targetVideos.orEmpty().any {
                            !it.firstAired.isNullOrBlank() || !it.released.isNullOrBlank()
                        }) {
                        requiredSeasons = (requiredSeasons.filter { it in 1..tmdbSeasonCount } +
                            (1..tmdbSeasonCount)).distinct()
                    }
                    if (targetVideos.orEmpty().any { it.seasonNumber == 0 })
                        requiredSeasons = (requiredSeasons + 0).distinct()
                    requiredSeasons.map { seasonNum ->
                        async(Dispatchers.IO) {
                            StremioC.networkSemaphore.withPermit withPermit@ {
                                withTimeoutOrNull(10000L) {
                                    runSuspendCatching {
                                        val seasonUrl = provider.buildTmdbUrl("/tv/$tmdbIdStr/season/$seasonNum")
                                        val seasonCacheKey = seasonUrl
                                        val ram = stremioCacheMemoryRead(tmdbSeasonCache[seasonCacheKey], SEASON_CACHE_TTL)
                                        val cachedSeason = ram ?: MetadataDiskCache.read("season", seasonCacheKey)?.let { (json, stamp) ->
                                            runCatching { parseJson<TmdbSeasonDetail>(json) }.getOrNull()?.let { value ->
                                                Pair(value, stamp).also {
                                                    tmdbSeasonCache[seasonCacheKey] = it
                                                }
                                            }
                                        }

                                        var stamp = cachedSeason?.second
                                        val seasonRes = if (cachedSeason != null) {
                                            cachedSeason.first
                                        } else {
                                            val fetchedSeasonText = fetchSharedMetadataText(seasonUrl)
                                            val fetchedSeason = run {
                                                if (fetchedSeasonText.isNotBlank()) parseJson<TmdbSeasonDetail>(fetchedSeasonText) else null
                                            }
                                            if (fetchedSeason != null) {
                                                val fetchedAt = System.currentTimeMillis()
                                                stamp = fetchedAt
                                                tmdbSeasonCache[seasonCacheKey] = Pair(fetchedSeason, fetchedAt)
                                                MetadataDiskCache.write("season", seasonCacheKey, fetchedSeasonText, at = fetchedAt)
                                            }
                                            fetchedSeason
                                        }

                                        seasonRes?.episodes?.forEach { ep -> if (ep.episodeNumber != null) episodeTmdbMeta["${seasonNum}_${ep.episodeNumber}"] = ep }
                                        val seasonRows = seasonRes?.episodes
                                        if (seasonRes?.seasonNumber == seasonNum &&
                                            !seasonRows.isNullOrEmpty() &&
                                            seasonRows.all { (it.episodeNumber ?: 0) > 0 } &&
                                            seasonRows.map { it.episodeNumber }.distinct().size == seasonRows.size &&
                                            seasonUrl.toHttpUrlOrNull()?.queryParameter("language").equals(langCode, true)) {
                                            stamp?.let { episodeTmdbStamps[seasonNum] = it }
                                        }
                                    }
                                }
                                Unit
                            }
                        }
                    }
                } else null

                val collectionDeferred = preFetchedCollection ?: async(Dispatchers.IO) {
                    val collectionId = detailRes.belongs_to_collection?.id
                    val active = isMovie && collectionId != null
                    val parts: List<TmdbMedia> = if (active) {
                        runSuspendCatching {
                            val colUrl = provider.buildTmdbUrl("/collection/$collectionId")
                            val colText = run {
                                fetchSharedMetadataText(colUrl)
                            }
                            run {
                                if (colText.isNotBlank()) parseJson<TmdbCollectionDetail>(colText).parts ?: emptyList() else emptyList()
                            }
                        }.getOrDefault(emptyList())
                    } else emptyList()
                    parts
                }

                val collectionParts = collectionDeferred.await()
                episodeDeferred?.awaitAll()

                // No per-recommendation Simkl or TMDB detail calls: use lightweight rows
                // from the two existing responses and keep collection ordering native.
                val candidates = linkedMapOf<String, RecommendationCandidate>()
                fun addTmdb(media: TmdbMedia, collectionIndex: Int?, rank: Int?) {
                    val id = media.id?.takeIf { it > 0 && it.toString() != tmdbIdStr } ?: return
                    val movie = media.mediaType == "movie" ||
                        (media.mediaType != "tv" && (media.title != null || tmdbMediaType == "movie"))
                    val type = if (movie) "movie" else "series"
                    val key = "$type:tmdb:$id"
                    val title = media.title ?: media.name ?: media.originalTitle ?: return
                    val poster = media.poster_path?.takeIf(String::isNotBlank)
                        ?.let { "https://image.tmdb.org/t/p/w500$it" }
                    val card = candidates.getOrPut(key) {
                        RecommendationCandidate(type, "tmdb:$id", id, title, poster)
                    }
                    if (card.poster == null) card.poster = poster
                    if (collectionIndex != null) {
                        card.collectionIndex = collectionIndex
                        card.collectionDate = media.releaseDate ?: media.firstAirDate ?: "9999-12-31"
                    }
                    if (rank != null) card.tmdbRank = rank
                    if ((!media.original_language.isNullOrBlank() &&
                            media.original_language == detailRes.original_language) ||
                        media.origin_country.orEmpty().any { it in detailRes.origin_country.orEmpty() })
                        card.sameOrigin = true
                }
                collectionParts.forEachIndexed { idx, media -> addTmdb(media, idx, null) }
                detailRes.recommendations?.results.orEmpty().forEachIndexed { idx, media ->
                    addTmdb(media, null, idx)
                }
                fetchedRecommendations = candidates.values.toList()
                
            }

            val countryCode = java.util.Locale.forLanguageTag(langCode).country

            val fetchedAgeRating = if (isMovie) {
                detailRes.release_dates?.results?.firstOrNull { it.iso_3166_1 == countryCode }?.release_dates?.firstOrNull { !it.certification.isNullOrEmpty() }?.certification
                    ?: detailRes.release_dates?.results?.firstOrNull { it.iso_3166_1 == "US" }?.release_dates?.firstOrNull { !it.certification.isNullOrEmpty() }?.certification
            } else {
                detailRes.content_ratings?.results?.firstOrNull { it.iso_3166_1 == countryCode }?.rating
                    ?: detailRes.content_ratings?.results?.firstOrNull { it.iso_3166_1 == "US" }?.rating
            }

            val fetchedTrailers = collectStremioTrailers(
                detailRes.videos?.results.orEmpty()
                    .filter { it.site.equals("YouTube", true) }
                    .map { StremioTrailerCandidate(it.key, it.name, it.type, it.language, it.region, it.publishedAt) }
            )
            val translationData = detailRes.translations?.translations?.firstOrNull { 
                it.iso_3166_1 == "US" || it.iso_639_1 == "en" 
            }?.data
            val enTranslation = (translationData?.title ?: translationData?.name)?.takeIf { it.isNotBlank() }

            val extractedEnglishTitle = if (detailRes.original_language == "en") {
                detailRes.original_title ?: detailRes.original_name
            } else {
                enTranslation ?: detailRes.original_title ?: detailRes.original_name
            }

            val preferred = langCode.substringBefore('-').lowercase()
            val preferredLogo = detailRes.images?.logos.orEmpty()
                .filter { logo ->
                    val language = logo.iso_639_1?.lowercase()
                    !logo.file_path.isNullOrBlank() &&
                        (language == preferred || (!addonLogoPreferred && language == "en"))
                }
                .maxWithOrNull(compareBy<TmdbLogo> {
                    when (it.iso_639_1?.lowercase()) { preferred -> 3; "en" -> 2; else -> 1 }
                }.thenBy { it.vote_average ?: 0.0 })
            // If the addon logo wins, TMDB is consulted only to decide whether
            // the app-language logo exists; no English/original fallback is needed.
            val originalLanguage = detailRes.original_language?.lowercase()
                ?.takeIf { it.matches(Regex("[a-z]{2,3}")) && it != preferred && it != "en" }
            val originalLogo = if (!addonLogoPreferred &&
                preferredLogo == null && originalLanguage != null) {
                val url = provider.buildTmdbUrl("/$tmdbMediaType/$tmdbIdStr/images",
                    "include_image_language" to originalLanguage)
                runSuspendCatching {
                    val cached = stremioCacheMemoryRead(tmdbOriginLogoCache[url], METADATA_CACHE_TTL)
                        ?: MetadataDiskCache.read("origin-logo", url)?.let { (json, stamp) ->
                            runCatching { parseJson<TmdbImages>(json) }.getOrNull()?.let { it to stamp }
                        }
                    val images = cached?.first ?: fetchSharedMetadataText(url)
                        .takeIf { it.isNotBlank() }?.let { text ->
                            parseJson<TmdbImages>(text).also { parsed ->
                                tmdbOriginLogoCache[url] = parsed to System.currentTimeMillis()
                                MetadataDiskCache.write("origin-logo", url, text)
                            }
                        }
                    images?.logos.orEmpty().filter { logo ->
                        logo.iso_639_1.equals(originalLanguage, true) &&
                            !logo.file_path.isNullOrBlank()
                    }.maxByOrNull { it.vote_average ?: 0.0 }
                }.getOrNull()
            } else null
            val selectedLogo = preferredLogo ?: originalLogo

            return FetchedTmdbData(
                if (isMovie) detailRes.title ?: detailRes.original_title else detailRes.name ?: detailRes.original_name,
                detailRes.overview, selectedLogo?.file_path?.let { path ->

                    val rasterPath = if (path.endsWith(".svg", ignoreCase = true))
                        path.dropLast(4) + ".png" else path
                    "https://image.tmdb.org/t/p/w500$rasterPath"
                },
                fetchedTrailers, fetchedRecommendations, if (isMovie) detailRes.runtime else null, fetchedAgeRating,
                (detailRes.releaseDate ?: detailRes.firstAirDate)?.split("-")?.first()?.toIntOrNull(),
                if (detailRes.status == "Returning Series") ShowStatus.Ongoing else ShowStatus.Completed, episodeTmdbMeta, detailRes.origin_country,
                detailRes.original_title ?: detailRes.original_name,
                extractedEnglishTitle,
                detailRes.vote_average,
                selectedLogo != null && selectedLogo.iso_639_1?.lowercase() != preferred,
                detailRes.genres.orEmpty().mapNotNull { it.id },
                detailRes.backdropPath?.takeIf(String::isNotBlank)
                    ?.let { "https://image.tmdb.org/t/p/w1280$it" },
                detailRes.posterPath?.takeIf(String::isNotBlank)
                    ?.let { "https://image.tmdb.org/t/p/w780$it" },
                detailRes.genres.orEmpty().mapNotNull { it.name?.takeIf(String::isNotBlank) },
                detailRes.id?.toString()?.takeIf { it == tmdbIdStr &&
                    finalImdbId?.let { imdb -> IMDB_ID_REGEX.matches(imdb) &&
                        detailRes.external_ids?.imdb_id == imdb } == true },
                detailRes.createdBy?.takeIf { !isMovie && detailRes.id?.toString() == tmdbIdStr },
                episodeTmdbStamps.toMap(), langCode
            )
        }

        private fun processEpisodes(
            provider: StremioC, 
            finalImdbId: String?, 
            episodeTmdbMeta: Map<String, TmdbEpisode>, 
            targetVideos: List<Video>?, 
            type: String?, 
            showTitle: String?, 
            tmdbId: Int?, 
            isAnime: Boolean, 
            isBollywood: Boolean, 
            isAsian: Boolean, 
            isCartoon: Boolean, 
            originalTitle: String?, 
            englishTitle: String?, 
            aniListId: Int?, 
            malId: Int?,
            kitsuId: String?,
            year: Int? = null, 
            originalAnimeId: String? = null,
            animeEpisodeSeasons: Map<Int, AnimeSeasonMapping> = emptyMap(),
            kitsuEpisodes: Map<Int, Map<Int, Int>> = emptyMap(),
            sourceStatuses: org.json.JSONArray? = null,
            verifiedKitsu: Set<Pair<Int, Int>> = emptySet(),
            kitsuApiImdbId: String? = null,
            kitsuApiImdbRows: Map<Pair<Int, Int>, KitsuApiImdbEpisode> = emptyMap(),
            verifiedStreamTmdbId: Int? = null,
            metadataTmdbType: String? = null
        ): List<Episode> {
            val videos = targetVideos ?: emptyList()

            val maxRegularSeason = videos.mapNotNull { it.seasonNumber }.filter { it > 0 }.maxOrNull() ?: 0
            val targetSeasonForZero = maxRegularSeason + 1

            val videosByDisplaySeason = videos.groupBy {
                val s = it.seasonNumber ?: 0
                if (s == 0) targetSeasonForZero else s
            }

            val processedEpisodes = mutableListOf<Episode>()
            val parser = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            fun day(value: String?): Long? = value?.take(10)?.let { stamp ->
                runCatching { parser.parse(stamp)?.time?.div(86_400_000L) }.getOrNull()
            }
            val tmdbEpisodeDays = episodeTmdbMeta.mapValues { (_, ep) -> day(ep.airDate) }
            val tmdbKeysByEpisode = episodeTmdbMeta.keys.groupBy { it.substringAfterLast('_') }
            val byAirDate = if (isAnime) tmdbEpisodeDays.entries.mapNotNull { (key, date) ->
                date?.let { it to key }
            }.groupBy({ it.first }, { it.second }) else emptyMap()
            val usedTmdb = mutableSetOf<String>()
            val titleScoped = originalAnimeId?.substringBefore(':') in animePrefixes &&
                videos.mapNotNull { it.seasonNumber?.takeIf { n -> n > 0 } }.distinct() == listOf(1)
            val absoluteByEpisode = mutableMapOf<Pair<Int, Int>, Int>()
            var total = 0
            var contiguous = true
            var nextSeason = 1
            for (s in videosByDisplaySeason.keys.filter { it > 0 }.sorted()) {
                val numbered = videosByDisplaySeason[s].orEmpty()
                    .mapNotNull { (it.episode ?: it.number)?.takeIf { n -> n > 0 } }
                    .distinct().sorted()
                if (titleScoped || !contiguous || s != nextSeason ||
                    numbered.isEmpty() || numbered != (1..numbered.size).toList()) {
                    contiguous = false
                    continue
                }
                for (n in numbered) absoluteByEpisode[s to n] = total + n
                total += numbered.size
                nextSeason++
            }

            for ((displaySeason, seasonVideos) in videosByDisplaySeason.toSortedMap()) {
                val normalEpisodes = seasonVideos.filter { (it.episode ?: it.number ?: 0) > 0 }
                    .sortedBy { it.episode ?: it.number ?: 0 }

                val zeroEpisodes = seasonVideos.filter { (it.episode ?: it.number ?: 0) <= 0 }
                    .sortedBy { it.title ?: it.name ?: "" }

                val uniqueEpisodeChecker = mutableSetOf<Int>()
                val finalSeasonVideos = mutableListOf<Pair<Video, Int>>()

                var maxEpisodeNum = 0
                for (video in normalEpisodes) {
                    val epNum = video.episode ?: video.number ?: 1
                    maxEpisodeNum = maxOf(maxEpisodeNum, epNum)
                    uniqueEpisodeChecker.add(epNum)
                    finalSeasonVideos.add(video to epNum)
                }

                var nextZeroEpNum = maxEpisodeNum + 1
                for (video in zeroEpisodes) {
                    while (uniqueEpisodeChecker.contains(nextZeroEpNum)) {
                        nextZeroEpNum++
                    }
                    uniqueEpisodeChecker.add(nextZeroEpNum)
                    finalSeasonVideos.add(video to nextZeroEpNum)
                    maxEpisodeNum = maxOf(maxEpisodeNum, nextZeroEpNum)
                }

                val usedBeforeSeason = usedTmdb.toSet()
                for ((video, displayEpisode) in finalSeasonVideos) {
                    val imdbSeason = if (originalAnimeId != null) video.imdbSeason
                        else video.imdbSeason ?: video.seasonNumber
                    val imdbEpisode = if (originalAnimeId != null) video.imdbEpisode
                        else video.imdbEpisode ?: video.episode ?: video.number

                    val rawTuple = provider.parseImdbStreamTuple(video.id)
                    val parentImdb = rawTuple?.first ?: finalImdbId?.takeIf(StremioC.IMDB_ID_REGEX::matches)
                    val epImdbId = parentImdb
                    val sourceSeason = video.seasonNumber?.takeIf { it >= 0 }
                    val sourceEpisode = (video.episode ?: video.number)?.takeIf { it > 0 }
                    val episodeImdbId = if (parentImdb != null && sourceSeason != null && sourceEpisode != null &&
                        (rawTuple == null || (rawTuple.second == sourceSeason && rawTuple.third == sourceEpisode))) {
                        listOfNotNull(video.imdb_id, video.id).filter {
                            it != parentImdb && StremioC.IMDB_ID_REGEX.matches(it)
                        }.distinct().singleOrNull()
                    } else null
                    val sourceImdbTuple = rawTuple ?: if (parentImdb != null && sourceSeason != null &&
                        sourceEpisode != null && originalAnimeId == null) {
                        val s = video.imdbSeason?.takeIf { it >= 0 }
                        val e = video.imdbEpisode?.takeIf { it > 0 }
                        if (s != null && e != null) Triple(parentImdb, s, e)
                        else Triple(parentImdb, sourceSeason, sourceEpisode)
                    } else null

                    val isSpecial = video.seasonNumber == 0
                    val mapping = if (isSpecial) null else animeEpisodeSeasons[displaySeason]
                    // A page-wide anime ID may belong to season 1, not this episode.
                    val seasonSpecificIds = isAnime && displaySeason > 1 && originalAnimeId == null &&
                        finalImdbId?.let { StremioC.IMDB_ID_REGEX.matches(it) } == true
                    val trackerMapping = if (seasonSpecificIds) mapping?.takeIf { candidate ->
                        listOf(candidate.imdbSeason, candidate.tvdbSeason,
                            candidate.traktSeason, candidate.tmdbSeason).any { it == displaySeason }
                    } else null
                    val tmdbSeason = mapping?.tmdbSeason
                    val priorEnd = if (mapping?.tmdbFromEpisode == null && tmdbSeason != null)
                        usedBeforeSeason.asSequence().filter { it.substringBefore('_').toIntOrNull() == tmdbSeason }
                            .mapNotNull { it.substringAfter('_').toIntOrNull() }.maxOrNull() else null
                    val sourceFrom = if (titleScoped) 1 else mapping?.run {
                        when {
                            imdbSeason == displaySeason && alternateImdbFromEpisode != null -> alternateImdbFromEpisode
                            tvdbSeason == displaySeason && tvdbFromEpisode != null -> tvdbFromEpisode
                            traktSeason == displaySeason && traktFromEpisode != null -> traktFromEpisode
                            tmdbSeason == displaySeason && tmdbFromEpisode != null -> tmdbFromEpisode
                            else -> null
                        }
                    } ?: 1
                    val directEpisode = (mapping?.tmdbFromEpisode ?: priorEnd?.plus(1) ?: 1) +
                        displayEpisode - sourceFrom
                    val originalDay = day(video.firstAired ?: video.released)
                    val explicitAbsolute = video.absoluteEpisode?.takeIf { it > 0 }
                    val absolute = explicitAbsolute ?: absoluteByEpisode[displaySeason to displayEpisode]
                    val claimedRange = absolute?.let { n -> mapping?.tmdbRanges
                        ?.singleOrNull { n >= it.start && (it.end == null || n <= it.end) } }
                    val range = claimedRange?.takeIf { candidate ->
                        val targetDay = tmdbEpisodeDays["${candidate.season}_$absolute"]
                        explicitAbsolute != null && (!titleScoped || absolute != displayEpisode) ||
                            originalDay != null && targetDay != null &&
                            kotlin.math.abs(originalDay - targetDay) <= 1L
                    }
                    val aioCandidate = if (isSpecial) "0_$displayEpisode" else
                        range?.let { "${it.season}_$absolute" }
                            ?: tmdbSeason?.takeIf { claimedRange == null || mapping?.tmdbFromEpisode != null }
                                ?.let { "${it}_$directEpisode" }
                    val aioEpisode = aioCandidate?.let { episodeTmdbMeta[it] }
                    val aioDateDiff = originalDay?.let { a ->
                        day(aioEpisode?.airDate)?.let { kotlin.math.abs(a - it) }
                    }
                    val rejectedAio = aioDateDiff != null && aioDateDiff >= 30L
                    val directKey = aioCandidate?.takeIf {
                        aioEpisode != null && !rejectedAio && it !in usedTmdb &&
                            (range != null || priorEnd == null || aioDateDiff != null && aioDateDiff <= 1L)
                    }
                    val kitsuAbsolute = explicitAbsolute ?: kitsuEpisodes[if (isSpecial) 0 else displaySeason]
                        ?.get(displayEpisode)
                    val kitsuMatches = if (directKey == null) kitsuAbsolute?.let { n ->
                        tmdbKeysByEpisode[n.toString()].orEmpty().filter { key ->
                            val targetDay = tmdbEpisodeDays[key]
                            key.endsWith("_$n") &&
                                key.startsWith("0_") == isSpecial &&
                                key != (if (rejectedAio) aioCandidate else null) &&
                                (originalDay != null && targetDay != null &&
                                    kotlin.math.abs(originalDay - targetDay) <= 1L ||
                                    n > displayEpisode &&
                                    (explicitAbsolute == n ||
                                        (if (isSpecial) 0 else displaySeason) to displayEpisode in verifiedKitsu ||
                                        mapping?.tmdbFromEpisode?.let { it + displayEpisode - 1 == n } == true) &&
                                    (originalDay == null || targetDay == null ||
                                        kotlin.math.abs(originalDay - targetDay) < 30L))
                        }
                    }.orEmpty() else emptyList()
                    val absoluteKey = kitsuMatches.singleOrNull()?.takeUnless { it in usedTmdb }
                    val dateMatches = if (isAnime && directKey == null && absoluteKey == null &&
                        originalDay != null) (-1L..1L)
                            .flatMap { byAirDate[originalDay + it].orEmpty() }
                            .filter { it.startsWith("0_") == isSpecial }.distinct()
                        else emptyList()
                    val airDateKey = dateMatches.singleOrNull()?.takeUnless { it in usedTmdb }
                    val mappedKey = directKey ?: absoluteKey ?: airDateKey
                    if (mappedKey != null) usedTmdb.add(mappedKey)
                    val localKitsuId = mapping?.kitsuId ?: kitsuId
                    val exactKitsuImdb = if (titleScoped && localKitsuId != null &&
                        kitsuApiImdbId != null && !isSpecial && (mapping?.alternateImdbId ?: mapping?.imdbId ?: kitsuApiImdbId) == kitsuApiImdbId)
                        kitsuApiImdbRows.entries.filter { (_, row) ->
                        row.kitsuId == localKitsuId && row.local == displayEpisode
                    }.singleOrNull()?.key?.let { (season, number) -> "$kitsuApiImdbId:$season:$number" } else null
                    val streamKitsu = sourceImdbTuple?.takeIf { it.first == kitsuApiImdbId && it.second > 0 }
                        ?.let { kitsuApiImdbRows[it.second to it.third] }
                        ?.takeIf { !it.identityAmbiguous && it.kitsuId != null && (it.local ?: 0) > 0 }
                    val ep = video.toEpisode(
                        provider, type, epImdbId, episodeTmdbMeta, 
                        displaySeason, displayEpisode, showTitle, tmdbId, 
                        isAnime, isBollywood, isAsian, isCartoon, 
                        imdbSeason, imdbEpisode, originalTitle, englishTitle,
                        if (seasonSpecificIds) trackerMapping?.aniListId else aniListId,
                        if (seasonSpecificIds) trackerMapping?.malId else malId,
                        if (seasonSpecificIds) trackerMapping?.kitsuId else kitsuId,
                        provider.mainUrl,
                        year, 
                        originalAnimeId,
                        mappedKey, isAnime || mapping != null || kitsuEpisodes.containsKey(displaySeason),
                        sourceImdbTuple?.let { "${it.first}:${it.second}:${it.third}" } ?: exactKitsuImdb,
                        parentImdb, episodeImdbId, verifiedStreamTmdbId, streamKitsu?.kitsuId, streamKitsu?.local,
                        metadataTmdbType?.takeIf {
                            (rawTuple == null || rawTuple.first == finalImdbId) &&
                                (it != "movie" || rawTuple == null && episodeImdbId == null &&
                                    listOfNotNull(video.imdb_id, video.id).none { child ->
                                        IMDB_ID_REGEX.matches(child) && child != finalImdbId
                                    })
                        }
                    )
                    sourceStatuses?.put(org.json.JSONObject()
                        .put("s", displaySeason).put("e", displayEpisode)
                        .put("episodeImdbId", episodeImdbId.takeIf { parentImdb == finalImdbId })
                        .put("available", video.available ?: org.json.JSONObject.NULL)
                        .put("released", video.released ?: org.json.JSONObject.NULL)
                        .put("firstAired", video.firstAired ?: org.json.JSONObject.NULL)
                        .put("absolute", video.absoluteEpisode ?: org.json.JSONObject.NULL)
                        .apply {
                            if (mappedKey != null) {
                                put("tmdbSeason", mappedKey.substringBefore('_').toIntOrNull())
                                put("tmdbEpisode", mappedKey.substringAfter('_').toIntOrNull())
                            }
                        })
                    processedEpisodes.add(ep)
                }
            }

            return processedEpisodes.sortedWith(compareBy({ it.season }, { it.episode }))
        }

        suspend fun toLoadResponse(
            provider: StremioC, 
            imdbId: String?, 
            addonDeferred: Deferred<CatalogEntry?>?, 
            preFetchedDetail: TmdbDetailResponse? = null,
            preFetchedDetailTmdbId: String? = null,
            preFetchedDetailMediaType: String? = null,
            preFetchedCollection: Deferred<List<TmdbMedia>>? = null,
            preFetchedFind: Pair<String, String>? = null,
            preFetchedFindImdbId: String? = null,
            fetchedAniListId: Int? = null, 
            fetchedMalId: Int? = null,
            fetchedKitsuId: String? = null,
            resolvedTmdbId: String? = null,
            resolvedTmdbMediaType: String? = null,
            resolvedIdHolder: Array<String?>? = null,
            requestedAnimeId: String? = null,
            requestedEntryId: String? = null,
            requestedEntryType: String? = null,
            requestedMapping: AnimeSeasonMapping? = null
        ): LoadResponse = coroutineScope {
            val syncedEntry = addonDeferred?.await()
            val detailedEntry = syncedEntry ?: this@CatalogEntry
            val fullMetadataSync = StremioC.isMetadataSwapAllowed(provider.mainUrl)
            val nonstandardType =
                provider.detailMediaType(detailedEntry.type ?: this@CatalogEntry.type) == null
            val originalAnimeId = requestedAnimeId
                ?: this@CatalogEntry.id?.takeIf { provider.isLibraryAnimeId(it) }
                ?: if (nonstandardType) {
                    detailedEntry.id?.takeIf { provider.isLibraryAnimeId(it) }
                        ?: detailedEntry.kitsuIdExt?.toIntOrNull()?.takeIf { it > 0 }?.let { "kitsu:$it" }
                        ?: detailedEntry.malIdExt?.toIntOrNull()?.takeIf { it > 0 }?.let { "mal:$it" }
                } else null
            val extraAnimeMapping = if (nonstandardType && originalAnimeId != null &&
                originalAnimeId != requestedAnimeId && originalAnimeId != this@CatalogEntry.id) {
                provider.resolveAnimeIdForLoad(originalAnimeId)
            } else null

            var finalImdbId = if (this@CatalogEntry.id?.startsWith("tt") == true) this@CatalogEntry.id 
                              else imdbId?.takeIf { it.startsWith("tt") || provider.isLibraryAnimeId(it) }

            if (finalImdbId == null && detailedEntry.links?.isNotEmpty() == true) {
                finalImdbId = detailedEntry.links.firstOrNull { it.category == "imdb" }?.url?.substringAfterLast("/")?.takeIf { it.startsWith("tt") }
            }
            if (finalImdbId == null) {
                finalImdbId = provider.extractImdbId(detailedEntry.logo) ?: provider.extractImdbId(detailedEntry.poster) ?: provider.extractImdbId(detailedEntry.background)
            }
            if (nonstandardType && finalImdbId == null) finalImdbId = extraAnimeMapping?.imdbId
            val eligibleNonstandardId = nonstandardType && (
                sequenceOf(this@CatalogEntry.id, detailedEntry.id, originalAnimeId, finalImdbId)
                    .any { provider.isTmdbEligibleId(it) } ||
                sequenceOf(this@CatalogEntry.tmdbIdExt, detailedEntry.tmdbIdExt,
                    this@CatalogEntry.malIdExt, detailedEntry.malIdExt,
                    this@CatalogEntry.kitsuIdExt, detailedEntry.kitsuIdExt)
                    .any { it?.toIntOrNull()?.let { n -> n > 0 } == true } ||
                (this@CatalogEntry.moviedb_id ?: 0) > 0 ||
                (detailedEntry.moviedb_id ?: 0) > 0
            )

            var tmdbIdStr: String? = resolvedTmdbId ?: extraAnimeMapping?.tmdbId?.toString()
                ?: if (this@CatalogEntry.id?.startsWith("tmdb:") == true)
                    this@CatalogEntry.id.removePrefix("tmdb:")
                else this@CatalogEntry.moviedb_id?.toString()
                    ?: this@CatalogEntry.tmdbIdExt ?: detailedEntry.tmdbIdExt
                    ?: detailedEntry.id?.takeIf { nonstandardType && it.startsWith("tmdb:") }
                        ?.removePrefix("tmdb:")
            var tmdbType = provider.detailMediaType(detailedEntry.type ?: this@CatalogEntry.type)
            if (nonstandardType) {
                if (!eligibleNonstandardId) tmdbIdStr = null
                tmdbType = if (eligibleNonstandardId) when {
                    tmdbIdStr != null && tmdbIdStr == resolvedTmdbId -> resolvedTmdbMediaType
                    tmdbIdStr != null && tmdbIdStr == extraAnimeMapping?.tmdbId?.toString() ->
                        extraAnimeMapping?.tmdbMediaType
                    else -> null
                } else null
            }
            if (tmdbType != null && tmdbIdStr == null && finalImdbId?.startsWith("tt") == true &&
                preFetchedFind?.second == tmdbType && preFetchedFindImdbId == finalImdbId) {
                tmdbIdStr = preFetchedFind.first
            }
            val lookupImdbId = finalImdbId?.takeIf { StremioC.IMDB_ID_REGEX.matches(it) }
            val lookupMediaType = tmdbType
            val needsTmdbFind = if (nonstandardType) tmdbType == null else tmdbIdStr == null
            val findApiDeferred: Deferred<Pair<String, String>?>? = if (
                needsTmdbFind && lookupImdbId != null &&
                    (!nonstandardType || eligibleNonstandardId)
            ) {
                async(Dispatchers.IO) {
                    provider.fetchTmdbFindForLoad(lookupImdbId, lookupMediaType)
                }
            } else null
            val recommendationMalId = fetchedMalId ?: detailedEntry.malIdExt?.toIntOrNull()
                ?: originalAnimeId?.takeIf { it.startsWith("mal:") }
                    ?.substringAfter(':')?.toIntOrNull()
            val sourceTracker = SimklAnimeCatalog.entryId(originalAnimeId ?: requestedEntryId)
            val recommendationSeed = listOfNotNull(requestedMapping, extraAnimeMapping).firstOrNull {
                (it.simklId ?: 0) > 0 && when (sourceTracker?.kind) {
                    "mal" -> it.malId?.toString() == sourceTracker?.value
                    "kitsu" -> it.kitsuId == sourceTracker?.value
                    "anilist" -> it.aniListId?.toString() == sourceTracker?.value
                    else -> false
                }
            }?.simklId?.let { "anime" to it.toString() }
            var resolvedSimklJob: Deferred<List<SimklSuggestion>>? = null
            fun startRecommendations() {
                if (resolvedSimklJob != null || tmdbType !in setOf("movie", "tv")) return
                resolvedSimklJob = StremioC.requestSimklSuggestions(
                    if (tmdbType == "movie") "movie" else "series",
                    tmdbIdStr, finalImdbId?.takeIf { StremioC.IMDB_ID_REGEX.matches(it) },
                    recommendationMalId, recommendationSeed)
            }
            if (!nonstandardType) startRecommendations()
            val relationEntryId = requestedEntryId ?: this@CatalogEntry.id
            val relationEntryType = canonicalDetailType(requestedEntryType ?: this@CatalogEntry.type)
                ?.takeIf { it == "movie" || it == "series" }
                ?: if (detailedEntry.type == "movie") "movie" else "series"
            val relations = relatedTitles(provider, detailedEntry, relationEntryId, relationEntryType)

            var finalVideos = detailedEntry.videos ?: this@CatalogEntry.videos
            val hasSourceVideos = !finalVideos.isNullOrEmpty()
            val finalTrailersSources = detailedEntry.trailersSources ?: this@CatalogEntry.trailersSources
            val finalTrailerStreams = detailedEntry.trailerStreams ?: this@CatalogEntry.trailerStreams
            val originalName = sequenceOf(detailedEntry.name, detailedEntry.title,
                this@CatalogEntry.name, this@CatalogEntry.title)
                .firstOrNull { !it.isNullOrBlank() }
            var finalGenre = listOfNotNull(detailedEntry.genre, detailedEntry.genres,
                this@CatalogEntry.genre, this@CatalogEntry.genres).firstOrNull { it.isNotEmpty() }
            // Skip unsupported SVG URLs, including an SVG wrapped by an art proxy.
            fun isSvgLogo(url: String): Boolean {
                val parsed = url.toHttpUrlOrNull() ?: return url.substringBefore('?')
                    .endsWith(".svg", ignoreCase = true)
                return parsed.encodedPath.endsWith(".svg", ignoreCase = true) ||
                    parsed.queryParameter("url")?.toHttpUrlOrNull()?.encodedPath
                        ?.endsWith(".svg", ignoreCase = true) == true
            }
            // Prefer the active addon's meta.logo regardless of which addon supplies it.
            val addonLogo = detailedEntry.logo?.takeIf { it.isNotBlank() && !isSvgLogo(it) }
            val fallbackAddonLogo = sequenceOf(detailedEntry.logoUrl, detailedEntry.providerArt?.logo,
                this@CatalogEntry.logo, this@CatalogEntry.logoUrl, this@CatalogEntry.providerArt?.logo)
                .firstOrNull { !it.isNullOrBlank() && !isSvgLogo(it) }
            val genreTargets = (detailedEntry.links.orEmpty() + this@CatalogEntry.links.orEmpty())
                .mapNotNull { link ->
                    val name = link.name?.takeIf { it in finalGenre.orEmpty() }
                        ?: return@mapNotNull null
                    if (!link.category.equals("Genres", ignoreCase = true)) return@mapNotNull null
                    val target = runCatching {
                        val uri = android.net.Uri.parse(link.url)
                        val parts = uri.pathSegments
                        if (uri.scheme != "stremio" || parts.size != 4 ||
                            parts[0] != "discover" || uri.getQueryParameter("genre") != name) null
                        else {
                            val manifest = android.net.Uri.parse(parts[1])
                            if (manifest.scheme !in listOf("http", "https") ||
                                manifest.host.isNullOrBlank() ||
                                manifest.authority.orEmpty().contains("@") ||
                                !manifest.path.orEmpty().endsWith("/manifest.json") ||
                                parts[2].isBlank() || parts[3].isBlank()) null
                            else CatalogShortcutTarget(parts[1], parts[2], parts[3], name)
                        }
                    }.getOrNull()
                    target?.let { name to it }
                }.toMap()
            var finalPoster = sequenceOf(detailedEntry.poster, this@CatalogEntry.poster)
                .firstOrNull { !it.isNullOrBlank() }
            val addonBackground = sequenceOf(detailedEntry.background, detailedEntry.backdrop,
                this@CatalogEntry.background, this@CatalogEntry.backdrop)
                .firstOrNull { !it.isNullOrBlank() }
                        val finalType = detailedEntry.type ?: this@CatalogEntry.type
            val extraActors = buildActorRows(detailedEntry.appExtras)
                .ifEmpty { buildActorRows(this@CatalogEntry.appExtras) }
            val nativeActors = if (extraActors.any { !it.crew }) extraActors else {
                fun plainCast(names: List<String>?) = names.orEmpty()
                    .mapNotNull { it.trim().takeIf { name -> name.isNotBlank() &&
                        !name.equals("null", ignoreCase = true) } }
                    .distinct()
                    .map { ActorRow(ActorData(Actor(it, noActorImage)), null, false) }
                extraActors + plainCast(detailedEntry.cast)
                    .ifEmpty { plainCast(this@CatalogEntry.cast) }
            }

            val videoSeasons = finalVideos.orEmpty().mapNotNull {
                it.seasonNumber?.takeIf { number -> number > 0 }
            }.distinct()
            val isMovieForSync = finalType == "movie" || isSingleMovie(finalType ?: "", finalVideos)

            val canSyncAnimeTrackers = isMovieForSync ||
                ((finalType == "series" || finalType == "tv" || eligibleNonstandardId) &&
                    videoSeasons.singleOrNull() != null)
            val useImdbSyncMapping = (originalAnimeId == null ||
                (originalAnimeId.startsWith("anilist:") &&
                    fetchedAniListId == null && fetchedMalId == null && fetchedKitsuId == null)) &&
                finalImdbId?.let { IMDB_ID_REGEX.matches(it) } == true && canSyncAnimeTrackers
            val animationNames = mutableSetOf("anime", "animation", "cartoon", "cartoons")
            CloudStreamApp.context?.let { ctx ->
                for (resource in listOf(com.lagradost.cloudstream3.R.string.anime,
                    com.lagradost.cloudstream3.R.string.anime_singular,
                    com.lagradost.cloudstream3.R.string.cartoons,
                    com.lagradost.cloudstream3.R.string.cartoons_singular)) {
                    runCatching { ctx.getString(resource).trim().lowercase(java.util.Locale.ROOT) }
                        .getOrNull()?.let(animationNames::add)
                }
            }
            val addonAnime = originalAnimeId != null || fetchedMalId != null ||
                fetchedAniListId != null || fetchedKitsuId != null ||
                sequenceOf(detailedEntry, this@CatalogEntry).any { entry ->
                    entry.type.equals("anime", true) || provider.isLibraryAnimeId(entry.id) ||
                        (entry.malIdExt?.toIntOrNull() ?: 0) > 0 ||
                        (entry.kitsuIdExt?.toIntOrNull() ?: 0) > 0 ||
                        (entry.genre.orEmpty() + entry.genres.orEmpty()).any {
                            it.trim().lowercase(java.util.Locale.ROOT) in animationNames
                        }
                }
            fun startImdbMapping() = async(Dispatchers.IO) {
                provider.fetchAnimeSeasonMapping(LoadData(
                    id = finalImdbId, imdbId = finalImdbId, isAnime = true))
            }
            var detailSyncMapping = if (useImdbSyncMapping && addonAnime) startImdbMapping() else null

            if (findApiDeferred != null) {
                val findResult = findApiDeferred.await()
                if (findResult != null && (nonstandardType || findResult.second == tmdbType)) {
                    if (nonstandardType) {
                        // Keep the IMDb find result's ID and type together.
                        tmdbIdStr = findResult.first
                        tmdbType = findResult.second
                    } else if (tmdbIdStr == null) tmdbIdStr = findResult.first
                }
            }
            var probedTmdbDetail: TmdbDetailResponse? = null
            if (eligibleNonstandardId && tmdbType == null &&
                tmdbIdStr?.toIntOrNull()?.let { it > 0 } == true) {
                // Direct TMDB ID with no type: check actual endpoints, never video counts.
                for (candidate in listOf("movie", "tv")) {
                    val detail = provider.fetchTmdbDetailForLoad(tmdbIdStr!!, candidate)
                    if (detail != null) {
                        tmdbType = candidate
                        probedTmdbDetail = detail
                        break
                    }
                }
            }
            val classificationDetail = probedTmdbDetail ?: preFetchedDetail?.takeIf {
                preFetchedDetailTmdbId == tmdbIdStr && preFetchedDetailMediaType == tmdbType
            }
            val earlyGenreIds = classificationDetail?.genres.orEmpty().mapNotNull { it.id }
            if (useImdbSyncMapping && detailSyncMapping == null && 16 in earlyGenreIds)
                detailSyncMapping = startImdbMapping()
            if (!nonstandardType || eligibleNonstandardId) startRecommendations()

            val castTmdbId = tmdbIdStr?.takeIf { it.toIntOrNull()?.let { id -> id > 0 } == true }
            val castTmdbType = tmdbType?.takeIf { it == "movie" || it == "tv" }
            val creditsDeferred = if (nativeActors.none { !it.crew } &&
                castTmdbId != null && castTmdbType != null &&
                (!nonstandardType || eligibleNonstandardId)) {
                async(Dispatchers.IO) {
                    buildActorRows(provider.fetchTmdbCredits(castTmdbType, castTmdbId))
                }
            } else null

            val animeEpisodeSeasons = if (tmdbType == "tv" && videoSeasons.isNotEmpty() &&
                (originalAnimeId != null || fetchedKitsuId != null ||
                    detailedEntry.kitsuIdExt != null || this@CatalogEntry.kitsuIdExt != null ||
                    fetchedMalId != null || fetchedAniListId != null ||
                    (nonstandardType && useImdbSyncMapping &&
                        (addonAnime || earlyGenreIds.isEmpty() || 16 in earlyGenreIds)))) {
                val bySeason = finalVideos.orEmpty().groupBy { it.seasonNumber }
                val eligible = videoSeasons.filter { season ->
                    val rows = bySeason[season].orEmpty()
                    val skip = rows.isNotEmpty() && rows.all { it.skipMetadataFallback() }
                    !skip
                }
                val regular = eligible.associateWith { season ->
                    bySeason[season].orEmpty().filter { (it.episode ?: it.number ?: 0) > 0 }
                }
                val directId = originalAnimeId?.takeIf { videoSeasons.size == 1 }
                coroutineScope {
                    fun reusable(season: Int, mapping: AnimeSeasonMapping?): AnimeSeasonMapping? =
                        mapping?.takeIf { previous ->
                            val rows = regular[season].orEmpty()
                            rows.isNotEmpty() && rows.all { ep ->
                                val absolute = ep.absoluteEpisode
                                absolute != null && previous.tmdbRanges.any { range ->
                                    absolute >= range.start && (range.end == null || absolute <= range.end)
                                }
                            }
                        }
                    suspend fun lookup(season: Int): AnimeSeasonMapping? =
                        StremioC.networkSemaphore.withPermit {
                            provider.fetchAnimeSeasonMapping(LoadData(
                                id = directId ?: finalImdbId,
                                imdbId = finalImdbId?.takeIf { directId == null },
                                originalAnimeId = directId,
                                kitsuId = fetchedKitsuId ?: detailedEntry.kitsuIdExt
                                    ?: this@CatalogEntry.kitsuIdExt,
                                malId = fetchedMalId, anilistId = fetchedAniListId,
                                isAnime = true, season = season
                            ))?.takeIf {
                                it.tmdbId == null || it.tmdbId.toString() == tmdbIdStr
                            }
                        }
                    val jobs = mutableMapOf<Int, Deferred<AnimeSeasonMapping?>>()
                    for (season in eligible) {
                        val rows = regular[season].orEmpty()
                        if (season == eligible.firstOrNull() || rows.isEmpty() || rows.any { it.absoluteEpisode == null })
                            jobs[season] = async(Dispatchers.IO) { lookup(season) }
                    }
                    var sharedRanges: AnimeSeasonMapping? = null
                    val results = linkedMapOf<Int, AnimeSeasonMapping>()
                    for ((index, season) in eligible.withIndex()) {
                        val reused = reusable(season, sharedRanges)
                        val mapping = if (reused != null) {
                            reused
                        } else jobs[season]?.await() ?: if (season in jobs) null else lookup(season)
                        if (mapping != null) results[season] = mapping
                        if (sharedRanges == null && mapping?.tmdbRanges?.isNotEmpty() == true)
                            sharedRanges = mapping
                        if (index == 0) {
                            for (next in eligible.drop(1)) {
                                if (next !in jobs && reusable(next, sharedRanges) == null)
                                    jobs[next] = async(Dispatchers.IO) { lookup(next) }
                            }
                        }
                    }
                    results
                }
            } else emptyMap()
            // Missing range/season mapping already requires Kitsu, irrespective of TMDB season responses.
            val earlyKitsuImdb = finalImdbId?.takeIf { IMDB_ID_REGEX.matches(it) }
            val earlyKitsu = if (addonAnime && tmdbType == "tv" && earlyKitsuImdb != null &&
                hasSourceVideos && !isSingleMovie(finalType, finalVideos) && finalVideos.orEmpty().any { video ->
                    val season = video.seasonNumber
                    season != null && !video.skipMetadataFallback() &&
                        animeEpisodeSeasons[season]?.let { mapping ->
                            mapping.tmdbSeason != null || video.absoluteEpisode?.let { n ->
                                mapping.tmdbRanges.singleOrNull { n >= it.start && (it.end == null || n <= it.end) }
                            } != null
                        } != true
                }) async(Dispatchers.IO) {
                    provider.fetchKitsuApiImdbEpisodes(earlyKitsuImdb)
                } else null
            var tmdbData: FetchedTmdbData? = null
            if (tmdbType != null && tmdbIdStr != null &&
                (!nonstandardType || eligibleNonstandardId)) {
                try {
                    val refinedMediaType = tmdbType
                    val safePrefetchedDetail = probedTmdbDetail ?: preFetchedDetail?.takeIf {
                        preFetchedDetailTmdbId == tmdbIdStr && preFetchedDetailMediaType == refinedMediaType
                    }
                    tmdbData = run {
                        fetchTmdbDetails(provider, refinedMediaType, tmdbIdStr!!,
                            refinedMediaType == "movie", finalImdbId, finalType, finalVideos,
                            safePrefetchedDetail, if (safePrefetchedDetail != null) preFetchedCollection else null,
                            addonLogoPreferred = !eligibleNonstandardId &&
                                (addonLogo != null || fallbackAddonLogo != null),
                            animeEpisodeSeasons = animeEpisodeSeasons,
                            requestKitsuSeason = animeEpisodeSeasons.isEmpty() &&
                                (fetchedKitsuId != null || detailedEntry.kitsuIdExt != null ||
                                    this@CatalogEntry.kitsuIdExt != null ||
                                    originalAnimeId?.startsWith("kitsu:") == true))
                    }
                } catch (e: Exception) {
                }
            }

            if (finalPoster == null) finalPoster = tmdbData?.fetchedPoster
            if (finalGenre.isNullOrEmpty()) finalGenre = tmdbData?.fetchedGenres
            val finalBackground = addonBackground ?: tmdbData?.fetchedBackdrop
            val finalName = (if (nonstandardType) tmdbData?.fetchedTitle else originalName)
                ?.takeIf { it.isNotBlank() }
                ?: (if (nonstandardType) originalName else tmdbData?.fetchedTitle)
                    ?.takeIf { it.isNotBlank() } ?: "Unknown Content"
            val finalAddonDescription = sequenceOf(detailedEntry.description, detailedEntry.overview,
                this@CatalogEntry.description, this@CatalogEntry.overview)
                .firstOrNull { !it.isNullOrBlank() }
            var finalDescription = if (fullMetadataSync)
                finalAddonDescription ?: tmdbData?.fetchedOverview?.takeIf { it.isNotBlank() }
            else if (eligibleNonstandardId)
                tmdbData?.fetchedOverview?.takeIf { it.isNotBlank() } ?: finalAddonDescription
            else finalAddonDescription ?: tmdbData?.fetchedOverview?.takeIf { it.isNotBlank() }


            if (finalType != "movie" && finalType != "series") {
                finalDescription = if (finalDescription.isNullOrBlank()) originalName else "$finalDescription<br>$originalName"
            }

            val movieId = originalAnimeId ?: this@CatalogEntry.kitsuIdExt?.let { "kitsu:$it" }
                ?: this@CatalogEntry.id ?: ""
            if (tmdbData != null && finalVideos.isNullOrEmpty() && tmdbData.episodeTmdbMeta.isNotEmpty()) {
                val generatedVideos = tmdbData.episodeTmdbMeta.mapNotNull { (key, tmdbEp) ->
                    val parts = key.split("_")
                    if (parts.size == 2) {
                        val s = parts[0].toIntOrNull() ?: return@mapNotNull null
                        val e = parts[1].toIntOrNull() ?: return@mapNotNull null
                        Video(
                            id = movieId, 
                            title = tmdbEp.name,
                            seasonNumber = s,
                            episode = e,
                            overview = tmdbEp.overview,
                            released = tmdbEp.airDate
                        )
                    } else null
                }
                if (generatedVideos.isNotEmpty()) {
                    finalVideos = generatedVideos
                }
            }

            val fallbackTrailers = finalTrailerStreams.orEmpty().mapNotNull { item ->
                parseTrailerYoutubeId(item.ytId)?.let { id ->
                    TrailerChoice(id, item.title?.takeIf { it.isNotBlank() } ?: "Trailer", "Trailer",
                        item.language ?: item.lang ?: item.isoLanguage)
                }
            }.ifEmpty {
                finalTrailersSources.orEmpty().mapNotNull { item ->
                    parseTrailerYoutubeId(item.source)?.let { id ->
                        TrailerChoice(id, item.type ?: "Trailer", item.type ?: "Trailer",
                            item.language ?: item.lang ?: item.isoLanguage)
                    }
                }
            }
            val finalTrailers = collectStremioTrailers(
                emptyList(), if (fullMetadataSync)
                    fallbackTrailers.ifEmpty { tmdbData?.fetchedTrailers.orEmpty() }
                else tmdbData?.fetchedTrailers.orEmpty().ifEmpty { fallbackTrailers }
            )

            val countries = tmdbData?.fetchedOriginCountry ?: emptyList()
            val isBollywood = countries.any { it.contains("IN", true) || it.contains("India", true) }
            val isAsian = countries.any { it.contains("KR", true) || it.contains("JP", true) || it.contains("CN", true) || it.contains("TH", true) || it.contains("TW", true) }
            val isCartoon = tmdbData?.fetchedGenreIds?.contains(16) == true ||
                finalGenre?.any { it.contains("Animation", true) } == true
            val isAnimeFromMetadata = originalAnimeId != null || fetchedMalId != null || provider.isLibraryAnimeId(finalImdbId) || finalGenre?.contains("Anime") == true || (countries.any { it.contains("JP", true) } && isCartoon)
            val genreIds = tmdbData?.fetchedGenreIds.orEmpty().ifEmpty { earlyGenreIds }
            val confirmedNonAnime = !addonAnime && genreIds.isNotEmpty() && 16 !in genreIds
            if (useImdbSyncMapping && detailSyncMapping == null && !confirmedNonAnime)
                detailSyncMapping = startImdbMapping()
            // Kitsu's IMDb lookup uses the source videos and TMDB episode metadata,
            // not the title-level AIO mapping; overlap only when it was already required.
            val dateParser = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val needsKitsu = !confirmedNonAnime && !finalVideos.isNullOrEmpty() &&
                !isSingleMovie(finalType, finalVideos) && finalVideos.orEmpty().any { video ->
                if (hasSourceVideos && video.skipMetadataFallback()) return@any false
                val season = video.seasonNumber ?: return@any false
                val mapping = animeEpisodeSeasons[season]
                val absolute = video.absoluteEpisode
                val range = absolute?.let { n -> mapping?.tmdbRanges
                    ?.singleOrNull { n >= it.start && (it.end == null || n <= it.end) } }
                val key = range?.let { "${it.season}_$absolute" }
                    ?: mapping?.tmdbSeason?.let { target ->
                        val number = (video.episode ?: video.number ?: 1) +
                            (mapping.tmdbFromEpisode ?: 1) - 1
                        "${target}_$number"
                    }
                val matched = key?.let { tmdbData?.episodeTmdbMeta?.get(it) }
                if (matched == null) true else {
                    val sourceDate = (video.firstAired ?: video.released)?.take(10)
                    val targetDate = matched.airDate?.take(10)
                    if (sourceDate == null || targetDate == null) false else
                        runCatching {
                            val left = dateParser.parse(sourceDate)?.time
                            val right = dateParser.parse(targetDate)?.time
                            left != null && right != null &&
                                kotlin.math.abs(left - right) >= 30L * 86_400_000L
                        }.getOrDefault(false)
                }
            }
            val kitsuApiImdbDeferred = earlyKitsu ?: if (needsKitsu) async(Dispatchers.IO) {
                provider.fetchKitsuApiImdbEpisodes(finalImdbId)
            } else null
            val imdbSyncMapping = detailSyncMapping?.await()
            val isAnimeMedia = isAnimeFromMetadata || imdbSyncMapping != null
            val originalTrackerId = originalAnimeId?.substringAfter(':')?.substringBefore(':')
                ?.toIntOrNull()?.takeIf { it > 0 }
            val finalMalId = imdbSyncMapping?.malId ?: fetchedMalId
                ?: originalTrackerId?.takeIf { originalAnimeId?.startsWith("mal:") == true }
            val finalAniId = imdbSyncMapping?.aniListId ?: fetchedAniListId
                ?: originalTrackerId?.takeIf { originalAnimeId?.startsWith("anilist:") == true }
            val finalKitsuId = imdbSyncMapping?.kitsuId?.toIntOrNull()?.takeIf { it > 0 }
                ?: fetchedKitsuId?.toIntOrNull()?.takeIf { it > 0 }
                ?: originalTrackerId?.takeIf { originalAnimeId?.startsWith("kitsu:") == true }
            val cleanImdbId = finalImdbId?.let(provider::parentMediaId)
            val cleanTmdbId = tmdbIdStr?.substringBefore(":")
            val verifiedStreamTmdbId = tmdbData?.verifiedTmdbId?.takeIf { it == cleanTmdbId }
                ?.toIntOrNull()?.takeIf { it > 0 }
            val metadataTmdbType = tmdbType?.takeIf {
                verifiedStreamTmdbId != null && it in setOf("movie", "tv")
            }
            val tmdbRecommendations = tmdbData?.fetchedRecommendations
            val recommendationJob = resolvedSimklJob
            val readySimklRows = if (recommendationJob?.isCompleted == true) {
                try { recommendationJob.await() } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { emptyList() }
            } else emptyList()
            val relationSource = SimklAnimeCatalog.entryId(relationEntryId)
            val recommendationEntry = relationEntryId?.let { "$relationEntryType:$it" }
            val currentIdentity = (when (tmdbType) {
                "movie" -> "movie"
                "tv" -> "series"
                else -> relationEntryType
            }) to buildSet<String> {
                cleanTmdbId?.let { add("tmdb:$it") }
                cleanImdbId?.let(::add)
                relationSource?.let { add(if (it.kind == "imdb") it.value else "${it.kind}:${it.value}") }
                recommendationMalId?.let { add("mal:$it") }
                recommendationSeed?.let { add("simkl:${it.second}") }
            }
            val relationSeeds = (listOfNotNull(requestedMapping, extraAnimeMapping, imdbSyncMapping) +
                animeEpisodeSeasons.toSortedMap().values).distinctBy { it.simklId }
            val relationAnimeId = originalAnimeId ?: fetchedKitsuId?.let { "kitsu:$it" }
                ?: detailedEntry.kitsuIdExt?.let { "kitsu:$it" }
                ?: fetchedMalId?.let { "mal:$it" } ?: detailedEntry.malIdExt?.let { "mal:$it" }
                ?: fetchedAniListId?.let { "anilist:$it" }
            val expandedRelations = if (relationSource != null && relations.any {
                    SimklAnimeCatalog.entryId(it.id)?.kind == relationSource.kind
                } && (isAnimeMedia || addonAnime || !confirmedNonAnime || relationSource.kind == "simkl"))
                StremioC.simklSuggestionScope.async {
                    withTimeoutOrNull(8_000L) {
                        expandRelations(provider, relations, relationSource, relationEntryType,
                            relationSeeds, cleanImdbId, relationAnimeId)
                    } ?: relations
                } else null
            val recommendationsForPage = mergeRecommendations(
                provider, relations, tmdbRecommendations, readySimklRows, currentIdentity
            )

            resolvedIdHolder?.let {
                it[0] = cleanImdbId
                it[1] = cleanTmdbId
            }

            val finalYear = sequenceOf(detailedEntry.year, this@CatalogEntry.year)
                .mapNotNull { it?.trim()?.toIntOrNull()?.takeIf { year -> year in 1800..3000 } }
                .firstOrNull() ?: tmdbData?.fetchedYear
            val countryCode = java.util.Locale.forLanguageTag(StremioTmdb.language()).country
            val finalAgeRating = sequenceOf(detailedEntry.appExtras, this@CatalogEntry.appExtras)
                .mapNotNull { it?.certificationLocal?.trim()?.takeIf(String::isNotBlank) }
                .firstOrNull()
                ?: sequenceOf(detailedEntry.appExtras, this@CatalogEntry.appExtras)
                    .mapNotNull { it?.certifications?.get(countryCode)?.trim()?.takeIf(String::isNotBlank) }
                    .firstOrNull()
                ?: sequenceOf(detailedEntry.appExtras, this@CatalogEntry.appExtras)
                    .mapNotNull { it?.certifications?.get("US")?.trim()?.takeIf(String::isNotBlank) }
                    .firstOrNull()
                ?: sequenceOf(detailedEntry.contentRating, detailedEntry.certification,
                    this@CatalogEntry.contentRating, this@CatalogEntry.certification)
                    .firstOrNull { !it.isNullOrBlank() }
                ?: tmdbData?.fetchedAgeRating
            val finalShowStatus = sequenceOf(detailedEntry.status, this@CatalogEntry.status)
                .mapNotNull { status -> when (status?.trim()?.lowercase()) {
                    "ended", "canceled", "cancelled" -> ShowStatus.Completed
                    "returning series", "in production" -> ShowStatus.Ongoing
                    else -> null
                } }.firstOrNull() ?: tmdbData?.fetchedStatus
            val finalRatingValue = sequenceOf(detailedEntry.imdbRating, this@CatalogEntry.imdbRating,
                detailedEntry.rating, this@CatalogEntry.rating)
                .mapNotNull { it?.trim()?.toDoubleOrNull()?.takeIf { n -> n.isFinite() && n > 0 && n <= 10 } }
                .firstOrNull()?.toString()
                ?: tmdbData?.fetchedVoteAverage?.takeIf { it.isFinite() && it > 0 && it <= 10 }?.toString()

            val hasAnimeTrackerIds = finalMalId != null || finalAniId != null ||
                this@CatalogEntry.kitsuIdExt != null || finalKitsuId != null
            val finalMovieType = when {
                finalType?.trim().equals("tv", ignoreCase = true) -> TvType.Live
                isAnimeMedia && hasAnimeTrackerIds -> TvType.AnimeMovie
                else -> TvType.Movie
            }
            val finalSeriesType = if (isAnimeMedia && hasAnimeTrackerIds) TvType.Anime else TvType.TvSeries
            val finalLogo = if (fullMetadataSync)
                addonLogo ?: fallbackAddonLogo ?: tmdbData?.fetchedLogo?.takeIf { it.isNotBlank() }
            else if (eligibleNonstandardId)
                tmdbData?.fetchedLogo?.takeIf { it.isNotBlank() } ?: addonLogo ?: fallbackAddonLogo
            else addonLogo ?: fallbackAddonLogo
                ?: tmdbData?.fetchedLogo?.takeIf { it.isNotBlank() }

            // With an addon logo, only the app-language TMDB logo decides whether
            // to show the title alongside it; without one, use normal TMDB fallback.
            val finalLogoFallback = stremioLogoNeedsTitle(
                finalLogo, tmdbData?.fetchedLogo, tmdbData?.fetchedLogoFallback == true
            )
            val fallbackActors = creditsDeferred?.await().orEmpty()
            val sourceActors = if (nativeActors.isEmpty()) fallbackActors
                else if (nativeActors.none { !it.crew })
                    nativeActors + fallbackActors.filter { !it.crew }
                else nativeActors
            val creators = if (!isAnimeMedia && tmdbType == "tv") tmdbData?.creators else null
            val finalActors = if (isAnimeMedia) sourceActors else {
                val creatorRows = creators.orEmpty().mapNotNull { person ->
                    val name = creditPersonName(person.name, person.originalName) ?: return@mapNotNull null
                    val id = person.id?.takeIf { it > 0 } ?: return@mapNotNull null
                    ActorRow(ActorData(Actor(name, provider.getActorUrl(person.profilePath)
                        ?: noActorImage), roleString = "Creator"), id, true)
                }.distinctBy { it.id }
                fun crew(role: String) = sourceActors.filter {
                    it.crew && it.data.roleString?.split(", ")?.contains(role) == true
                }.map { it.copy(data = it.data.copy(roleString = role)) }
                val selected = if (isMovieForSync) crew("Director").ifEmpty { crew("Writer") }
                    else creatorRows.ifEmpty { crew("Writer") }
                val seen = HashSet<Pair<Int, String>>()
                selected + sourceActors.filter { row ->
                    !row.crew && (row.id == null || seen.add(row.id to creditRoleKey(row.data.roleString)))
                }
            }

            fun LoadResponse.attachMappedIds() {
                recommendationEntry?.let { syncData["stremioc_recommendation_entry"] = it }
                val validImdb = cleanImdbId?.takeIf { it.startsWith("tt") }
                validImdb?.let { addImdbId(it) }
                validImdb?.takeIf(StremioC.IMDB_ID_REGEX::matches)?.let { work ->
                    sequenceOf(detailedEntry, this@CatalogEntry).mapNotNull { entry ->
                        val declared = entry.imdbIdExt?.takeIf(StremioC.IMDB_ID_REGEX::matches)
                        val otherTitle = entry.id?.substringBefore(':')?.takeIf(StremioC.IMDB_ID_REGEX::matches)
                        if ((entry.id == work && (declared == null || declared == work)) ||
                            (declared == work && (otherTitle == null || otherTitle == work)))
                            entry.imdbRating?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 && it <= 10 }
                        else null
                    }.firstOrNull()?.let { score ->
                        syncData["metadata_imdb_title_rating"] = org.json.JSONObject()
                            .put("imdb", work).put("rating", score).toString()
                    }
                }
                if (validImdb == null) cleanTmdbId?.takeIf { it.isNotBlank() }?.let { addTMDbId(it) }
                tmdbData?.verifiedTmdbId?.takeIf { it == cleanTmdbId }?.let { id ->
                    syncData["metadata_tmdb_id"] = id
                    tmdbType?.let { syncData["metadata_tmdb_type"] = it }
                    if (tmdbType == "tv") {
                        // Portable metadata only: no consumer or disk-cache dependency.
                        tmdbData?.let { data ->
                            val seasons = org.json.JSONObject()
                            data.episodeTmdbMeta.entries.groupBy {
                                it.key.substringBefore('_').toIntOrNull()
                            }.forEach { (season, rows) ->
                                if (season == null || season < 0) return@forEach
                                val stamp = data.episodeTmdbStamps[season] ?: return@forEach
                                val episodes = org.json.JSONArray()
                                rows.forEach { (_, ep) ->
                                    episodes.put(org.json.JSONObject()
                                        .put("episode_number", ep.episodeNumber)
                                        .put("name", ep.name).put("overview", ep.overview)
                                        .put("air_date", ep.airDate).put("vote_average", ep.voteAverage?.takeIf { it.isFinite() })
                                        .put("runtime", ep.runtime).put("still_path", ep.stillPath))
                                }
                                seasons.put(season.toString(), org.json.JSONObject()
                                    .put("at", stamp).put("count", rows.size).put("episodes", episodes))
                            }
                            if (seasons.length() > 0 && data.episodeTmdbLocale != null) {
                                val payload = org.json.JSONObject()
                                    .put("id", id).put("locale", data.episodeTmdbLocale)
                                    .put("seasons", seasons).toString()
                                if (payload.length <= 2 * 1024 * 1024 &&
                                    payload.toByteArray(Charsets.UTF_8).size <= 2 * 1024 * 1024)
                                    syncData["metadata_tmdb_episode_data"] = payload
                            }
                        }
                    }
                }

                if (this@CatalogEntry.id?.let { IMDB_ID_REGEX.matches(it) } != true || canSyncAnimeTrackers) {
                    finalAniId?.let { addAniListId(it) }
                    finalMalId?.let { addMalId(it) }
                    finalKitsuId?.let { syncData["kitsu"] = it.toString() }
                }
                apiName = provider.getTargetApiName()
                if (finalActors.isNotEmpty()) {
                    actors = finalActors.map { it.data }
                    syncData["tmdb_people"] = org.json.JSONArray().apply {
                        finalActors.forEach { row ->
                            put(org.json.JSONObject()
                                .put("name", row.data.actor.name)
                                .put("id", row.id ?: org.json.JSONObject.NULL)
                                .put("crew", row.crew))
                        }
                    }.toString()
                }

                sequenceOf(detailedEntry.original_language, detailedEntry.providerArt?.originalLanguage,
                    this@CatalogEntry.original_language, this@CatalogEntry.providerArt?.originalLanguage)
                    .mapNotNull { it?.trim()?.lowercase()?.takeIf { code ->
                        code.matches(Regex("[a-z]{2,3}")) && code != "und"
                    } }.firstOrNull()?.let { syncData["original_language"] = it }
                val verifiedCreatorId = tmdbData?.verifiedTmdbId
                if (creators != null && verifiedCreatorId != null) {
                    syncData["tmdb_creators"] = org.json.JSONObject()
                        .put("id", verifiedCreatorId).put("locale", StremioTmdb.language())
                        .put("people", org.json.JSONArray().apply {
                            creators.forEach { person ->
                                put(org.json.JSONObject().put("id", person.id)
                                    .put("name", person.name).put("original_name", person.originalName)
                                    .put("profile_path", person.profilePath))
                            }
                        }).toString()
                }
                if (genreIds.isNotEmpty()) syncData["tmdb_animation"] = (16 in genreIds).toString()
                val metadataSwapAllowed = StremioC.isMetadataSwapAllowed(provider.mainUrl)
                syncData["metadata_swap_allowed"] = metadataSwapAllowed.toString()
                syncData["watch_progress_allowed"] = StremioC.isWatchProgressAllowed(provider.mainUrl).toString()
                syncData["watch_progress_prefer_kitsu"] = (isAnimeMedia && finalKitsuId != null).toString()
                syncData["trailer_choices"] = serializeStremioTrailers(finalTrailers)
                syncData["logo_expected"] = (!finalLogo.isNullOrBlank()).toString()
                syncData["logo_foreign_language"] = finalLogoFallback.toString()
                trailers = NoNativeTrailerPreview()
            }

            val seasonCounts = finalVideos.orEmpty().asSequence().mapNotNull { it.seasonNumber }
                .filter { it > 0 }.groupingBy { it }.eachCount()
            fun LoadResponse.finishDetail(metaUrl: String): LoadResponse {
                plot = finalDescription
                tags = finalGenre
                recommendations = recommendationsForPage
                contentRating = finalAgeRating
                finalLogo?.let { logoUrl = it }
                scheduleRecommendationRefresh(provider, metaUrl, relations, tmdbRecommendations, recommendationJob, currentIdentity, recommendationEntry, expandedRelations)
                attachMappedIds()
                return this
            }
            if (finalVideos.isNullOrEmpty() || isSingleMovie(finalType, finalVideos)) {
                val metaUrl = provider.getUnifiedMetaUrl(finalType ?: "movie", this@CatalogEntry.id ?: "")
                StremioC.animeAudioByUrl[metaUrl] = isAnimeMedia
                StremioC.episodeBasedByUrl[metaUrl] = false
                StremioC.seasonalAnimeByUrl.remove(metaUrl)
                StremioC.seasonEpisodeCountsByUrl[metaUrl] = seasonCounts
                StremioC.genreCatalogsByUrl[metaUrl] = genreTargets
                val resolvedMovieId = if (finalType != "movie" && finalType != "series" && finalVideos?.size == 1) {
                    finalVideos[0].id ?: movieId
                } else {
                    movieId
                }

                val response = run { provider.newMovieLoadResponse(
                    finalName, metaUrl, finalMovieType, 
                    LoadData(
                        type = finalType, 
                        id = resolvedMovieId, 
                        imdbId = cleanImdbId, 
                        year = finalYear, 
                        title = finalName, 
                        tmdbId = cleanTmdbId?.toIntOrNull(),
                        verifiedStreamTmdbId = verifiedStreamTmdbId,
                        metadataTmdbType = metadataTmdbType,
                        isAnime = isAnimeMedia,
                        isBollywood = isBollywood,
                        isAsian = isAsian,
                        isCartoon = isCartoon,
                        anilistId = finalAniId,
                        malId = finalMalId,
                        kitsuId = finalKitsuId?.toString() ?: this@CatalogEntry.kitsuIdExt,
                        originalTitle = tmdbData?.fetchedOriginalTitle,
                        englishTitle = tmdbData?.fetchedEnglishTitle,
                        addonUrl = provider.mainUrl,
                        watchProgressAllowed = StremioC.isWatchProgressAllowed(provider.mainUrl),
                        watchProgressPreferKitsu = isAnimeMedia && finalKitsuId != null,
                        originalAnimeId = originalAnimeId,
                        embeddedStreams = finalVideos?.singleOrNull()?.embeddedStreamsJson(),
                        embeddedStreamTitle = finalVideos?.singleOrNull()?.let { it.title ?: it.name }
                    )
                ) {
                    posterUrl = finalPoster; backgroundPosterUrl = finalBackground; score = Score.from10(finalRatingValue); year = finalYear
                    this.duration = stremioRuntimeMinutes(detailedEntry.runtime ?: this@CatalogEntry.runtime)
                        ?: finalVideos?.singleOrNull()?.runtime?.let(::stremioRuntimeMinutes)
                        ?: tmdbData?.fetchedRuntime
                } }
                return@coroutineScope response.finishDetail(metaUrl)

            } else {
                val representativeRunTime = stremioRuntimeMinutes(detailedEntry.runtime ?: this@CatalogEntry.runtime)
                val kitsuImdb = kitsuApiImdbDeferred?.await().orEmpty()
                val verifiedKitsu = mutableSetOf<Pair<Int, Int>>()
                val kitsuEpisodes = (videoSeasons +
                    (if (finalVideos.orEmpty().any { it.seasonNumber == 0 }) listOf(0)
                    else emptyList())).distinct().mapNotNull { season ->
                    val titleScoped = originalAnimeId != null && videoSeasons == listOf(1) && season == 1
                    val mapped = animeEpisodeSeasons[season]
                    val imdbSeason = if (titleScoped) mapped?.imdbSeason?.takeIf {
                        (mapped.alternateImdbId ?: mapped.imdbId) == finalImdbId
                    } else season
                    val offset = if (titleScoped) (mapped?.alternateImdbFromEpisode ?: 1) - 1 else 0
                    val matched = if (imdbSeason == null) emptyMap() else kitsuImdb.entries.mapNotNull { (se, value) ->
                        if (se.first != imdbSeason || se.second <= offset) return@mapNotNull null
                        val absolute = value.absolute ?: return@mapNotNull null
                        if (titleScoped && (value.identityAmbiguous ||
                            value.kitsuId != null && mapped?.kitsuId != null &&
                            value.kitsuId != mapped.kitsuId)) return@mapNotNull null
                        val local = if (titleScoped) value.local ?: (se.second - offset).let { number ->
                            var corrected = number
                            for (excluded in mapped?.nonImdbEpisodes.orEmpty().sorted())
                                if (excluded <= corrected) corrected++
                            corrected
                        } else se.second
                        local to absolute
                    }.groupBy({ it.first }, { it.second }).mapNotNull { (local, values) ->
                        values.distinct().singleOrNull()?.let { local to it }
                    }.toMap()
                    if (matched.isNotEmpty()) {
                        matched.keys.forEach { verifiedKitsu += season to it }
                        season to matched
                    } else if (season > 0 && needsKitsu && videoSeasons.size == 1) {
                        val fallbackId = animeEpisodeSeasons[season]?.kitsuId
                            ?: finalKitsuId?.toString() ?: detailedEntry.kitsuIdExt
                            ?: this@CatalogEntry.kitsuIdExt
                        fallbackId?.let { season to provider.fetchKitsuApiAbsoluteEpisodes(it) }
                    } else null
                }.toMap()
                val sourceStatuses = if (hasSourceVideos) org.json.JSONArray() else null
                val finalEpisodes = processEpisodes(
                    provider, 
                    cleanImdbId, 
                    tmdbData?.episodeTmdbMeta ?: emptyMap(), 
                    finalVideos, 
                    finalType, 
                    finalName, 
                    cleanTmdbId?.toIntOrNull(), 
                    isAnimeMedia, 
                    isBollywood, 
                    isAsian, 
                    isCartoon, 
                    tmdbData?.fetchedOriginalTitle, 
                    tmdbData?.fetchedEnglishTitle, 
                    finalAniId, 
                    finalMalId, 
                    finalKitsuId?.toString() ?: this@CatalogEntry.kitsuIdExt,
                    finalYear, 
                    originalAnimeId,
                    animeEpisodeSeasons, kitsuEpisodes, sourceStatuses, verifiedKitsu, finalImdbId, kitsuImdb,
                    verifiedStreamTmdbId, metadataTmdbType
                ).onEach { episode ->
                    if (episode.runTime == null) episode.runTime = representativeRunTime
                }
                val metaUrl = provider.getUnifiedMetaUrl(finalType ?: "series", this@CatalogEntry.id ?: "")
                StremioC.animeAudioByUrl[metaUrl] = isAnimeMedia
                StremioC.episodeBasedByUrl[metaUrl] = true
                val specialsSeason = finalVideos.orEmpty().takeIf { videos ->
                    videos.any { it.seasonNumber == 0 }
                }?.let { videos ->
                    (videos.mapNotNull { it.seasonNumber?.takeIf { n -> n > 0 } }.maxOrNull() ?: 0) + 1
                }
                if (eligibleNonstandardId && isAnimeMedia &&
                    finalVideos.orEmpty().any { it.seasonNumber != null }) {
                    StremioC.seasonalAnimeByUrl[metaUrl] =
                        cleanImdbId?.takeIf { IMDB_ID_REGEX.matches(it) } to specialsSeason
                } else StremioC.seasonalAnimeByUrl.remove(metaUrl)
                StremioC.seasonEpisodeCountsByUrl[metaUrl] = seasonCounts
                StremioC.genreCatalogsByUrl[metaUrl] = genreTargets
                val response = run { provider.newTvSeriesLoadResponse(
                    finalName, metaUrl, finalSeriesType, finalEpisodes
                ) {
                    posterUrl = finalPoster; backgroundPosterUrl = finalBackground; score = Score.from10(finalRatingValue); year = finalYear
                    this.showStatus = finalShowStatus
                    // Optional, immutable season mapping metadata. No consumer dependency.
                    // Only publish actual mapping results with a matching parent identity.
                    val mappings = animeEpisodeSeasons.filter { (season, mapping) ->
                        season > 0 && (
                            cleanImdbId?.takeIf { IMDB_ID_REGEX.matches(it) } == mapping.imdbId &&
                                mapping.imdbId != null ||
                            cleanTmdbId?.toIntOrNull() == mapping.tmdbId && mapping.tmdbId != null
                        )
                    }
                    if (mappings.isNotEmpty()) syncData["metadata_season_mappings"] = mappings.toJson()
                    val seasonYears = (detailedEntry.seasons ?: this@CatalogEntry.seasons)
                        ?.takeIf { it.isArray }?.mapNotNull { row ->
                            val sn = (row.get("season") ?: row.get("season_number") ?: row.get("seasonNumber")).intOrNull()
                            val yr = sequenceOf("year", "air_date", "firstAired", "released")
                                .mapNotNull { row.get(it)?.asText()?.take(4)?.toIntOrNull() }
                                .firstOrNull { it in 1800..2100 }
                            if (sn != null && sn >= 0 && yr != null) sn.toString() to yr else null
                        }.orEmpty().groupBy({ it.first }, { it.second }).mapNotNull { (sn, years) ->
                            years.distinct().singleOrNull()?.let { sn to it }
                        }.toMap()
                    if (seasonYears.isNotEmpty()) syncData["metadata_season_years"] = seasonYears.toJson()
                    sourceStatuses?.takeIf { it.length() > 0 }?.let {
                        syncData["metadata_episode_source_status"] = it.toString()
                    }
                    // Optional provider-neutral coordinates from the existing Kitsu snapshot.
                    finalImdbId?.let { imdb ->
                        kitsuApiImdbEpisodeCache[imdb]?.takeIf { it.first === kitsuImdb }?.let { (_, at) ->
                            val rows = kitsuImdb.mapNotNull { (se, row) ->
                                val kitsu = row.kitsuId ?: return@mapNotNull null
                                val local = row.local ?: return@mapNotNull null
                                if (se.first <= 0) return@mapNotNull null
                                mapOf("season" to se.first, "episode" to se.second,
                                    "kitsu_id" to kitsu, "kitsuEpisode" to local)
                            }
                            if (rows.isNotEmpty())
                                syncData["metadata_kitsu_imdb_episodes"] = mapOf(
                                    "imdb" to imdb, "at" to at,
                                    "meta" to mapOf("videos" to rows)).toJson()
                        }
                    }
                    if (specialsSeason != null) {
                        val seasonLabel = CloudStreamApp.context
                            ?.getString(com.lagradost.cloudstream3.R.string.season)
                            ?.let { "$it S" } ?: "S"
                        this.seasonNames = listOf(SeasonData(specialsSeason, seasonLabel))
                    }
                } }
                return@coroutineScope response.finishDetail(metaUrl)
            }
        }
    }

    private data class Video(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("season") val seasonNumber: Int? = null,
        @JsonProperty("number") val number: Int? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("firstAired") val firstAired: String? = null,
        @JsonProperty("released") val released: String? = null,
        @JsonProperty("available") val available: Boolean? = null,
        @JsonProperty("runtime") val runtime: String? = null,
        @JsonProperty("rating") val rating: JsonNode? = null,
        @JsonProperty("tvdb_id") val tvdb_id: Int? = null,
        @JsonProperty("imdbSeason") val imdbSeason: Int? = null,
        @JsonProperty("imdbEpisode") val imdbEpisode: Int? = null,
        @JsonProperty("imdb_id") val imdb_id: String? = null,
        @JsonProperty("streams") val streams: JsonNode? = null,
        @JsonProperty("absoluteEpisode") val absoluteEpisode: Int? = null
    ) {
        fun skipMetadataFallback(): Boolean = available == false || released == null

        fun embeddedStreamsJson(): String? = streams?.takeIf { it.isArray && it.size() > 0 }
            ?.let { runCatching { it.toString() }.getOrNull() }

        fun toEpisode(
            provider: StremioC, 
            type: String?, 
            imdbId: String?, 
            tmdbMetaMap: Map<String, TmdbEpisode>, 
            displaySeason: Int, 
            displayEpisode: Int, 
            showTitle: String?, 
            tmdbId: Int?, 
            isAnime: Boolean, 
            isBollywood: Boolean, 
            isAsian: Boolean, 
            isCartoon: Boolean, 
            imdbSeason: Int?, 
            imdbEpisode: Int?, 
            originalTitle: String?, 
            englishTitle: String?, 
            aniListId: Int?, 
            malId: Int?, 
            kitsuId: String?, 
            addonUrl: String? = null,
            year: Int? = null, 
            originalAnimeId: String? = null,
            tmdbEpisodeKey: String? = null,
            mappedTmdbOnly: Boolean = false,
            streamImdbEpisodeId: String? = null,
            seriesImdbParent: String? = null,
            episodeImdbId: String? = null,
            verifiedStreamTmdbId: Int? = null,
            streamKitsuId: String? = null,
            streamKitsuEpisode: Int? = null,
            metadataTmdbType: String? = null
        ): Episode { 
            val preferAddon = type == "movie" || type == "series"
            val unknownEpisode = !preferAddon && (episode ?: number ?: 0) <= 0
            fun validText(value: String?): String? =
                value?.takeIf { it.isNotBlank() && !it.trim().equals("null", ignoreCase = true) }
            val tmdbEp = when {
                unknownEpisode -> null
                mappedTmdbOnly -> tmdbEpisodeKey?.let { tmdbMetaMap[it] }
                else -> tmdbMetaMap["${displaySeason}_${displayEpisode}"]
                    ?: tmdbMetaMap["${seasonNumber ?: 0}_${episode ?: number ?: 0}"]
            }
            val finalAirDate = when {
                unknownEpisode -> null
                preferAddon -> validText(this@Video.firstAired) ?: validText(this@Video.released)
                    ?: validText(tmdbEp?.airDate)
                else -> tmdbEp?.airDate?.takeIf { it.isNotBlank() } ?: this@Video.firstAired ?: this@Video.released
            }
            val airedYearInt = finalAirDate?.split("-")?.first()?.toIntOrNull()

            return provider.newEpisode(LoadData(
                type = type, 
                id = id, 
                season = displaySeason, 
                episode = displayEpisode, 
                imdbId = imdbId, 
                year = year, 
                title = showTitle, 
                tmdbId = tmdbId, 
                isAnime = isAnime,
                isBollywood = isBollywood,
                isAsian = isAsian,
                isCartoon = isCartoon,
                firstAired = finalAirDate, 
                airedYear = airedYearInt, 
                imdbSeason = imdbSeason, 
                imdbEpisode = imdbEpisode,
                originalTitle = originalTitle,
                englishTitle = englishTitle,
                anilistId = aniListId,
                malId = malId,
                kitsuId = kitsuId,
                addonUrl = addonUrl,
                watchProgressAllowed = StremioC.isWatchProgressAllowed(addonUrl),
                watchProgressPreferKitsu = isAnime && !kitsuId.isNullOrBlank(),
                originalAnimeId = originalAnimeId,
                embeddedStreams = embeddedStreamsJson(),
                embeddedStreamTitle = title ?: name,
                streamImdbEpisodeId = streamImdbEpisodeId,
                seriesImdbParent = seriesImdbParent,
                episodeImdbId = episodeImdbId,
                verifiedStreamTmdbId = verifiedStreamTmdbId,
                streamKitsuId = streamKitsuId,
                streamKitsuEpisode = streamKitsuEpisode,
                streamTmdbSeason = tmdbEpisodeKey?.substringBefore('_')?.toIntOrNull(),
                streamTmdbEpisode = tmdbEpisodeKey?.substringAfter('_')?.toIntOrNull(),
                absoluteEpisode = absoluteEpisode,
                metadataTmdbType = metadataTmdbType?.takeIf {
                    verifiedStreamTmdbId != null && verifiedStreamTmdbId > 0 &&
                        verifiedStreamTmdbId == tmdbId
                }
            )) {
                val sourceTitle = if (preferAddon)
                    validText(this@Video.name) ?: validText(this@Video.title)
                else this@Video.name ?: this@Video.title
                val rawTitle = sourceTitle ?: "Episode $displayEpisode"
                val cleanOriginalTitle = if (rawTitle.contains("📄")) rawTitle.substringAfter("📄").replace("\n", "").trim() else rawTitle.replace("\n", "").trim()

                this.name = if (preferAddon)
                    sourceTitle?.let { validText(cleanOriginalTitle) }
                        ?: validText(tmdbEp?.name) ?: "Episode $displayEpisode"
                else if (tmdbEp?.name != null) tmdbEp.name else cleanOriginalTitle
                val tmdbThumb = tmdbEp?.stillPath?.takeIf(String::isNotBlank)
                    ?.let { "https://image.tmdb.org/t/p/w500$it" }
                val originalThumb = thumbnail?.takeIf(String::isNotBlank)
                this.posterUrl = if (mappedTmdbOnly && tmdbEpisodeKey != null)
                    tmdbThumb ?: originalThumb ?: TRANSPARENT_PIXEL
                else originalThumb ?: tmdbThumb ?: TRANSPARENT_PIXEL

                var finalEpDesc = if (preferAddon)
                    validText(this@Video.overview) ?: validText(this@Video.description)
                        ?: validText(tmdbEp?.overview)
                else (tmdbEp?.overview ?: this@Video.overview ?: this@Video.description)?.takeIf { it != "null" }
                if (!preferAddon && !unknownEpisode) {
                    finalEpDesc = if (finalEpDesc.isNullOrBlank()) cleanOriginalTitle else "$finalEpDesc<br>$cleanOriginalTitle"
                }

                this.description = if (unknownEpisode) null else finalEpDesc
                this.season = displaySeason
                this.episode = displayEpisode
                this.runTime = stremioRuntimeMinutes(this@Video.runtime)
                    ?: tmdbEp?.runtime?.takeIf { it > 0 }
                val episodeRating = this@Video.rating?.asText()?.toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it > 0 && it <= 10 }
                    ?: tmdbEp?.voteAverage?.takeIf { it.isFinite() && it > 0 && it <= 10 }
                episodeRating?.let { this.score = Score.from10(it) }

                finalAirDate?.takeIf { it.isNotBlank() }?.let { this.addDate(it) }
            }
        }
    }

    /** Optional stream metadata capability. Any consumer can ask for a returned link.
     * No check of another plugin's settings or presence. */
    fun streamPlaybackMetadata(url: String, name: String): Map<String, String>? {
        val key = url + "\u0000" + name
        return streamIdentityByLink[key] ?: streamFilenameByLink[key]?.let { mapOf("filename" to it) }
    }

    private fun streamMetadataHeaders(addonUrl: String): Map<String, String> = runCatching {
        val context = CloudStreamApp.context ?: return@runCatching emptyMap()
        val prefs = context.getSharedPreferences("StremioC_Manifest", Context.MODE_PRIVATE)
        val key = stremioCatalogKey(addonUrl)
        if (prefs.getBoolean("manifest_no_store_" + key, false)) return@runCatching emptyMap()
        val raw = prefs.getString(key, null) ?: return@runCatching emptyMap()
        val id = org.json.JSONObject(raw).optString("id")
        if (!id.split('.').any { it.equals("aiostreams", true) }) return@runCatching emptyMap()
        // AIOStreams uses the User-Agent prefix to include optional streamData
        // in the existing response. No extra request or change to its sort order.
        mapOf("User-Agent" to "AIOStreams-compatible/StremioC")
    }.getOrDefault(emptyMap())

    private fun parseStreams(body: String, status: Int, route: String, addonUrl: String): StreamsResponse? {
        if (status !in 200..299) {
            // Error responses are not Stremio stream schemas. Keep diagnostics free of URLs and bodies.
            runCatching {
                android.util.Log.w("StremioC", "STREAM_HTTP_FAILURE route=$route addon=${streamDiagnosticAddonKey(addonUrl)} http=$status")
            }
            return null
        }
        if (body.isBlank()) return null
        return try {
            parseJson<StreamsResponse>(body)
        } catch (error: Exception) {
            // Only schema and status; never exception.message, JSON values, URL,
            // headers, or credentials. Mapping paths can contain arbitrary map keys.
            runCatching { logStreamSchemaFailure(body, status, route, addonUrl, error) }
            throw error
        }
    }

    private fun streamDiagnosticAddonKey(addonUrl: String): String =
        MessageDigest.getInstance("SHA-256").digest(stremioManifestUrl(addonUrl).toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    private fun logStreamSchemaFailure(body: String, status: Int, route: String, addonUrl: String, error: Exception) {
        val mapping = error as? JsonMappingException
        // The installed host may throw the old MissingKotlinParameterException
        // even though the compile-time Jackson 2.20 uses KotlinInvalidNullException.
        val kotlinParameter = if (error.javaClass.simpleName in
            setOf("MissingKotlinParameterException", "KotlinInvalidNullException")) runCatching {
            (error.javaClass.getMethod("getParameter").invoke(error) as? kotlin.reflect.KParameter)?.name
        }.getOrNull() else null
        val parameter = (kotlinParameter ?: (error as? InvalidNullException)?.propertyName?.simpleName
            ?.takeIf { it.isNotBlank() } ?: mapping?.path?.lastOrNull()?.fieldName)
            ?.takeIf { it.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}")) } ?: "-"
        val schemaNames = setOf("streams", "name", "title", "url", "description", "ytId",
            "externalUrl", "behaviorHints", "infoHash", "fileIdx", "sources", "subtitles",
            "type", "streamData", "filename", "headers", "proxyHeaders", "request", "response",
            "notWebReady", "bingeGroup", "videoHash", "videoSize", "lang", "lang_code",
            "label", "torrent", "parsedFile", "addon", "service")
        val path = mapping?.path.orEmpty()
        val pathText = path.take(12).joinToString("") { ref ->
            when {
                ref.index >= 0 -> "[${ref.index}]"
                ref.fieldName in schemaNames -> ".${ref.fieldName}"
                else -> ".<field>"
            }
        }.ifEmpty { "-" }
        // Diagnostic parsing happens only on failure; cap the extra work.
        val root = if (body.length <= 2_000_000) runCatching { parseJson<JsonNode>(body) }.getOrNull() else null
        var node: JsonNode? = root
        path.take(12).forEach { ref ->
            node = if (ref.index >= 0) node?.get(ref.index)
                else ref.fieldName?.let { node?.get(it) }
        }
        if (parameter != "-" && path.lastOrNull()?.fieldName != parameter)
            node = node?.get(parameter)
        val field = node?.nodeType?.name ?: "MISSING"
        val addonKey = streamDiagnosticAddonKey(addonUrl)
        val stream = root?.get("streams")
        android.util.Log.w("StremioC",
            "STREAM_SCHEMA_FAILURE route=$route addon=$addonKey http=$status type=${error.javaClass.simpleName} " +
                "path=$pathText parameter=$parameter node=$field root=${root?.nodeType?.name ?: "UNKNOWN"} " +
                "streams=${stream?.nodeType?.name ?: "MISSING"} count=${if (stream?.isArray == true) stream.size() else -1}")
    }

    private data class StreamsResponse(@JsonProperty("streams") val streams: List<Stream>)    
    private data class SubtitlesResponse(@JsonProperty("subtitles") val subtitles: List<Subtitle>?)
    private data class Subtitle(
        @JsonProperty("url") val url: String?,
        @JsonProperty("lang") val lang: String?,
        @JsonProperty("lang_code") val lang_code: String?,
        @JsonProperty("label") val label: JsonNode? = null,
        @JsonProperty("name") val name: JsonNode? = null
    )

    private val subtitleLanguageNames by lazy {
        SubtitleHelper.languages.map { it.languageName.lowercase(java.util.Locale.ROOT) }.toSet()
    }

    private fun cleanSubtitleDisplayLabel(label: String, language: String): String? {
        var cleaned = label.trim()

        val repeatedPrefix = Regex("^${Regex.escape(language)}\\s*(?:[·•|:]|\\s[-—–]\\s)\\s*", RegexOption.IGNORE_CASE)
        while (repeatedPrefix.containsMatchIn(cleaned)) {
            cleaned = repeatedPrefix.replaceFirst(cleaned, "").trim()
        }

        val beforeParentheses = cleaned
        cleaned = Regex("\\s*\\(([^()]+)\\)").replace(cleaned) { match ->
            if (match.groupValues[1].trim().lowercase(java.util.Locale.ROOT) in subtitleLanguageNames) ""
            else match.value
        }.trim()
        if (cleaned != beforeParentheses) {
            cleaned = cleaned.trimStart('·', '•', '|', ' ').trim()
            cleaned = Regex("\\s+[·•|]\\s*[·•|]\\s+").replace(cleaned, " · ")
        }
        return cleaned.takeIf { it.isNotBlank() }
    }

    private suspend fun Subtitle.toCloudStreamSubtitle(
        addonName: String?, preferredName: String? = null
    ): SubtitleFile? {
        val subtitleUrl = url ?: return null
        val rawLang = lang?.trim()?.takeUnless { it.isBlank() || it.equals("Unknown", true) }
            ?: lang_code?.trim()?.takeUnless { it.isBlank() || it.equals("Unknown", true) }
            ?: return null
        val language = SubtitleHelper.fromTagToEnglishLanguageName(rawLang) ?: rawLang
        val mainLabel = label.textOrNull()?.let { cleanSubtitleDisplayLabel(it, language) }
        val responseSource = name.textOrNull()?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("StremioC", true) && !it.startsWith("http", true) &&
                !it.equals(mainLabel, true) && !it.equals(language, true)
        }
        val sourceLabel = preferredName?.trim()?.takeIf { it.isNotBlank() }
            ?: (responseSource ?: addonName?.trim())?.takeIf {
                it.isNotBlank() && !it.equals("StremioC", true) && !it.startsWith("http", true) &&
                    !it.equals(mainLabel, true) && !it.equals(language, true)
            }
        val detail = buildString {
            if (mainLabel != null && !mainLabel.equals(language, true)) append(mainLabel)
            if (sourceLabel != null) {
                if (isNotEmpty()) append(" — ")
                append(sourceLabel)
            }
        }
        if (detail.isNotBlank()) synchronized(subtitleDetailByUrl) {
            subtitleDetailByUrl[subtitleUrl] = detail
        }
        if (sourceLabel != null) synchronized(subtitleSourceByUrl) {
            subtitleSourceByUrl[subtitleUrl] = sourceLabel
        }
        return newSubtitleFile(language, subtitleUrl)
    }
    private data class ProxyHeaders(
        @JsonProperty("request") val request: Map<String, String>?,
        @JsonProperty("response") val response: JsonNode? = null
    )
    private data class BehaviorHints(
        @JsonProperty("proxyHeaders") val proxyHeaders: ProxyHeaders?,
        @JsonProperty("headers") val headers: Map<String, String>?,
        @JsonProperty("filename") val filename: String? = null,
        @JsonProperty("bingeGroup") val bingeGroup: JsonNode? = null,
        @JsonProperty("videoHash") val videoHash: JsonNode? = null,
        @JsonProperty("videoSize") val videoSize: JsonNode? = null
    )


    // Share only concurrently running extractor work within one addon's response.
    // Each stream still receives its own callbacks in the original order.

    // Share only an in-flight "no matching extractor" result within one response.
    // Successful extractor calls and their mutable links/callbacks remain independent.
    private class ExtractorFlightGroup {
        private val flights = HashMap<Pair<String, String>, CompletableDeferred<Boolean>>()

        suspend fun load(
            kind: String, url: String,
            subtitleCallback: (SubtitleFile) -> Unit,
            linkCallback: (ExtractorLink) -> Unit
        ) {
            val key = kind to url
            var leader = false
            val flight = synchronized(flights) {
                flights[key] ?: CompletableDeferred<Boolean>().also {
                    flights[key] = it
                    leader = true
                }
            }
            if (!leader) {
                if (flight.await()) return
                loadExtractor(url, subtitleCallback, linkCallback)
                return
            }
            var callbacks = 0
            try {
                val found = loadExtractor(url,
                    { subtitle -> callbacks++; subtitleCallback(subtitle) },
                    { link -> callbacks++; linkCallback(link) })
                flight.complete(!found && callbacks == 0)
            } catch (error: Throwable) {
                flight.complete(false)
                throw error
            } finally {
                synchronized(flights) {
                    if (flights[key] === flight) flights.remove(key)
                }
            }
        }
    }

    private data class Stream(
        @JsonProperty("name") val name: String?,
        @JsonProperty("title") val title: String?,
        @JsonProperty("url") val url: String?,
        @JsonProperty("description") val description: String?,
        @JsonProperty("ytId") val ytId: String?,
        @JsonProperty("externalUrl") val externalUrl: String?,
        @JsonProperty("behaviorHints") val behaviorHints: BehaviorHints?,
        @JsonProperty("infoHash") val infoHash: String?,
        @JsonProperty("fileIdx") val fileIdx: Int? = null,
        @JsonProperty("sources") val sources: List<String> = emptyList(),
        @JsonProperty("subtitles") val subtitles: List<Subtitle> = emptyList(),
        @JsonProperty("type") val type: JsonNode? = null,
        @JsonProperty("streamData") val streamData: JsonNode? = null
    ) {
        suspend fun runCallback(
            provider: StremioC,
            sourceName: String,
            stremioSubtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
            preferredName: String? = null,
            addonUrl: String? = null,
            emitLinks: Boolean = true,
            emitSubtitles: Boolean = true,
            extractorFlights: ExtractorFlightGroup? = null
        ) {
            val displaySource = sourceName.takeIf { it.isNotBlank() } ?: name ?: ""
            fun rememberFilename(url: String, displayName: String) {
                val key = url + "\u0000" + displayName
                val filename = behaviorHints?.filename?.trim()?.takeIf { it.isNotEmpty() }
                if (filename == null) streamFilenameByLink.remove(key)
                else streamFilenameByLink[key] = filename
                val metadata = streamData
                val torrent = metadata?.get("torrent")
                val parsed = metadata?.get("parsedFile")
                fun JsonNode?.identityText(): String? = this?.takeIf { it.isTextual || it.isIntegralNumber }
                    ?.asText()?.trim()?.takeIf { it.isNotEmpty() && it.length <= 1024 }
                val identity = buildMap<String, String> {
                    fun putValue(name: String, value: String?) {
                        value?.trim()?.takeIf { it.isNotEmpty() && it.length <= 1024 }?.let { put(name, it) }
                    }
                    putValue("filename", filename ?: metadata?.get("filename").identityText())
                    putValue("bingeGroup", behaviorHints?.bingeGroup.identityText())
                    putValue("videoHash", behaviorHints?.videoHash.identityText())
                    putValue("videoSize", behaviorHints?.videoSize.identityText()?.toLongOrNull()?.takeIf { it > 0 }?.toString()
                        ?: metadata?.get("size").identityText())
                    putValue("infoHash", infoHash ?: torrent?.get("infoHash").identityText())
                    putValue("fileIdx", fileIdx?.takeIf { it >= 0 }?.toString()
                        ?: torrent?.get("fileIdx").identityText())
                    putValue("releaseGroup", parsed?.get("releaseGroup").identityText())
                    putValue("resolution", parsed?.get("resolution").identityText())
                    putValue("quality", parsed?.get("quality").identityText())
                    putValue("encode", parsed?.get("encode").identityText())
                    putValue("addon", metadata?.get("addon").identityText())
                    putValue("service", metadata?.get("service")?.get("id").identityText())
                }
                if (identity.isEmpty()) streamIdentityByLink.remove(key)
                else streamIdentityByLink[key] = identity
            }
            suspend fun torrentLink(raw: String, type: ExtractorLinkType): String {
                val withTrackers = StremioTorrentFiles.addTrackers(raw, sources)
                val index = fileIdx?.takeIf { it >= 0 }
                    ?: StremioTorrentFiles.explicitIndex(withTrackers)
                    ?: StremioTorrentFiles.largestIndex(withTrackers, type, infoHash)
                return if (index == null) withTrackers
                else StremioTorrentFiles.withIndex(withTrackers, type, index)
            }

            if (emitLinks && url != null) {
                val linkType = streamLinkType(
                    url, type.textOrNull(), behaviorHints?.proxyHeaders?.response,
                    name, title, description
                )

                val displayTitle = description ?: title ?: name ?: ""
                val playbackUrl = if (linkType == ExtractorLinkType.MAGNET ||
                    linkType == ExtractorLinkType.TORRENT) torrentLink(url, linkType) else url
                val linkName = "[$displaySource] $displayTitle"
                rememberFilename(playbackUrl, linkName)
                callback.invoke(newExtractorLink(displaySource, linkName, playbackUrl, linkType) {
                    this.quality = getQuality(listOf(description, title, name))
                    this.headers = behaviorHints?.proxyHeaders?.request ?: behaviorHints?.headers ?: mapOf()
                })
            }

            if ((emitLinks || emitSubtitles) && (ytId != null || externalUrl != null)) {
                val subs = if (emitSubtitles) stremioSubtitleCallback else { _: SubtitleFile -> }
                val links = if (emitLinks) callback else { _: ExtractorLink -> }
                suspend fun extract(kind: String, target: String) {
                    if (extractorFlights != null) extractorFlights.load(kind, target, subs, links)
                    else loadExtractor(target, subs, links)
                }
                ytId?.let { extract("youtube", "https://m.youtube.com/watch?v=$it") }
                externalUrl?.let { extract("external", it) }
            }
            if (emitLinks && infoHash != null) {
                val displayTitle = description ?: title ?: name ?: ""
                val magnet = torrentLink("magnet:?xt=urn:btih:" + infoHash, ExtractorLinkType.MAGNET)
                val linkName = "[$displaySource] $displayTitle"
                rememberFilename(magnet, linkName)
                callback.invoke(newExtractorLink(displaySource, linkName, magnet, ExtractorLinkType.MAGNET) {
                    this.quality = Qualities.Unknown.value
                })
            }

            val hasPlayableTarget = url != null || ytId != null || externalUrl != null || infoHash != null
            if (emitSubtitles && hasPlayableTarget) {
                subtitles.forEach { sub ->
                    provider.run {
                        sub.toCloudStreamSubtitle(sourceName, preferredName)
                    }?.let { file ->
                        stremioSubtitleCallback(file)
                    }
                }
            }
        }
    }
}

private object StremioTorrentFiles {
    private const val LOOKUP_TIMEOUT_MS = 12_000L
    private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
    private val slots = Semaphore(10)
    private val firstLookupLock = Mutex()
    @Volatile private var torrentServerInitialized = false
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Int?>>()
    private val cache = lruCacheMap<String, Pair<Int, Long>>(256)
    private val hashPattern = Regex("""(?i)urn:btih:([0-9a-z]+)""")
    private val indexPattern = Regex("""(?i)[?&]index=(\d+)""")
    private val indexParameter = Regex("""(?i)[?&]index=[^&#]*""")
    private val videoExtensions = setOf(
        "mkv", "mp4", "avi", "mov", "m4v", "webm", "ts", "m2ts",
        "mpg", "mpeg", "wmv", "flv", "ogv", "3gp", "vob"
    )

    fun explicitIndex(url: String): Int? =
        indexPattern.find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }

    fun addTrackers(url: String, sources: List<String>): String {
        if (!url.startsWith("magnet:", ignoreCase = true)) return url
        val known = Regex("""(?i)[?&]tr=([^&#]*)""").findAll(url)
            .mapNotNull {
                runCatching { URLDecoder.decode(it.groupValues[1], "UTF-8") }.getOrNull()
            }.toMutableSet()
        val added = StringBuilder(url)
        sources.forEach { source ->
            if (!source.startsWith("tracker:", ignoreCase = true)) return@forEach
            val tracker = source.substringAfter(':').trim()
            if (tracker.startsWith("udp://", true) ||
                tracker.startsWith("http://", true) ||
                tracker.startsWith("https://", true)) {
                if (known.add(tracker)) {
                    added.append("&tr=").append(tracker.urlEncodeLocal())
                }
            }
        }
        return added.toString()
    }

    fun withIndex(url: String, type: ExtractorLinkType, index: Int): String {
        val withoutIndex = indexParameter.replace(url, "")
        if (type == ExtractorLinkType.TORRENT &&
            (url.startsWith("https://", true) || url.startsWith("http://", true))) {
            return withoutIndex.substringBefore('#') + "#index=" + index
        }
        val base = withoutIndex.substringBefore('#')
        val fragment = withoutIndex.substringAfter('#', "")
        val separator = if (base.contains('?')) "&" else "?"
        return base + separator + "index=" + index +
            (if (fragment.isEmpty()) "" else "#" + fragment)
    }

    suspend fun largestIndex(
        url: String,
        type: ExtractorLinkType,
        infoHash: String?
    ): Int? {
        if (Torrent.hasAcceptedTorrentForThisSession == false) return null
        val key = infoHash?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: hashPattern.find(url)?.groupValues?.getOrNull(1)?.lowercase()
            ?: url.substringBefore('#')
        synchronized(cache) {
            cache[key]?.let { (index, savedAt) ->
                val age = System.currentTimeMillis() - savedAt
                if (age >= 0L && age < CACHE_TTL_MS) return index
            }
        }
        val task = CompletableDeferred<Int?>()
        val existing = pending.putIfAbsent(key, task)
        if (existing != null) return existing.await()
        try {
            val result = slots.withPermit {
                withTimeoutOrNull(LOOKUP_TIMEOUT_MS) {
                    val link = newExtractorLink("Torrent", "Torrent", url, type)
                    val status = if (torrentServerInitialized) {
                        Torrent.transformLink(link).second
                    } else {
                        firstLookupLock.withLock {
                            val fetched = Torrent.transformLink(link).second
                            torrentServerInitialized = true
                            fetched
                        }
                    }
                    val files = status.fileStats.orEmpty().filter {
                        it.id != null && (it.length ?: 0L) > 0L
                    }
                    val videos = files.filter { file ->
                        file.path?.substringAfterLast('.', "")?.lowercase() in videoExtensions
                    }
                    (videos.ifEmpty { files }).maxByOrNull { it.length ?: 0L }?.id
                }
            }
            if (result != null) {
                synchronized(cache) { cache[key] = result to System.currentTimeMillis() }
            }
            task.complete(result)
            return result
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            task.complete(null)
            return null
        } finally {
            if (!task.isCompleted) task.complete(null)
            pending.remove(key, task)
        }
    }
}

private data class TmdbFindResponse(
    @JsonProperty("movie_results") val movie_results: List<TmdbFindResult>? = null,
    @JsonProperty("tv_results") val tv_results: List<TmdbFindResult>? = null
)

private data class TmdbFindResult(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("media_type") val media_type: String? = null
)

private data class TmdbCollection(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("poster_path") val poster_path: String? = null,
    @JsonProperty("backdrop_path") val backdrop_path: String? = null
)

private data class TmdbCollectionDetail(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("parts") val parts: List<TmdbMedia>? = null
)

private data class TmdbTranslations(@JsonProperty("translations") val translations: List<TmdbTranslationItem>?)
private data class TmdbTranslationItem(@JsonProperty("iso_3166_1") val iso_3166_1: String?, @JsonProperty("iso_639_1") val iso_639_1: String?, @JsonProperty("data") val data: TmdbTranslationData?)
private data class TmdbTranslationData(@JsonProperty("title") val title: String?, @JsonProperty("name") val name: String?, @JsonProperty("overview") val overview: String?)

private data class TmdbGenre(@JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null)

private data class TmdbDetailResponse(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("genres") val genres: List<TmdbGenre>? = null,
    @JsonProperty("number_of_seasons") val number_of_seasons: Int? = null,
    @JsonProperty("title") val title: String? = null, 
    @JsonProperty("name") val name: String? = null, 
    @JsonProperty("original_title") val original_title: String? = null, 
    @JsonProperty("original_name") val original_name: String? = null, 
    @JsonProperty("overview") val overview: String? = null, 
    @JsonProperty("release_date") val releaseDate: String? = null, 
    @JsonProperty("first_air_date") val firstAirDate: String? = null, 
    @JsonProperty("status") val status: String? = null, 
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("origin_country") val origin_country: List<String>? = null, 
    @JsonProperty("original_language") val original_language: String? = null, 
    @JsonProperty("belongs_to_collection") val belongs_to_collection: TmdbCollection? = null, 
    @JsonProperty("recommendations") val recommendations: TmdbRecommendations? = null,
    @JsonProperty("runtime") val runtime: Int? = null, 
    @JsonProperty("release_dates") val release_dates: TmdbReleaseDates? = null, 
    @JsonProperty("content_ratings") val content_ratings: TmdbContentRatings? = null, 
    @JsonProperty("images") val images: TmdbImages? = null, 
    @JsonProperty("videos") val videos: ResultsTrailer? = null, 
    @JsonProperty("external_ids") val external_ids: ExternalIds? = null, 
    @JsonProperty("translations") val translations: TmdbTranslations? = null,
    @JsonProperty("vote_average") val vote_average: Double? = null,
    @JsonProperty("created_by") val createdBy: List<TmdbCreditPerson>? = null
)

private data class TmdbImages(@JsonProperty("logos") val logos: List<TmdbLogo>? = null)
private data class TmdbLogo(
    @JsonProperty("file_path") val file_path: String? = null,
    @JsonProperty("iso_639_1") val iso_639_1: String? = null,
    @JsonProperty("vote_average") val vote_average: Double? = null
)
private data class TmdbRecommendations(@JsonProperty("results") val results: List<TmdbMedia>? = null)
private data class TmdbMedia(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("media_type") val mediaType: String? = null,
    @JsonProperty("poster_path") val poster_path: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("origin_country") val origin_country: List<String>? = null,
    @JsonProperty("original_language") val original_language: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null
)

private data class TmdbReleaseDates(@JsonProperty("results") val results: List<TmdbReleaseDateResult>?)
private data class TmdbReleaseDateResult(@JsonProperty("iso_3166_1") val iso_3166_1: String?, @JsonProperty("release_dates") val release_dates: List<TmdbReleaseDate>?)
private data class TmdbReleaseDate(@JsonProperty("certification") val certification: String?)
private data class TmdbContentRatings(@JsonProperty("results") val results: List<TmdbContentRatingResult>?)
private data class TmdbContentRatingResult(@JsonProperty("iso_3166_1") val iso_3166_1: String?, @JsonProperty("rating") val rating: String?)
private data class TmdbSeasonDetail(@JsonProperty("episodes") val episodes: List<TmdbEpisode>? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null)
private data class TmdbEpisode(@JsonProperty("name") val name: String?, @JsonProperty("overview") val overview: String?, @JsonProperty("episode_number") val episodeNumber: Int?, @JsonProperty("air_date") val airDate: String?, @JsonProperty("vote_average") val voteAverage: Double?, @JsonProperty("runtime") val runtime: Int?, @JsonProperty("still_path") val stillPath: String? = null)

private data class TmdbCreditsResponse(
    @JsonProperty("cast") val cast: List<TmdbCreditPerson>? = null,
    @JsonProperty("crew") val crew: List<TmdbCreditPerson>? = null
)
private data class TmdbCreditPerson(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("profile_path") val profilePath: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("job") val job: String? = null,
    @JsonProperty("original_name") val originalName: String? = null
)

data class Trailers(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("published_at") val publishedAt: String? = null,
    @JsonProperty("site") val site: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("iso_639_1") val language: String? = null,
    @JsonProperty("iso_3166_1") val region: String? = null
)
data class ResultsTrailer(@JsonProperty("results") val results: ArrayList<Trailers>? = arrayListOf())
data class ExternalIds(@JsonProperty("imdb_id") val imdb_id: String? = null, @JsonProperty("tvdb_id") val tvdb_id: String? = null)

private fun String.toUniqueKey(): String {
    val bytes = java.security.MessageDigest.getInstance("SHA-256")
        .digest(this.toByteArray(Charsets.UTF_8))
    return "v2_" + bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

private fun String.toLegacyUniqueKey(): String {
    return this.lowercase().filter { it.isLetter() }
}

internal fun String.urlEncodeLocal(): String = try {
    java.net.URLEncoder.encode(this, "UTF-8").replace("+", "%20")
} catch (e: Exception) {
    this
}

fun getSafeAllProviders(): List<MainAPI> {
    return try {
        val method = APIHolder::class.java.methods.find { it.name == "getAllProviders" }
        val obj = method?.invoke(APIHolder)
        when (obj) {
            is Iterable<*> -> obj.filterIsInstance<MainAPI>()
            is Array<*> -> obj.filterIsInstance<MainAPI>()
            else -> emptyList()
        }
    } catch (e: Exception) {
        emptyList()
    }
}

private data class FlatTab(val key: String, val displayName: String, val urlPath: String)

internal data class StremioCatalogPresentation(val name: String, val type: String) {
    val label: String get() = "$name - ${type.replaceFirstChar { it.uppercase() }}"
}

internal fun stremioCatalogRoute(path: String): Pair<String, String> {
    val route = path.substringAfter("/catalog/", "")
    val type = route.substringBefore('/').ifBlank { "movie" }
    val idAndExtras = route.substringAfter('/', "")
    val id = if ('/' in idAndExtras) idAndExtras.substringBefore('/')
        else idAndExtras.removeSuffix(".json")
    // Our request paths are encoded by urlEncodeLocal; avoid modifying the actual request.
    return android.net.Uri.decode(type) to android.net.Uri.decode(id)
}

internal fun stremioCatalogOverrideKey(addonKey: String, tabKey: String, field: String): String =
    "tab_${field}_${addonKey}_$tabKey"

internal fun stremioCatalogOverride(prefs: SharedPreferences, addonKey: String, tabKey: String, field: String): String? =
    prefs.getString(stremioCatalogOverrideKey(addonKey, tabKey, field), null)?.trim()?.takeIf { it.isNotEmpty() }

internal fun stremioCatalogEditedValue(field: String, value: String, original: String): String? {
    if (value == original) return null
    val edit = value.trim()
    val unchanged = if (field == "type") edit.equals(original.trim(), ignoreCase = true) else edit == original
    return edit.takeUnless { it.isEmpty() || unchanged }
}

internal fun saveStremioCatalogOverride(editor: SharedPreferences.Editor, addonKey: String,
    tabKey: String, field: String, value: String, original: String) {
    val key = stremioCatalogOverrideKey(addonKey, tabKey, field)
    val edit = stremioCatalogEditedValue(field, value, original)
    if (edit == null) editor.remove(key) else editor.putString(key, edit)
}

internal fun stremioCatalogPresentation(
    prefs: SharedPreferences, addonKey: String, catalog: StremioC.Catalog
): StremioCatalogPresentation {
    val id = catalog.id.orEmpty()
    val type = catalog.type ?: "movie"
    val tab = "${id}_${type}_default"
    return StremioCatalogPresentation(
        stremioCatalogOverride(prefs, addonKey, tab, "name") ?: catalog.name ?: id,
        stremioCatalogOverride(prefs, addonKey, tab, "type") ?: type)
}

// Only the exact tv token is live. Keep untouched non-live catalogs as Others;
// explicit user edits can select the corresponding supported card type.
internal fun stremioCatalogCardType(originalType: String, overrideType: String?): TvType {
    val edited = overrideType?.trim()?.takeIf { it.isNotEmpty() }
    val type = (edited ?: originalType).trim().lowercase(java.util.Locale.ROOT)
    if (type == "tv") return TvType.Live
    if (edited == null || type == originalType.trim().lowercase(java.util.Locale.ROOT)) return TvType.Others
    return when (type) {
        "movie" -> TvType.Movie
        "series" -> TvType.TvSeries
        "anime" -> TvType.Anime
        else -> TvType.Others
    }
}

internal fun stremioManifestUrl(source: String): String {
    val base = source.substringBefore("?").trimEnd('/').removeSuffix("/manifest.json")
    val query = source.querySuffix()
    return "$base/manifest.json$query"
}

internal fun stremioCatalogKey(source: String): String = stremioManifestUrl(source).toUniqueKey()

private fun stremioOldCatalogKeys(source: String): List<String> = listOf(
    source.toLegacyUniqueKey(),
    stremioManifestUrl(source).substringBefore("?").toLegacyUniqueKey(),
    stremioManifestUrl(source).toLegacyUniqueKey(),
    stremioManifestUrl(source).substringBefore("?").toUniqueKey()
).distinct()

internal fun migrateStremioCatalogSettings(prefs: SharedPreferences, source: String) {
    val key = stremioCatalogKey(source)
    val marker = "catalog_keys_migrated_$key"
    synchronized(StremioC::class.java) {
        if (prefs.getBoolean(marker, false)) return
        val all = prefs.all
        val editor = prefs.edit()
        val written = mutableSetOf<String>()
        for (old in stremioOldCatalogKeys(source)) {
            if (old == key) continue
            for ((name, value) in all) {
                val target = when {
                    name == "catalog_order_$old" -> "catalog_order_$key"
                    name.startsWith("tab_enabled_${old}_") -> "tab_enabled_${key}_" + name.removePrefix("tab_enabled_${old}_")
                    name.startsWith("genres_enabled_${old}_") -> "genres_enabled_${key}_" + name.removePrefix("genres_enabled_${old}_")
                    else -> continue
                }

                if (!written.add(target)) continue
                when (value) {
                    is Boolean -> editor.putBoolean(target, value)
                    is String -> editor.putString(target, value)
                }
            }
        }
        editor.putBoolean(marker, true).apply()
    }
}

internal fun stremioReadManifest(
    prefs: SharedPreferences, source: String, requireFresh: Boolean = false
): String? {
    val key = stremioCatalogKey(source)
    if (prefs.getBoolean("manifest_no_store_" + key, false)) {
        return null
    }
    val raw = prefs.getString(key, null) ?: stremioOldCatalogKeys(source)
        .firstNotNullOfOrNull { prefs.getString(it, null) }
    if (raw == null) {
        return null
    }
    val now = System.currentTimeMillis()
    val stampKey = "manifest_saved_at_$key"
    val savedAt = prefs.getLong(stampKey, 0L)

    if (savedAt == 0L) {
        prefs.edit().putString(key, raw).putLong(stampKey, now).apply()
        return raw
    }
    val maxAge = if (requireFresh) prefs.getLong(
        "manifest_ttl_ms_" + key, 3_600_000L
    ).coerceIn(0L, 72L * 60 * 60 * 1000) else 72L * 60 * 60 * 1000
    val valid = savedAt <= now && (if (requireFresh) now - savedAt < maxAge else now - savedAt <= maxAge)
    return raw.takeIf { valid }
}
