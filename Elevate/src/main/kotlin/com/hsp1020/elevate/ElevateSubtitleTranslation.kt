package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.SubtitleHelper
import kotlinx.coroutines.sync.withPermit
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object ElevateSubtitleTranslation {
    private const val MAX_BYTES = 4 * 1024 * 1024
    // Waiters recheck the file under the same key. Keep the mutex until
    // the last waiter leaves, including cancellation before acquiring it.
    private class Gate(val mutex: Mutex = Mutex(), var users: Int = 0, var published: Boolean = false)
    private val translationGates = mutableMapOf<String, Gate>()
    private suspend fun <T> withTranslationKey(key: String, action: suspend (Gate) -> T): T {
        val gate = synchronized(translationGates) {
            translationGates.getOrPut(key) { Gate() }.also { it.users++ }
        }
        try {
            return gate.mutex.withLock { action(gate) }
        } finally {
            synchronized(translationGates) {
                if (--gate.users == 0) translationGates.remove(key)
            }
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    fun translationEnabled(context: Context) =
        ElevateFeaturePrefs.enabled(context, ElevateFeature.SUBTITLE_TRANSLATION)
    val engines = listOf(TranslationEngine.Google, TranslationEngine.Papago, TranslationEngine.Gemini)
    fun engineFromPreference(value: String?): TranslationEngine =
        engines.firstOrNull { it.name == value } ?: TranslationEngine.Gemini
    fun engine(context: Context) = engineFromPreference(
        prefs(context).getString(ElevateFeaturePrefs.SUBTITLE_TRANSLATION_ENGINE, null))

    private fun version(engine: TranslationEngine) =
        if (engine == TranslationEngine.Gemini) GeminiSubtitles.VERSION else "subtitle-web-v1:${engine.name}"
    fun validConfig(config: String) = engines.any { version(it) == config }

    private fun isLocalResult(context: Context, sub: SubtitleData): Boolean =
        sub.origin == SubtitleOrigin.DOWNLOADED_FILE &&
            runCatching { File(java.net.URI(sub.url)).parentFile?.canonicalFile ==
                File(context.cacheDir, "elevate-gemini-subtitles").canonicalFile }.getOrDefault(false)

    fun canTranslate(context: Context, sub: SubtitleData, player: androidx.media3.common.Player?): Boolean {
        fun decision(allowed: Boolean, reason: String): Boolean {
            SubtitleSwitchDiagnostics.changed("ELIGIBILITY", SubtitleSwitchDiagnostics.key(sub.url),
                SubtitleSwitchDiagnostics.sub(sub) + " allowed=$allowed reason=$reason")
            return allowed
        }
        if (!translationEnabled(context)) return decision(false, "TRANSLATION_DISABLED")
        if (engine(context) == TranslationEngine.Gemini && apiKey(context).isEmpty())
            return decision(false, "MISSING_GEMINI_KEY")
        when (sub.mimeType.orEmpty().substringBefore(';').trim().lowercase()) {
            "application/pgs", "application/x-pgs", "application/vobsub", "application/x-vobsub",
            "application/dvbsubs" -> return decision(false, "BITMAP_SUBTITLE")
        }
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO)
            return decision(EmbeddedTextSession.supports(sub, player), "EMBEDDED_TRACK_ID_OR_CODEC")
        if (ElevateSubtitleCacheHook.isEmbedded(sub.url))
            return decision(ElevateSubtitleCacheHook.embeddedEnabled(context), "EMBEDDED_CACHE")
        if (ElevateSubtitleCacheHook.isLocal(sub.url)) return decision(false, "LOCAL_ALIAS")
        if (isLocalResult(context, sub)) return decision(false, "LOCAL_RESULT")
        return decision(isSubtitleRequestUrl(sub.url), "URI_SCHEME")
    }

    private fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun digest(value: String) = digest(value.toByteArray(Charsets.UTF_8))

    private fun apiKey(context: Context) =
        prefs(context).getString(ElevateFeaturePrefs.SUBTITLE_GEMINI_API_KEY, null).orEmpty().trim()

    fun targetLanguage(context: Context): String {
        val appTag = getCurrentLocale(context)
        val code = SubtitleHelper.fromCodeToLangTagIETF(appTag) ?: appTag.substringBefore('-')
        val locale = Locale.Builder().setLanguageTag(code.trim().replace('_', '-')).build()
        require(locale.language.isNotBlank() && locale.language != "und")
        return locale.toLanguageTag()
    }

    private val geminiClient by lazy {
        okhttp3.OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            // Match the existing long subtitle request timeouts. Do not replay a paid POST.
            .retryOnConnectionFailure(false)
            .readTimeout(480, TimeUnit.SECONDS).callTimeout(600, TimeUnit.SECONDS).build()
    }

    private fun targetTag(code: String) = SubtitleHelper.fromCodeToLangTagIETF(code)
        ?: SubtitleHelper.fromCodeToLangTagIETF(code.substringBefore('-'))

    private fun targetName(code: String): String =
        targetTag(code)?.let(::name) ?: code

    private suspend fun request(apiKey: String, body: JSONObject, stream: GeminiSubtitles.Stream) {
        val builder = Request.Builder().url(
            GEMINI_ENDPOINT.removeSuffix(":generateContent") + ":streamGenerateContent?alt=sse")
            .header("x-goog-api-key", apiKey)
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        return suspendCancellableCoroutine { continuation ->
            val call = geminiClient.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) {
                                SubtitleSwitchDiagnostics.log("GEMINI_HTTP_ERROR", "id=${stream.trace} code=${it.code}")
                                throw IOException("http-${it.code}")
                            }
                            stream.headersReceived = true
                            val source = (it.body ?: error("Empty subtitle response")).source()
                            var remaining = MAX_BYTES.toLong()
                            val event = StringBuilder()
                            fun flush() {
                                if (event.isNotEmpty()) stream.event(event.toString())
                                event.setLength(0)
                            }
                            while (!source.exhausted()) {
                                if (!continuation.isActive) throw IOException("Cancelled")
                                val line = source.readUtf8LineStrict(remaining)
                                remaining -= line.toByteArray().size + 1L
                                check(remaining >= 0) { "Subtitle response exceeds limit" }
                                if (line.isEmpty()) flush()
                                else if (line.startsWith("data:")) {
                                    if (event.isNotEmpty()) event.append('\n')
                                    event.append(line.substring(5).removePrefix(" "))
                                }
                            }
                            flush()
                        }
                        if (continuation.isActive) continuation.resume(Unit)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    private fun checkedText(bytes: ByteArray): String {
        val text = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', '\r', '\n', ' ', '\t')
        check(text.isNotBlank() &&
            !text.startsWith("<html", true) && !text.startsWith("<!doctype", true)) { "Invalid subtitle response" }
        check(text.contains("-->") || text.contains("[Events]", true)) { "No text subtitle cues" }
        return text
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

    private fun name(lang: String) = SubtitleHelper.fromTagToEnglishLanguageName(lang) ?: lang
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
        subtitleMime(file), emptyMap(), targetTag(lang) ?: lang
    )

    suspend fun translate(context: Context, sub: SubtitleData, lang: String,
                          protectedUrls: Set<String> = emptySet(), media: Pair<String, Int>? = null,
                          sourceBytes: ByteArray? = null, embeddedSource: Boolean = false,
                          promptContext: String = "", retranslate: Boolean = false,
                          selectedEngine: TranslationEngine = engine(context),
                          previewEnabled: () -> Boolean = { false },
                          preview: (String) -> Unit = {}): SubtitleData = withContext(Dispatchers.IO) {
        val engine = selectedEngine
        SubtitleSwitchDiagnostics.log("TRANSLATE_ENGINE", SubtitleSwitchDiagnostics.sub(sub) + " target=$lang engine=$engine")
        val geminiKey = if (engine == TranslationEngine.Gemini) apiKey(context) else ""
        check((engine != TranslationEngine.Gemini || geminiKey.isNotBlank()) && lang == targetLanguage(context))
        val config = version(engine)
        val sourceLang = sub.getIETF_tag() ?: "und"
        val bytes = sourceBytes?.takeIf { it.size <= MAX_BYTES }
            ?: ElevateSubtitleRefreshRegistry.readBytes(sub.getFixedUrl(), sub.headers, MAX_BYTES)
        val original = withContext(Dispatchers.Default) { readSourceText(context, bytes, embeddedSource) }
        val sourceId = SubtitleSwitchDiagnostics.key(sub.url)
        val reference = when (engine) {
            TranslationEngine.Gemini -> promptContext
            TranslationEngine.Papago -> sourceLang
            else -> ""
        }
        val key = digest(config + "|" + digest(original) + "|" + lang + "|" + digest(reference))
        withTranslationKey(key) { gate ->
            val dir = File(context.cacheDir, "elevate-gemini-subtitles").apply { mkdirs() }
            val path = File(dir, key + ".srt")
            val marker = File(dir, path.name + ".complete")
            val suffix = engine.name + " · " + name(sourceLang)
            fun remember(track: SubtitleData): SubtitleData {
                if (media != null) runCatching {
                    ElevateSubtitleCacheHook.bindTranslation(context, media, track, config)
                }
                return track
            }
            val localId = SubtitleSwitchDiagnostics.key(Uri.fromFile(path).toString())
            val aliasId = SubtitleSwitchDiagnostics.key(ElevateSubtitleCacheHook.aliasForUrl(Uri.fromFile(path).toString()))
            SubtitleSwitchDiagnostics.log("TR_LINK", "source=$sourceId local=$localId alias=$aliasId media=$media sourceLang=$sourceLang target=$lang")
            // Concurrent aliases share one fresh result, even for a forced request.
            val hasComplete = path.isFile && marker.isFile
            if (hasComplete && (!retranslate || gate.published) &&
                System.currentTimeMillis() - marker.lastModified() < 7L * 86_400_000L) {
                path.setLastModified(System.currentTimeMillis())
                SubtitleSwitchDiagnostics.log("TRANSLATE_CACHE", "id=${SubtitleSwitchDiagnostics.key(sub.url)} complete=true")
                return@withTranslationKey remember(fileTrack(path, lang, suffix))
            }
            // Keep the last complete file and marker readable until atomic replacement.
            val translated = if (engine == TranslationEngine.Gemini) {
                GeminiSubtitles.translate(original, lang, sourceId, promptContext,
                    sourceLang, previewEnabled, preview) { payload, stream ->
                    geminiHttpGate.withPermit { request(geminiKey, payload, stream) }
                }
            } else {
                val translator = ElevateTranslation(context, engine)
                try {
                    GeminiSubtitles.translateBatched(original, lang, sourceLang, engine, translator,
                        sourceId, previewEnabled, preview)
                } finally { translator.stop() }
            }
            SubtitleSwitchDiagnostics.log(
                if (engine == TranslationEngine.Gemini) {
                    if (translated.complete) "SSE_TRANSLATION_COMPLETE" else "SSE_TRANSLATION_PARTIAL"
                } else if (translated.complete) "TRANSLATION_COMPLETE" else "TRANSLATION_PARTIAL",
                "source=$sourceId engine=$engine translated=${translated.translated} total=${translated.total}")
            check(translated.complete || !retranslate || !hasComplete) { "Incomplete retranslation" }
            val output = translated.text.toByteArray(Charsets.UTF_8)
            // Partial output is playable in the current episode, but must never
            // replace a completed file or enter its persistent download index.
            val outputPath = if (translated.complete) path else File(dir, "$key-partial.srt")
            check(output.size <= MAX_BYTES)
            ensureActive()
            val file = withContext(Dispatchers.IO) {
                val tmp = File.createTempFile("subtitle-", ".tmp", dir)
                try {
                    tmp.writeBytes(output)
                    ensureActive()
                    check(tmp.renameTo(outputPath)) { "Unable to store subtitle" }
                    outputPath
                } finally { tmp.delete() }
            }
            val track = fileTrack(file, lang, if (translated.complete) suffix else "$suffix · Partial")
            if (translated.complete) {
                marker.writeText("1")
                gate.published = true
            }
            synchronized(translationGates) {
                // Never remove files registered with the current video.
                val protected = protectedUrls + track.url
                val files = dir.listFiles()?.filter { it.extension == "srt" }
                    ?.sortedByDescending { it.lastModified() }.orEmpty()
                var total = files.sumOf { it.length() }
                var count = files.size
                for (candidate in files.asReversed()) {
                    if (count <= 32 && total <= 32L * 1024L * 1024L) break
                    if (candidate.nameWithoutExtension.removeSuffix("-partial") in translationGates ||
                        Uri.fromFile(candidate).toString() in protected ||
                        ElevateSubtitleCacheHook.isProtectedAlias(candidate.name, protected)) continue
                    val size = candidate.length()
                    if (candidate.delete()) {
                        File(dir, candidate.name + ".complete").delete()
                        ElevateSubtitleCacheHook.forgetTranslation(context, candidate.name)
                        total -= size
                        count--
                    }
                }
            }
            if (translated.complete) remember(track) else track
        }
    }

    suspend fun completedBytes(context: Context, sub: SubtitleData): ByteArray = withContext(Dispatchers.IO) {
        val local = isLocalResult(context, sub)
        val file = if (local) File(java.net.URI(sub.url)) else null
        if (file != null && file.isFile && File(file.parentFile, file.name + ".complete").isFile) {
            val bytes = file.readBytes()
            checkedText(bytes)
            return@withContext bytes
        }
        error("Translation is not complete")
    }
}
