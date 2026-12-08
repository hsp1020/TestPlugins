package com.hsp1020.elevate

import android.net.Uri
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Shared, validated external IDs for Elevate features. */
internal object ElevateIdResolver {
    data class Mapping(
        val imdb: String?, val tmdb: String?, val mal: String?,
        val anilist: String?, val kitsu: String?, val movie: Boolean,
        val segment: String
    )
    private data class Cached<T>(val at: Long, val value: T)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val POSITIVE_TTL = 86_400_000L
    private const val MISSING_TTL = 900_000L
    private val imdbPattern = Regex("tt[0-9]{5,10}")
    private val simklLimiter = Semaphore(8)
    private val tmdbLimiter = Semaphore(6)
    private val simklCache = LinkedHashMap<String, Cached<Mapping?>>()
    private val simklFlights = mutableMapOf<String, Deferred<Mapping?>>()
    private val redirectCache = LinkedHashMap<String, Cached<Pair<String, String>?>>(48, .75f, true)
    private val redirectFlights = mutableMapOf<String, Deferred<Pair<String, String>?>>()
    private val tmdbCache = LinkedHashMap<String, Cached<String?>>()
    private class TmdbFlightState {
        var httpStarted = false
        var waiters = 0
        var nonPoster = false
    }
    private data class TmdbFlight(val task: Deferred<String?>, val state: TmdbFlightState)
    private val tmdbFlights = mutableMapOf<String, TmdbFlight>()
    private val imdbCache = LinkedHashMap<String, Cached<String?>>()
    private val imdbFlights = mutableMapOf<String, Deferred<String?>>()

    internal fun tmdbApiKey(): String? {
        val key = runCatching {
            Class.forName("com.lagradost.cloudstream3.ui.search.SearchSuggestionApi")
                .getDeclaredField("TMDB_API_KEY").apply { isAccessible = true }
                .get(null) as? String
        }.getOrNull()?.takeIf(String::isNotBlank)
        if (key != null) return key
        // Kotlin private constants can be inlined; use the core metadata provider's
        // actual instance field as a fallback, without embedding an API key.
        return runCatching {
            val type = Class.forName("com.lagradost.cloudstream3.metaproviders.TmdbProvider")
            val field = type.getDeclaredField("tmdbApiKey").apply { isAccessible = true }
            field.get(type.getDeclaredConstructor().newInstance()) as? String
        }.getOrNull()?.takeIf(String::isNotBlank)
    }

    private fun simklClientId(): String? = runCatching {
        SimklApi::class.java.getDeclaredField("CLIENT_ID")
            .apply { isAccessible = true }.get(null) as? String
    }.getOrNull()?.takeIf(String::isNotBlank)



    /** Resolve a TMDB credit ID through Simkl's exact-ID redirect. */
    suspend fun simklForTmdb(tmdbId: Int, movie: Boolean): Pair<String, String>? {
        if (tmdbId <= 0) return null
        val auth = AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }?.authData()
        val clientId = simklClientId() ?: auth?.let { SimklApi.getHeaders(it.token)["simkl-api-key"] }
            ?: return null
        val type = if (movie) "movie" else "tv"
        val key = "${auth?.token?.hashCode() ?: 0}:${clientId.hashCode()}:$type:$tmdbId"
        val label = "tmdb=$tmdbId type=$type"
        val flight = synchronized(redirectCache) {
            val now = System.currentTimeMillis()
            redirectCache[key]?.takeIf {
                now - it.at in 0 until (if (it.value == null) MISSING_TTL else 3_600_000L)
            }?.let {
                MetaTrace.log("SIMKL_REDIRECT_CACHE", "$label state=RAM")
                return it.value
            }
            redirectFlights[key]?.also {
                MetaTrace.log("SIMKL_REDIRECT_CACHE", "$label state=JOIN")
            } ?: scope.async(start = CoroutineStart.LAZY) {
                MetaTrace.log("SIMKL_REDIRECT_CACHE", "$label state=MISS")
                var http = -1
                var reason = "TIMEOUT"
                val found = try {
                    withTimeoutOrNull(9_000L) {
                        val response = app.get("https://api.simkl.com/redirect",
                            params = mapOf(
                                "to" to "simkl", "tmdb" to tmdbId.toString(),
                                "type" to type, "client_id" to clientId,
                                "app-name" to "elevate", "app-version" to "1.0"
                            ),
                            headers = (auth?.let { SimklApi.getHeaders(it.token) } ?: emptyMap()) +
                                ("User-Agent" to "Elevate/1.0"),
                            timeout = 8L, allowRedirects = false)
                        http = response.code
                        val location = response.headers["Location"] ?: response.headers["location"]
                        val destination = location?.let(Uri::parse)
                        reason = when {
                            http !in 300..399 -> "HTTP_$http"
                            location.isNullOrBlank() -> "MISSING_LOCATION"
                            destination?.host?.lowercase() !in setOf("simkl.com", "www.simkl.com") ->
                                "UNEXPECTED_HOST"
                            else -> "INVALID_PATH"
                        }
                        if (reason != "INVALID_PATH" || destination == null)
                            return@withTimeoutOrNull null
                        if (http == 301 && destination.encodedPath.isNullOrEmpty()) {
                            reason = "NO_MAPPING"
                            return@withTimeoutOrNull null
                        }
                        val path = destination.pathSegments
                        val segment = path.getOrNull(0) ?: return@withTimeoutOrNull null
                        if (if (movie) segment != "movies" else segment !in setOf("tv", "anime")) {
                            reason = "UNEXPECTED_SEGMENT"
                            return@withTimeoutOrNull null
                        }
                        reason = "INVALID_ID"
                        val id = path.getOrNull(1)?.toLongOrNull()
                            ?.takeIf { it > 0L }?.toString() ?: return@withTimeoutOrNull null
                        reason = "MATCH"
                        id to segment
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reason = error.javaClass.simpleName
                    null
                }
                MetaTrace.log("SIMKL_REDIRECT",
                    "$label http=$http" +
                        " result=${if (found == null) "EMPTY" else "MATCH"} reason=$reason")
                if (found != null || reason == "NO_MAPPING") {
                    synchronized(redirectCache) {
                        redirectCache[key] = Cached(System.currentTimeMillis(), found)
                        if (redirectCache.size > 96) redirectCache.remove(redirectCache.keys.first())
                    }
                    MetaTrace.log("SIMKL_REDIRECT_CACHE", "$label state=WRITE ttl=${if (found == null) "15m" else "1h"}")
                } else {
                    MetaTrace.log("SIMKL_REDIRECT_CACHE", "$label state=SKIP_UNVERIFIED")
                }
                found
            }.also { task ->
                redirectFlights[key] = task
                task.invokeOnCompletion {
                    synchronized(redirectCache) {
                        if (redirectFlights[key] === task) redirectFlights.remove(key)
                    }
                }
            }
        }
        flight.start()
        return flight.await()
    }

    suspend fun simkl(rawId: String, movie: Boolean, route: String? = null): Mapping? {
        val id = rawId.toLongOrNull()?.takeIf { it > 0L }?.toString() ?: return null
        val auth = AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }
            ?.authData()
        val clientId = simklClientId()
            ?: auth?.let { SimklApi.getHeaders(it.token)["simkl-api-key"] }
            ?: return null
        val headers = auth?.let { SimklApi.getHeaders(it.token) }
            ?: mapOf("simkl-api-key" to clientId)
        val segment = when (route) {
            "movie", "movies" -> "movies"
            "tv", "series", "show", "shows" -> "tv"
            "anime" -> "anime"
            else -> null
        }
        val accountKey = auth?.token?.hashCode() ?: 0
        val key = "$accountKey:$id:$movie:${segment ?: "lookup"}"
        val now = System.currentTimeMillis()
        val flight = synchronized(simklCache) {
            if (segment == null) {
                val accountPrefix = "$accountKey:$id:$movie:"
                val known = listOf("movies", "tv", "anime").mapNotNull { type ->
                    simklCache[accountPrefix + type]?.takeIf {
                        
                            now - it.at in 0 until 3_600_000L
                    }?.value?.takeIf { it.movie == movie }
                }.distinct()
                if (known.size == 1) return known.first()
            }
            simklCache[key]?.takeIf {
                 it.value != null && now - it.at in 0 until 3_600_000L
            }?.let { return it.value }
            simklFlights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                val found = try {
                    simklLimiter.withPermit {
                    withTimeoutOrNull(16_000L) {
                        val params = mapOf("client_id" to clientId)
                        val resolvedSegment = segment ?: run {
                            val response = app.get("https://api.simkl.com/search/id",
                                params = params + ("simkl" to id), headers = headers, timeout = 7L)
                            if (response.code !in 200..299) return@withTimeoutOrNull null
                            val result = JSONArray(response.text)
                            val match = (0 until result.length())
                                .mapNotNull(result::optJSONObject).firstOrNull {
                                    it.optJSONObject("ids")?.optString("simkl") == id &&
                                        when (it.optString("type")) {
                                            "movie" -> movie
                                            "tv" -> !movie
                                            "anime" -> true
                                            else -> false
                                        }
                                } ?: return@withTimeoutOrNull null
                            when (match.optString("type")) {
                                "movie" -> "movies"
                                "tv" -> "tv"
                                "anime" -> "anime"
                                else -> return@withTimeoutOrNull null
                            }
                        }
                        val response = app.get("https://api.simkl.com/" +
                            resolvedSegment + "/" + id, params = params, headers = headers, timeout = 7L)
                        if (response.code !in 200..299) return@withTimeoutOrNull null
                        val detail = JSONObject(response.text)
                        val ids = detail.optJSONObject("ids") ?: return@withTimeoutOrNull null
                        val actualMovie = when (resolvedSegment) {
                            "movies" -> true
                            "tv" -> false
                            else -> detail.optString("anime_type").equals("movie", true)
                        }
                        if (ids.optString("simkl") != id ||
                            (actualMovie != movie && segment != "anime"))
                            return@withTimeoutOrNull null
                        fun numeric(field: String): String? = ids.optString(field)
                            .toLongOrNull()?.takeIf { it > 0L }?.toString()
                        Mapping(
                            ids.optString("imdb").takeIf(imdbPattern::matches),
                            numeric("tmdb"), if (resolvedSegment == "anime") numeric("mal") else null,
                            if (resolvedSegment == "anime") numeric("anilist") else null,
                            if (resolvedSegment == "anime") numeric("kitsu") else null,
                            actualMovie, resolvedSegment
                        ).takeIf { it.imdb != null || it.tmdb != null ||
                            it.mal != null || it.anilist != null || it.kitsu != null ||
                            it.segment == "anime" }
                    }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) { null }
                if (found != null) synchronized(simklCache) {
                    val entry: Cached<Mapping?> = Cached(System.currentTimeMillis(), found)
                    simklCache[key] = entry
                    simklCache["$accountKey:$id:$movie:${found.segment}"] = entry
                    if (simklCache.size > 96) simklCache.remove(simklCache.keys.first())
                }
                // Only unambiguous movie/TV identifiers can seed TMDB-to-IMDb.
                if ( found?.segment != "anime" && found?.imdb != null &&
                    found.tmdb != null) {
                    synchronized(tmdbCache) {
                        val type = if (found.movie) "movie" else "tv"
                        tmdbCache["${type}:${found.tmdb}"] =
                            Cached(System.currentTimeMillis(), found.imdb)
                        if (tmdbCache.size > 256) tmdbCache.remove(tmdbCache.keys.first())
                    }
                    ElevateMetadataDiskCache.write("tmdb_imdb",
                        "${if (found.movie) "movie" else "tv"}:${found.tmdb}", found.imdb, POSITIVE_TTL)
                }
                found
            }.also { task ->
                simklFlights[key] = task
                task.invokeOnCompletion {
                    synchronized(simklCache) {
                        if (simklFlights[key] === task) simklFlights.remove(key)
                    }
                }
            }
        }
        flight.start()
        return flight.await()
    }

    /** Cache-only lookup: a recommendation with TMDB artwork need not start HTTP. */
    suspend fun cachedImdbForTmdb(rawId: String, movie: Boolean): String? {
        val id = rawId.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return null
        val key = "${if (movie) "movie" else "tv"}:$id"
        synchronized(tmdbCache) {
            tmdbCache[key]?.takeIf {
                System.currentTimeMillis() - it.at in 0 until (if (it.value == null) MISSING_TTL else POSITIVE_TTL)
            }?.let { return it.value }
        }
        val entry = ElevateMetadataDiskCache.read("tmdb_imdb", key) ?: return null
        if (entry.body != "null" && !imdbPattern.matches(entry.body)) return null
        val value = entry.body.takeUnless { it == "null" }
        synchronized(tmdbCache) {
            val existing = tmdbCache[key]
            if (existing != null && existing.at >= entry.at &&
                System.currentTimeMillis() - existing.at in 0 until
                    (if (existing.value == null) MISSING_TTL else POSITIVE_TTL)) return existing.value
            tmdbCache[key] = Cached(entry.at, value)
            if (tmdbCache.size > 256) tmdbCache.remove(tmdbCache.keys.first())
        }
        return value
    }

    suspend fun imdbForTmdb(rawId: String, movie: Boolean, origin: String): String? {
        val id = rawId.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return null
        val key = "${if (movie) "movie" else "tv"}:$id"
        val now = System.currentTimeMillis()
        val request = MetaTrace.next()
        MetaTrace.log("ID_REQUEST", "id=$request key=$key origin=$origin direction=TMDB_IMDB")
        val flight = synchronized(tmdbCache) {
            tmdbCache[key]?.takeIf {
                 now - it.at in 0 until (if (it.value == null) MISSING_TTL else POSITIVE_TTL)
            }?.let { MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=RAM request=$request origin=$origin"); return it.value }
            val active = tmdbFlights[key]?.also { MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=JOIN request=$request origin=$origin flight=${System.identityHashCode(it.task)}") } ?: run {
                val state = TmdbFlightState()
                val task = scope.async(start = CoroutineStart.LAZY) {
                    ElevateMetadataDiskCache.read("tmdb_imdb", key)?.let { disk ->
                        if (disk.body == "null" || imdbPattern.matches(disk.body)) {
                            val value = disk.body.takeUnless { it == "null" }
                            synchronized(tmdbCache) {
                                tmdbCache[key] = Cached(disk.at, value)
                                if (tmdbCache.size > 256) tmdbCache.remove(tmdbCache.keys.first())
                            }
                            MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=DISK request=$request origin=$origin")
                            return@async value
                        }
                    }
                    MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=MISS request=$request origin=$origin")
                    var noMapping = false
                    val found = try {
                        val apiKey = tmdbApiKey()
                        if (apiKey == null) null else MetaTrace.permit(tmdbLimiter, "TMDB_ID", key) {
                            synchronized(tmdbCache) { state.httpStarted = true }
                            currentCoroutineContext().ensureActive()
                            withTimeoutOrNull(8_000L) {
                            val type = if (movie) "movie" else "tv"
                            val response = MetaTrace.timed("TMDB_ID_HTTP", "$request:$key:$origin") {
                                app.get("https://api.themoviedb.org/3/$type/$id/external_ids",
                                    params = mapOf("api_key" to apiKey), timeout = 7L)
                            }
                            MetaTrace.log("ID_HTTP", "request=$request key=$key origin=$origin status=${response.code}")
                            val root = JSONObject(response.text)
                            noMapping = response.code == 404 && root.optInt("status_code") == 34 ||
                                response.code == 200 && root.optLong("id") == id.toLong() &&
                                root.has("imdb_id") && root.isNull("imdb_id")
                            if (response.code == 200 && root.optLong("id") == id.toLong())
                                root.optString("imdb_id").takeIf(imdbPattern::matches) else null
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { null }
                    if (found != null || noMapping) {
                        synchronized(tmdbCache) {
                            tmdbCache[key] = Cached(System.currentTimeMillis(), found)
                            if (tmdbCache.size > 256) tmdbCache.remove(tmdbCache.keys.first())
                        }
                        ElevateMetadataDiskCache.write("tmdb_imdb", key, found ?: "null",
                            if (found == null) MISSING_TTL else POSITIVE_TTL)
                        MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=WRITE noMapping=$noMapping")
                    } else MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=SKIP_UNVERIFIED")
                    found
                }
                val created = TmdbFlight(task, state)
                tmdbFlights[key] = created
                task.invokeOnCompletion {
                    synchronized(tmdbCache) {
                        if (tmdbFlights[key] === created) tmdbFlights.remove(key)
                    }
                }
                created
            }
            active.state.waiters++
            if (origin != "RECOMMENDATION_POSTER") active.state.nonPoster = true
            active
        }
        flight.task.start()
        try {
            return MetaTrace.timed("ID_AWAIT", "$request:$key:$origin") { flight.task.await() }
        } finally {
            synchronized(tmdbCache) {
                flight.state.waiters--
                if (flight.state.waiters == 0 && !flight.state.nonPoster &&
                    !flight.state.httpStarted && !flight.task.isCompleted &&
                    tmdbFlights[key] === flight) {
                    tmdbFlights.remove(key)
                    flight.task.cancel()
                    MetaTrace.log("ID_CACHE", "kind=tmdb_imdb key=$key state=ABANDONED_QUEUE")
                }
            }
        }
    }

    fun cachedTmdbForImdb(imdb: String, movie: Boolean): String? = synchronized(imdbCache) {
        imdbCache["${if (movie) "movie" else "tv"}:$imdb"]?.takeIf {
            System.currentTimeMillis() - it.at in 0 until POSITIVE_TTL
        }?.value
    }

    /** Public Simkl ID lookup, independent of the user's Simkl login state. */
    suspend fun tmdbForImdb(rawImdb: String, movie: Boolean): String? {
        val imdb = rawImdb.takeIf(imdbPattern::matches) ?: return null
        val auth = AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }?.authData()
        val clientId = simklClientId() ?: auth?.let { SimklApi.getHeaders(it.token)["simkl-api-key"] }
        val apiKey = tmdbApiKey()
        val key = "${if (movie) "movie" else "tv"}:$imdb"
        val now = System.currentTimeMillis()
        val task = synchronized(imdbCache) {
            imdbCache[key]?.takeIf {
                 it.value != null && now - it.at in 0 until POSITIVE_TTL
            }?.let { MetaTrace.log("ID_CACHE", "kind=imdb_tmdb key=$key state=RAM"); return it.value }
            imdbFlights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                ElevateMetadataDiskCache.read("imdb_tmdb", key)?.let { disk ->
                    disk.body.toLongOrNull()?.takeIf { it > 0 }?.toString()?.let { value ->
                        synchronized(imdbCache) {
                            imdbCache[key] = Cached(disk.at, value)
                            if (imdbCache.size > 256) imdbCache.remove(imdbCache.keys.first())
                        }
                        MetaTrace.log("ID_CACHE", "kind=imdb_tmdb key=$key state=DISK")
                        return@async value
                    }
                }
                if (clientId == null && apiKey == null) return@async null
                // A confirmed TMDB miss does not suppress the independent Simkl fallback.
                val missKey = "$key:tmdb-missing"
                val ramMissing = synchronized(imdbCache) {
                    imdbCache[missKey]?.let { it.value == null && System.currentTimeMillis() - it.at in 0 until MISSING_TTL } == true
                }
                val diskMissing = if (ramMissing) null else ElevateMetadataDiskCache.read("tmdb_find_missing", key)?.takeIf { it.body == "null" }
                if (diskMissing != null) synchronized(imdbCache) {
                    imdbCache[missKey] = Cached(diskMissing.at, null)
                    if (imdbCache.size > 256) imdbCache.remove(imdbCache.keys.first())
                }
                var directMissing = false
                val direct = if (ramMissing || diskMissing != null) {
                    MetaTrace.log("ID_CACHE", "kind=tmdb_find key=$key state=NO_MAPPING_HIT")
                    null
                } else try {
                    if (apiKey == null) null else tmdbLimiter.withPermit {
                        withTimeoutOrNull(9_000L) {
                            val res = app.get("https://api.themoviedb.org/3/find/$imdb",
                                params = mapOf("api_key" to apiKey,
                                    "external_source" to "imdb_id"),
                                 timeout = 8L)
                            if (res.code != 200) return@withTimeoutOrNull null
                            val rows = JSONObject(res.text).optJSONArray(
                                if (movie) "movie_results" else "tv_results")
                            directMissing = rows?.length() == 0
                            val unique = (0 until (rows?.length() ?: 0)).mapNotNull {
                                rows?.optJSONObject(it)?.takeIf { row -> row.optInt("id") > 0 }
                            }.distinctBy { it.optInt("id") }.singleOrNull()
                            unique?.let { row ->
                                ElevateTmdbMetadata.rememberOriginalLanguage(
                                    row.optInt("id").toString(), movie, row.optString("original_language"))
                                ElevateTmdbMetadata.rememberAnimation(row.optInt("id").toString(), movie,
                                    ElevateTmdbMetadata.animationFromGenres(row.optJSONArray("genre_ids"), false))
                                row.optInt("id").toString()
                            }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                  catch (e: Exception) {
                    null
                }
                if (directMissing) {
                    synchronized(imdbCache) {
                        imdbCache[missKey] = Cached(System.currentTimeMillis(), null)
                        if (imdbCache.size > 256) imdbCache.remove(imdbCache.keys.first())
                    }
                    ElevateMetadataDiskCache.write("tmdb_find_missing", key, "null", MISSING_TTL)
                    MetaTrace.log("ID_CACHE", "kind=tmdb_find key=$key state=NO_MAPPING_WRITE")
                }
                val result = direct ?: try {
                    if (clientId == null) null else simklLimiter.withPermit {
                        withTimeoutOrNull(10_000L) {
                            val response = app.get("https://api.simkl.com/search/id",
                                params = mapOf("client_id" to clientId, "imdb" to imdb),
                                headers = auth?.let { SimklApi.getHeaders(it.token) }
                                    ?: mapOf("simkl-api-key" to clientId), timeout = 8L)
                            if (response.code !in 200..299) return@withTimeoutOrNull null
                            val rows = JSONArray(response.text)
                            (0 until rows.length()).mapNotNull(rows::optJSONObject)
                                .firstNotNullOfOrNull { entry ->
                                    val ids = entry.optJSONObject("ids") ?: return@firstNotNullOfOrNull null
                                    if (ids.optString("imdb") != imdb) return@firstNotNullOfOrNull null
                                    val kind = entry.optString("type")
                                    if (kind == "movie" && !movie || kind == "tv" && movie ||
                                        kind !in setOf("movie", "tv", "anime"))
                                        return@firstNotNullOfOrNull null
                                    ids.optString("tmdb").toLongOrNull()
                                        ?.takeIf { it > 0L }?.toString()
                                }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                  catch (e: Exception) { null }
                if (result != null) {
                    synchronized(imdbCache) {
                        imdbCache[key] = Cached(System.currentTimeMillis(), result)
                        if (imdbCache.size > 256) imdbCache.remove(imdbCache.keys.first())
                    }
                    ElevateMetadataDiskCache.write("imdb_tmdb", key, result, POSITIVE_TTL)
                    MetaTrace.log("ID_CACHE", "kind=imdb_tmdb key=$key state=WRITE")
                } else MetaTrace.log("ID_CACHE", "kind=imdb_tmdb key=$key state=SKIP_UNVERIFIED")
                result
            }.also { flight ->
                imdbFlights[key] = flight
                flight.invokeOnCompletion {
                    synchronized(imdbCache) {
                        if (imdbFlights[key] === flight) imdbFlights.remove(key)
                    }
                }
            }
        }
        task.start()
        return task.await()
    }

}

/** One XRDB version value shared by library, recommendations and actor overlays. */
internal object ElevateXrdbVersion {
    private data class Entry(val at: Long, val version: String?)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = mutableMapOf<PosterConfig, Entry>()
    private val flights = mutableMapOf<PosterConfig, Deferred<String?>>()
    private val validVersion = Regex("[a-fA-F0-9]{8}")

    suspend fun resolve(config: PosterConfig): String? {
        if (config.service != PosterService.XRDB) return null
        config.xrdbVersionOverride.takeIf { it.isNotBlank() }?.let { return it }
        if (config.xrdbProfile.isBlank()) return null
        val now = System.currentTimeMillis()
        val flight = synchronized(cache) {
            cache[config]?.takeIf { now - it.at in 0 until 30_000L }?.let {
                return it.version
            }
            flights[config] ?: scope.async(start = CoroutineStart.LAZY) {
                val found = fetch(config)
                synchronized(cache) {
                    cache[config] = Entry(System.currentTimeMillis(), found)
                    if (cache.size > 16) cache.remove(cache.keys.first())
                }
                found
            }.also { task ->
                flights[config] = task
                task.invokeOnCompletion {
                    synchronized(cache) { if (flights[config] === task) flights.remove(config) }
                }
            }
        }
        flight.start()
        return flight.await()
    }

    private suspend fun fetch(config: PosterConfig): String? {
        val base = Uri.parse(config.xrdbBase.trim().trimEnd('/'))
        if (base.scheme != "https" || base.host.isNullOrBlank() ||
            !base.userInfo.isNullOrEmpty() || !base.query.isNullOrEmpty() ||
            !base.fragment.isNullOrEmpty()) return null
        val headers = if (config.xrdbRenderKey.isBlank()) emptyMap() else
            mapOf("Authorization" to "Bearer ${config.xrdbRenderKey}")
        val profileUrl = base.buildUpon().appendPath("profile")
            .appendPath(config.xrdbProfile).build().toString()
        try {
            val body = app.get(profileUrl, headers = headers, timeout = 6L).text
            JSONObject(body).optString("versionToken").takeIf(validVersion::matches)
                ?.let { return it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { /* Public metadata may still expose the version. */ }
        val fallback = base.buildUpon().appendPath("stremio")
            .appendPath("c").appendPath(config.xrdbProfile)
            .appendPath("meta").appendPath("movie").appendPath("tt0111161.json")
            .apply {
                if (config.xrdbRenderKey.isNotBlank())
                    appendQueryParameter("key", config.xrdbRenderKey)
            }.build().toString()
        return try {
            val body = app.get(fallback, headers = headers, timeout = 8L).text
            val poster = JSONObject(body).optJSONObject("meta")?.optString("poster")
            poster?.let { Uri.parse(it).getQueryParameter("v") }
                ?.takeIf(validVersion::matches)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
    }
}
