package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import kotlinx.coroutines.sync.withPermit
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
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object ElevateSubtitleTranslation {
    const val CACHE_TTL_MS = 7L * 86_400_000L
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
    val engines = TranslationEngine.options(actor = false)
    fun engineFromPreference(value: String?): TranslationEngine =
        engines.firstOrNull { it.name == value } ?: TranslationEngine.Gemini
    fun engine(context: Context) = engineFromPreference(
        prefs(context).getString(ElevateFeaturePrefs.SUBTITLE_TRANSLATION_ENGINE, null))

    private fun version(engine: TranslationEngine) =
        when (engine) {
            TranslationEngine.Gemini -> SubtitleTranslation.VERSION
            TranslationEngine.GeminiAccount -> "subtitle-v5:$ANTIGRAVITY_MODEL"
            TranslationEngine.GptApi, TranslationEngine.GptAccount -> "subtitle-v5:$GPT_MODEL"
            // Old Auto files may contain mixed-engine cues. Keep manual caches.
            TranslationEngine.Auto -> "subtitle-web-v2:Auto"
            else -> "subtitle-web-v1:${engine.name}"
        }
    // Previously registered Sol translations remain readable until normal expiry.
    // New translation/cache lookups use only the current model; do not migrate old files.
    fun validConfig(config: String) = config == "subtitle-v5:gpt-6.2-sol" || engines.any { version(it) == config }

    private fun isLocalResult(context: Context, sub: SubtitleData): Boolean =
        sub.origin == SubtitleOrigin.DOWNLOADED_FILE &&
            runCatching { File(java.net.URI(sub.url)).parentFile?.canonicalFile ==
                File(context.cacheDir, "elevate-gemini-subtitles").canonicalFile }.getOrDefault(false)

    fun canTranslate(context: Context, sub: SubtitleData, player: androidx.media3.common.Player?): Boolean {
        if (!translationEnabled(context)) return false
        val selected = engine(context)
        if (selected == TranslationEngine.Gemini && apiKey(context).isEmpty() ||
            selected == TranslationEngine.GeminiAccount && !ElevateAntigravityAuth.configured(context) ||
            selected.isGpt && !ElevateGptAuth.configured(context, selected)) return false
        when (sub.mimeType.orEmpty().substringBefore(';').trim().lowercase()) {
            "application/pgs", "application/x-pgs", "application/vobsub", "application/x-vobsub",
            "application/dvbsubs" -> return false
        }
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO)
            return EmbeddedTextSession.supports(sub, player)
        if (ElevateSubtitleCacheHook.isEmbedded(sub.url))
            return ElevateSubtitleCacheHook.embeddedEnabled(context)
        if (ElevateSubtitleCacheHook.isAnissia(sub.url))
            return ElevateSubtitleCacheHook.anissiaEnabled(context)
        if (ElevateSubtitleCacheHook.isOnline(sub.url))
            return OnlineSubtitleResolver.enabled(context)
        if (ElevateSubtitleCacheHook.isLocalPack(sub.url))
            return ElevateSubtitleCacheHook.localPackEnabled(context)
        if (ElevateSubtitleCacheHook.isLocal(sub.url)) return false
        if (isLocalResult(context, sub)) return false
        return isSubtitleRequestUrl(sub.url)
    }

    private fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun digest(value: String) = digest(value.toByteArray(Charsets.UTF_8))

    private fun apiKey(context: Context) =
        prefs(context).getString(ElevateFeaturePrefs.GEMINI_API_KEY, null).orEmpty().trim()

    fun targetLanguage(context: Context): String =
        requireNotNull(translationTargetLanguage(context, subtitle = true))

    private fun targetTag(code: String) = SubtitleHelper.fromCodeToLangTagIETF(code)
        ?: SubtitleHelper.fromCodeToLangTagIETF(code.substringBefore('-'))

    private fun targetName(code: String): String =
        targetTag(code)?.let(::name) ?: code

    private suspend fun request(context: Context, engine: TranslationEngine, apiKey: String,
                                body: JSONObject, stream: SubtitleTranslation.Stream) {
        val encoded = body.toString()
        val request = if (engine == TranslationEngine.GeminiAccount)
            ElevateAntigravityAuth.generationRequest(context, body, true)
        else Request.Builder().url(
            GEMINI_ENDPOINT.removeSuffix(":generateContent") + ":streamGenerateContent?alt=sse")
            .header("x-goog-api-key", apiKey)
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .post(encoded.toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { continuation ->
            val timing = TranslationPerformance(engine, "subtitle", true, encoded.length).also { it.performanceId = stream.performanceId }
            val call = geminiClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    timing.log(if (continuation.isActive) "network-failure" else "cancelled")
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    var outcome = "failed"
                    var stoppedAfterTail = false
                    try {
                        response.use {
                            timing.headers()
                            if (!it.isSuccessful) {
                                outcome = "http-${it.code}"
                                throw IOException("http-${it.code}")
                            }
                            stream.headersReceived = true
                            val source = (it.body ?: error("Empty subtitle response")).source()
                            var remaining = MAX_BYTES.toLong()
                            val event = StringBuilder()
                            fun flush() {
                                if (event.isNotEmpty()) {
                                    val data = event.toString()
                                    try {
                                        timing.sseEvent { stream.event(data, timing) }
                                        if (continuation.isActive) stoppedAfterTail = stream.finishUnexpectedTail()
                                    } catch (e: Exception) {
                                        stream.logInvalidEvent(data)
                                        throw e
                                    }
                                }
                                event.setLength(0)
                            }
                            while (true) {
                                val line = timing.sseRead {
                                    if (source.exhausted()) null else {
                                        if (!continuation.isActive) throw IOException("Cancelled")
                                        source.readUtf8LineStrict(remaining)
                                    }
                                } ?: break
                                remaining -= line.toByteArray().size + 1L
                                check(remaining >= 0) { "Subtitle response exceeds limit" }
                                if (line.isEmpty()) {
                                    flush()
                                    if (stoppedAfterTail) {
                                        call.cancel()
                                        break
                                    }
                                } else if (line.startsWith("data:")) {
                                    if (event.isNotEmpty()) event.append('\n')
                                    event.append(line.substring(5).removePrefix(" "))
                                }
                            }
                            if (!stoppedAfterTail) {
                                flush()
                                timing.eof()
                            }
                        }
                        outcome = if (!continuation.isActive) "cancelled"
                            else if (stoppedAfterTail) "trailing-output-stopped"
                            else if (stream.limited) "limited" else "received"
                        if (stoppedAfterTail) stream.logRawResponse(outcome) else stream.logRawResponse()
                        if (continuation.isActive) continuation.resume(Unit)
                    } catch (e: Exception) {
                        stream.logRawResponse()
                        if (!continuation.isActive) outcome = "cancelled"
                        else if (outcome == "failed") outcome = "stream-failure"
                        if (continuation.isActive) continuation.resumeWithException(e)
                    } finally {
                        timing.log(outcome)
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

    internal fun readSourceText(context: Context, bytes: ByteArray, embeddedSource: Boolean): String {
        // Matroska text is UTF-8; do not apply the user's external-file encoding override.
        if (embeddedSource) return checkedText(bytes)
        ElevateSami.convert(bytes)?.let { return it.toString(Charsets.UTF_8) }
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
    private val ttmlRoot = Regex("""(?s)^(?:<\?xml\b[^?]*\?>\s*|<!--.*?-->\s*)*<(?:[\w.-]+:)?tt(?=\s|/?>)""")
    internal fun subtitleMime(bytes: ByteArray): String {
        val prefix = bytes.copyOfRange(0, minOf(bytes.size, 2048))
        val head = when {
            prefix.size >= 2 && prefix[0] == 0xff.toByte() && prefix[1] == 0xfe.toByte() ->
                prefix.toString(Charsets.UTF_16LE)
            prefix.size >= 2 && prefix[0] == 0xfe.toByte() && prefix[1] == 0xff.toByte() ->
                prefix.toString(Charsets.UTF_16BE)
            else -> prefix.toString(Charsets.UTF_8)
        }
        if (ttmlRoot.containsMatchIn(head.trimStart('\uFEFF', ' ', '\r', '\n', '\t'))) return "application/ttml+xml"
        val trimmed = prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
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
                          sourceReferer: String? = null,
                          previewEnabled: () -> Boolean = { false },
                          preview: (String) -> Unit = {}): SubtitleData = withContext(Dispatchers.IO) {
        val engine = selectedEngine
        val geminiKey = if (engine == TranslationEngine.Gemini) apiKey(context) else ""
        check((engine != TranslationEngine.Gemini || geminiKey.isNotBlank()) &&
            (engine != TranslationEngine.GeminiAccount || ElevateAntigravityAuth.configured(context)) &&
            (!engine.isGpt || ElevateGptAuth.configured(context, engine)) && lang == targetLanguage(context))
        val config = version(engine)
        val sourceLang = SubtitleLanguageNormalizer.languageTag(sub) ?: "und"
        val bytes = sourceBytes?.takeIf { it.size <= MAX_BYTES }
            ?: ElevateSubtitleLoader.readBytes(sub.getFixedUrl(), sub.headers, MAX_BYTES, sourceReferer)
        val original = withContext(Dispatchers.Default) { readSourceText(context, bytes, embeddedSource) }
        val reference = when (engine) {
            TranslationEngine.Gemini, TranslationEngine.GeminiAccount, TranslationEngine.GptApi, TranslationEngine.GptAccount -> promptContext
            TranslationEngine.Papago, TranslationEngine.Auto -> sourceLang
            else -> ""
        }
        val key = digest(config + "|" + digest(original) + "|" + lang + "|" + digest(reference))
        withTranslationKey(key) { gate ->
            val dir = File(context.cacheDir, "elevate-gemini-subtitles").apply { mkdirs() }
            val path = File(dir, key + ".srt")
            val marker = File(dir, path.name + ".complete")
            val engineLabel = if (engine.isGpt) "GPT" else if (engine == TranslationEngine.GeminiAccount) "Gemini" else engine.name
            val legacySuffix = "$engineLabel · ${name(sourceLang)}"
            fun remember(track: SubtitleData): SubtitleData {
                if (media != null) runCatching {
                    ElevateSubtitleCacheHook.bindTranslation(context, media, track, config)
                }
                return track
            }
            // Concurrent aliases share one fresh result, even for a forced request.
            val hasComplete = path.isFile && marker.isFile
            // Never relabel an existing translation on cache hits or retranslation.
            val suffix = if (hasComplete) ElevateSubtitleCacheHook.translationSuffix(context, path.name)
                ?: runCatching { marker.takeIf { it.length() in 1L..1024L }?.readText()
                    ?.takeIf { it.startsWith("$engineLabel · ") } }.getOrNull() ?: legacySuffix
                else if (ElevateFeaturePrefs.enabled(context, ElevateFeature.SUBTITLE_LANGUAGE_NAMES))
                    "$engineLabel · ${SubtitleHelper.fromTagToLanguageName(sourceLang, getCurrentLocale(context).replace('_', '-')) ?: name(sourceLang)}"
                else legacySuffix
            if (hasComplete && (!retranslate || gate.published) &&
                System.currentTimeMillis() - marker.lastModified() < ElevateSubtitleTranslation.CACHE_TTL_MS) {
                path.setLastModified(System.currentTimeMillis())
                return@withTranslationKey remember(fileTrack(path, lang, suffix))
            }
            // Keep the last complete file and marker readable until atomic replacement.
            val translated = if (engine.isLlm) {
                val parallelism = if (engine.isGpt) GPT_HTTP_PARALLELISM else GEMINI_HTTP_PARALLELISM
                val httpGate = if (engine.isGpt) gptHttpGate else geminiHttpGate
                SubtitleTranslation.translate(original, lang, promptContext,
                    sourceLang, previewEnabled, preview, engine, parallelism) { payload, stream ->
                    val queued = System.nanoTime()
                    httpGate.withPermit {
                        val event = if (engine.isGpt) "GPT_SUB_HTTP" else "GEMINI_SUB_HTTP"
                        android.util.Log.i("ElevateTransPerf", "event=$event id=${stream.performanceId} engine=$engine " +
                            "parallelism=$parallelism inFlight=${parallelism - httpGate.availablePermits} " +
                            "waitMs=${(System.nanoTime() - queued) / 1_000_000L}")
                        if (engine.isGpt) ElevateGptTranslation.subtitle(context, engine, payload, stream)
                        else request(context, engine, geminiKey, payload, stream)
                    }
                }
            } else {
                val translator = ElevateTranslation(context, engine)
                try {
                    SubtitleTranslation.translateBatched(original, lang, sourceLang, engine, translator,
                        previewEnabled, preview)
                } finally { translator.stop() }
            }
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
                marker.writeText(suffix)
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
