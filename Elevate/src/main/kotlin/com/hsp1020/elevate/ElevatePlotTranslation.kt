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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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

    // TEMP diagnostic: one active range per translator lifetime; probes never publish or write results.
    private val titleAuditClaimed = java.util.concurrent.atomic.AtomicBoolean(false)
    internal data class TitleAudit(val episode: Int, val source: String, val cached: String?)

    suspend fun captureTitleAudit(titles: List<Pair<Int, String>>, target: String): List<TitleAudit> =
        withContext(Dispatchers.IO) {
            val candidates = titles.filter { (_, name) -> name.isNotBlank() && name.length <= 1500 }
                .distinctBy { it.second }.take(20)
            if (candidates.isEmpty() || !titleAuditClaimed.compareAndSet(false, true))
                return@withContext emptyList()
            val captured = ArrayList<TitleAudit>()
            var length = 0
            for ((episode, source) in candidates) {
                if (length + source.length > 6000) break
                length += source.length
                val cached = ElevateMetadataDiskCache.read("plot_translation", translationKey(source, target))
                    ?.body?.takeIf { it.isNotBlank() }
                captured.add(TitleAudit(episode, source, cached))
                MetaTrace.log("PLOT_TITLE_CACHE",
                    "ep=$episode key=" + source.hashCode() + " target=$target hit=" + (cached != null) +
                        " sourceChars=" + source.length + " cacheChars=" + (cached?.length ?: 0) +
                        " source=" + JSONArray().put(source) + " cached=" + JSONArray().put(cached ?: org.json.JSONObject.NULL))
            }
            captured
        }

    suspend fun diagnoseTitles(audit: List<TitleAudit>, target: String, normal: Map<String, String>) {
        if (audit.isEmpty()) return
        withContext(Dispatchers.IO) {
            for (row in audit) {
                val value = normal[row.source]?.html()?.toString() ?: row.source
                MetaTrace.log("PLOT_TITLE_NORMAL",
                    "ep=" + row.episode + " key=" + row.source.hashCode() +
                        " chars=" + value.length + " text=" + JSONArray().put(value))
            }
            val rows = audit.filter { it.cached != null }
            if (rows.isEmpty()) {
                MetaTrace.log("PLOT_TITLE_AUDIT", "event=NO_EXISTING_CACHE")
                return@withContext
            }
            val chunks = rows.map { Chunk(it.source, plainText(it.source)) }
            gate.withPermit {
                val batch = request(chunks, target, "BATCH")
                // Compare individual requests for the most shortened cached titles.
                val singles = rows.indices.sortedBy { i ->
                    rows[i].cached!!.length.toDouble() / rows[i].source.length
                }.take(3)
                for (i in singles) {
                    val single = request(listOf(chunks[i]), target, "SINGLE").firstOrNull()
                    val b = batch.getOrNull(i)
                    MetaTrace.log("PLOT_TITLE_COMPARE",
                        "ep=" + rows[i].episode + " key=" + rows[i].source.hashCode() +
                            " cacheChars=" + rows[i].cached!!.length + " batchChars=" + (b?.length ?: 0) +
                            " singleChars=" + (single?.length ?: 0) +
                            " batchEqualsCache=" + (b == rows[i].cached) +
                            " singleEqualsBatch=" + (single != null && single == b))
                }
            }
            MetaTrace.log("PLOT_TITLE_AUDIT", "event=COMPLETE count=" + rows.size)
        }
    }

    private fun translationKey(source: String, target: String) = "translateHtml\u0000$target\u0000$source"

    private fun plainText(source: String): String =
        if ('<' in source || '&' in source)
            source.replace("\n", "<br>").html().toString().trim() else source.trim()

    private suspend fun request(chunks: List<Chunk>, target: String, audit: String? = null): List<String?> {
        return try {
            val texts = JSONArray(chunks.map { TextUtils.htmlEncode(it.text).replace("\n", "<br>") })
            val payload = JSONArray().put(JSONArray().put(texts).put("auto").put(target)).put("wt_lib")
            if (audit != null) chunks.forEachIndexed { i, chunk ->
                MetaTrace.log("PLOT_TITLE_REQUEST",
                    "mode=$audit key=" + chunk.source.hashCode() + " index=$i target=$target" +
                        " chars=" + chunk.text.length + " text=" + JSONArray().put(texts.optString(i)))
            }
            val response = app.post("https://translate-pa.googleapis.com/v1/translateHtml",
                headers = mapOf("X-Goog-API-Key" to "AIzaSyATBXajvzQLTDHEQbcpq0Ihe0vWDHmO520"),
                requestBody = payload.toString().toRequestBody("application/json+protobuf".toMediaType()),
                timeout = 12L)
            if (audit != null) MetaTrace.log("PLOT_TITLE_HTTP",
                "mode=$audit code=" + response.code + " chars=" + response.text.length + " requested=" + chunks.size)
            if (response.code !in 200..299) return emptyList()
            val json = JSONArray(response.text)
            val translations = json.optJSONArray(0) ?: return emptyList()
            val detected = json.optJSONArray(1)
            if (audit != null) MetaTrace.log("PLOT_TITLE_SHAPE",
                "mode=$audit requested=" + chunks.size + " received=" + translations.length())
            if (translations.length() != chunks.size) return emptyList()
            chunks.mapIndexed { index, chunk ->
                val value = translations.opt(index) as? String
                val parsed = if (value.isNullOrBlank()) null
                else if (detected?.optString(index)?.let { sameLanguage(it, target) } == true) chunk.text
                else if ('<' in value || '&' in value) value.html().toString()
                else value
                if (audit != null) MetaTrace.log("PLOT_TITLE_RESPONSE",
                    "mode=$audit key=" + chunk.source.hashCode() + " index=$index" +
                        " detected=" + detected?.optString(index) + " rawChars=" + (value?.length ?: 0) +
                        " parsedChars=" + (parsed?.length ?: 0) + " raw=" + JSONArray().put(value ?: org.json.JSONObject.NULL) +
                        " parsed=" + JSONArray().put(parsed ?: org.json.JSONObject.NULL))
                parsed
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (error: Exception) {
              if (audit != null) MetaTrace.log("PLOT_TITLE_HTTP", "mode=$audit error=" + error.javaClass.simpleName)
              emptyList()
          }
    }

    private suspend fun resolve(sources: List<String>, target: String): Map<String, String> {
        val results = mutableMapOf<String, String>()
        val plainTexts = mutableMapOf<String, String>()
        val chunks = ArrayList<Chunk>()
        fun key(source: String) = translationKey(source, target)
        suspend fun publish(source: String, plain: String, value: String, cached: Boolean) {
            if (value.isBlank()) return
            if (!cached)
                ElevateMetadataDiskCache.write("plot_translation", key(source), value, 30L * 24 * 60 * 60 * 1000)
            if (value.trim() != plain.trim())
                results[source] = TextUtils.htmlEncode(value).replace("\n", "<br>")
        }
        for (source in sources) {
            val plain = plainText(source)
            if (plain.isBlank()) continue
            val cached = ElevateMetadataDiskCache.read("plot_translation", key(source))?.body
                ?.takeIf { it.isNotBlank() }
            if (cached != null) {
                publish(source, plain, cached, true)
                continue
            }
            if (plain.length >= 32 && detectedLanguage(plain)?.let { sameLanguage(it, target) } == true) {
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
            val first = request(batch, target)
            val values = MutableList(batch.size) { first.getOrNull(it) }
            val retry = values.indices.filter { values[it].isNullOrBlank() }
            if (retry.isNotEmpty()) {
                // Retry only unresolved chunks once; keep successful chunks in source order.
                delay(350L)
                val recovered = request(retry.map { batch[it] }, target)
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
        return results
    }
}
