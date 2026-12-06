package com.hsp1020.elevate

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale

/** Only active consumers share work; no background prefetch or separate persistent cache. */
internal class ElevatePlotTranslation(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(6)
    private val flights = mutableMapOf<Pair<String, String>, Flight>()
    private class Flight(val task: Deferred<Map<String, String>>, var consumers: Int = 0)

    fun stop() = scope.cancel()

    fun targetLanguage(): String? {
        val locale = Locale.forLanguageTag(tmdbAppLocale(context).replace('_', '-'))
        val language = locale.language.takeIf { it.isNotBlank() && it != "und" } ?: return null
        return if (language == "zh") {
            if (locale.script == "Hant" || locale.country in setOf("TW", "HK", "MO")) "zh-TW"
            else "zh-CN"
        } else language
    }

    private fun sameLanguage(source: String, target: String): Boolean {
        val a = Locale.forLanguageTag(source.replace('_', '-'))
        val b = Locale.forLanguageTag(target)
        if (a.language.isBlank() || a.language != b.language) return false
        if (a.language != "zh") return true
        // A generic Chinese language prediction cannot distinguish the two scripts.
        val variant = when {
            a.script == "Hant" || a.country in setOf("TW", "HK", "MO") -> "zh-TW"
            a.script == "Hans" || a.country in setOf("CN", "SG") -> "zh-CN"
            else -> return false
        }
        return variant == target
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

    suspend fun translateMany(sources: Collection<String>, target: String): Map<String, String> {
        val keys = sources.filter(String::isNotBlank).distinct().map { it to target }
        if (keys.isEmpty()) return emptyMap()
        val acquired = synchronized(flights) {
            val missing = keys.filterNot(flights::containsKey)
            if (missing.isNotEmpty()) {
                val flight = Flight(scope.async(start = CoroutineStart.LAZY) {
                    gate.withPermit { resolve(missing.map { it.first }, target) }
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

    private data class Chunk(val source: String, val text: String)

    private suspend fun request(chunks: List<Chunk>, target: String, attempt: Int): List<String?> {
        val started = SystemClock.elapsedRealtime()
        var status = "ERROR"
        var received = 0
        Log.i("ElevatePlotTrace", "phase=REQUEST target=$target attempt=$attempt chunks=${chunks.size}")
        return try {
            val texts = JSONArray(chunks.map { TextUtils.htmlEncode(it.text).replace("\n", "<br>") })
            val payload = JSONArray().put(JSONArray().put(texts).put("auto").put(target)).put("wt_lib")
            val response = app.post("https://translate-pa.googleapis.com/v1/translateHtml",
                headers = mapOf("X-Goog-API-Key" to "AIzaSyATBXajvzQLTDHEQbcpq0Ihe0vWDHmO520"),
                requestBody = payload.toString().toRequestBody("application/json+protobuf".toMediaType()),
                timeout = 12L)
            status = "HTTP_${response.code}"
            if (response.code !in 200..299) return emptyList()
            status = "INVALID_RESPONSE"
            val json = JSONArray(response.text)
            val translations = json.optJSONArray(0) ?: return emptyList()
            val detected = json.optJSONArray(1)
            received = translations.length()
            if (received != chunks.size) {
                status = "COUNT_MISMATCH"
                return emptyList()
            }
            chunks.mapIndexed { index, chunk ->
                val value = translations.opt(index) as? String
                if (value.isNullOrBlank()) null
                else if (detected?.optString(index)?.let { sameLanguage(it, target) } == true) chunk.text
                else if ('<' in value || '&' in value) value.html().toString()
                else value
            }.also { values ->
                received = values.count { !it.isNullOrBlank() }
                status = if (received == chunks.size) "OK" else "PARTIAL"
            }
        } catch (cancelled: CancellationException) {
            status = "CANCELLED"
            throw cancelled
        } catch (error: Exception) {
            status = error.javaClass.simpleName
            emptyList()
        } finally {
            Log.i("ElevatePlotTrace", "phase=RESPONSE target=$target attempt=$attempt" +
                " chunks=${chunks.size} received=$received status=$status" +
                " elapsedMs=${SystemClock.elapsedRealtime() - started}")
        }
    }

    private suspend fun resolve(sources: List<String>, target: String): Map<String, String> {
        val results = mutableMapOf<String, String>()
        val plainTexts = mutableMapOf<String, String>()
        val chunks = ArrayList<Chunk>()
        var cacheHits = 0
        var sameLanguageCount = 0
        var cacheWrites = 0
        fun key(source: String) = "translateHtml\u0000$target\u0000$source"
        suspend fun publish(source: String, plain: String, value: String, cached: Boolean) {
            if (value.isBlank()) return
            if (!cached) {
                ElevateMetadataDiskCache.write("plot_translation", key(source), value, 30L * 24 * 60 * 60 * 1000)
                cacheWrites++
            }
            if (value.trim() != plain.trim())
                results[source] = TextUtils.htmlEncode(value).replace("\n", "<br>")
        }
        for (source in sources) {
            val plain = if ('<' in source || '&' in source)
                source.replace("\n", "<br>").html().toString().trim() else source.trim()
            if (plain.isBlank()) continue
            val cached = ElevateMetadataDiskCache.read("plot_translation", key(source))?.body
                ?.takeIf { it.isNotBlank() }
            if (cached != null) {
                cacheHits++
                publish(source, plain, cached, true)
                continue
            }
            if (plain.length >= 32 && detectedLanguage(plain)?.let { sameLanguage(it, target) } == true) {
                sameLanguageCount++
                publish(source, plain, plain, false)
                continue
            }
            plainTexts[source] = plain
            var start = 0
            while (start < plain.length) {
                var end = minOf(start + 1500, plain.length)
                if (end < plain.length) {
                    val split = plain.lastIndexOfAny(charArrayOf(' ', '\n', '\t'), end - 1)
                    if (split > start + 750) end = split + 1
                    if (plain[end - 1].isHighSurrogate()) end--
                }
                chunks.add(Chunk(source, plain.substring(start, end)))
                start = end
            }
        }
        Log.i("ElevatePlotTrace", "phase=CACHE target=$target sources=${sources.size}" +
            " hits=$cacheHits localLanguage=$sameLanguageCount pendingSources=${plainTexts.size}" +
            " chunks=${chunks.size}")
        val translated = mutableMapOf<String, MutableList<String>>()
        val failed = mutableSetOf<String>()
        var offset = 0
        while (offset < chunks.size) {
            var end = offset
            var length = 0
            while (end < chunks.size && end - offset < 20 &&
                length + chunks[end].text.length <= 6000) {
                length += chunks[end].text.length
                end++
            }
            val batch = chunks.subList(offset, end)
            val first = request(batch, target, 1)
            val values = MutableList(batch.size) { first.getOrNull(it) }
            val retry = values.indices.filter { values[it].isNullOrBlank() }
            if (retry.isNotEmpty()) {
                // Retry only unresolved chunks once; keep successful chunks in source order.
                delay(350L)
                val recovered = request(retry.map { batch[it] }, target, 2)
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
        for ((source, values) in translated) {
            if (source !in failed) publish(source, plainTexts.getValue(source), values.joinToString(" "), false)
        }
        Log.i("ElevatePlotTrace", "phase=RESOLVE target=$target sources=${sources.size}" +
            " changed=${results.size} failed=${failed.size} cacheWriteAttempts=$cacheWrites")
        return results
    }
}
