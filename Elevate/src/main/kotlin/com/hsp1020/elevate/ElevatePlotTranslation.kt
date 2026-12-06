package com.hsp1020.elevate

import android.content.Context
import android.os.Build
import android.text.TextUtils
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import java.util.Locale

/** Only active consumers share work; no background prefetch or separate persistent cache. */
internal class ElevatePlotTranslation(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(6)
    private val flights = mutableMapOf<Pair<String, String>, Flight>()
    private class Flight(val task: Deferred<String?>, var consumers: Int = 0)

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

    suspend fun translate(source: String, target: String): String? {
        if (source.isBlank()) return null
        val key = source to target
        val flight = synchronized(flights) {
            (flights[key] ?: Flight(scope.async(start = CoroutineStart.LAZY) {
                gate.withPermit { resolve(source, target) }
            }).also { flights[key] = it }).also { it.consumers++ }
        }
        return try {
            flight.task.start()
            flight.task.await()
        } finally {
            synchronized(flights) {
                if (--flight.consumers == 0 && flights[key] === flight) {
                    flights.remove(key)
                    flight.task.cancel()
                }
            }
        }
    }

    private suspend fun resolve(source: String, target: String): String? {
        return try {
            // Preserve paragraph breaks; send text rather than markup to the translator.
            val plain = if ('<' in source || '&' in source)
                source.replace("\n", "<br>").html().toString().trim() else source.trim()
            if (plain.isBlank()) return null
            val key = "$target\u0000$source"
            val cached = ElevateMetadataDiskCache.read("plot_translation", key)?.body
                ?.takeIf { it.isNotBlank() }
            val result = cached ?: if (detectedLanguage(plain)?.let { sameLanguage(it, target) } == true) {
                plain
            } else {
                val chunks = ArrayList<String>()
                var start = 0
                while (start < plain.length) {
                    var end = minOf(start + 1500, plain.length)
                    if (end < plain.length) {
                        val split = plain.lastIndexOfAny(charArrayOf(' ', '\n', '\t'), end - 1)
                        if (split > start + 750) end = split + 1
                        if (plain[end - 1].isHighSurrogate()) end--
                    }
                    chunks.add(plain.substring(start, end))
                    start = end
                }
                val translated = ArrayList<String>(chunks.size)
                for (chunk in chunks) {
                    val response = app.get("https://translate.googleapis.com/translate_a/single",
                        params = mapOf("client" to "gtx", "sl" to "auto", "tl" to target,
                            "dt" to "t", "q" to chunk), timeout = 12L)
                    if (response.code !in 200..299) return null
                    val json = JSONArray(response.text)
                    val detected = json.optString(2)
                    if (sameLanguage(detected, target)) {
                        translated.add(chunk)
                    } else {
                        val rows = json.optJSONArray(0) ?: return null
                        val value = buildString {
                            for (i in 0 until rows.length()) {
                                val row = rows.optJSONArray(i) ?: continue
                                if (!row.isNull(0)) append(row.optString(0))
                            }
                        }
                        if (value.isBlank() || value.trim() == chunk.trim()) return null
                        translated.add(value)
                    }
                }
                if (chunks.size == 1) translated.first() else translated.joinToString(" ")
            }
            if (cached == null)
                ElevateMetadataDiskCache.write("plot_translation", key, result, 30L * 24 * 60 * 60 * 1000)
            if (result == plain) null else TextUtils.htmlEncode(result).replace("\n", "<br>")
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { null }
    }
}
