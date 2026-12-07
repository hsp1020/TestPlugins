package com.hsp1020.elevate

import android.os.SystemClock
import android.util.Log
import com.lagradost.cloudstream3.app
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.Request
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicLong

/** Temporary read-only AniList network diagnostics; never log query bodies or credentials. */
internal object ElevateAniListAudit {
    private const val TAG = "ElevateAniListAudit"
    private val sequence = AtomicLong()
    private val literalId = Regex("""\b(?:Media|Staff|Character)\s*\(\s*id\s*:\s*(\d+)""")
    private val defaultId = Regex("""\b(?:id|animeId)\s*:\s*Int\s*=\s*(\d+)""")
    private val page = Regex("""\bpage\s*:\s*(\d+)""")
    private val spaces = Regex("""\s+""")
    @Volatile private var active = false

    private fun describe(request: Request): String {
        val form = request.body as? FormBody
        val raw = form?.let { body ->
            (0 until body.size).firstOrNull { body.name(it) == "query" }?.let { body.value(it) }
        }.orEmpty()
        val query = if (raw.contains("%7B", true) || raw.contains("%28", true))
            runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw) else raw
        val q = spaces.replace(query, " ")
        val id = literalId.find(q)?.groupValues?.get(1)
            ?: defaultId.find(q)?.groupValues?.get(1) ?: "unknown"
        val kind = when {
            q.contains("characters(") && q.contains("staff(") -> "ELEVATE_CAST"
            q.contains("characters(") && q.contains("recommendations") -> "CORE_METADATA"
            q.contains("profile:") && q.contains("credits:") -> "ELEVATE_INITIAL"
            q.contains("c0_") -> "ELEVATE_CREDITS"
            q.contains("description(asHtml: true)") &&
                (q.contains("Staff(") || q.contains("Character(")) -> "ELEVATE_PROFILE"
            q.contains("mediaListEntry") -> "USER_STATUS"
            q.contains("mutation", true) -> "USER_MUTATION"
            q.contains("MediaListCollection") -> "USER_LIBRARY"
            q.contains("Viewer") -> "USER_ACCOUNT"
            q.contains("search:") -> "SEARCH"
            q.contains("Media(") && q.contains("coverImage") -> "MEDIA"
            else -> "UNKNOWN"
        }
        val pages = page.findAll(q).map { it.groupValues[1] }.distinct().joinToString(",")
        return "kind=$kind id=$id pages=${pages.ifEmpty { "-" }}"
    }

    private val interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!active || request.url.host != "graphql.anilist.co") {
            chain.proceed(request)
        } else {
            val number = sequence.incrementAndGet()
            val start = SystemClock.elapsedRealtime()
            val detail = runCatching { describe(request) }.getOrDefault("kind=UNKNOWN id=unknown")
            Log.i(TAG, "stage=HTTP_START seq=$number ms=$start $detail")
            try {
                val response = chain.proceed(request)
                Log.i(TAG, "stage=HTTP_END seq=$number ms=${SystemClock.elapsedRealtime()} $detail " +
                    "durationMs=${SystemClock.elapsedRealtime() - start} code=${response.code} " +
                    "limit=${response.header("X-RateLimit-Limit")} " +
                    "remaining=${response.header("X-RateLimit-Remaining")} " +
                    "retryAfter=${response.header("Retry-After")} reset=${response.header("X-RateLimit-Reset")}")
                response
            } catch (error: IOException) {
                Log.i(TAG, "stage=HTTP_ERROR seq=$number ms=${SystemClock.elapsedRealtime()} $detail " +
                    "durationMs=${SystemClock.elapsedRealtime() - start} error=${error.javaClass.simpleName}")
                throw error
            }
        }
    }

    fun cache(kind: String, id: String, state: String) {
        if (active) Log.i(TAG, "stage=CACHE ms=${SystemClock.elapsedRealtime()} kind=$kind id=$id state=$state")
    }

    fun blocked(seconds: Long) {
        if (active) Log.i(TAG, "stage=LOCAL_BLOCK ms=${SystemClock.elapsedRealtime()} retrySeconds=$seconds")
    }

    fun start() {
        runCatching {
            val client = app.baseClient
            if (client.networkInterceptors.none { it === interceptor }) {
                app.baseClient = client.newBuilder().addNetworkInterceptor(interceptor).build()
            }
            active = true
            Log.i(TAG, "stage=START ms=${SystemClock.elapsedRealtime()}")
        }.onFailure { Log.w(TAG, "stage=INSTALL_FAILED error=${it.javaClass.simpleName}") }
    }

    fun stop() {
        active = false
        runCatching {
            val client = app.baseClient
            if (client.networkInterceptors.any { it === interceptor }) {
                app.baseClient = client.newBuilder().apply {
                    networkInterceptors().removeAll { it === interceptor }
                }.build()
            }
        }.onFailure { Log.w(TAG, "stage=REMOVE_FAILED error=${it.javaClass.simpleName}") }
    }
}
