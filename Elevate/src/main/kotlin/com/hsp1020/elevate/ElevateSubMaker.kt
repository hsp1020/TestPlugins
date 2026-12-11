package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.Companion.toSubtitleMimeType
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Standalone SubMaker adapter; no provider-plugin state or dependency. */
internal object ElevateSubMaker {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val FILE_LIMIT = 1024 * 1024
    private const val CACHE_TTL = 120_000L
    private const val TRANSLATE_INTERVAL = 6_000L
    private val searchCache = object : LinkedHashMap<String, Pair<Long, List<SubtitleData>>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<SubtitleData>>>?) = size > 24
    }
    private val searchGate = Mutex()
    private val translationGate = Mutex()
    private val lastFetch = object : LinkedHashMap<String, Long>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 128
    }
    private val translatedCache = object : LinkedHashMap<String, Pair<SubtitleData, Boolean>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<SubtitleData, Boolean>>?) = size > 24
    }
    private data class Config(val addon: HttpUrl, val server: HttpUrl, val token: String) {
        fun api(name: String) = server.newBuilder().addPathSegment("api").addPathSegment(name).build()
    }
    data class TranslationBody(val bytes: ByteArray, val complete: Boolean)
    data class Result(val subtitle: SubtitleData, val progressive: Boolean)
    private data class Payload(val bytes: ByteArray, val disposition: String)
    private class HttpFailure(val status: Int) : IOException("SubMaker HTTP " + status)
    private var clientBase: okhttp3.OkHttpClient? = null
    private var shortClient: okhttp3.OkHttpClient? = null
    private var longClient: okhttp3.OkHttpClient? = null
    @Synchronized
    private fun client(long: Boolean): okhttp3.OkHttpClient {
        val base = app.baseClient
        if (clientBase !== base) {
            clientBase = base
            shortClient = null
            longClient = null
        }
        (if (long) longClient else shortClient)?.let { return it }
        return base.newBuilder().cache(null).followRedirects(false).followSslRedirects(false)
            .readTimeout(if (long) 480L else 30L, TimeUnit.SECONDS)
            .callTimeout(if (long) 600L else 45L, TimeUnit.SECONDS).build().also {
                if (long) longClient = it else shortClient = it
            }
    }

    fun markComplete(url: String) {
        synchronized(translatedCache) {
            val entry = translatedCache.entries.firstOrNull { it.value.first.url == url }
            if (entry != null) entry.setValue(entry.value.first to false)
        }
        runCatching {
            val file = File(java.net.URI(url))
            File(file.parentFile, file.name + ".complete").writeText("1")
        }
    }
    private fun prefs(context: Context) = context.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private fun enabled(context: Context, key: String) =
        ElevateFeaturePrefs.enabled(context, ElevateFeature.SUBTITLE_SEARCH_TRANSLATION) &&
            prefs(context).getBoolean(key, false)
    fun searchEnabled(context: Context) = enabled(context, ElevateFeaturePrefs.SUBMAKER_SEARCH)
    fun translationEnabled(context: Context) = enabled(context, ElevateFeaturePrefs.SUBMAKER_TRANSLATION)
    private fun config(context: Context): Config? {
        val url = prefs(context).getString(ElevateFeaturePrefs.SUBMAKER_URL, null)?.toHttpUrlOrNull() ?: return null
        val parts = url.pathSegments
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || parts.size < 3 ||
            parts.last() != "manifest.json" || parts[parts.size - 3] != "addon" ||
            parts[parts.size - 2].isBlank()) return null
        val addon = url.newBuilder().query(null).fragment(null).removePathSegment(parts.lastIndex).build()
        val server = url.newBuilder().query(null).fragment(null)
        repeat(3) { server.removePathSegment(parts.lastIndex - it) }
        return Config(addon, server.build(), parts[parts.size - 2])
    }
    private fun sameOrigin(a: HttpUrl, b: HttpUrl) =
        a.scheme == b.scheme && a.host == b.host && a.port == b.port

    fun isMakeUrl(raw: String): Boolean {
        val context = CloudStreamApp.context ?: return false
        val cfg = config(context) ?: return false
        val url = raw.toHttpUrlOrNull() ?: return false
        val parts = url.pathSegments
        val prefix = cfg.addon.pathSegments.dropLast(1)
        return sameOrigin(url, cfg.addon) && parts.size == prefix.size + 4 &&
            parts.take(prefix.size) == prefix && parts[prefix.size + 1] == "translate"
    }
    private fun isLocalResult(context: Context, sub: SubtitleData): Boolean =
        sub.origin == SubtitleOrigin.DOWNLOADED_FILE &&
            runCatching { File(java.net.URI(sub.url)).parentFile?.canonicalFile ==
                File(context.cacheDir, "elevate-submaker").canonicalFile }.getOrDefault(false)

    fun canTranslate(context: Context, sub: SubtitleData): Boolean {
        if (!translationEnabled(context) || config(context) == null ||
            sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return false
        if (isLocalResult(context, sub)) return ElevateSubtitleRefreshRegistry.find(sub.url)?.bridge == true
        return sub.url.startsWith("http://", true) || sub.url.startsWith("https://", true) ||
            sub.url.startsWith("content://", true) || sub.url.startsWith("file://", true)
    }

    private fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun digest(value: String) = digest(value.toByteArray(Charsets.UTF_8))

    private fun target(context: Context): String {
        val locale = Locale.forLanguageTag(getCurrentLocale(context).replace('_', '-'))
        return locale.toLanguageTag().takeIf { locale.language.isNotBlank() && locale.language != "und" }
            ?: Locale.getDefault().toLanguageTag()
    }

    private suspend fun request(url: HttpUrl, body: JSONObject? = null, max: Int = MAX_BYTES,
                                long: Boolean = false): Payload {
        // No provider-specific auth headers or cross-origin redirects.
        val client = client(long)
        val builder = Request.Builder().url(url)
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(IOException("SubMaker request failed"))
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            if (!it.isSuccessful) throw HttpFailure(it.code)
                            val data = it.body ?: error("Empty SubMaker response")
                            require(data.contentLength() <= max || data.contentLength() < 0)
                            val bytes = data.byteStream().use { input ->
                                val out = ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                while (true) {
                                    if (!continuation.isActive) throw IOException("Cancelled")
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    check(out.size() + count <= max) { "SubMaker response exceeds limit" }
                                    out.write(buffer, 0, count)
                                }
                                out.toByteArray()
                            }
                            Payload(bytes, it.header("Content-Disposition").orEmpty())
                        }
                        if (continuation.isActive) continuation.resume(result)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    private fun checkedText(bytes: ByteArray): String {
        val text = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', '\r', '\n', ' ', '\t')
        check(text.isNotBlank() && !text.contains("[TRANSLATION_ERROR]") &&
            !text.startsWith("<html", true) && !text.startsWith("<!doctype", true)) { "Invalid subtitle response" }
        check(text.contains("-->") || text.contains("[Events]", true)) { "No text subtitle cues" }
        return text
    }

    suspend fun fetchTranslation(raw: String): TranslationBody {
        check(isMakeUrl(raw)) { "Not a configured SubMaker translation" }
        val url = raw.toHttpUrlOrNull() ?: error("Invalid translation URL")
        val key = url.newBuilder().query(null).fragment(null).build().toString()
        // SubMaker's triple click within 5 seconds resets its final cache. Space
        // out our explicit requests even when a manual click follows polling.
        val wait = synchronized(lastFetch) {
            val now = android.os.SystemClock.elapsedRealtime()
            val next = maxOf(now, (lastFetch[key] ?: -TRANSLATE_INTERVAL) + TRANSLATE_INTERVAL)
            lastFetch[key] = next
            next - now
        }
        if (wait > 0) kotlinx.coroutines.delay(wait)
        val response = request(url, long = true)
        val text = checkedText(response.bytes)
        // The route's loading and partial replies normally use translating_.
        // Localized loading tails can look final; four-hour sentinel is not a
        // completion indicator. Never stop on a bare cache-control header.
        val complete = response.disposition.contains("filename=\"translated_", true) &&
            !text.contains("04:00:00,000") && !text.contains("TRANSLATION IN PROGRESS", true)
        return TranslationBody(text.toByteArray(Charsets.UTF_8), complete)
    }

    private fun readSourceText(context: Context, bytes: ByteArray): String {
        val forced = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            .getString(context.getString(com.lagradost.cloudstream3.R.string.subtitles_encoding_key), null)
            ?.takeIf { it.isNotBlank() }
        val encoding = forced ?: runCatching {
            // The host already ships the encoding detector; no new plugin dependency.
            val type = Class.forName("org.mozilla.universalchardet.UniversalDetector",
                true, com.lagradost.cloudstream3.ui.player.CustomDecoder::class.java.classLoader)
            val detector = type.getDeclaredConstructor().newInstance()
            type.getMethod("handleData", ByteArray::class.java, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!).invoke(detector, bytes, 0, bytes.size)
            type.getMethod("dataEnd").invoke(detector)
            type.getMethod("getDetectedCharset").invoke(detector) as? String
        }.getOrNull()
        val charset = runCatching { java.nio.charset.Charset.forName(encoding ?: "UTF-8") }
            .getOrDefault(Charsets.UTF_8)
        val content = bytes.toString(charset).trimStart('\uFEFF')
        check(content.contains("-->") || content.contains("[Events]", true)) { "Unsupported text subtitle format" }
        return content
    }

    private fun name(lang: String) = SubtitleHelper.fromTagToEnglishLanguageName(lang) ?: lang
    private fun fileTrack(file: File, lang: String, suffix: String) = SubtitleData(
        name(lang), suffix, Uri.fromFile(file).toString(), SubtitleOrigin.DOWNLOADED_FILE,
        "application/x-subrip", emptyMap(), lang
    )

    suspend fun translate(context: Context, sub: SubtitleData,
                          protectedUrls: Set<String> = emptySet()): Result = withContext(Dispatchers.IO) {
        translationGate.withLock {
            val cfg = config(context) ?: error("Invalid SubMaker manifest URL")
            val lang = target(context)
            val sourceLang = sub.getIETF_tag() ?: "und"
            val bytes = ElevateSubtitleRefreshRegistry.readBytes(sub.getFixedUrl(), sub.headers, MAX_BYTES)
            val original = withContext(Dispatchers.Default) { readSourceText(context, bytes) }
            val sourceHash = digest(original)
            val key = digest(cfg.addon.toString() + "|" + sourceHash + "|" + sourceLang + "|" + lang)
            val dir = File(context.cacheDir, "elevate-submaker").apply { mkdirs() }
            val path = File(dir, key + ".srt")
            val marker = File(dir, path.name + ".complete")
            val suffix = "SubMaker · " + name(sourceLang)
            val cached = synchronized(translatedCache) { translatedCache[key] }
            if (path.isFile && marker.isFile &&
                System.currentTimeMillis() - marker.lastModified() < 7L * 86_400_000L) {
                path.setLastModified(System.currentTimeMillis())
                return@withLock Result(cached?.first ?: fileTrack(path, lang, suffix), false)
            }
            if (cached != null && cached.second && path.isFile &&
                ElevateSubtitleRefreshRegistry.find(cached.first.url)?.bridge == true) {
                return@withLock Result(cached.first, true)
            }
            marker.delete()
            // Use a private namespace derived from the config and subtitle content,
            // never the real video hash (which could overwrite xEmbed originals).
            val videoHash = digest("elevate-external|" + cfg.addon + "|" + sourceHash)
            val upload = JSONObject().put("configStr", cfg.token).put("videoHash", videoHash)
                .put("trackId", "elevate_" + sourceHash).put("languageCode", sourceLang)
                .put("content", original)
            val stored = try {
                JSONObject(request(cfg.api("save-embedded-subtitle"), upload, 64 * 1024).bytes.toString(Charsets.UTF_8))
            } catch (e: HttpFailure) {
                if (e.status !in setOf(404, 405, 501)) throw e
                null
            }
            if (stored != null) check(stored.optBoolean("success")) { "SubMaker rejected source subtitle" }
            val cacheKey = stored?.optString("cacheKey")?.takeIf {
                stored?.optBoolean("kept") == true && it.isNotBlank() && it != "null"
            }
            val remote = cacheKey?.let { cfg.addon.newBuilder().addPathSegment("translate")
                .addPathSegment("xembed_" + it).addPathSegment(lang + ".srt").build().toString() }
            val result = if (remote != null) fetchTranslation(remote) else {
                check(original.length <= FILE_LIMIT) { "Subtitle exceeds file translation limit" }
                val body = JSONObject().put("configStr", cfg.token).put("content", original)
                    .put("targetLanguage", lang)
                if (sourceLang != "und") body.put("sourceLanguage", sourceLang)
                TranslationBody(checkedText(request(cfg.api("translate-file"), body, long = true).bytes)
                    .toByteArray(Charsets.UTF_8), true)
            }
            val file = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("subtitle-", ".tmp", dir)
                try {
                    tmp.writeBytes(result.bytes)
                    ensureActive()
                    check(tmp.renameTo(path)) { "Unable to store subtitle" }
                    path
                } finally { tmp.delete() }
            }
            val track = fileTrack(file, lang, suffix)
            if (remote != null) ElevateSubtitleRefreshRegistry.registerBridge(track.url, remote, lang)
            val progressive = remote != null && !result.complete
            synchronized(translatedCache) { translatedCache[key] = track to progressive }
            if (!progressive) markComplete(track.url)
            // Never remove files registered with the current video.
            val protected = protectedUrls + track.url
            val files = dir.listFiles()?.filter { it.extension == "srt" }
                ?.sortedByDescending { it.lastModified() }.orEmpty()
            var total = files.sumOf { it.length() }
            var count = files.size
            for (candidate in files.asReversed()) {
                if (count <= 32 && total <= 32L * 1024L * 1024L) break
                if (Uri.fromFile(candidate).toString() in protected) continue
                val size = candidate.length()
                if (candidate.delete()) {
                    File(dir, candidate.name + ".complete").delete()
                    total -= size
                    count--
                }
            }
            Result(track, progressive)
        }
    }

    @Suppress("DEPRECATION_ERROR")
    suspend fun search(context: Context, vm: PlayerGeneratorViewModel): List<SubtitleData> {
        val state = vm.state.generatorState ?: error("Missing video metadata")
        return withContext(Dispatchers.IO) {
            val cfg = config(context) ?: error("Invalid SubMaker manifest URL")
            val response = state.response
            val episode = state.meta as? ResultEpisode
            val offline = state.meta as? ExtractorUri
            val type = episode?.tvType ?: offline?.tvType ?: response?.type
            var movie = type?.isMovieType() == true
            var ids = ElevateMediaIdentity.collect(response, episode?.data, episodeFirst = true)
            if (offline?.parentId != null) {
                val saved = withContext(Dispatchers.IO) {
                    context.getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, offline.parentId.toString())
                        ?.let { ElevateSkipRepository.identityDownloaded(it, offline, 0L) }
                }
                if (saved != null) {
                    movie = saved.movie
                    ids = ids.merge(ElevateMediaIdentity.Ids(imdb = saved.imdb, tmdb = saved.tmdb,
                        mal = saved.mal, anilist = saved.anilist, kitsu = saved.kitsu,
                        original = saved.original, imdbSeason = saved.imdbSeason, imdbEpisode = saved.imdbEpisode))
                }
            }
            val ep = episode?.episode ?: offline?.episode
            val season = episode?.season ?: offline?.season
            val direct = ids.original?.takeIf { it.substringBefore(':') in ElevateMediaIdentity.animePrefixes }
            val id = if (movie) {
                ids.imdb ?: ids.tmdb?.let { "tmdb:" + it } ?: direct
            } else {
                val number = ep?.takeIf { it > 0 } ?: error("Missing episode number")
                when {
                    ids.imdb != null && ids.imdbSeason != null && ids.imdbEpisode != null ->
                        "${ids.imdb}:${ids.imdbSeason}:${ids.imdbEpisode}"
                    direct != null -> {
                        val mapped = ElevateAnimeIdResolver.verifiedEpisode(ids.imdb, season, number, direct, "SUBMAKER_SEARCH")
                        val m = mapped?.mapping
                        val verified = m?.kitsu?.let { "kitsu:" + it } ?: m?.mal?.let { "mal:" + it }
                            ?: m?.anilist?.let { "anilist:" + it }
                        if (verified != null && mapped != null) "$verified:${mapped.localEpisode}"
                        else if (season == null || season == 1) "$direct:$number" else null
                    }
                    ids.imdb != null && season != null -> "${ids.imdb}:$season:$number"
                    ids.tmdb != null && season != null && season > 0 -> "tmdb:${ids.tmdb}:$season:$number"
                    else -> {
                        val anime = ids.kitsu?.let { "kitsu:" + it } ?: ids.mal?.let { "mal:" + it }
                            ?: ids.anilist?.let { "anilist:" + it }
                        if (anime != null && (season == null || season == 1)) "$anime:$number" else null
                    }
                }
            } ?: error("No verified subtitle ID")
            val url = cfg.addon.newBuilder().addPathSegment("subtitles")
                .addPathSegment(if (movie) "movie" else "series").addPathSegment(id + ".json").build()
            val cacheKey = digest(url.toString())
            searchGate.withLock {
                synchronized(searchCache) { searchCache[cacheKey] }
                    ?.takeIf { System.currentTimeMillis() - it.first < CACHE_TTL }
                    ?.let { return@withLock it.second }
                val list = JSONObject(request(url, max = 1024 * 1024).bytes.toString(Charsets.UTF_8))
                    .optJSONArray("subtitles") ?: return@withLock emptyList()
                val rows = (0 until list.length()).mapNotNull { i ->
                    val row = list.optJSONObject(i) ?: return@mapNotNull null
                    val raw = row.optString("url")
                    val parsed = raw.toHttpUrlOrNull() ?: return@mapNotNull null
                    val lang = row.optString("lang", row.optString("lang_code")).ifBlank { "und" }
                    val label = row.optString("label").takeIf { it.isNotBlank() && it != "null" }
                    val code = SubtitleHelper.fromCodeToLangTagIETF(lang)
                        ?: SubtitleHelper.fromLanguageToTagIETF(lang, halfMatch = true)
                    val headers = mutableMapOf<String, String>()
                    row.optJSONObject("headers")?.let { h -> h.keys().forEach { headers[it] = h.optString(it) } }
                    val make = isMakeUrl(parsed.toString())
                    val targetCode = if (make) parsed.pathSegments.last().substringBeforeLast('.') else null
                    val subtitle = SubtitleData(if (make) lang else code?.let(::name) ?: lang,
                        label ?: "SubMaker", parsed.toString(), SubtitleOrigin.URL,
                        parsed.encodedPath.toSubtitleMimeType(), headers, targetCode ?: code ?: lang)
                    if (isMakeUrl(subtitle.url)) ElevateSubtitleRefreshRegistry.remember(
                        subtitle.url, cfg.addon.toString(), row.optString("id").takeIf { it.isNotBlank() },
                        lang, url.toString(), i, headers
                    )
                    subtitle
                }.distinctBy { it.url }
                if (rows.isNotEmpty()) synchronized(searchCache) {
                    searchCache[cacheKey] = System.currentTimeMillis() to rows
                }
                rows
            }
        }
    }
}
