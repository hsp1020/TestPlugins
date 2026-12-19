package com.hsp1020.elevate

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal class AccountHttpFailure(val status: Int) : IOException("HTTP $status")

internal fun Response.accountJson(maxBytes: Long = 2L * 1024 * 1024): JSONObject {
    if (!isSuccessful) throw AccountHttpFailure(code)
    val source = body?.source() ?: error("Empty response")
    val out = okio.Buffer()
    while (true) {
        val count = source.read(out, 8192)
        if (count == -1L) break
        check(out.size <= maxBytes) { "Response too large" }
    }
    return JSONObject(out.readUtf8())
}

/** Account-only, read-only limit labels. Never infer a missing usage window. */
internal object ElevateAccountQuota {
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    }
    private fun percent(value: Double): Int? =
        value.takeIf { it.isFinite() && it in 0.0..100.0 }?.roundToInt()

    private fun label(fiveHours: Int?, weekly: Int?): String =
        if (fiveHours == null && weekly == null) "Limit unavailable"
        else "5-hour limit ${fiveHours?.let { "$it%" } ?: "—"} / Weekly limit ${weekly?.let { "$it%" } ?: "—"}"

    internal fun gptLabel(data: JSONObject): String {
        val rate = data.optJSONObject("rate_limit") ?: return "Limit unavailable"
        val windows = listOfNotNull(rate.optJSONObject("primary_window"), rate.optJSONObject("secondary_window"))
        fun remaining(seconds: Long): Int? = windows.firstOrNull {
            it.optLong("limit_window_seconds") == seconds
        }?.let { percent(100.0 - it.optDouble("used_percent", Double.NaN)) }
        return label(remaining(18_000), remaining(604_800))
    }

    internal fun antigravityLabel(data: JSONObject): String {
        val groups = data.optJSONObject("quotaSummary")?.optJSONArray("groups") ?: return "Limit unavailable"
        var fiveHours: Int? = null
        var weekly: Int? = null
        for (i in 0 until groups.length()) {
            val buckets = groups.optJSONObject(i)?.optJSONArray("buckets") ?: continue
            for (j in 0 until buckets.length()) {
                val bucket = buckets.optJSONObject(j) ?: continue
                val remaining = percent(bucket.optDouble("remainingFraction", Double.NaN) * 100.0)
                when (bucket.optString("bucketId")) {
                    "gemini-5h" -> fiveHours = remaining
                    "gemini-weekly" -> weekly = remaining
                }
            }
        }
        return label(fiveHours, weekly)
    }

    suspend fun status(context: Context, engine: TranslationEngine): String = withContext(Dispatchers.IO) {
        try {
            when (engine) {
                TranslationEngine.GptAccount -> {
                    val token = ElevateGptAuth.bearer(context, engine)
                    // The official usage endpoint can reject Sign in with ChatGPT tokens.
                    // Do not retry, change scopes, or interpret rejection as a translation error.
                    val request = Request.Builder().url("https://chatgpt.com/backend-api/wham/usage")
                        .header("Authorization", "Bearer $token")
                        .cacheControl(CacheControl.Builder().noCache().noStore().build()).build()
                    http.newCall(request).execute().use { gptLabel(it.accountJson()) }
                }
                TranslationEngine.GeminiAccount -> antigravityLabel(ElevateAntigravityAuth.quota(context))
                else -> "Limit unavailable"
            }
        } catch (e: CancellationException) { throw e }
          catch (e: AccountHttpFailure) { "Limit HTTP ${e.status}" }
          catch (e: ElevateGptAuth.AuthFailure) { "Limit HTTP ${e.status}" }
          catch (_: Exception) { "Limit unavailable" }
    }
}
