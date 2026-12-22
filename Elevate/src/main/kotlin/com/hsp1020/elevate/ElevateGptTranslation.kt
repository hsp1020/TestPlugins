package com.hsp1020.elevate

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val GPT_MODEL = "gpt-6-luna"
internal const val GPT_HTTP_PARALLELISM = 20
internal val gptHttpGate = Semaphore(GPT_HTTP_PARALLELISM)

/** Both GPT authentication modes share the same Responses API and JSON translation prompts. */
internal object ElevateGptTranslation {
    internal class HttpFailure(val status: Int, val code: String = "-", val param: String = "-",
                               val requestId: String = "-", val shape: String = "-",
                               val inputLimit: Boolean = false) : IOException("GPT HTTP $status")
    private class StreamFailure(val event: String, val code: String, val param: String,
                                val inputLimit: Boolean = false) :
        IOException("GPT response failed")
    private const val TAG = "ElevateGPT"
    // Keep HTTP/auth failure diagnostics free of response messages, prompts and credentials.
    private fun safeField(value: String?) = value?.takeIf {
        it.matches(Regex("[A-Za-z0-9_.:/-]{1,128}"))
    } ?: "-"
    private fun httpFailure(response: Response, summary: Boolean): HttpFailure {
        val body = runCatching { JSONObject(response.peekBody(8192L).string()) }.getOrNull()
        val error = body?.optJSONObject("error")
        val shape = when {
            error != null -> "error-object"
            body?.has("detail") == true -> "detail"
            body?.has("error") == true -> "error-other"
            body != null -> "json-other"
            else -> "non-json-or-empty"
        }
        return HttpFailure(response.code, safeField(error?.optString("code")), safeField(error?.optString("param")),
            safeField(response.header("x-request-id")), shape,
            summary && (response.code == 413 || (response.code == 400 || response.code == 422) &&
                isSummaryInputLimit(error?.optString("code"), error?.optString("message"))))
    }

    private fun reportFailure(engine: TranslationEngine, purpose: String, stage: String, failure: Exception) {
        val details = when (failure) {
            is HttpFailure -> " http=${failure.status} code=${failure.code} param=${failure.param} requestId=${failure.requestId} shape=${failure.shape}"
            is ElevateGptAuth.AuthFailure -> " http=${failure.status} code=${safeField(failure.code)}"
            is StreamFailure -> " event=${failure.event} code=${failure.code} param=${failure.param}"
            else -> ""
        }
        Log.w(TAG, "GPT_FAILURE engine=$engine purpose=$purpose stage=$stage error=${failure.javaClass.simpleName}$details")
    }
    private const val MAX_BYTES = 4L * 1024 * 1024
    private val client by lazy {
        OkHttpClient.Builder().dispatcher(okhttp3.Dispatcher().apply {
            maxRequestsPerHost = GPT_HTTP_PARALLELISM
        }).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .readTimeout(480, TimeUnit.SECONDS).callTimeout(600, TimeUnit.SECONDS).build()
    }

    private val metadataClient by lazy { client.newBuilder().callTimeout(30, TimeUnit.SECONDS).build() }

    internal fun payload(prompt: JSONObject, engine: TranslationEngine, metadata: Boolean,
                         summary: Boolean = false): JSONObject {
        require(engine.isGpt)
        fun parts(message: JSONObject): String {
            val entries = message.getJSONArray("parts")
            return (0 until entries.length()).joinToString("\n\n") { entries.getJSONObject(it).getString("text") }
        }
        val instructions = parts(prompt.getJSONObject("systemInstruction")) +
            if (metadata && !summary) "\nReturn a JSON object with a single key items containing the array of {id,text} translations." else ""
        val contents = prompt.getJSONArray("contents")
        val input = JSONArray()
        val prefix = when {
            summary -> ""
            metadata -> "Translate the following JSON:\n"
            else -> prompt.optString("subtitleInputPrefix", "Translate the following JSON:") + "\n"
        }
        for (i in 0 until contents.length()) input.put(JSONObject()
            .put("role", "user").put("content", prefix + parts(contents.getJSONObject(i))))
        val result = JSONObject().put("model", GPT_MODEL)
            .put("instructions", instructions).put("input", input)
            .put("store", false).put("stream", true)
            .put("reasoning", JSONObject().put("effort", "none"))
        // Both subtitle and metadata requests use a root object around ID/text rows.
        if (!summary) result.put("text", JSONObject().put("format", JSONObject().put("type", "json_object")))
        // ChatGPT plan usage rejects max_output_tokens; only the key route permits it.
        if (engine == TranslationEngine.GptApi) result.put("max_output_tokens",
            prompt.getJSONObject("generationConfig").getInt("maxOutputTokens"))
        return result
    }

    /** Parse only the model's one text content stream, never tool/reasoning text. */
    internal class Events(private val delta: (String) -> Unit) {
        var completed = false
            private set
        var limited = false
            private set
        private var channel: Pair<Int, Int>? = null

        fun accept(data: String, timing: TranslationPerformance? = null) {
            if (data == "[DONE]") return
            val event = JSONObject(data)
            when (event.optString("type")) {
                "response.output_text.delta" -> {
                    check(!completed && !limited)
                    val key = event.optInt("output_index") to event.optInt("content_index")
                    check(channel == null || channel == key) { "Unexpected GPT output channel" }
                    channel = key
                    val text = event.getString("delta")
                    timing?.text(text.length)
                    delta(text)
                }
                "response.completed" -> {
                    check(!completed && !limited)
                    check(event.optJSONObject("response")?.optString("status") == "completed")
                    timing?.terminal()
                    timing?.gptUsage(event.optJSONObject("response")?.optJSONObject("usage"))
                    completed = true
                }
                "response.incomplete" -> {
                    check(!completed && !limited)
                    check(event.optJSONObject("response")?.optJSONObject("incomplete_details")
                        ?.optString("reason") == "max_output_tokens") { "GPT response incomplete" }
                    timing?.terminal()
                    timing?.gptUsage(event.optJSONObject("response")?.optJSONObject("usage"))
                    limited = true
                }
                "response.failed", "response.output_text.refusal", "response.refusal.delta", "error" -> {
                    timing?.terminal()
                    timing?.gptUsage(event.optJSONObject("response")?.optJSONObject("usage"))
                    val error = event.optJSONObject("response")?.optJSONObject("error")
                        ?: event.optJSONObject("error") ?: event
                    throw StreamFailure(event.getString("type"),
                        safeField(error.optString("code")), safeField(error.optString("param")),
                        isSummaryInputLimit(error.optString("code"), error.optString("message")))
                }
            }
        }

        fun verify() { check(completed || limited) { "GPT stream ended without completion" } }
    }

    private suspend fun request(context: Context, engine: TranslationEngine, prompt: JSONObject,
                                metadata: Boolean, purpose: String, performanceId: String? = null,
                                subtitleStream: SubtitleTranslation.Stream? = null,
                                summary: Boolean = false,
                                delta: (String) -> Unit): Boolean {
        Log.i(TAG, "GPT_START engine=$engine purpose=$purpose model=$GPT_MODEL")
        val bearer = try {
            ElevateGptAuth.bearer(context, engine)
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) {
              reportFailure(engine, purpose, "auth", e)
              throw e
          }
        Log.i(TAG, "GPT_AUTH_READY engine=$engine purpose=$purpose")
        val body = payload(prompt, engine, metadata, summary).toString()
        val request = Request.Builder().url("https://api.openai.com/v1/responses")
            .header("Authorization", "Bearer $bearer")
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .post(body.toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { continuation ->
            val timing = TranslationPerformance(engine, purpose, true, body.length).also { it.performanceId = performanceId }
            val call = (if (metadata && !summary) metadataClient else client).newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    timing.log(if (continuation.isActive) "network-failure" else "cancelled")
                    if (continuation.isActive) {
                        reportFailure(engine, purpose, "network", e)
                        continuation.resumeWithException(e)
                    }
                }
                override fun onResponse(call: Call, response: Response) {
                    var outcome = "failed"
                    var stoppedAfterTail = false
                    try {
                        val events = Events(delta)
                        response.use {
                            timing.headers()
                            if (!it.isSuccessful) throw httpFailure(it, summary)
                            Log.i(TAG, "GPT_HTTP engine=$engine purpose=$purpose http=${it.code} requestId=${safeField(it.header("x-request-id"))}")
                            val source = it.body?.source() ?: error("Empty GPT response")
                            var remaining = MAX_BYTES
                            val event = StringBuilder()
                            fun flush() {
                                if (event.isNotEmpty()) {
                                    timing.sseEvent { events.accept(event.toString(), timing) }
                                    if (continuation.isActive && !events.completed && !events.limited) {
                                        stoppedAfterTail = subtitleStream?.finishUnexpectedTail() == true
                                    }
                                }
                                event.setLength(0)
                            }
                            while (true) {
                                val line = timing.sseRead {
                                    if (source.exhausted()) null else {
                                        check(continuation.isActive)
                                        source.readUtf8LineStrict(remaining)
                                    }
                                } ?: break
                                remaining -= line.toByteArray().size + 1L
                                check(remaining >= 0) { "GPT response exceeds limit" }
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
                            if (!stoppedAfterTail) events.verify()
                        }
                        outcome = if (!continuation.isActive) "cancelled"
                            else if (stoppedAfterTail) "trailing-output-stopped"
                            else if (events.limited) "limited" else "complete"
                        if (continuation.isActive) {
                            Log.i(TAG, "GPT_STREAM_END engine=$engine purpose=$purpose limited=${events.limited} outcome=$outcome")
                            continuation.resume(events.limited)
                        }
                    } catch (e: Exception) {
                        outcome = if (!continuation.isActive) "cancelled" else if (e is HttpFailure) "http-${e.status}" else "stream-failure"
                        if (continuation.isActive) {
                            reportFailure(engine, purpose, if (e is HttpFailure) "http" else "stream", e)
                            continuation.resumeWithException(e)
                        }
                    } finally {
                        timing.log(outcome)
                        // Run on the response reader thread after the final delta, even on failure.
                        // Metadata never supplies a subtitle trace.
                        subtitleStream?.logRawResponse(outcome)
                    }
                }
            })
        }
    }

    suspend fun metadata(context: Context, engine: TranslationEngine, prompt: JSONObject, purpose: String): JSONArray {
        val raw = StringBuilder()
        check(!request(context, engine, prompt, true, purpose) { raw.append(it) }) { "Incomplete GPT metadata" }
        return try {
            JSONObject(raw.toString()).getJSONArray("items")
        } catch (e: Exception) {
            reportFailure(engine, purpose, "metadata-json", e)
            throw e
        }
    }

    suspend fun summary(context: Context, engine: TranslationEngine, prompt: JSONObject): String? {
        val raw = StringBuilder()
        val limited = try {
            request(context, engine, prompt, true, "summary", summary = true) { raw.append(it) }
        } catch (failure: HttpFailure) {
            if (failure.inputLimit) throw SummaryInputLimitException()
            throw failure
        } catch (failure: StreamFailure) {
            if (failure.inputLimit) throw SummaryInputLimitException()
            throw failure
        }
        return if (limited) null else raw.toString().trim().takeIf { it.isNotEmpty() }
    }

    suspend fun subtitle(context: Context, engine: TranslationEngine, prompt: JSONObject, stream: SubtitleTranslation.Stream) {
        // Do not mark headersReceived on a failed/aborted GPT response.
        // A validated terminal event or intentional stop after a closed root
        // with unexpected trailing output authorizes local cue validation.
        val limited = request(context, engine, prompt, false, "subtitle", stream.performanceId,
            subtitleStream = stream, delta = stream::textDelta)
        try { stream.gptFinish(limited) }
        catch (e: Exception) {
            reportFailure(engine, "subtitle", "cue-json", e)
            throw e
        }
    }
}
