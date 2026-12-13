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
import com.lagradost.cloudstream3.LoadResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import android.os.SystemClock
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
    internal const val TRANSLATE_INTERVAL = 6_000L
    // Waiters recheck the file/bridge under the same key. Keep the mutex until
    // the last waiter leaves, including cancellation before acquiring it.
    private class Gate(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val translationGates = mutableMapOf<String, Gate>()
    private suspend fun <T> withTranslationKey(key: String, action: suspend () -> T): T {
        val gate = synchronized(translationGates) {
            translationGates.getOrPut(key) { Gate() }.also { it.users++ }
        }
        try {
            return gate.mutex.withLock { action() }
        } finally {
            synchronized(translationGates) {
                if (--gate.users == 0) translationGates.remove(key)
            }
        }
    }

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
    private var animeClient: okhttp3.OkHttpClient? = null
    private var longClient: okhttp3.OkHttpClient? = null
    // Native subtitle downloads can occupy all of the host dispatcher’s per-host slots.
    private val translationDispatcher by lazy { okhttp3.Dispatcher() }
    @Synchronized
    private fun client(long: Boolean, animeSearch: Boolean): okhttp3.OkHttpClient {
        val base = app.baseClient
        if (clientBase !== base) {
            clientBase = base
            shortClient = null
            animeClient = null
            longClient = null
        }
        (when {
            long -> longClient
            animeSearch -> animeClient
            else -> shortClient
        })?.let { return it }
        return base.newBuilder().apply { if (long) dispatcher(translationDispatcher) }.cache(null).followRedirects(false).followSslRedirects(false)
            .readTimeout(when {
                long -> 480L
                animeSearch -> 60L
                else -> 30L
            }, TimeUnit.SECONDS)
            .callTimeout(when {
                long -> 600L
                animeSearch -> 75L
                else -> 45L
            }, TimeUnit.SECONDS).build().also {
                when {
                    long -> longClient = it
                    animeSearch -> animeClient = it
                    else -> shortClient = it
                }
            }
    }

    // A download and a long-click refresh can finish out of order.
    suspend fun writeBridge(url: String, bytes: ByteArray, complete: Boolean) {
        val file = File(java.net.URI(url))
        val temp = File.createTempFile("subtitle-", ".tmp", file.parentFile)
        try {
            temp.writeBytes(bytes)
            SubtitleSwitchDiagnostics.trFile("BRIDGE_TEMP", SubtitleSwitchDiagnostics.key(url), temp, "complete=$complete")
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            synchronized(translatedCache) {
                if (!complete && File(file.path + ".complete").isFile) {
                    SubtitleSwitchDiagnostics.log("TR_BRIDGE_SKIP", "id=${SubtitleSwitchDiagnostics.key(url)} reason=ALREADY_COMPLETE")
                    return
                }
                check(temp.renameTo(file)) { "Could not update translated subtitle" }
                val entry = translatedCache.entries.firstOrNull { it.value.first.url == url }
                if (entry != null) entry.setValue(entry.value.first.copy(mimeType = subtitleMime(bytes)) to !complete)
                if (complete) markComplete(url)
            }
            SubtitleSwitchDiagnostics.trPayload("BRIDGE_COMMITTED", SubtitleSwitchDiagnostics.key(url), bytes, "complete=$complete")
        } finally { temp.delete() }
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
    // Match SubMaker's optional cache-buster alias, not a particular release number.
    private val versionSegment = Regex("""v[0-9]+(?:\.[0-9]+)*""")

    fun manifest(context: Context): String? =
        prefs(context).getString(ElevateFeaturePrefs.SUBMAKER_URL, null)?.takeIf { it.isNotBlank() }

    private fun config(context: Context): Config? {
        val url = manifest(context)?.toHttpUrlOrNull() ?: return null
        val parts = url.pathSegments
        if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
            parts.size < 3 || parts.last() != "manifest.json") return null
        val addonIndex = when {
            parts[parts.size - 3] == "addon" -> parts.size - 3
            parts.size >= 4 && parts[parts.size - 4] == "addon" &&
                versionSegment.matches(parts[parts.size - 2]) -> parts.size - 4
            else -> return null
        }
        val token = parts[addonIndex + 1].takeIf { it.isNotBlank() } ?: return null
        // Use the supported unversioned transport for stable cache and provenance keys.
        val server = url.newBuilder().query(null).fragment(null)
        for (index in parts.lastIndex downTo addonIndex) server.removePathSegment(index)
        val base = server.build()
        val addon = base.newBuilder().addPathSegment("addon").addPathSegment(token)
            .addPathSegment("").build()
        return Config(addon, base, token)
    }

    private fun sameOrigin(a: HttpUrl, b: HttpUrl) =
        a.scheme == b.scheme && a.host == b.host && a.port == b.port

    private data class MakeRoute(val sourceId: String, val targetCode: String)
    private fun makeRoute(cfg: Config, url: HttpUrl): MakeRoute? {
        if (!sameOrigin(url, cfg.addon) || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val prefix = cfg.addon.pathSegments.dropLast(1)
        val parts = url.pathSegments
        if (parts.take(prefix.size) != prefix) return null
        return translationRoute(parts, prefix.size)
    }

    private fun translationRoute(parts: List<String>, start: Int): MakeRoute? {
        var offset = start
        if (parts.getOrNull(offset)?.let(versionSegment::matches) == true) offset++
        if (parts.size != offset + 3 || parts[offset] != "translate") return null
        val source = parts[offset + 1].takeIf { it.isNotBlank() } ?: return null
        val target = parts[offset + 2].replace(Regex("""\.(srt|vtt|sub|ass|ssa)$""", RegexOption.IGNORE_CASE), "")
            .takeIf { it.isNotBlank() } ?: return null
        return MakeRoute(source, target)
    }

    // Both the passive observer and direct search use exactly the same addon identity.
    // Version aliases and trailing slashes must not mark the same track as ambiguous.
    fun makeAddonIdentity(raw: String): String? {
        val context = CloudStreamApp.context ?: return null
        val cfg = config(context) ?: return null
        val url = subtitleRequestUrl(raw).toHttpUrlOrNull() ?: return null
        if (makeRoute(cfg, url) == null) return null
        return cfg.addon.toString()
    }

    fun isMakeUrl(raw: String): Boolean = makeAddonIdentity(raw) != null
    private fun isLocalResult(context: Context, sub: SubtitleData): Boolean =
        sub.origin == SubtitleOrigin.DOWNLOADED_FILE &&
            runCatching { File(java.net.URI(sub.url)).parentFile?.canonicalFile ==
                File(context.cacheDir, "elevate-submaker").canonicalFile }.getOrDefault(false)

    fun canTranslate(context: Context, sub: SubtitleData): Boolean {
        fun decision(allowed: Boolean, reason: String): Boolean {
            SubtitleSwitchDiagnostics.changed("ELIGIBILITY", SubtitleSwitchDiagnostics.key(sub.url),
                SubtitleSwitchDiagnostics.sub(sub) + " allowed=$allowed reason=$reason")
            return allowed
        }
        if (!translationEnabled(context)) return decision(false, "TRANSLATION_DISABLED")
        if (config(context) == null) return decision(false, "INVALID_CONFIG")
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO)
            return decision(EmbeddedTextSession.supports(sub), "EMBEDDED_TRACK_ID_OR_MIME")
        if (ElevateSubMakerHook.isEmbedded(sub.url))
            return decision(ElevateSubMakerHook.embeddedEnabled(context), "EMBEDDED_CACHE")
        if (ElevateSubMakerHook.isLocal(sub.url)) return decision(false, "LOCAL_ALIAS")
        if (isLocalResult(context, sub))
            return decision(ElevateSubtitleRefreshRegistry.find(sub.url)?.bridge == true, "LOCAL_RESULT_BRIDGE")
        return decision(isSubtitleRequestUrl(sub.url), "URI_SCHEME")
    }

    private fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun digest(value: String) = digest(value.toByteArray(Charsets.UTF_8))

    private val targetGate = Mutex()
    private var targetCache: Triple<Config, Long, List<String>>? = null

    suspend fun targets(context: Context): List<String> = targetGate.withLock {
        val cfg = config(context) ?: error("Invalid SubMaker manifest URL")
        targetCache?.takeIf { it.first == cfg && SystemClock.elapsedRealtime() - it.second < 60_000L }
            ?.let { return@withLock it.third }
        val url = cfg.api("validate-session").newBuilder().addPathSegment(cfg.token).build()
        val result = JSONObject(request(url, max = 64 * 1024).bytes.toString(Charsets.UTF_8))
        check(result.optBoolean("valid")) { "Invalid SubMaker session" }
        val array = result.optJSONArray("targetLanguages") ?: error("Missing target languages")
        val values = (0 until array.length()).mapNotNull { index ->
            array.optString(index).trim().takeIf { it.isNotBlank() && it != "null" }
        }.distinct()
        check(values.isNotEmpty()) { "No SubMaker target languages configured" }
        targetCache = Triple(cfg, SystemClock.elapsedRealtime(), values)
        values
    }

    fun targetName(code: String): String =
        languageTag(code)?.let(::name) ?: code

    private suspend fun request(url: HttpUrl, body: JSONObject? = null, max: Int = MAX_BYTES,
                                long: Boolean = false, animeSearch: Boolean = false): Payload {
        // No provider-specific auth headers or cross-origin redirects.
        val client = client(long, animeSearch)
        val builder = Request.Builder().url(url)
            .tag(ElevateSubMaker::class.java, this)
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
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

    private class PendingTranslation : IOException("Translation still in progress")

    suspend fun fetchTranslation(raw: String, full: Boolean = false): TranslationBody {
        check(isMakeUrl(raw)) { "Not a configured SubMaker translation" }
        val url = subtitleRequestUrl(raw).toHttpUrlOrNull() ?: error("Invalid translation URL")
        val context = CloudStreamApp.context ?: error("Missing application context")
        val cfg = config(context) ?: error("Missing SubMaker configuration")
        val route = makeRoute(cfg, url) ?: error("Invalid translation route")
        val key = cfg.addon.toString() + route.sourceId + "|" + route.targetCode
        // SubMaker's triple click within 5 seconds resets its final cache. Space
        // out our explicit requests even when a manual click follows polling.
        val wait = synchronized(lastFetch) {
            val now = android.os.SystemClock.elapsedRealtime()
            val next = maxOf(now, (lastFetch[key] ?: -TRANSLATE_INTERVAL) + TRANSLATE_INTERVAL)
            lastFetch[key] = next
            next - now
        }
        if (wait > 0) kotlinx.coroutines.delay(wait)
        val requestUrl = if (full) url.newBuilder().setQueryParameter("mobileMode", "true").build() else url
        SubtitleSwitchDiagnostics.log("MAKE_HTTP_START", "id=${SubtitleSwitchDiagnostics.key(raw)} full=$full")
        val response = request(requestUrl, long = true)
        val text = try {
            checkedText(response.bytes)
        } catch (e: IllegalStateException) {
            SubtitleSwitchDiagnostics.log("TR_RESPONSE_INVALID", "id=${SubtitleSwitchDiagnostics.key(raw)} full=$full bytes=${response.bytes.size}")
            // A duplicate mobile-mode request can return a plain status message
            // without a subtitle filename while the primary request completes.
            if (full && response.disposition.isBlank()) throw PendingTranslation()
            throw e
        }
        // The route's loading and partial replies normally use translating_.
        // Localized loading tails can look final; four-hour sentinel is not a
        // completion indicator. Never stop on a bare cache-control header.
        val complete = response.disposition.contains("filename=\"translated_", true) &&
            !text.contains("04:00:00,000") && !text.contains("TRANSLATION IN PROGRESS", true)
        SubtitleSwitchDiagnostics.log("MAKE_HTTP_RESULT", "id=${SubtitleSwitchDiagnostics.key(raw)} full=$full complete=$complete " +
            "sentinel=${text.contains("04:00:00,000")} progress=${text.contains("TRANSLATION IN PROGRESS", true)} bytes=${response.bytes.size}")
        SubtitleSwitchDiagnostics.trPayload("HTTP_RAW", SubtitleSwitchDiagnostics.key(raw), response.bytes,
            "full=$full complete=$complete")
        if (full && !complete && response.disposition.contains("filename=\"translated_", true))
            throw IOException("SubMaker returned an incomplete or error subtitle")
        val normalized = text.toByteArray(Charsets.UTF_8)
        SubtitleSwitchDiagnostics.trPayload("HTTP_NORMALIZED", SubtitleSwitchDiagnostics.key(raw), normalized,
            "full=$full complete=$complete")
        return TranslationBody(normalized, complete)
    }

    private fun readSourceText(context: Context, bytes: ByteArray, embeddedSource: Boolean): String {
        // Matroska text is UTF-8; do not apply the user's external-file encoding override.
        if (embeddedSource) return checkedText(bytes)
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

    internal fun legacySourceHash(context: Context, bytes: ByteArray): String? =
        runCatching { digest(readSourceText(context, bytes, false)) }.getOrNull()

    private fun name(lang: String) = SubtitleHelper.fromTagToEnglishLanguageName(lang) ?: lang
    // The bridge keeps a stable URI while partial SRT can become final ASS.
    // Inspect payloads, never use the cache filename to determine the MIME type.
    internal fun subtitleMime(bytes: ByteArray): String {
        val head = bytes.copyOfRange(0, minOf(bytes.size, 2048)).toString(Charsets.UTF_8)
        val trimmed = head.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
        return when {
            trimmed.startsWith("WEBVTT", true) -> "text/vtt"
            trimmed.startsWith("Title:", true) || trimmed.lineSequence().any {
                val line = it.trim()
                line.equals("[Script Info]", true) || line.equals("[Events]", true) ||
                    line.equals("[V4+ Styles]", true) || line.equals("[V4 Styles]", true)
            } -> "text/x-ssa"
            else -> "application/x-subrip"
        }
    }

    internal fun subtitleMime(file: File): String = runCatching {
        file.inputStream().use { input ->
            val buffer = ByteArray(2048)
            val n = input.read(buffer)
            subtitleMime(if (n > 0) buffer.copyOf(n) else byteArrayOf())
        }
    }.getOrDefault("application/x-subrip")

    private fun fileTrack(file: File, lang: String, suffix: String) = SubtitleData(
        targetName(lang), suffix, Uri.fromFile(file).toString(), SubtitleOrigin.DOWNLOADED_FILE,
        subtitleMime(file), emptyMap(), languageTag(lang) ?: lang
    )

    suspend fun translate(context: Context, sub: SubtitleData, lang: String,
                          protectedUrls: Set<String> = emptySet(), media: Pair<String, Int>? = null,
                          sourceBytes: ByteArray? = null, embeddedSource: Boolean = false,
                          legacySourceHash: String? = null): Result = withContext(Dispatchers.IO) {
        SubtitleSwitchDiagnostics.log("TRANSLATE_ENGINE", SubtitleSwitchDiagnostics.sub(sub) + " target=$lang")
        val cfg = config(context) ?: error("Invalid SubMaker manifest URL")
        check(lang in targets(context)) { "SubMaker target language changed" }
        val sourceLang = sub.getIETF_tag() ?: "und"
        val bytes = sourceBytes?.takeIf { it.size <= MAX_BYTES }
            ?: ElevateSubtitleRefreshRegistry.readBytes(sub.getFixedUrl(), sub.headers, MAX_BYTES)
        val original = withContext(Dispatchers.Default) { readSourceText(context, bytes, embeddedSource) }
        val sourceId = SubtitleSwitchDiagnostics.key(sub.url)
        SubtitleSwitchDiagnostics.trPayload("SOURCE_READ", sourceId, bytes, "embedded=$embeddedSource")
        val sourceHash = digest(original)
        fun translationKey(hash: String) = digest(cfg.addon.toString() + "|" + hash + "|" + sourceLang + "|" + lang)
        val key = translationKey(sourceHash)
        val legacyKey = legacySourceHash?.takeIf { it != sourceHash }?.let(::translationKey)
        withTranslationKey(key) {
            val dir = File(context.cacheDir, "elevate-submaker").apply { mkdirs() }
            val path = File(dir, key + ".srt")
            val marker = File(dir, path.name + ".complete")
            val suffix = "SubMaker · " + name(sourceLang)
            fun remember(track: SubtitleData, progressive: Boolean): Result {
                synchronized(translatedCache) { translatedCache[key] = track to progressive }
                if (media != null) runCatching {
                    val configKey = digest(cfg.addon.toString())
                    ElevateSubMakerHook.bindTranslation(context, media, track, configKey)
                    if (legacyKey != null) ElevateSubMakerHook.forgetLegacyBinding(context, media, legacyKey + ".srt", configKey)
                }
                return Result(track, progressive)
            }
            val localId = SubtitleSwitchDiagnostics.key(Uri.fromFile(path).toString())
            val aliasId = SubtitleSwitchDiagnostics.key(ElevateSubMakerHook.aliasForUrl(Uri.fromFile(path).toString()))
            SubtitleSwitchDiagnostics.log("TR_LINK", "source=$sourceId local=$localId alias=$aliasId media=$media sourceLang=$sourceLang target=$lang")
            val cached = synchronized(translatedCache) { translatedCache[key] }
            if (path.isFile && marker.isFile &&
                System.currentTimeMillis() - marker.lastModified() < 7L * 86_400_000L) {
                path.setLastModified(System.currentTimeMillis())
                SubtitleSwitchDiagnostics.log("TRANSLATE_CACHE", "id=${SubtitleSwitchDiagnostics.key(sub.url)} complete=true")
                SubtitleSwitchDiagnostics.trFile("CACHE_HIT", localId, path, "complete=true")
                return@withTranslationKey remember(fileTrack(path, lang, suffix), false)
            }
            if (cached != null && cached.second && path.isFile &&
                ElevateSubtitleRefreshRegistry.find(cached.first.url)?.bridge == true) {
                SubtitleSwitchDiagnostics.log("TRANSLATE_CACHE", "id=${SubtitleSwitchDiagnostics.key(sub.url)} complete=false")
                SubtitleSwitchDiagnostics.trFile("CACHE_HIT", localId, path, "complete=false")
                return@withTranslationKey remember(cached.first, true)
            }
            marker.delete()
            // Use a private namespace derived from the config and subtitle content,
            // never the real video hash (which could overwrite xEmbed originals).
            val videoHash = digest("elevate-external|" + cfg.addon + "|" + sourceHash)
            val upload = JSONObject().put("configStr", cfg.token).put("videoHash", videoHash)
                .put("trackId", "elevate_" + sourceHash).put("languageCode", sourceLang)
                .put("content", original)
            if (embeddedSource && sub.mimeType == "text/x-ssa") {
                val sourceFormat = if (sub.url.endsWith(".ssa", true)) "ssa" else "ass"
                upload.put("metadata", JSONObject().put("sourceFormat", sourceFormat))
            }
            SubtitleSwitchDiagnostics.log("SOURCE_UPLOAD", "id=${SubtitleSwitchDiagnostics.key(sub.url)}")
            SubtitleSwitchDiagnostics.trPayload("UPLOAD", sourceId, upload.getString("content").toByteArray(Charsets.UTF_8),
                "route=save-embedded-subtitle local=$localId")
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
            SubtitleSwitchDiagnostics.log("TR_UPLOAD_RESULT", "source=$sourceId local=$localId remote=${SubtitleSwitchDiagnostics.key(remote)} supported=${stored != null} success=${stored?.optBoolean("success")} kept=${stored?.optBoolean("kept")}")
            val result = if (remote != null) fetchTranslation(remote) else {
                check(original.length <= FILE_LIMIT) { "Subtitle exceeds file translation limit" }
                val body = JSONObject().put("configStr", cfg.token).put("content", original)
                    .put("targetLanguage", lang)
                if (sourceLang != "und") body.put("sourceLanguage", sourceLang)
                SubtitleSwitchDiagnostics.log("TRANSLATE_FILE_HTTP", "id=${SubtitleSwitchDiagnostics.key(sub.url)} target=$lang")
                SubtitleSwitchDiagnostics.trPayload("UPLOAD", sourceId, body.getString("content").toByteArray(Charsets.UTF_8),
                    "route=translate-file local=$localId")
                val response = request(cfg.api("translate-file"), body, long = true)
                val text = checkedText(response.bytes)
                SubtitleSwitchDiagnostics.trPayload("HTTP_RAW", localId, response.bytes, "route=translate-file")
                check(!text.contains("04:00:00,000") && !text.contains("TRANSLATION IN PROGRESS", true))
                TranslationBody(text.toByteArray(Charsets.UTF_8), true)
            }
            val file = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("subtitle-", ".tmp", dir)
                try {
                    SubtitleSwitchDiagnostics.trPayload("CACHE_INPUT", localId, result.bytes, "complete=${result.complete}")
                    tmp.writeBytes(result.bytes)
                    ensureActive()
                    check(tmp.renameTo(path)) { "Unable to store subtitle" }
                    SubtitleSwitchDiagnostics.trFile("CACHE_STORED", localId, path, "complete=${result.complete}")
                    path
                } finally { tmp.delete() }
            }
            val track = fileTrack(file, lang, suffix)
            if (remote != null) ElevateSubtitleRefreshRegistry.registerBridge(track.url, remote, lang)
            val progressive = remote != null && !result.complete
            if (!progressive) markComplete(track.url)
            synchronized(translationGates) {
                // Never remove files registered with the current video.
                val protected = protectedUrls + track.url
                val files = dir.listFiles()?.filter { it.extension == "srt" }
                    ?.sortedByDescending { it.lastModified() }.orEmpty()
                var total = files.sumOf { it.length() }
                var count = files.size
                for (candidate in files.asReversed()) {
                    if (count <= 32 && total <= 32L * 1024L * 1024L) break
                    if (candidate.nameWithoutExtension in translationGates ||
                        Uri.fromFile(candidate).toString() in protected ||
                        ElevateSubMakerHook.isProtectedAlias(candidate.name, protected)) continue
                    val size = candidate.length()
                    if (candidate.delete()) {
                        File(dir, candidate.name + ".complete").delete()
                        ElevateSubMakerHook.forgetTranslation(context, candidate.name)
                        total -= size
                        count--
                    }
                }
            }
            remember(track, progressive)
        }
    }

    fun configId(context: Context) = config(context)?.let { digest(it.addon.toString()) }

    // Never write a loading/error response to permanent storage. A local completed
    // result is copied without making a new network request.
    suspend fun completedBytes(context: Context, sub: SubtitleData): ByteArray = withContext(Dispatchers.IO) {
        val local = isLocalResult(context, sub)
        val file = if (local) File(java.net.URI(sub.url)) else null
        if (file != null && file.isFile && File(file.parentFile, file.name + ".complete").isFile) {
            val bytes = file.readBytes()
            val text = checkedText(bytes)
            if (!text.contains("04:00:00,000") && !text.contains("TRANSLATION IN PROGRESS", true)) {
                SubtitleSwitchDiagnostics.trPayload("DOWNLOAD_CACHE", SubtitleSwitchDiagnostics.key(sub.url), bytes)
                return@withContext bytes
            }
        }
        val remote = if (local) ElevateSubtitleRefreshRegistry.find(sub.url)?.latestUrl else sub.url
        check(remote != null && isMakeUrl(remote)) { "Translation is not complete" }
        withTimeout(600_000L) {
            // First try the full-result endpoint. If another request is already
            // translating, it may return a loading response instead of holding.
            var result: TranslationBody? = null
            while (result?.complete != true) {
                ensureActive()
                result = try { fetchTranslation(remote, full = true) }
                catch (e: CancellationException) { throw e }
                catch (_: PendingTranslation) { null }
                if (result?.complete != true) delay(10_000L)
            }
            if (local) writeBridge(sub.url, result.bytes, true)
            SubtitleSwitchDiagnostics.trPayload("DOWNLOAD_FINAL", SubtitleSwitchDiagnostics.key(sub.url), result.bytes,
                "remote=${SubtitleSwitchDiagnostics.key(remote)}")
            result.bytes
        }
    }

    private data class SearchRoute(val type: String, val id: String)

    private fun languageTag(raw: String?): String? = raw?.takeIf { it.isNotBlank() }
        ?.let { SubtitleHelper.fromCodeToLangTagIETF(it)
            ?: SubtitleHelper.fromLanguageToTagIETF(it, halfMatch = true) }

    // CloudStream also uses nameSuffix as a filename. Keep the complete picker
    // label separate from that short, filesystem-safe track identifier.
    private data class SearchLabel(val text: String, val rank: Int, val translation: Boolean)
    private val searchLabels = android.util.LruCache<String, SearchLabel>(2400)
    private var nextRank = 0
    fun searchLabel(url: String): String? = searchLabels.get(url)?.text
    fun searchRank(url: String): Int? = searchLabels.get(url)?.rank

    // CloudStream also infers language from originalName. Keep manual actions opaque
    // until the picker decodes the label, including when replaying the host cache.
    internal fun manualGroup(label: String) = buildString {
        var i = 0
        while (i < label.length) {
            val cp = Character.codePointAt(label, i)
            append("&#").append(cp).append(';')
            i += Character.charCount(cp)
        }
    }

    fun isTranslationAction(sub: SubtitleData): Boolean {
        if (sub.origin != SubtitleOrigin.URL) return false
        searchLabels.get(sub.url)?.let { return it.translation }
        return isTranslationUrl(sub.url)
    }

    internal fun isTranslationUrl(url: String): Boolean {
        val requestUrl = subtitleRequestUrl(url)
        if (!requestUrl.contains("/translate/")) return false
        val entry = ElevateSubtitleRefreshRegistry.find(url)
        if (entry != null && !entry.bridge && entry.addonUrl.isNotBlank()) return true
        // A provider can supply a translation without a configured Elevate addon.
        // This only classifies the row. Requests still require makeRoute(cfg, url).
        val parts = requestUrl.toHttpUrlOrNull()?.pathSegments ?: return false
        val addon = parts.lastIndexOf("addon")
        if (addon < 0 || parts.getOrNull(addon + 1).isNullOrBlank()) return false
        return translationRoute(parts, addon + 2) != null
    }

    fun optionLabel(url: String, number: Int): String? = searchLabel(url)?.let {
        if (it.isBlank()) number.toString() else "$number($it)"
    }

    private val unsafeName = Regex("""[\\/:*?"<>|\p{Cntrl}]""")
    private fun safeLabel(value: String) = value.replace(unsafeName, " ").trim()

    private fun sourceLanguage(row: JSONObject, route: MakeRoute, originals: Map<String, String>): String? {
        // The actual sourceFileId is part of the verified translate route. It
        // matches the server's original subtitle id even when the label changes.
        val derivedId = row.optString("id").removePrefix("translate_").substringBeforeLast("_to_", "")
        val tag = originals[route.sourceId] ?: originals[derivedId]
            ?: languageTag(row.optString("sourceLanguage"))
            ?: languageTag(row.optString("sourceLang"))
            ?: return null
        return SubtitleHelper.languages.firstOrNull { it.IETF_tag == tag }
            ?.ISO_639_3?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
            ?: tag.uppercase(Locale.ROOT)
    }

    private suspend fun searchRoute(cfg: Config, route: SearchRoute): List<SubtitleData> {
        val url = cfg.addon.newBuilder().addPathSegment("subtitles")
            .addPathSegment(route.type).addPathSegment(route.id + ".json").build()
        val animeSearch = route.type == "anime" ||
            route.id.substringBefore(':').lowercase(Locale.ROOT) in ElevateMediaIdentity.animePrefixes
        val response = request(url, max = 1024 * 1024, animeSearch = animeSearch)
        val list = JSONObject(response.bytes.toString(Charsets.UTF_8)).optJSONArray("subtitles")
        val entries = (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it) }
        val originals = entries.mapNotNull { row ->
            val id = row.optString("id").takeIf { it.isNotBlank() && !it.startsWith("translate_") }
                ?: return@mapNotNull null
            val tag = languageTag(row.optString("lang_code").ifBlank { row.optString("lang") })
                ?: return@mapNotNull null
            id to tag
        }.toMap()
        val rows = entries.mapIndexedNotNull { i, row ->
            val parsed = row.optString("url").toHttpUrlOrNull() ?: return@mapIndexedNotNull null
            val lang = row.optString("lang").ifBlank { row.optString("lang_code") }
            if (lang.isBlank() || lang.equals("und", true) || lang.equals("Unknown", true))
                return@mapIndexedNotNull null
            val code = languageTag(row.optString("lang_code").ifBlank { lang })
            val headers = mutableMapOf<String, String>()
            row.optJSONObject("headers")?.let { h -> h.keys().forEach { headers[it] = h.optString(it) } }
            val translation = makeRoute(cfg, parsed)
            val make = translation != null || isTranslationUrl(parsed.toString())
            val source = translation?.let { sourceLanguage(row, it, originals) }
            val baseName = if (make) lang else code?.let(::name) ?: lang
            val group = if (source == null || baseName.endsWith(" ($source)", true)) baseName
                else "$baseName ($source)"
            val label = row.optString("label").trim().takeUnless { it == "null" }.orEmpty()
            val detail = if (label.substringBefore(" • ").equals(baseName, true))
                label.substringAfter(" • ", "").trim() else label
            val suffix = safeLabel(detail).take(40).trimEnd { it.isWhitespace() || it.isHighSurrogate() } + " " + (i + 1)
            // Native sortSubs sorts by filename. Retain provider order across late batches.
            synchronized(searchLabels) {
                val rank = searchRank(parsed.toString()) ?: nextRank++
                searchLabels.put(parsed.toString(), SearchLabel(detail, rank, make))
            }
            val title = safeLabel(group)
            val subtitle = SubtitleData(if (make) manualGroup(title) else title, suffix.trim(), parsed.toString(),
                SubtitleOrigin.URL, parsed.encodedPath.toSubtitleMimeType(), headers,
                if (make) null else code ?: lang)
            if (translation != null) ElevateSubtitleRefreshRegistry.remember(
                subtitle.url, cfg.addon.toString(), row.optString("id").takeIf { it.isNotBlank() },
                lang, url.toString(), i, headers
            )
            subtitle
        }.distinctBy { it.url }
        return rows
    }

    @Suppress("DEPRECATION_ERROR")
    suspend fun search(context: Context, vm: PlayerGeneratorViewModel,
                       onRows: suspend (List<SubtitleData>) -> Unit) {
        val state = vm.state.generatorState ?: error("Missing video metadata")
        val episode = state.meta as? ResultEpisode
        if (episode != null) {
            ElevateSubMakerHook.collect(context, episode, state.response, onRows)
        } else search(context, state.response, null, state.meta as? ExtractorUri, onRows)
    }

    @Suppress("DEPRECATION_ERROR")
    suspend fun search(context: Context, response: LoadResponse?, episode: ResultEpisode?,
                       offline: ExtractorUri? = null,
                       onRows: suspend (List<SubtitleData>) -> Unit) {
        withContext(Dispatchers.IO) {
            val cfg = config(context) ?: error("Invalid SubMaker manifest URL")
            val type = episode?.tvType ?: offline?.tvType ?: response?.type
            var movie = type?.isMovieType() == true
            var ids = ElevateMediaIdentity.collect(response, episode?.data, episodeFirst = true)
            if (episode != null && response == null) {
                val saved = ElevateOfflineMedia.episodeIdentity(context, episode.parentId, episode.id)
                    ?: ElevateOfflineMedia.titleIdentity(context, episode.parentId)
                if (saved != null) ids = ids.merge(ElevateMediaIdentity.Ids(imdb = saved.imdb,
                    tmdb = saved.tmdb, mal = saved.mal, anilist = saved.anilist, kitsu = saved.kitsu,
                    original = saved.original, imdbSeason = saved.imdbSeason, imdbEpisode = saved.imdbEpisode))
            }
            if (offline?.parentId != null) {
                val saved = context.getKey<DownloadObjects.DownloadHeaderCached>(
                    DOWNLOAD_HEADER_CACHE, offline.parentId.toString())
                    ?.let { ElevateSkipRepository.identityDownloaded(it, offline, 0L) }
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
            val anime = direct != null || ElevateMediaIdentity.anime(response, episode, ids)
            val number = ep?.takeIf { it > 0 }
            val explicitImdb = ids.imdb?.let { imdb ->
                if (movie) imdb
                else if (ids.imdbSeason != null && ids.imdbEpisode != null)
                    "$imdb:${ids.imdbSeason}:${ids.imdbEpisode}"
                else if (direct == null && season != null && number != null) "$imdb:$season:$number"
                else null
            }
            val tmdb = ids.tmdb?.let { id ->
                if (movie) "tmdb:$id"
                else if (direct == null && season != null && season > 0 && number != null)
                    "tmdb:$id:$season:$number" else null
            }
            val requested = java.util.Collections.synchronizedSet(mutableSetOf<Pair<String, String>>())
            val successful = java.util.concurrent.atomic.AtomicInteger()
            val mediaType = if (movie) "movie" else "series"
            coroutineScope {
                suspend fun fetch(route: SearchRoute) {
                    if (!requested.add(route.type to route.id)) return
                    val rows = try {
                        searchRoute(cfg, route)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { return }
                    successful.incrementAndGet()
                    if (rows.isNotEmpty()) onRows(rows)
                }
                val ordinary = explicitImdb ?: tmdb
                if (ordinary != null) launch {
                    fetch(SearchRoute(mediaType, ordinary))
                }
                if (anime) launch {
                    if (movie) {
                        val animeId = ids.anilist?.let { "anilist:$it" } ?: direct
                            ?: ids.kitsu?.let { "kitsu:$it" } ?: ids.mal?.let { "mal:$it" }
                        if (animeId != null) fetch(SearchRoute("anime", animeId))
                        return@launch
                    }
                    if (number == null) return@launch
                    val provided = ElevateMediaIdentity.seasonMapping(response?.syncData, ids, season)
                    val mapped = ElevateAnimeIdResolver.verifiedEpisode(ids.imdb,
                        if (direct != null) season else ids.imdbSeason ?: season,
                        if (direct != null) number else ids.imdbEpisode ?: number,
                        direct, "SUBMAKER_SEARCH", provided, setOf("anilist"))
                    val m = mapped?.mapping
                    // Keep the existing title-local fallback when there is no general
                    // ID and the episode belongs to the first/only season.
                    val nativeAnimeId = if (ordinary == null && (season == null || season == 1))
                        ElevateEpisodeMapping.directAnimeLookup(ids)?.let { (kind, id) -> "$kind:$id" }
                    else null
                    val animeId = m?.anilist?.let { "anilist:$it" }
                        ?: m?.kitsu?.let { "kitsu:$it" } ?: m?.mal?.let { "mal:$it" }
                        ?: direct ?: nativeAnimeId
                    val local = mapped?.localEpisode ?: number.takeIf { direct != null || nativeAnimeId != null }
                    if (animeId != null && local != null) launch {
                        fetch(SearchRoute("anime", "$animeId:$local"))
                    }
                    // For a local anime episode, never pair the local number with a title-wide IMDb ID.
                    // Only derive a general route when the mapper supplied its explicit offset.
                    val mappedImdb = m?.episodeImdb
                    val mappedSeason = m?.imdbSeason
                    val offset = m?.imdbFromEpisode
                    if (ordinary == null && mappedImdb != null && mappedSeason != null &&
                        offset != null && offset > 0 && local != null) launch {
                        fetch(SearchRoute("series", "$mappedImdb:$mappedSeason:${offset + local - 1}"))
                    }
                }
            }
            check(requested.isNotEmpty()) { "No verified subtitle ID" }
            check(successful.get() > 0) { "All SubMaker searches failed" }
        }
    }
}
