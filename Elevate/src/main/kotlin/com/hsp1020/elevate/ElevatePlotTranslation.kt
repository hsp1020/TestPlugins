package com.hsp1020.elevate

import android.content.Context
import android.icu.util.ULocale
import android.os.Build
import android.text.TextUtils
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale

internal enum class PlotTranslationEngine {
    Auto, Google, Papago;

    companion object {
        fun fromPreference(value: String?): PlotTranslationEngine =
            entries.firstOrNull { it.name == value } ?: Auto
    }
}

/** Only active consumers share work; no background prefetch or separate persistent cache. */
internal class ElevatePlotTranslation(private val context: Context, private val engine: PlotTranslationEngine) {
    private val eastAsian = setOf("ko", "ja", "zh")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(6)
    // One shared HTTP limit for both engines, including fallback requests.
    private val httpGate = Semaphore(6)
    private val flights = mutableMapOf<Triple<String, String, PlotTranslationEngine>, Flight>()
    private class Flight(val task: Deferred<Map<String, String>>, var consumers: Int = 0)

    fun stop() = scope.cancel()

    fun targetLanguage(): String? {
        val locale = Locale.forLanguageTag(tmdbAppLocale(context).replace('_', '-'))
        val language = locale.language.takeIf { it.isNotBlank() && it != "und" } ?: return null
        return if (language == "zh") {
            // Keep the original app script before TMDB's language-region normalization.
            val appLocale = Locale.forLanguageTag(getCurrentLocale(context).replace('_', '-'))
            chineseTarget(appLocale)
        } else language
    }

    private fun chineseTarget(locale: Locale): String? =
        when (ULocale.addLikelySubtags(ULocale.forLocale(locale)).script) {
            "Hant" -> "zh-TW"
            "Hans" -> "zh-CN"
            else -> null
        }

    private fun sameLanguage(source: String, target: String): Boolean {
        val a = Locale.forLanguageTag(source.replace('_', '-'))
        val b = Locale.forLanguageTag(target)
        if (a.language.isBlank() || a.language != b.language) return false
        if (a.language != "zh") return true
        // Do not infer the script of text reported only as generic Chinese.
        if (a.script.isBlank() && a.country.isBlank()) return false
        return chineseTarget(a) == target
    }

    private fun detectedLanguage(text: String): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        return try {
            val classifier = context.getSystemService(TextClassificationManager::class.java)
                ?.textClassifier ?: return null
            val result = classifier.detectLanguage(TextLanguage.Request.Builder(text).build())
            if (result.localeHypothesisCount == 0) return null
            val locale = result.getLocale(0)
            locale.toLanguageTag().takeIf { result.getConfidenceScore(locale) >= 0.85f }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { null }
    }

    // Contextual link markers must never reach Papago, including Auto fallback.
    suspend fun prefersGoogleDescription(text: String, target: String): Boolean =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            engine == PlotTranslationEngine.Google || (engine == PlotTranslationEngine.Auto &&
                !(detectedLanguage(text)?.let { Locale.forLanguageTag(it).language } in eastAsian &&
                    Locale.forLanguageTag(target).language in eastAsian))
        }

    suspend fun translateMany(sources: Collection<String>, target: String,
        googleOnly: Boolean = false): Map<String, String> {
        val mode = if (googleOnly) PlotTranslationEngine.Google else engine
        val keys = sources.filter(String::isNotBlank).distinct().map { Triple(it, target, mode) }
        if (keys.isEmpty()) return emptyMap()
        val acquired = synchronized(flights) {
            val missing = keys.filterNot(flights::containsKey)
            if (missing.isNotEmpty()) {
                val flight = Flight(scope.async(start = CoroutineStart.LAZY) {
                    gate.withPermit { resolve(missing.map { it.first }, target, mode) }
                })
                missing.forEach { flights[it] = flight }
            }
            keys.map { key -> key to checkNotNull(flights[key]) }.also { pairs ->
                pairs.map { it.second }.distinct().forEach { it.consumers++ }
            }
        }
        val active = acquired.map { it.second }.distinct()
        return try {
            active.forEach { it.task.start() }
            val results = active.associateWith { it.task.await() }
            acquired.mapNotNull { (key, flight) ->
                results[flight]?.get(key.first)?.let { key.first to it }
            }.toMap()
        } finally {
            synchronized(flights) {
                active.forEach { flight ->
                    if (--flight.consumers == 0) {
                        flights.entries.removeAll { it.value === flight }
                        flight.task.cancel()
                    }
                }
            }
        }
    }

    private data class Chunk(val source: String, val text: String, val language: String?)
    private val separator = "\n\n\n\n\n"

    private fun translationKey(source: String, target: String, papago: Boolean): String {
        val engine = if (papago) "papago" else "translateHtml"
        return "$engine\u0000$target\u0000$source"
    }

    private fun batchLanguage(detected: String?): String? {
        val locale = Locale.forLanguageTag(detected ?: return null)
        return when (locale.language) {
            "", "und" -> null
            "zh" -> if (locale.script.isBlank() && locale.country.isBlank()) null else chineseTarget(locale)
            else -> locale.language
        }
    }

    private fun batchSafe(text: String): Boolean =
        '\r' !in text && separator !in text && !text.startsWith('\n') && !text.endsWith('\n')

    private fun plainText(source: String): String =
        if ('<' in source || '&' in source)
            source.replace("\n", "<br>").html().toString().trim() else source.trim()

    private fun appendChunks(chunks: MutableList<Chunk>, source: String, plain: String, language: String?) {
        var start = 0
        while (start < plain.length) {
            var end = minOf(start + 1500, plain.length)
            if (end < plain.length) {
                val split = plain.lastIndexOfAny(charArrayOf(' ', '\n', '\t'), end - 1)
                if (split > start + 750) end = split + 1
                if (plain[end - 1].isHighSurrogate()) end--
            }
            chunks.add(Chunk(source, plain.substring(start, end), language))
            start = end
        }
    }

    private fun batchEnd(chunks: List<Chunk>, offset: Int, papago: Boolean): Int {
        var end = offset
        var length = 0
        val language = chunks[offset].language
        if (papago && language != null && !batchSafe(chunks[offset].text)) return offset + 1
        while (end < chunks.size && end - offset < 20) {
            val chunk = chunks[end]
            val extra = if (papago && end > offset) separator.length else 0
            if (length + chunk.text.length + extra > 6000 ||
                (papago && language != null && !batchSafe(chunk.text))) break
            length += chunk.text.length + extra
            end++
        }
        return end
    }

    private suspend fun requestGoogle(chunks: List<Chunk>, target: String): List<String?> = httpGate.withPermit {
        try {
            val texts = JSONArray(chunks.map { TextUtils.htmlEncode(it.text).replace("\n", "<br>") })
            val payload = JSONArray().put(JSONArray().put(texts).put("auto").put(target)).put("wt_lib")
            val response = app.post("https://translate-pa.googleapis.com/v1/translateHtml",
                headers = mapOf("X-Goog-API-Key" to "AIzaSyATBXajvzQLTDHEQbcpq0Ihe0vWDHmO520"),
                requestBody = payload.toString().toRequestBody("application/json+protobuf".toMediaType()),
                timeout = 12L)
            if (response.code !in 200..299) return@withPermit emptyList()
            val json = JSONArray(response.text)
            val translations = json.optJSONArray(0) ?: return@withPermit emptyList()
            val detected = json.optJSONArray(1)
            if (translations.length() != chunks.size) return@withPermit emptyList()
            chunks.mapIndexed { index, chunk ->
                val value = translations.opt(index) as? String
                if (value.isNullOrBlank()) null
                else if (detected?.optString(index)?.let { sameLanguage(it, target) } == true) chunk.text
                else if ('<' in value || '&' in value) value.html().toString()
                else value
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { emptyList() }
    }

    private data class PapagoReply(val text: String, val source: String)

    private suspend fun papagoRequest(text: String, target: String): PapagoReply? =
        httpGate.withPermit {
            try {
                val body = FormBody.Builder()
                    .add("source", "auto").add("target", target).add("text", text)
                    .add("dict", "false").add("useGlossary", "false").add("honorific", "false")
                    .build()
                val response = app.post("https://papago.naver.com/api/text/translation",
                    headers = mapOf("Origin" to "https://papago.naver.com",
                        "Referer" to "https://papago.naver.com/",
                        "Accept" to "application/json, text/plain, */*",
                        "User-Agent" to "Mozilla/5.0"),
                    requestBody = body, timeout = 12L)
                if (response.code !in 200..299) return@withPermit null
                val json = JSONObject(response.text)
                val value = (json.opt("translatedText") as? String)?.takeIf { it.isNotBlank() }
                    ?: return@withPermit null
                val source = json.optString("srcLangType").takeIf { it.isNotBlank() }
                    ?: return@withPermit null
                if (!sameLanguage(json.optString("tarLangType"), target)) return@withPermit null
                PapagoReply(value, source)
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (_: Exception) { null }
        }

    private suspend fun papagoSingles(chunks: List<Chunk>, target: String): List<String?> =
        coroutineScope {
            chunks.map { chunk ->
                async {
                    papagoRequest(chunk.text, target)?.let {
                        if (sameLanguage(it.source, target)) chunk.text else it.text
                    }
                }
            }.map { it.await() }
        }

    private suspend fun requestPapago(chunks: List<Chunk>, target: String): List<String?> {
        val language = chunks.firstOrNull()?.language
        if (chunks.size < 2 || language == null || chunks.any { !batchSafe(it.text) })
            return papagoSingles(chunks, target)
        val reply = papagoRequest(chunks.joinToString(separator) { it.text }, target)
            ?: return emptyList()
        // Papago AUTO detects one language for the whole request. Never trust a mismatched batch.
        val parts = reply.text.split(separator)
        if (!sameLanguage(reply.source, language) ||
            parts.size != chunks.size || parts.any { it.isBlank() } ||
            Regex("\n{5,}").findAll(reply.text).any { it.value.length != separator.length })
            return papagoSingles(chunks, target)
        // An unchanged foreign-language item may have been skipped by the batch engine.
        val unchanged = parts.indices.filter {
            parts[it].trim() == chunks[it].text.trim() && !sameLanguage(language, target)
        }
        if (unchanged.isEmpty()) return parts
        val recovered = papagoSingles(unchanged.map { chunks[it] }, target)
        val values = parts.map<String, String?> { it }.toMutableList()
        unchanged.forEachIndexed { index, original -> values[original] = recovered[index] }
        return values
    }

    private suspend fun request(chunks: List<Chunk>, target: String, papago: Boolean): List<String?> =
        if (papago) requestPapago(chunks, target) else requestGoogle(chunks, target)

    private suspend fun translateChunks(chunks: List<Chunk>, target: String, papago: Boolean,
        retrySameEngine: Boolean): Map<String, String> {
        if (chunks.isEmpty()) return emptyMap()
        val translated = mutableMapOf<String, MutableList<String>>()
        val failed = mutableSetOf<String>()
        val groups = if (papago) chunks.groupBy { it.language }.values else listOf(chunks)
        for (group in groups) {
            var offset = 0
            while (offset < group.size) {
                val end = batchEnd(group, offset, papago)
                val batch = group.subList(offset, end)
                val first = request(batch, target, papago)
                val values = MutableList(batch.size) { first.getOrNull(it) }
                val retry = values.indices.filter { values[it].isNullOrBlank() }
                if (retrySameEngine && retry.isNotEmpty()) {
                    // Retry only unresolved chunks once; keep successful chunks in source order.
                    delay(350L)
                    val recovered = request(retry.map { batch[it] }, target, papago)
                    retry.forEachIndexed { index, original ->
                        values[original] = recovered.getOrNull(index)
                    }
                }
                batch.forEachIndexed { index, chunk ->
                    val value = values.getOrNull(index)
                    if (value.isNullOrBlank()) failed.add(chunk.source)
                    else translated.getOrPut(chunk.source) { ArrayList() }.add(value)
                }
                offset = end
            }
        }
        return translated.filterKeys { it !in failed }.mapValues { it.value.joinToString(" ") }
    }

    private suspend fun translateEngines(googleChunks: List<Chunk>, papagoChunks: List<Chunk>,
        target: String, retrySameEngine: Boolean): Map<String, String> = when {
        googleChunks.isEmpty() -> translateChunks(papagoChunks, target, true, retrySameEngine)
        papagoChunks.isEmpty() -> translateChunks(googleChunks, target, false, retrySameEngine)
        else -> coroutineScope {
            val google = async { translateChunks(googleChunks, target, false, retrySameEngine) }
            val papago = async { translateChunks(papagoChunks, target, true, retrySameEngine) }
            google.await() + papago.await()
        }
    }

    private data class Pending(val plain: String, val papago: Boolean)

    private suspend fun resolve(sources: List<String>, target: String, mode: PlotTranslationEngine): Map<String, String> {
        val results = mutableMapOf<String, String>()
        val pending = mutableMapOf<String, Pending>()
        val googleChunks = ArrayList<Chunk>()
        val papagoChunks = ArrayList<Chunk>()
        val auto = mode == PlotTranslationEngine.Auto
        val targetBase = Locale.forLanguageTag(target).language
        suspend fun publish(source: String, plain: String, value: String, cached: Boolean, key: String) {
            if (value.isBlank()) return
            if (!cached)
                ElevateMetadataDiskCache.write("plot_translation", key, value, 30L * 24 * 60 * 60 * 1000)
            if (value.trim() != plain.trim())
                results[source] = TextUtils.htmlEncode(value).replace("\n", "<br>")
        }
        for (source in sources) {
            val plain = plainText(source)
            if (plain.isBlank()) continue
            // Auto selects the actual text language, not the work's original language.
            var detected = if (auto) detectedLanguage(plain) else null
            val language = detected?.let { Locale.forLanguageTag(it).language }
            val papago = mode == PlotTranslationEngine.Papago ||
                (auto && language in eastAsian && targetBase in eastAsian)
            val key = translationKey(source, target, papago)
            val cached = ElevateMetadataDiskCache.read("plot_translation", key)?.body
                ?.takeIf { it.isNotBlank() }
            if (cached != null) {
                publish(source, plain, cached, true, key)
                continue
            }
            if (!auto && (papago || plain.length >= 32)) detected = detectedLanguage(plain)
            if (plain.length >= 32 && detected?.let { sameLanguage(it, target) } == true) {
                publish(source, plain, plain, false, key)
                continue
            }
            pending[source] = Pending(plain, papago)
            appendChunks(if (papago) papagoChunks else googleChunks, source, plain,
                if (papago || auto) batchLanguage(detected) else null)
        }
        val translated = translateEngines(googleChunks, papagoChunks, target, !auto && engine != PlotTranslationEngine.Auto)
        for ((source, value) in translated) {
            val item = pending.remove(source) ?: continue
            publish(source, item.plain, value, false, translationKey(source, target, item.papago))
        }
        if (auto && pending.isNotEmpty()) {
            // Replace the same-engine retry with one alternate-engine attempt for failed sources.
            // Use only the alternate engine's cache key; never overwrite the preferred engine's cache.
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val (source, item) = iterator.next()
                val key = translationKey(source, target, !item.papago)
                val cached = ElevateMetadataDiskCache.read("plot_translation", key)?.body
                    ?.takeIf { it.isNotBlank() }
                if (cached != null) {
                    publish(source, item.plain, cached, true, key)
                    iterator.remove()
                }
            }
            if (pending.isNotEmpty()) {
                val recovered = translateEngines(
                    papagoChunks.filter { it.source in pending },
                    googleChunks.filter { it.source in pending }, target, false)
                for ((source, value) in recovered) {
                    val item = pending.getValue(source)
                    publish(source, item.plain, value, false, translationKey(source, target, !item.papago))
                }
            }
        }
        return results
    }
}
