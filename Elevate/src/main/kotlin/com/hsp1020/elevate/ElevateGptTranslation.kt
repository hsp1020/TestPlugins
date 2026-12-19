package com.hsp1020.elevate

import android.content.Context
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
internal val gptHttpGate = Semaphore(3)

/** Both GPT authentication modes share the same Responses API and JSON translation prompts. */
internal object ElevateGptTranslation {
    internal class HttpFailure(val status: Int) : IOException("GPT HTTP $status")
    private const val MAX_BYTES = 4L * 1024 * 1024
    private val client by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .readTimeout(480, TimeUnit.SECONDS).callTimeout(600, TimeUnit.SECONDS).build()
    }

    private val metadataClient by lazy { client.newBuilder().callTimeout(30, TimeUnit.SECONDS).build() }

    internal fun payload(prompt: JSONObject, engine: TranslationEngine, metadata: Boolean): JSONObject {
        require(engine.isGpt)
        fun parts(message: JSONObject): String {
            val entries = message.getJSONArray("parts")
            return (0 until entries.length()).joinToString("\n\n") { entries.getJSONObject(it).getString("text") }
        }
        val instructions = parts(prompt.getJSONObject("systemInstruction")) +
            if (metadata) "\nReturn a JSON object with a single key items containing the array of {id,text} translations." else ""
        val contents = prompt.getJSONArray("contents")
        val input = JSONArray()
        for (i in 0 until contents.length()) input.put(JSONObject()
            .put("role", "user").put("content", parts(contents.getJSONObject(i))))
        val result = JSONObject().put("model", GPT_MODEL)
            .put("instructions", instructions).put("input", input)
            .put("store", false).put("stream", true)
            .put("reasoning", JSONObject().put("effort", "none"))
            // Subtitle map has dynamic keys; metadata shares the same JSON mode
            // with a root object around the existing ID/text array.
            .put("text", JSONObject().put("format", JSONObject().put("type", "json_object")))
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

        fun accept(data: String) {
            if (data == "[DONE]") return
            val event = JSONObject(data)
            when (event.optString("type")) {
                "response.output_text.delta" -> {
                    check(!completed && !limited)
                    val key = event.optInt("output_index") to event.optInt("content_index")
                    check(channel == null || channel == key) { "Unexpected GPT output channel" }
                    channel = key
                    delta(event.getString("delta"))
                }
                "response.completed" -> {
                    check(!completed && !limited)
                    check(event.optJSONObject("response")?.optString("status") == "completed")
                    completed = true
                }
                "response.incomplete" -> {
                    check(!completed && !limited)
                    check(event.optJSONObject("response")?.optJSONObject("incomplete_details")
                        ?.optString("reason") == "max_output_tokens") { "GPT response incomplete" }
                    limited = true
                }
                "response.failed", "response.output_text.refusal", "response.refusal.delta", "error" ->
                    error("GPT response failed")
            }
        }

        fun verify() { check(completed || limited) { "GPT stream ended without completion" } }
    }

    private suspend fun request(context: Context, engine: TranslationEngine, prompt: JSONObject,
                                metadata: Boolean, delta: (String) -> Unit): Boolean {
        val bearer = ElevateGptAuth.bearer(context, engine)
        val body = payload(prompt, engine, metadata)
        val request = Request.Builder().url("https://api.openai.com/v1/responses")
            .header("Authorization", "Bearer $bearer")
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return suspendCancellableCoroutine { continuation ->
            val call = (if (metadata) metadataClient else client).newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val events = Events(delta)
                        response.use {
                            if (!it.isSuccessful) throw HttpFailure(it.code)
                            val source = it.body?.source() ?: error("Empty GPT response")
                            var remaining = MAX_BYTES
                            val event = StringBuilder()
                            fun flush() {
                                if (event.isNotEmpty()) events.accept(event.toString())
                                event.setLength(0)
                            }
                            while (!source.exhausted()) {
                                check(continuation.isActive)
                                val line = source.readUtf8LineStrict(remaining)
                                remaining -= line.toByteArray().size + 1L
                                check(remaining >= 0) { "GPT response exceeds limit" }
                                if (line.isEmpty()) flush()
                                else if (line.startsWith("data:")) {
                                    if (event.isNotEmpty()) event.append('\n')
                                    event.append(line.substring(5).removePrefix(" "))
                                }
                            }
                            flush()
                            events.verify()
                        }
                        if (continuation.isActive) continuation.resume(events.limited)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    suspend fun metadata(context: Context, engine: TranslationEngine, prompt: JSONObject): JSONArray {
        val raw = StringBuilder()
        check(!request(context, engine, prompt, true) { raw.append(it) }) { "Incomplete GPT metadata" }
        return JSONObject(raw.toString()).getJSONArray("items")
    }

    suspend fun subtitle(context: Context, engine: TranslationEngine, prompt: JSONObject, stream: SubtitleTranslation.Stream) {
        // Do not mark headersReceived on a failed/aborted GPT response. Only a
        // validated terminal event may authorize reuse/repair of complete rows.
        val limited = request(context, engine, prompt, false, stream::textDelta)
        stream.gptFinish(limited)
    }
}
