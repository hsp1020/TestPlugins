package com.hsp1020.elevate

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Public catalog only. Never use a user's token or cache personal history here. */
internal object SimklCatalog {
    data class Title(val ids: Map<String, String>, val type: String, val year: Int? = null) {
        val id: String get() = ids.getValue("simkl")
        val keys: Set<String> get() = listOf("simkl", "mal", "anilist", "kitsu")
            .mapNotNull { kind -> ids[kind]?.let { "$kind:$it" } }.toSet()
    }
    data class Detail(val title: Title, val relations: List<Title>,
        val tvdbSeasons: Set<Int> = emptySet())
    data class Row(val id: String, val local: Int, val season: Int?, val episode: Int?,
        val rating: Double?, val date: String? = null)
    data class Hit(val title: Title, val row: Row)


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(3)
    private const val TTL = 600_000L
    private class Cache<T>(private val limit: Int, private val weight: (T) -> Int) {
        val values = LinkedHashMap<String, Pair<Long, T>>(32, .75f, true)
        val flights = mutableMapOf<String, Deferred<T?>>()
        suspend fun get(key: String, retain: Boolean = true, load: suspend () -> T?): T? {
            val task = synchronized(values) {
                values[key]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }
                    ?.let { return it.second }
                flights[key]
                    ?: scope.async(start = CoroutineStart.LAZY) {

                    val value = load()
                    if (retain && value != null) synchronized(values) {
                        values[key] = System.currentTimeMillis() to value
                        while (values.size > 32 || values.values.sumOf { weight(it.second) } > limit)
                            values.remove(values.keys.first())
                    }
                    value
                }.also { pending ->
                    flights[key] = pending
                    pending.invokeOnCompletion {
                        synchronized(values) { if (flights[key] === pending) flights.remove(key) }
                    }
                }
            }
            task.start()
            return task.await()
        }
    }
    private val details = Cache<Detail>(1024) { 1 + it.relations.size }
    private data class CatalogRows(val rows: List<Row>, val historyCompatible: Boolean)
    private val episodes = Cache<CatalogRows>(6000) { 1 + it.rows.size }
    private val franchiseHits = Cache<Hit>(32) { 1 }
    private val tvIdentities = Cache<String>(48) { 1 }
    private fun positive(value: String?): String? = value?.toLongOrNull()
        ?.takeIf { it > 0 }?.toString()
    private fun JSONObject.text(field: String): String? = optString(field)
        .takeUnless { it.isBlank() || it == "null" }
    private fun title(row: JSONObject): Title? {
        val ids = row.optJSONObject("ids") ?: return null
        val values = listOf("simkl", "mal", "anilist", "kitsu", "tmdb", "tvdb")
            .mapNotNull { k -> positive(ids.text(k))?.let { k to it } }.toMap().toMutableMap()
        if ("simkl" !in values) return null
        ids.text("imdb")?.takeIf { it.matches(Regex("tt[0-9]+")) }?.let { values["imdb"] = it }
        return Title(values, row.text("anime_type")?.lowercase().orEmpty(), row.optInt("year").takeIf { it in 1800..2100 })
    }

    internal fun clientId(): String? = runCatching {
        SimklApi::class.java.getDeclaredField("CLIENT_ID").apply { isAccessible = true }
            .get(null) as? String
    }.getOrNull()?.takeIf(String::isNotBlank) ?: runCatching {
        Class.forName("com.lagradost.cloudstream3.BuildConfig")
            .getField("SIMKL_CLIENT_ID").get(null) as? String
    }.getOrNull()?.takeIf(String::isNotBlank) ?: runCatching {
        AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }?.authData()
            ?.let { SimklApi.getHeaders(it.token)["simkl-api-key"] }
    }.getOrNull()?.takeIf(String::isNotBlank)

    fun redirectTarget(code: Int, location: String?, movie: Boolean,
        allowAnime: Boolean = true, failure: (String) -> Unit = {}): Pair<String, String>? {
        fun reject(reason: String): Pair<String, String>? {
            failure(reason)
            return null
        }
        if (code !in 300..399) return reject("HTTP_$code")
        if (location.isNullOrBlank()) return reject("MISSING_LOCATION")
        val uri = android.net.Uri.parse(location)
        if (uri.host?.lowercase() !in setOf("simkl.com", "www.simkl.com")) return reject("UNEXPECTED_HOST")
        if (code == 301 && uri.encodedPath.isNullOrEmpty()) return reject("NO_MAPPING")
        val path = uri.pathSegments
        val segment = path.firstOrNull() ?: return reject("INVALID_PATH")
        val expected = if (movie) "movies" else "tv"
        if (segment != expected && !(allowAnime && segment == "anime")) return reject("UNEXPECTED_SEGMENT")
        val id = positive(path.getOrNull(1)) ?: return reject("INVALID_ID")
        return id to segment
    }

    // Share only in-flight public bodies. Callers own validation and parsed caches.
    private val publicBodies = Cache<String>(0) { 0 }
    suspend fun publicBody(path: String): String? {
        val key = clientId()
        return publicBodies.get("$path|$key", retain = false) {
            val response = app.get("https://api.simkl.com/$path",
                params = key?.let { mapOf("client_id" to it) } ?: emptyMap(),
                headers = key?.let { mapOf("simkl-api-key" to it) } ?: emptyMap(), timeout = 7L)
            if (response.code == 200) response.text else {
                response.okhttpResponse.close()
                null
            }
        }
    }

    private suspend fun body(path: String): String? {
        return try {
            withTimeoutOrNull(6_000L) {
                gate.withPermit {
                    withTimeoutOrNull(5_000L) { publicBody(path) }?.takeIf { it.length <= 2 * 1024 * 1024 }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    suspend fun detail(id: String?, tv: Boolean = false): Detail? {
        val key = positive(id) ?: return null
        val route = if (tv) "tv" else "anime"
        return details.get("$route/$key") {
            val raw = body("$route/$key") ?: return@get null
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@get null
            val current = title(root)?.takeIf {
                it.id == key && root.text("type") == (if (tv) "show" else "anime")
            }
                ?: return@get null
            val array = root.optJSONArray("relations")
            val seasons = root.optJSONArray("mapped_tvdb_seasons")
            Detail(current, (0 until (array?.length() ?: 0)).mapNotNull { i ->
                array?.optJSONObject(i)?.let(::title)
            }.filter { it.id != key }.distinctBy { it.id },
                (0 until (seasons?.length() ?: 0)).mapNotNull { i ->
                    seasons?.opt(i)?.toString()?.toIntOrNull()?.takeIf { it >= 0 }
                }.toSet())
        }
    }

    suspend fun rows(id: String?, tv: Boolean = false): List<Row>? = catalogRows(id, tv)?.rows

    // History previously accepted positive native rows without a public episode UID.
    // Use its authenticated fallback instead of silently dropping any such row.
    suspend fun historyRows(id: String?): List<Row>? =
        catalogRows(id, false)?.takeIf { it.historyCompatible }?.rows

    private suspend fun catalogRows(id: String?, tv: Boolean): CatalogRows? {
        val key = positive(id) ?: return null
        val route = if (tv) "tv" else "anime"
        return episodes.get("$route/$key") {
            val raw = body("$route/episodes/$key") ?: return@get null
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return@get null
            if (array.length() > 5000) return@get null
            var historyCompatible = true
            val rows = (0 until array.length()).mapNotNull { i ->
                val ep = array.optJSONObject(i) ?: return@mapNotNull null
                val local = ep.optInt("episode").takeIf { it > 0 } ?: return@mapNotNull null
                if (ep.text("type") != "episode") {
                    if (ep.text("type") != "special") historyCompatible = false
                    return@mapNotNull null
                }
                val rowId = positive(ep.optJSONObject("ids")?.text("simkl_id"))
                if (rowId == null) {
                    historyCompatible = false
                    return@mapNotNull null
                }
                val tvdb = ep.optJSONObject("tvdb")
                val rating = ep.optJSONObject("ratings")?.optJSONObject("imdb")
                    ?.optDouble("rating", Double.NaN)?.takeIf { it.isFinite() && it > 0 && it <= 10 }
                val season = if (tv) ep.optInt("season", -1).takeIf { it > 0 }
                    else tvdb?.optInt("season", -1)?.takeIf { it >= 0 }
                val number = if (tv) local else tvdb?.optInt("episode")?.takeIf { it > 0 }
                Row(rowId, local, season, number, rating, ep.text("date"))
            }
            CatalogRows(rows, historyCompatible)
        }
    }

    /** Public TV redirect: no user token or application key is required. */
    suspend fun tvId(tmdb: String?, imdb: String?, known: String?,
        matches: suspend (String) -> Boolean): String? {
        val tmdbId = positive(tmdb)
        val suppliedImdb = imdb?.takeIf { it.matches(Regex("tt[0-9]+")) }
        if (tmdbId == null && suppliedImdb == null) return null
        suspend fun redirect(kind: String, value: String): String? =
            try {
                withTimeoutOrNull(5_000L) {
                    gate.withPermit {
                        val response = app.get("https://api.simkl.com/redirect",
                            params = mapOf("to" to "simkl", kind to value, "type" to "show"),
                            allowRedirects = false, timeout = 4L)
                        response.okhttpResponse.use {
                            redirectTarget(it.code, it.header("Location"), movie = false, allowAnime = false)?.first
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }

        // Share the redirect/detail flight without storing an unverified identity.
        suspend fun tmdbTitle(): Title? = tmdbId?.let { id ->
            details.get("tv-redirect/$id", retain = false) {
                detail(redirect("tmdb", id), tv = true)
            }?.title
        }

        // Keep the existing resolver/cache; overlap only a pending ID lookup
        // with the first SIMKL candidate. No episode lookup before cross-validation.
        val (imdbId, prefetched) = coroutineScope {
            val lookup = if (suppliedImdb == null && tmdbId != null)
                async(start = CoroutineStart.UNDISPATCHED) {
                    ElevateIdResolver.imdbForTmdb(tmdbId, false, "EPISODE_RATINGS")
                } else null
            // The other provider may already have cached (or be resolving) this work.
            // In that case resolve the exact key first instead of starting another redirect.
            val pending = lookup != null && !lookup.isCompleted
            val reusable = pending && synchronized(tvIdentities.values) {
                tvIdentities.values.any { (key, entry) ->
                    key.startsWith("$tmdbId:") && System.currentTimeMillis() - entry.first in 0 until TTL
                } || tvIdentities.flights.keys.any { it.startsWith("$tmdbId:") }
            }
            val primary = if (pending && !reusable)
                async {
                    if (known != null) detail(known, tv = true)?.title else tmdbTitle()
                } else null
            (suppliedImdb ?: lookup?.await()) to primary
        }
        val cacheKey = "$tmdbId:$imdbId"
        suspend fun resolve(): String? {
            suspend fun verify(title: Title?): String? {
                val candidate = title?.takeIf {
                    (tmdbId == null || it.ids["tmdb"] == tmdbId) &&
                        (imdbId == null || it.ids["imdb"] == imdbId)
                } ?: return null
                return if (matches(candidate.id)) candidate.id else null
            }
            if (known != null) {
                verify(if (prefetched != null) prefetched.await()
                    else detail(known, tv = true)?.title)?.let { return it }
            }
            if (tmdbId != null) {
                verify(if (known == null && prefetched != null) prefetched.await()
                    else tmdbTitle())?.let { return it }
            }
            return imdbId?.let { verify(detail(redirect("imdb", it), tv = true)?.title) }
        }
        // Cache identities only when the current episode lookup has a matching row.
        val selected = tvIdentities.get(cacheKey) { resolve() } ?: return null
        if (matches(selected)) return selected
        // A cached/shared identity must also cover this caller's requested episodes.
        synchronized(tvIdentities.values) {
            if (tvIdentities.values[cacheKey]?.second == selected)
                tvIdentities.values.remove(cacheKey)
        }
        val retried = tvIdentities.get(cacheKey) { resolve() } ?: return null
        return if (matches(retried)) retried else null
    }

    fun cachedAnimeYear(id: String, season: Int?): Int? {
        fun dateYear(value: String?) = value?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2100 }
        val detail = synchronized(details.values) {
            details.values["anime/$id"]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }?.second
        }
        val rows = synchronized(episodes.values) {
            episodes.values["anime/$id"]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }?.second?.rows
        }.orEmpty()
        // A franchise entry may cover more than one numbered TVDB season.
        if (season != null) rows.filter { it.season == season && it.episode == 1 }
            .mapNotNull { dateYear(it.date) }.distinct().singleOrNull()?.let { return it }
        return detail?.title?.year ?: rows.firstOrNull { it.local == 1 }?.let { dateYear(it.date) }
    }

    fun cachedHistoryTitle(id: Int): Title? = synchronized(details.values) {
        details.values["anime/$id"]?.takeIf {
            System.currentTimeMillis() - it.first in 0 until TTL
        }?.second?.title
    }

    /** Reuse already loaded franchise titles as discovery hints, never as episode proof. */
    fun cachedHistoryTitles(seed: String?, tvdb: String?, imdb: String): List<Title> {
        val id = positive(seed) ?: return emptyList()
        val detail = synchronized(details.values) {
            details.values["anime/$id"]?.takeIf {
                System.currentTimeMillis() - it.first in 0 until TTL
            }?.second
        } ?: return emptyList()
        return (listOf(detail.title) + detail.relations).filter {
            it.ids["imdb"] == imdb && (tvdb == null || it.ids["tvdb"] == tvdb) &&
                it.type != "movie"
        }.distinctBy { it.id }
    }

    /** Rating-only batch index; the shared playback/history resolver stays unchanged. */
    suspend fun ratingIndex(detail: Detail, tvdb: String, imdb: String,
        wanted: Set<Pair<Int, Int>>): Map<Pair<Int, Int>, Hit> = coroutineScope {
        if (wanted.isEmpty()) return@coroutineScope emptyMap()
        val candidates = (listOf(detail.title) + detail.relations).filter {
            it.ids["tvdb"] == tvdb && it.ids["imdb"] == imdb && it.type != "movie"
        }.distinctBy { it.id }
        if (candidates.size > 24) return@coroutineScope emptyMap()
        val hits = mutableMapOf<Pair<Int, Int>, Hit>()
        val ambiguous = mutableSetOf<Pair<Int, Int>>()
        var missing = 0
        for (batch in candidates.chunked(3)) {
            val loaded = batch.map { title -> async { title to rows(title.id) } }.awaitAll()
            for ((title, values) in loaded) {
                if (values == null) { missing++; continue }
                for (row in values) {
                    val season = row.season ?: continue
                    val episode = row.episode ?: continue
                    val key = season to episode
                    if (key !in wanted || key in ambiguous) continue
                    if (hits.putIfAbsent(key, Hit(title, row)) != null) {
                        hits.remove(key)
                        ambiguous.add(key)
                    }
                }
            }
        }
        // Do not assert uniqueness across an unavailable catalog.
        if (missing == 0) hits else emptyMap()
    }

    /** Do not infer identity from a shared IMDb/TMDB id, or choose among duplicate coordinates. */
    suspend fun find(seed: String?, tvdb: String?, season: Int, episode: Int): Hit? {
        val id = positive(seed) ?: return null
        if (tvdb == null || season <= 0 || episode <= 0) return null
        return franchiseHits.get("franchise/$id/$tvdb/$season/$episode") {
            findUncached(id, tvdb, season, episode)
        }
    }

    private suspend fun findUncached(seed: String, tvdb: String, season: Int, episode: Int): Hit? {

        val detail = detail(seed)?.takeIf { it.title.ids["tvdb"] == tvdb } ?: run {
            return null
        }
        val candidates = (listOf(detail.title) + detail.relations)
            .filter { it.ids["tvdb"] == tvdb && it.type != "movie" }.distinctBy { it.id }
        if (candidates.size > 24) return null
        val matches = ArrayList<Hit>()
        for (batch in candidates.chunked(3)) {
            val results = coroutineScope { batch.map { candidate ->
                async { candidate to rows(candidate.id) }
            }.awaitAll() }
            for ((candidate, rows) in results) {
                if (rows == null) {
                    return null
                }
                for (row in rows) if (row.season == season && row.episode == episode) {
                    matches.add(Hit(candidate, row))
                    if (matches.size > 1) {
                        return null
                    }
                }
            }
        }
        return matches.singleOrNull()
    }

}
