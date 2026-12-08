package com.hsp1020.elevate

import android.os.SystemClock
import android.util.Log
import com.lagradost.cloudstream3.app
import okhttp3.Call
import android.os.Handler
import android.os.Looper
import okhttp3.FormBody
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import okio.Buffer
import org.json.JSONObject
import java.util.Collections
import java.util.WeakHashMap
import okhttp3.Interceptor
import okhttp3.Request
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicLong

/** Temporary read-only anime API diagnostics; never log request bodies, account IDs or credentials. */
internal object ElevateAniListAudit {
    private const val TAG = "ElevateAniListAudit"
    private val sequence = AtomicLong()
    private val literalId = Regex("""\b(?:Media|Staff|Character)\s*\(\s*id\s*:\s*(\d+)""")
    private val defaultId = Regex("""\b(?:id|animeId)\s*:\s*Int\s*=\s*(\d+)""")
    private val page = Regex("""\bpage\s*:\s*(\d+)""")
    private val spaces = Regex("""\s+""")
    @Volatile private var active = false
    @Volatile private var flags = "unset"
    private val explicitOwner = ThreadLocal<String?>()
    private val callers = Collections.synchronizedMap(WeakHashMap<Call, String>())
    private val handler = Handler(Looper.getMainLooper())
    private var observedClient: okhttp3.OkHttpClient? = null
    private val checkClient = object : Runnable {
        override fun run() {
            if (!active) return
            ensureInstalled()
            if (active) handler.postDelayed(this, 2_000L)
        }
    }
    private val safeKey = Regex("""[A-Za-z0-9_:|=\-]{1,160}""")
    private val numericId = Regex("""(?:tt)?[0-9]+""")
    private val mediaId = Regex("""(?:tt[0-9]+|(?:kitsu|mal|anilist|tmdb):[0-9]+)(?::[0-9]+){0,2}""")
    private val aioHosts = setOf("aiostreams.elfhosted.com", "aiostreams.fortheweak.cloud",
        "aiostreamsfortheweebsstable.midnightignite.me", "aio.atbphosting.com",
        "aiostreams.stremio.ru", "aiostreams.viren070.me")

    private fun safe(value: String?): String = value?.takeIf(safeKey::matches) ?: "-"
    private fun id(value: String?): String = value?.takeIf(numericId::matches) ?: "-"
    private fun provider(request: Request): String? {
        val url = request.url
        return when {
            url.host == "graphql.anilist.co" -> "ANILIST"
            url.host == "api.myanimelist.net" || url.host == "myanimelist.net" -> "MAL"
            url.host in setOf("kitsu.io", "kitsu.app", "api.kitsu.io", "api.kitsu.app") -> "KITSU"
            url.host == "anime-kitsu.strem.fun" -> "KITSU_ADDON"
            url.host == "api.simkl.com" -> "SIMKL"
            url.host in aioHosts && url.encodedPath.startsWith("/api/v1/") -> "AIOSTREAMS"
            else -> null
        }
    }

    fun owner(): String {
        if (!active) return "UNKNOWN"
        explicitOwner.get()?.let { return it }
        val frames = Thread.currentThread().stackTrace
        for (frame in frames) {
            val name = frame.className
            if (!name.startsWith("com.hsp1020.") &&
                !name.startsWith("com.lagradost.cloudstream3.")) continue
            when {
                name.contains("ElevateWatchHistory") -> return "ELEVATE_HISTORY"
                name.contains("ElevateWatchProgress") -> return "ELEVATE_PROGRESS"
                name.contains("ElevateActorHook") || name.contains("ElevateActorInformation") ->
                    return "ELEVATE_ACTOR"
                name.contains("ElevateMetadataSwap") -> return "ELEVATE_SWAP"
                name.contains("ElevateMdbRatings") -> return "ELEVATE_MDB"
                name.contains("ElevateSkip") -> return "ELEVATE_SKIP"
                name.contains("ElevateAudioTrackSelector") -> return "ELEVATE_AUDIO"
                name.contains("SyncViewModel") && name.contains("cloudstream3") ->
                    return "NATIVE_DETAIL_SYNC"
                name.contains("APIHolder") && name.contains("cloudstream3") ->
                    return "NATIVE_TRACKER"
                name.contains("ResultViewModel2") && name.contains("cloudstream3") ->
                    return "NATIVE_DETAIL_META"
                name.contains("GeneratorPlayer") || name.contains("SyncRepo") &&
                    frame.methodName == "modifyMaxEpisode" -> return "NATIVE_PLAYER"
                name.contains("com.hsp1020.StremioC") -> return "STREMIOC"
            }
        }
        return "UNKNOWN"
    }

    fun context(caller: String) = explicitOwner.asContextElement(caller)
    suspend fun <T> owned(caller: String, block: suspend () -> T): T =
        withContext(context(caller)) { block() }

    private fun recordCaller(call: Call) {
        if (active && provider(call.request()) != null) {
            val caller = runCatching { owner() }.getOrDefault("UNKNOWN")
            callers[call] = if (caller == "UNKNOWN" && provider(call.request()) == "ANILIST") {
                val origin = Thread.currentThread().stackTrace.asSequence()
                    .map { it.className }.filterNot { name ->
                        name.contains("ElevateAniListAudit") ||
                            listOf("java.", "javax.", "dalvik.", "android.", "androidx.",
                                "kotlin.", "kotlinx.", "okhttp3.", "okio.",
                                "com.lagradost.nicehttp.").any { name.startsWith(it) }
                    }.distinct().take(8).joinToString(",").ifBlank { "-" }
                "$caller origin=$origin"
            } else caller
        }
    }

    fun settings(application: android.app.Application) {
        if (!active) return
        flags = listOf(
            "history" to ElevateFeature.WATCH_HISTORY_SYNC,
            "progress" to ElevateFeature.WATCH_PROGRESS_SYNC,
            "swap" to ElevateFeature.METADATA_SWAP,
            "actor" to ElevateFeature.ACTOR_INFORMATION,
            "mdb" to ElevateFeature.PMDB_RATINGS,
            "skip" to ElevateFeature.SKIP,
            "audio" to ElevateFeature.AUDIO_TRACKS
        ).joinToString(",") { (key, feature) ->
            "$key=${if (ElevateFeaturePrefs.enabled(application, feature)) 1 else 0}"
        }
        Log.i(TAG, "stage=SETTINGS ms=${SystemClock.elapsedRealtime()} flags=$flags")
    }

    fun event(kind: String, detail: String) {
        if (active) Log.i(TAG, "stage=EVENT ms=${SystemClock.elapsedRealtime()} kind=$kind $detail flags=$flags")
    }

    fun historyTrace(detail: () -> String) {
        if (active) runCatching { event("HISTORY_TRACE", detail()) }
    }

    fun tracker(operation: String, source: String, rawId: String, season: Int? = null) {
        event("HISTORY_REPO", "owner=ELEVATE_HISTORY op=$operation provider=${safe(source)} id=${id(rawId)} season=$season")
    }

    fun mapping(kind: String, key: String, state: String, caller: String = owner()) {
        if (active) Log.i(TAG, "stage=MAPPING ms=${SystemClock.elapsedRealtime()} owner=$caller kind=$kind key=${safe(key)} state=$state flags=$flags")
    }

    fun transport(url: String, state: String) {
        if (!active) return
        // Only resolver-generated URLs are passed; do not log URL or query string.
        val uri = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return
        val key = listOf(uri.getQueryParameter("idType"), uri.getQueryParameter("idValue"),
            uri.getQueryParameter("season"), uri.getQueryParameter("episode")).joinToString("|")
        mapping("RAW", key, state)
    }

    private fun safeJson(request: Request): JSONObject? {
        val body = request.body ?: return null
        return runCatching {
            if (body.contentType()?.subtype?.contains("json", true) != true ||
                body.isOneShot() || body.isDuplex() || body.contentLength() !in 1L..32768L)
                return null
            val buffer = Buffer()
            body.writeTo(buffer)
            JSONObject(buffer.readUtf8())
        }.getOrNull()
    }

    private fun describeOther(request: Request, provider: String): String {
        val url = request.url
        val segments = url.pathSegments
        val type = url.queryParameter("idType")?.takeIf {
            it in setOf("imdbId", "tmdbId", "malId", "anilistId", "kitsuId", "tvdbId", "simklId")
        }
        val mappingId = id(url.queryParameter("idValue"))
        val pathId = segments.firstOrNull(numericId::matches) ?: segments.lastOrNull()
            ?.removeSuffix(".json")?.takeIf(mediaId::matches)
        val queryId = listOf("imdb", "tmdb", "mal", "anilist", "kitsu", "simkl",
            "filter[animeId]").firstNotNullOfOrNull { key ->
            url.queryParameter(key)?.takeIf(numericId::matches)?.let { "$key:$it" }
        }
        val kind = when (provider) {
            "AIOSTREAMS" -> "ID_MAPPING"
            "KITSU_ADDON" -> "EPISODE_MAPPING"
            "SIMKL" -> when {
                segments.firstOrNull() == "sync" -> "SYNC_" + safe(segments.getOrNull(1))
                segments.firstOrNull() in setOf("redirect", "search") -> "ID_MAPPING"
                else -> "MEDIA"
            }
            "MAL" -> when {
                segments.contains("my_list_status") -> "USER_MUTATION"
                url.queryParameter("fields")?.contains("my_list_status") == true -> "USER_STATUS"
                segments.contains("anime") -> "MEDIA"
                else -> "OTHER"
            }
            else -> when {
                segments.contains("library-entries") ->
                    if (request.method == "GET") "USER_STATUS" else "USER_MUTATION"
                segments.contains("anime") && url.queryParameter("filter[text]") != null -> "ID_SEARCH"
                segments.contains("anime") -> "MEDIA"
                else -> "OTHER"
            }
        }
        return "provider=$provider kind=$kind id=${if (mappingId != "-") mappingId else queryId ?: pathId ?: "-"} " +
            "idType=${type ?: "-"} season=${id(url.queryParameter("season"))} episode=${id(url.queryParameter("episode"))}"
    }

    private fun describe(request: Request): String {
        val form = request.body as? FormBody
        val raw = form?.let { body ->
            (0 until body.size).firstOrNull { body.name(it) == "query" }?.let { body.value(it) }
        }.orEmpty()
        val json = if (raw.isBlank()) safeJson(request) else null
        val input = raw.ifBlank { json?.optString("query").orEmpty() }
        val query = if (input.contains("%7B", true) || input.contains("%28", true))
            runCatching { URLDecoder.decode(input, "UTF-8") }.getOrDefault(input) else input
        val q = spaces.replace(query, " ")
        val id = literalId.find(q)?.groupValues?.get(1)
            ?: defaultId.find(q)?.groupValues?.get(1)
            ?: json?.optJSONObject("variables")?.let { variables ->
                listOf("id", "mediaId", "animeId").firstNotNullOfOrNull {
                    variables.optString(it).takeIf(numericId::matches)
                }
            } ?: "unknown"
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
            q.contains("search:") -> "ID_SEARCH"
            q.contains("Media(") && q.contains("coverImage") -> "MEDIA"
            else -> "UNKNOWN"
        }
        val pages = page.findAll(q).map { it.groupValues[1] }.distinct().joinToString(",")
        return "provider=ANILIST kind=$kind id=$id pages=${pages.ifEmpty { "-" }}"
    }

    private val interceptor = Interceptor { chain ->
        val request = chain.request()
        val provider = if (active) provider(request) else null
        if (provider == null) {
            chain.proceed(request)
        } else {
            val number = sequence.incrementAndGet()
            val start = SystemClock.elapsedRealtime()
            val caller = callers[chain.call()] ?: "UNKNOWN"
            val detail = runCatching {
                if (provider == "ANILIST") describe(request) else describeOther(request, provider)
            }.getOrDefault("provider=$provider kind=UNKNOWN id=unknown") +
                " owner=$caller flags=$flags"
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

    @Synchronized fun ensureInstalled() {
        if (!active) return
        runCatching {
            val client = app.baseClient
            if (client === observedClient) return
            val missing = client.networkInterceptors.none { it === interceptor }
            if (missing) app.baseClient = client.newBuilder().addNetworkInterceptor(interceptor).build()
            ElevateHttpCallHooks.ensureInstalled()
            observedClient = app.baseClient
            Log.i(TAG, "stage=CLIENT_CHANGED ms=${SystemClock.elapsedRealtime()} networkReattached=$missing")
        }.onFailure { Log.w(TAG, "stage=INSTALL_FAILED error=${it.javaClass.simpleName}") }
    }

    fun start() {
        if (active) return
        active = true
        runCatching { ElevateHttpCallHooks.set(this, ::recordCaller) }
        ensureInstalled()
        handler.removeCallbacks(checkClient)
        handler.postDelayed(checkClient, 2_000L)
        Log.i(TAG, "stage=START ms=${SystemClock.elapsedRealtime()}")
    }

    fun stop() {
        active = false
        handler.removeCallbacks(checkClient)
        observedClient = null
        callers.clear()
        flags = "unset"
        runCatching {
            val client = app.baseClient
            if (client.networkInterceptors.any { it === interceptor }) {
                app.baseClient = client.newBuilder().apply {
                    networkInterceptors().removeAll { it === interceptor }
                }.build()
            }
            ElevateHttpCallHooks.set(this, null)
        }.onFailure { Log.w(TAG, "stage=REMOVE_FAILED error=${it.javaClass.simpleName}") }
    }
}
