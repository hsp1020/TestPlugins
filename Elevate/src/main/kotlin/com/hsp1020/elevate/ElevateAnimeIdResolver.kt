package com.hsp1020.elevate

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONArray

/** Shared AIOStreams title ID mapping; no dependency on the StremioC plugin. */
internal object ElevateAnimeIdResolver {
    val kitsuHosts = listOf("https://kitsu.io/api/edge", "https://kitsu.app/api/edge")
    private val crosswalkHosts = kitsuHosts.asReversed()

    internal data class TmdbRange(val season: Int, val start: Int, val end: Int?)
    internal data class TvdbRange(val season: Int, val start: Int, val end: Int?, val offset: Int)
    internal data class Mapping(
        val kitsu: String?, val mal: String?, val anilist: String?,
        val imdb: String?, val tmdb: String?, val fromEpisode: Int? = null,
        val simkl: String? = null, val tvdb: String? = null,
        val tvdbSeason: Int? = null, val tmdbSeason: Int? = null,
        val traktSeason: Int? = null,
        val imdbSeason: Int? = null, val tmdbFromEpisode: Int? = null,
        val tmdbRanges: List<TmdbRange> = emptyList(),
        val tvdbFromEpisode: Int? = null, val tvdbAbsoluteOrder: Boolean? = null,
        val tvdbRanges: List<TvdbRange> = emptyList(),
        val imdbFromEpisode: Int? = null, val traktFromEpisode: Int? = null,
        val alternateImdbId: String? = null,
        val animeYear: Int? = null, val title: String? = null, val synonyms: List<String> = emptyList()
    ) {
        // IMDb S/E belongs to the nested IMDb object, not the merged catalog ID.
        val episodeImdb: String? get() = alternateImdbId ?: imdb
        fun matchesSeason(season: Int): Boolean =
            ElevateWatchHistoryRules.consistentSeason(season,
                listOf(imdbSeason, tvdbSeason, tmdbSeason, traktSeason))
    }
    /** Only supplement a season when both results identify the same anime title. */
    fun supplementSeason(primary: Mapping, other: Mapping?): Mapping {
        if (other == null) return primary
        val anime = listOf(primary.kitsu to other.kitsu, primary.mal to other.mal,
            primary.anilist to other.anilist)
        val claims = anime + listOf(primary.imdb to other.imdb, primary.tmdb to other.tmdb,
            primary.tvdb to other.tvdb, primary.simkl to other.simkl,
            primary.alternateImdbId to other.alternateImdbId)
        if (anime.none { (a, b) -> a != null && a == b } ||
            claims.any { (a, b) -> a != null && b != null && a != b }) return primary
        val seasons = listOf(primary.imdbSeason to other.imdbSeason,
            primary.tvdbSeason to other.tvdbSeason, primary.tmdbSeason to other.tmdbSeason,
            primary.traktSeason to other.traktSeason)
        if (seasons.any { (a, b) -> a != null && b != null && a != b }) return primary
        return primary.copy(
            kitsu = primary.kitsu ?: other.kitsu, mal = primary.mal ?: other.mal,
            anilist = primary.anilist ?: other.anilist, imdb = primary.imdb ?: other.imdb,
            tmdb = primary.tmdb ?: other.tmdb, simkl = primary.simkl ?: other.simkl,
            tvdb = primary.tvdb ?: other.tvdb, tvdbSeason = primary.tvdbSeason ?: other.tvdbSeason,
            tmdbSeason = primary.tmdbSeason ?: other.tmdbSeason,
            imdbSeason = primary.imdbSeason ?: other.imdbSeason,
            traktSeason = primary.traktSeason ?: other.traktSeason,
            alternateImdbId = primary.alternateImdbId ?: other.alternateImdbId,
            animeYear = primary.animeYear ?: other.animeYear, title = primary.title ?: other.title,
            synonyms = (primary.synonyms + other.synonyms).distinct().take(48),
            imdbFromEpisode = if (primary.episodeImdb == (primary.alternateImdbId ?: other.alternateImdbId ?: primary.imdb ?: other.imdb))
                primary.imdbFromEpisode ?: other.imdbFromEpisode.takeIf { other.episodeImdb == primary.episodeImdb }
            else other.imdbFromEpisode)
    }

    private fun Mapping.hasIds(required: Set<String>): Boolean = required.all {
        when (it) {
            "mal" -> mal != null
            "anilist" -> anilist != null
            "kitsu" -> kitsu != null
            else -> false
        }
    }

    internal data class VerifiedEpisode(val mapping: Mapping, val localEpisode: Int,
        val via: String)
    internal data class EpisodeMapping(val mal: String?, val anilist: String?, val episode: Int,
        val kitsu: String? = null, val season: Int? = null,
        val imdb: String? = null, val tmdb: String? = null,
        val imdbSeason: Int? = null, val tmdbSeason: Int? = null,
        val tmdbFromEpisode: Int? = null)

    private const val POSITIVE_TTL = 86_400_000L
    private const val MISSING_TTL = 900_000L
    private val hosts = listOf(
        "aiostreams.elfhosted.com", "aiostreams.fortheweak.cloud",
        "aiostreamsfortheweebsstable.midnightignite.me",
        "aio.atbphosting.com", "aiostreams.stremio.ru", "aiostreams.viren070.me"
    )
    private data class KitsuApiEntry(val root: JSONObject, val at: Long, val ttl: Long)
    private val kitsuApiCache = object : LinkedHashMap<String, KitsuApiEntry>(96, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KitsuApiEntry>) =
            size > 96
    }
    private val kitsuApiFlights = mutableMapOf<String, Deferred<JSONObject?>>()
    private val verifiedCache = object : LinkedHashMap<String, Pair<Long, VerifiedEpisode?>>(48, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, VerifiedEpisode?>>) = size > 96
    }
    private val verifiedFlights = mutableMapOf<String, Deferred<VerifiedEpisode?>>()
    private val limiter = Semaphore(10)
    private val kitsuLimiter = Semaphore(5)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flights = mutableMapOf<String, Deferred<Mapping?>>()
    // Only transport is shared; every caller still validates and caches its own mapping.
    private val rawFlights = mutableMapOf<String, CompletableDeferred<Pair<Int, String>?>>()
    // Small cross-policy window for the same successful HTTP query; each
    // caller still validates its own Mapping. At most 8 * 16 KiB of characters.
    private val rawMappings = LinkedHashMap<String, ElevateMetadataDiskCache.Entry>(8, .75f, true)

    private suspend fun mappingHttp(url: String): Pair<Int, String> {
        val (flight, owner) = synchronized(rawFlights) {
            rawFlights[url]?.let { it to false }
                ?: (CompletableDeferred<Pair<Int, String>?>().also { rawFlights[url] = it } to true)
        }
        suspend fun request(): Pair<Int, String> {
            val response = app.get(url, timeout = 5L)
            return response.code to response.text
        }
        if (!owner) {
            val shared = flight.await()
            // Failed or malformed shared responses retain the independent host request.
            if (shared != null && shared.first in 200..299 &&
                runCatching { JSONObject(shared.second) }.isSuccess) return shared
            return request()
        }
        var result: Pair<Int, String>? = null
        try {
            return request().also { result = it }
        } finally {
            synchronized(rawFlights) {
                if (rawFlights[url] === flight) rawFlights.remove(url)
            }
            flight.complete(result)
        }
    }
    private val cache = object : LinkedHashMap<String, Pair<Long, Mapping?>>(48, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Mapping?>>) =
            size > 96
    }

    suspend fun resolve(source: String, rawId: String, origin: String? = null): Mapping? {
        val field = ElevateMediaIdentity.animeSourceField(source) ?: return null
        val id = rawId.removePrefix(source + ":").substringBefore(':')
            .toLongOrNull()?.takeIf { it > 0L }?.toString() ?: return null
        return resolveByField(field, id, null, trace = origin)
    }

    /** Season watch-history lookups may use verified TVDB/Simkl-only mappings.
     * The existing resolver methods keep their original anime-ID contract. */
    suspend fun resolveTrackingSource(source: String, rawId: String): Mapping? {
        val field = ElevateMediaIdentity.animeSourceField(source) ?: return null
        val id = rawId.removePrefix(source + ":").substringBefore(':')
            .toLongOrNull()?.takeIf { it > 0L }?.toString() ?: return null
        return resolveByField(field, id, null, allowTrackerOnly = true)
    }

    suspend fun resolveTrackingImdbSeason(rawId: String, season: Int): Mapping? {
        val id = rawId.takeIf { it.matches(Regex("tt[0-9]+")) } ?: return null
        if (season <= 0) return null
        return resolveByField("imdbId", id, season, allowTrackerOnly = true)
    }

    /** History-only episode lookup: accept IMDb coordinates even when TVDB is absent. */
    suspend fun resolveTrackingImdbEpisode(imdb: String, season: Int, episode: Int): Mapping? {
        if (!imdb.matches(Regex("tt[0-9]+")) || season <= 0 || episode <= 0) return null
        return resolveByField("imdbId", imdb, season, allowTrackerOnly = true,
            trace = "HISTORY_SPLIT", episode = episode)?.takeIf {
            it.episodeImdb == imdb && it.imdbSeason == season &&
                (it.imdbFromEpisode ?: Int.MAX_VALUE) <= episode
        }
    }

    /** History-only TMDB lookup. The caller proves the display-to-TMDB axis first. */
    suspend fun resolveTrackingTmdbEpisode(rawId: String, season: Int, episode: Int): Mapping? {
        val id = rawId.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return null
        if (season <= 0 || episode <= 0) return null
        return resolveByField("themoviedbId", id, season, allowTrackerOnly = true,
            trace = "HISTORY_SPLIT", episode = episode)?.takeIf {
            it.tmdb == id && it.tmdbSeason == season &&
                (it.tmdbFromEpisode ?: 1) <= episode
        }
    }

    // Native Kitsu crosswalks are separate from the Stremio Kitsu metadata API.
    // Retain only small ID sets and share the existing limiter / same-request flights.
    private val kitsuCrosswalk = object : LinkedHashMap<String, Pair<Long, Map<String, Set<String>>>>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Map<String, Set<String>>>>) =
            size > 48
    }
    private val kitsuCrosswalkFlights = mutableMapOf<String, Deferred<Map<String, Set<String>>?>>()

    private suspend fun nativeKitsuCrosswalk(key: String, path: String,
        params: Map<String, String>, reverse: Boolean): Map<String, Set<String>> {
        val task = synchronized(kitsuCrosswalk) {
            kitsuCrosswalk[key]?.takeIf { System.currentTimeMillis() - it.first in 0 until POSITIVE_TTL }
                ?.let { return it.second }
            kitsuCrosswalkFlights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                val result = try {
                    withTimeoutOrNull(10_000L) {
                        kitsuLimiter.withPermit {
                            var found: Map<String, Set<String>>? = null
                            for (host in crosswalkHosts) {
                                try {
                                    val response = app.get("$host/$path", params = params, timeout = 4L)
                                    if (response.code !in 200..299) {
                                        response.okhttpResponse.close()
                                        continue
                                    }
                                    val root = JSONObject(response.text)
                                    // Do not assert uniqueness using an incomplete page.
                                    if (root.optJSONObject("links")?.optString("next")
                                            ?.takeUnless { it.isBlank() || it == "null" } != null) continue
                                    val rows = root.optJSONArray("data") ?: continue
                                    val ids = linkedMapOf<String, MutableSet<String>>()
                                    for (i in 0 until rows.length()) {
                                        val row = rows.optJSONObject(i) ?: continue
                                        val attrs = row.optJSONObject("attributes") ?: continue
                                        val provider = when (attrs.optString("externalSite")) {
                                            "myanimelist/anime" -> "mal"
                                            "anilist/anime" -> "anilist"
                                            else -> continue
                                        }
                                        val external = attrs.optString("externalId").toLongOrNull()
                                            ?.takeIf { it > 0 }?.toString() ?: continue
                                        if (reverse) {
                                            if (attrs.optString("externalSite") != params["filter[externalSite]"] ||
                                                external != params["filter[externalId]"]) continue
                                            val item = row.optJSONObject("relationships")?.optJSONObject("item")
                                                ?.optJSONObject("data") ?: continue
                                            if (item.optString("type") != "anime") continue
                                            val local = item.optString("id").toLongOrNull()
                                                ?.takeIf { it > 0 }?.toString() ?: continue
                                            ids.getOrPut("kitsu") { linkedSetOf() }.add(local)
                                        } else ids.getOrPut(provider) { linkedSetOf() }.add(external)
                                    }
                                    found = ids.mapValues { it.value.toSet() }
                                    break
                                } catch (e: CancellationException) { throw e }
                                  catch (_: Exception) {}
                            }
                            found
                        }
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { null }
                if (result != null) synchronized(kitsuCrosswalk) {
                    kitsuCrosswalk[key] = System.currentTimeMillis() to result
                }
                result
            }.also { pending ->
                kitsuCrosswalkFlights[key] = pending
                pending.invokeOnCompletion { synchronized(kitsuCrosswalk) {
                    if (kitsuCrosswalkFlights[key] === pending) kitsuCrosswalkFlights.remove(key)
                } }
            }
        }
        task.start()
        return task.await().orEmpty()
    }

    suspend fun kitsuTrackingIds(kitsu: String): Map<String, String> {
        val id = kitsu.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return emptyMap()
        return nativeKitsuCrosswalk("kitsu:$id", "anime/$id/mappings",
            mapOf("page[limit]" to "20"), false).mapNotNull { (provider, ids) ->
            ids.singleOrNull()?.let { provider to it }
        }.toMap()
    }

    suspend fun kitsuTrackingCandidates(provider: String, rawId: String): Set<String> {
        val id = rawId.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return emptySet()
        val site = when (provider) {
            "mal" -> "myanimelist/anime"
            "anilist" -> "anilist/anime"
            else -> return emptySet()
        }
        return nativeKitsuCrosswalk("$provider:$id", "mappings",
            mapOf("filter[externalSite]" to site, "filter[externalId]" to id,
                "include" to "item", "page[limit]" to "20"), true)["kitsu"].orEmpty()
    }

    /** Resolve an IMDb title at the selected season, independently of StremioC. */
    suspend fun resolveImdbSeason(rawId: String, season: Int, origin: String? = null): Mapping? {
        val id = rawId.takeIf { it.matches(Regex("tt[0-9]+")) } ?: return null
        if (season <= 0) return null
        return resolveByField("imdbId", id, season, trace = origin, allowSplitSeasons = true)
    }

    /** Optional reuse for source-unavailable seasons; never starts a network request. */
    fun cachedImdbSeason(imdb: String, season: Int): Mapping? = synchronized(cache) {
        cache["imdbId:$imdb:$season:episode-mapping"]?.takeIf {
            System.currentTimeMillis() - it.first in 0 until POSITIVE_TTL
        }?.second
    }

    /** Catalog bridge only: keep caller's tracker identity separate from the returned catalog. */
    suspend fun resolveImdbCatalogEpisode(imdb: String, season: Int, episode: Int): Mapping? {
        if (!imdb.matches(Regex("tt[0-9]+")) || season <= 0 || episode <= 0) return null
        fun coordinate(mapping: Mapping): Pair<Int, Int>? {
            if (mapping.episodeImdb != imdb || mapping.imdbSeason != season ||
                mapping.tvdbAbsoluteOrder != false || mapping.tvdbRanges.isNotEmpty()) return null
            val start = mapping.imdbFromEpisode ?: return null
            val tvdbStart = mapping.tvdbFromEpisode ?: return null
            val tvdbSeason = mapping.tvdbSeason ?: return null
            if (episode < start) return null
            val number = tvdbStart.toLong() + episode - start
            return if (number in 1L..Int.MAX_VALUE.toLong()) tvdbSeason to number.toInt() else null
        }
        val exact = resolveByField("imdbId", imdb, season, allowTrackerOnly = true, episode = episode)
        if (exact?.simkl != null && coordinate(exact) != null) return exact
        val anchor = exact?.takeIf { coordinate(it) != null } ?: resolveImdbSeason(imdb, season)
            ?: return null
        val parent = anchor.tvdb ?: return null
        val target = coordinate(anchor) ?: return null
        return resolveTvdbEpisode(parent, target.first, target.second)?.takeIf {
            it.simkl != null && coordinate(it) == target
        }
    }

    /** Resolve a specific TVDB episode without confusing split anime cours. */
    suspend fun resolveTvdbEpisode(rawId: String, season: Int, episode: Int, origin: String? = null): Mapping? {
        val id = rawId.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return null
        if (season <= 0 || episode <= 0) return null
        return resolveByField("thetvdbId", id, season,
            allowTrackerOnly = true, trace = origin, episode = episode)?.takeIf {
            it.tvdb == id && it.tvdbSeason == season &&
                it.tvdbAbsoluteOrder == false && it.kitsu != null &&
                (it.tvdbFromEpisode == null || episode >= it.tvdbFromEpisode)
        }
    }

    /** Same AIOStreams flight/cache as title and season mapping, with episode offset retained. */
    suspend fun resolveEpisode(
        imdb: String?, mal: String?, anilist: String?, kitsu: String?,
        season: Int?, episode: Int, trace: String? = null
    ): EpisodeMapping? {
        if (episode <= 0) {

            return null
        }
        val (field, raw) = when {
            imdb != null -> "imdbId" to imdb
            mal != null -> "malId" to mal
            anilist != null -> "anilistId" to anilist
            kitsu != null -> "kitsuId" to kitsu
            else -> {

                return null
            }
        }
        val id = if (field == "imdbId")
            raw.takeIf { it.matches(Regex("tt[0-9]+")) }
        else raw.toLongOrNull()?.takeIf { it > 0L }?.toString()
        if (id == null) {

            return null
        }

        val mapped = resolveByField(field, id, if (field == "imdbId") season else null, trace = trace)
        if (mapped == null) {

            return null
        }
        val local = if (field == "imdbId" && mapped.fromEpisode != null)
            (episode - mapped.fromEpisode + 1).takeIf { it > 0 }
        else episode
        if (local == null) {

            return null
        }
        val result = EpisodeMapping(mapped.mal, mapped.anilist, local, mapped.kitsu,
            mapped.imdbSeason ?: mapped.tvdbSeason ?: mapped.tmdbSeason,
            mapped.episodeImdb, mapped.tmdb, mapped.imdbSeason, mapped.tmdbSeason,
            mapped.tmdbFromEpisode)

        return result
    }

    /** Verified episode-local identity. Never turn an unverified title-wide ID into a season ID. */
    suspend fun verifiedEpisode(imdb: String?, season: Int?, episode: Int,
        original: String? = null, feature: String = "UNKNOWN",
        provided: Mapping? = null, requiredIds: Set<String> = emptySet()): VerifiedEpisode? {
        val baseKey = listOf(imdb, season, episode, original).joinToString("|")
        val key = "$baseKey|${requiredIds.sorted().joinToString(",")}"
        val now = System.currentTimeMillis()
        fun report(stage: String, result: VerifiedEpisode? = null, extra: String = "") {
            ElevateAnimeTrace.emit(feature, stage) {
                "imdb=${ElevateAnimeTrace.id(imdb)} origin=${ElevateAnimeTrace.id(original)} " +
                    "s=$season e=$episode provided=${provided != null} " +
                    "required=${requiredIds.intersect(ElevateMediaIdentity.animePrefixes)} " +
                    "via=${result?.via} local=${result?.localEpisode} " +
                    "kitsu=${ElevateAnimeTrace.id(result?.mapping?.kitsu)} mal=${ElevateAnimeTrace.id(result?.mapping?.mal)} " +
                    "ani=${ElevateAnimeTrace.id(result?.mapping?.anilist)} simkl=${ElevateAnimeTrace.id(result?.mapping?.simkl)} $extra"
            }
        }
        if (episode <= 0) {
            report("VERIFY_SKIP", extra = "reason=INVALID_EPISODE")
            return null
        }
        val flight = synchronized(verifiedCache) {
            verifiedCache[baseKey]?.takeIf { now - it.first < 3_600_000L }
                ?.second?.takeIf { it.mapping.hasIds(requiredIds) }?.let {
                    report("VERIFY_CACHE", it, "scope=shared")
                    return it
                }
            verifiedCache[key]?.takeIf { now - it.first < if (it.second == null) 120_000L else 3_600_000L }
                ?.let {
                    report("VERIFY_CACHE", it.second, "scope=exact negative=${it.second == null}")
                    return it.second
                }
            verifiedFlights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                report("VERIFY_START")
                val source = original?.let { Regex("^(${ElevateMediaIdentity.animePrefixPattern}):([0-9]+)$").matchEntire(it) }
                // A supplied season mapping only replaces identity discovery. The
                // original ID / Kitsu episode confirmation is still mandatory.
                val supplied = provided
                val resolved = withTimeoutOrNull(20_000L) {
                    if (source != null) {
                        val kind = source.groupValues[1]
                        val id = source.groupValues[2]
                        val candidate = supplied?.takeIf {
                            when (kind) {
                                "kitsu" -> it.kitsu == id
                                "mal" -> it.mal == id
                                else -> it.anilist == id
                            }
                        }
                        val mapped = if (candidate == null) resolve(kind, id, feature)
                            else if (candidate.hasIds(requiredIds)) candidate
                            else supplementSeason(candidate, resolve(kind, id, feature))
                        if (mapped != null && when (kind) {
                            "kitsu" -> mapped.kitsu == id
                            "mal" -> mapped.mal == id
                            else -> mapped.anilist == id
                        }) VerifiedEpisode(mapped, episode, "ORIGINAL_${kind.uppercase()}")
                        else null
                    } else if (imdb != null && imdb.matches(Regex("tt[0-9]+")) &&
                        season != null && season >= 0) {
                        // The IMDb-form Kitsu metadata carries exact S/E -> Kitsu local E pairs.
                        val exact = try {
                            val meta = kitsuApiRoot(imdb)?.optJSONObject("meta")
                            val videos = meta?.optJSONArray("videos")
                            (0 until (videos?.length() ?: 0)).mapNotNull { index ->
                                val v = videos?.optJSONObject(index) ?: return@mapNotNull null
                                if (v.optInt("season", -1) != season ||
                                    v.optInt("episode", v.optInt("number", -1)) != episode) return@mapNotNull null
                                val id = v.optString("kitsu_id").toLongOrNull()?.takeIf { it > 0 }
                                    ?.toString() ?: return@mapNotNull null
                                val local = v.optInt("kitsuEpisode").takeIf { it > 0 }
                                    ?: return@mapNotNull null
                                id to local
                            }.distinct().singleOrNull()
                        } catch (cancelled: CancellationException) { throw cancelled }
                          catch (_: Exception) { null }
                        report("VERIFY_KITSU_COORD", extra = "exact=${exact != null} local=${exact?.second}")
                        if (exact != null) {
                            val candidate = supplied?.takeIf { it.kitsu == exact.first && it.episodeImdb == imdb }
                            val m = if (candidate == null) resolve("kitsu", exact.first, feature)
                                else if (candidate.hasIds(requiredIds)) candidate
                                else supplementSeason(candidate, resolve("kitsu", exact.first, feature))
                            if (m != null && m.kitsu == exact.first)
                                return@withTimeoutOrNull VerifiedEpisode(m, exact.second, "KITSU_API_IMDB")
                        }
                        if (season == 0) return@withTimeoutOrNull null
                        suspend fun verifyRange(candidate: Mapping?): VerifiedEpisode? {
                            if (candidate?.kitsu == null) return null
                            val local = candidate.tvdbRanges.mapNotNull { r ->
                                val absolute = episode.toLong() - r.offset
                                if (r.season != season || absolute < r.start ||
                                    r.end != null && absolute > r.end ||
                                    absolute !in 1L..Int.MAX_VALUE.toLong()) null
                                else (candidate.tvdbFromEpisode?.let { episode - it + 1 }
                                    ?: absolute.toInt()).takeIf { it > 0 }
                            }.distinct().singleOrNull() ?: return null
                            if (!kitsuApiEpisodeExists(candidate.kitsu, local)) return null
                            val result = if (candidate.hasIds(requiredIds)) candidate else
                                supplementSeason(candidate, resolve("kitsu", candidate.kitsu, feature))
                            return VerifiedEpisode(result, local, "AIO_TVDB_RANGE")
                        }
                        val candidate = supplied?.takeIf { it.episodeImdb == imdb && it.matchesSeason(season) }
                        verifyRange(candidate)?.let { return@withTimeoutOrNull it }
                        val mapped = resolveByField("imdbId", imdb, season, trace = feature, allowSplitSeasons = true)
                        if (mapped != candidate) verifyRange(mapped)?.let { return@withTimeoutOrNull it }
                        val tvdbId = mapped?.tvdb
                        if (tvdbId != null) {
                            val tvdb = resolveTvdbEpisode(tvdbId, season, episode, feature)
                            val local = if (tvdb != null && tvdb.tvdb == tvdbId &&
                                tvdb.tvdbSeason == season && tvdb.tvdbAbsoluteOrder == false)
                                (episode - (tvdb.tvdbFromEpisode ?: 1) + 1).takeIf { it > 0 } else null
                            if (local != null && tvdb != null && tvdb.kitsu != null &&
                                kitsuApiEpisodeExists(tvdb.kitsu, local)) {
                                val checked = resolve("kitsu", tvdb.kitsu, feature)
                                if (checked != null && checked.tvdb == tvdbId &&
                                    checked.tvdbSeason == season)
                                    return@withTimeoutOrNull VerifiedEpisode(checked, local, "AIO_TVDB")
                            }
                        }
                        val simkl = try { withTimeoutOrNull(4_000L) {
                            val seed = listOfNotNull(mapped, supplied).firstOrNull {
                                it.imdb == imdb && it.simkl != null && it.tvdb != null
                            } ?: resolveByField("imdbId", imdb, null, trace = feature, allowTrackerOnly = true)
                                ?.takeIf { it.imdb == imdb && it.simkl != null && it.tvdb != null }
                            val parent = seed?.tvdb
                            if (parent != null) simklEpisode(seed, imdb, parent, season, episode, requiredIds)
                            else null
                        } } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        simkl?.let { return@withTimeoutOrNull it }
                        if (tvdbId != null && mapped != null && mapped.kitsu != null) {
                            franchiseEpisode(mapped.kitsu, tvdbId, mapped.tvdbSeason, season, episode, feature)
                        } else null
                    } else null
                }
                // Only explicit cached no-mapping responses establish absence.
                val confirmedMissing = resolved == null && if (source != null) {
                    val field = when (source.groupValues[1]) {
                        "kitsu" -> "kitsuId"
                        "mal" -> "malId"
                        else -> "anilistId"
                    }
                    knownMissingMapping("$field:${source.groupValues[2]}")
                } else if (imdb != null && season != null && season >= 0) {
                    val kitsuApiMissing = synchronized(kitsuApiCache) {
                        kitsuApiCache[imdb]?.let { it.root.optString("err") == "not found" &&
                            System.currentTimeMillis() - it.at in 0 until it.ttl } == true
                    }
                    kitsuApiMissing && (season == 0 || knownMissingMapping("imdbId:$imdb:$season:episode-mapping"))
                } else false
                report("VERIFY_RESULT", resolved, "success=${resolved != null} confirmedMissing=$confirmedMissing")
                if (resolved != null || confirmedMissing) synchronized(verifiedCache) {
                    val entry = System.currentTimeMillis() to resolved
                    verifiedCache[key] = entry
                    // The same verified episode can satisfy another feature's
                    // smaller ID requirement without another verification.
                    if (resolved != null) {
                        val previous = verifiedCache[baseKey]?.second?.mapping
                        val previousIds = listOfNotNull(
                            previous?.mal?.let { "mal" },
                            previous?.anilist?.let { "anilist" },
                            previous?.kitsu?.let { "kitsu" }).toSet()
                        if (resolved.mapping.hasIds(previousIds)) verifiedCache[baseKey] = entry
                    }
                }
                resolved
            }.also { task ->
                verifiedFlights[key] = task
                task.invokeOnCompletion { synchronized(verifiedCache) {
                    if (verifiedFlights[key] === task) verifiedFlights.remove(key)
                } }
            }
        }
        flight.start()
        return flight.await().also { report("VERIFY_RETURN", it, "success=${it != null}") }
    }

    private fun knownMissingMapping(key: String): Boolean = synchronized(cache) {
        cache[key]?.let { it.second == null &&
            System.currentTimeMillis() - it.first in 0 until MISSING_TTL } == true
    }


    private suspend fun kitsuApiMeta(kitsu: String): JSONObject? = try {
        kitsuApiRoot(kitsu)?.optJSONObject("meta")?.takeIf {
            it.optString("id") == "kitsu:$kitsu" || it.optString("kitsu_id") == kitsu
        }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { null }

    private fun hasLocal(meta: JSONObject, kitsu: String, local: Int): Boolean {
        val videos = meta.optJSONArray("videos") ?: return false
        return (0 until videos.length()).count { index ->
            val v = videos.optJSONObject(index)
            v != null && v.optString("id") == "kitsu:$kitsu:$local" &&
                v.optInt("episode", v.optInt("number")) == local &&
                v.optInt("season", 1) > 0
        } == 1
    }

    private suspend fun kitsuApiEpisodeExists(kitsu: String, local: Int): Boolean =
        kitsuApiMeta(kitsu)?.let { hasLocal(it, kitsu, local) } == true

    private suspend fun simklEpisode(seed: Mapping?, imdb: String, tvdb: String,
        season: Int, episode: Int, required: Set<String>): VerifiedEpisode? {
        val hit = SimklCatalog.find(seed?.simkl, tvdb, season, episode) ?: return null
        val ids = hit.title.ids
        if (ids["imdb"] != imdb) return null
        val kitsu = ids["kitsu"] ?: return null
        val local = hit.row.local
        if (!kitsuApiEpisodeExists(kitsu, local)) return null
        fun matches(m: Mapping): Boolean =
            m.kitsu == kitsu && (m.simkl == null || m.simkl == hit.title.id) &&
                (m.tvdb == null || m.tvdb == tvdb) &&
                (m.imdb == null || m.imdb == imdb) &&
                (m.tmdb == null || ids["tmdb"] == null || m.tmdb == ids["tmdb"]) &&
                (m.mal == null || ids["mal"] == null || m.mal == ids["mal"]) &&
                (m.anilist == null || ids["anilist"] == null || m.anilist == ids["anilist"])
        // Only the selected title needs AIO's independent IMDb/TMDB coordinates.
        val mapped = seed?.takeIf(::matches) ?: resolve("kitsu", kitsu)
        if (mapped != null && !matches(mapped)) return null
        val result = mapped?.copy(mal = mapped.mal ?: ids["mal"],
            anilist = mapped.anilist ?: ids["anilist"], simkl = hit.title.id,
            tvdb = tvdb) ?: Mapping(kitsu, ids["mal"], ids["anilist"],
            ids["imdb"], ids["tmdb"], simkl = hit.title.id, tvdb = tvdb)
        return result.takeIf { it.hasIds(required) }?.let {
            VerifiedEpisode(it, local, "SIMKL_TVDB")
        }
    }

    /** Reuse an already verified episode without starting any request. */
    fun cachedVerifiedEpisode(imdb: String, season: Int, episode: Int): VerifiedEpisode? =
        synchronized(verifiedCache) {
            verifiedCache[listOf(imdb, season, episode, null).joinToString("|")]
                ?.takeIf { System.currentTimeMillis() - it.first in 0 until 3_600_000L }
                ?.second
        }

    /** Match the supplied episode to an independent mapping already in memory. */
    fun cachedSourceKitsuEpisode(imdb: String?, season: Int?, episode: Int?, raw: String?): Boolean {
        if (imdb == null || season == null || season <= 0 || episode == null || episode <= 0 ||
            raw == null) return false
        val exact = cachedVerifiedEpisode(imdb, season, episode)
        val now = System.currentTimeMillis()
        val tracker = synchronized(cache) {
            cache["imdbId:$imdb:$season:watch-history"]?.takeIf {
                now - it.first in 0 until POSITIVE_TTL
            }?.second
        }
        val mapped = cachedImdbSeason(imdb, season)
        if (exact == null && tracker == null && mapped == null) return false
        val source = sourceKitsuImdbIdentities(raw)?.takeIf { it.first == imdb }?.second ?: return false
        val (kitsu, local) = source[season to episode] ?: return false
        if (exact?.mapping?.kitsu != null)
            return exact.mapping.kitsu == kitsu && exact.localEpisode == local

        fun matches(candidate: Mapping?): Boolean {
            if (candidate == null || candidate.episodeImdb != imdb ||
                candidate.imdbSeason != season || candidate.kitsu != kitsu) return false
            val start = candidate.imdbFromEpisode ?: 1
            return episode >= start && source[season to start] == (kitsu to 1) &&
                episode - start + 1 == local
        }
        return matches(tracker) || matches(mapped)
    }

    /** Cache-only subtitle hints; do not trigger mapping or metadata lookups. */
    suspend fun cachedSubtitleMapping(ids: ElevateMediaIdentity.Ids, season: Int?, episode: Int?): Mapping? {
        val imdb = ids.imdb
        if (imdb != null && season != null && episode != null)
            cachedVerifiedEpisode(imdb, season, episode)?.mapping?.let { return it }
        val original = ids.original?.split(':')
        if (original?.size == 2) {
            val field = ElevateMediaIdentity.animeSourceField(original[0])
            if (field != null) synchronized(cache) {
                cache["$field:${original[1]}"]?.takeIf {
                    System.currentTimeMillis() - it.first in 0 until POSITIVE_TTL
                }?.second
            }?.let { return it }
            if (field != null) resolveByField(field, original[1], null, cacheOnly = true)?.let { return it }
        }
        if (imdb != null && season != null) {
            val exact = if (episode != null) resolveByField("imdbId", imdb, season, allowSplitSeasons = true,
                episode = episode, cacheOnly = true) else null
            return (exact ?: cachedImdbSeason(imdb, season)
                ?: resolveByField("imdbId", imdb, season, allowSplitSeasons = true, cacheOnly = true))
                ?.takeIf { it.matchesSeason(season) && it.episodeImdb == imdb }
        }
        return null
    }

    suspend fun cachedKitsuYear(kitsu: String?, imdb: String?, season: Int?): Int? {
        suspend fun meta(key: String): JSONObject? {
            val memory = synchronized(kitsuApiCache) {
                kitsuApiCache[key]?.takeIf { System.currentTimeMillis() - it.at in 0 until it.ttl }?.root
            }
            return (memory ?: ElevateMetadataDiskCache.read("kitsuapi", key)?.let {
                runCatching { JSONObject(it.body) }.getOrNull()
            })?.optJSONObject("meta")
        }
        fun year(obj: JSONObject?, vararg fields: String): Int? = fields.firstNotNullOfOrNull { field ->
            obj?.optString(field)?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2100 }
        }
        fun first(meta: JSONObject?, sn: Int?): Int? {
            val videos = meta?.optJSONArray("videos") ?: return null
            return (0 until videos.length()).mapNotNull { i ->
                val v = videos.optJSONObject(i) ?: return@mapNotNull null
                if (v.optInt("episode", v.optInt("number", -1)) != 1 ||
                    sn != null && v.optInt("season", -1) != sn) null
                else year(v, "released", "firstAired", "airdate")
            }.distinct().singleOrNull()
        }
        if (kitsu != null) {
            val local = meta(kitsu)
            (year(local, "startDate", "released", "year", "releaseInfo") ?: first(local, null))?.let { return it }
        }
        return if (imdb != null && season != null) first(meta(imdb), season) else null
    }

    /** Exact source coordinates, for presentation-only episode metadata. */
    suspend fun kitsuApiImdbIdentities(imdb: String): Map<Pair<Int, Int>, Pair<String, Int>> =
        imdbIdentities(kitsuApiRoot(imdb))

    /** Optional page data; never treat it as an independently fetched API cache entry. */
    fun sourceKitsuImdbIdentities(raw: String?): Pair<String, Map<Pair<Int, Int>, Pair<String, Int>>>? {
        val root = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val imdb = root.optString("imdb").takeIf { it.matches(Regex("tt[0-9]+")) } ?: return null
        val at = root.optLong("at", -1)
        if (at <= 0 || System.currentTimeMillis() - at !in 0 until POSITIVE_TTL) return null
        return imdbIdentities(root).takeIf { it.isNotEmpty() }?.let { imdb to it }
    }

    private fun imdbIdentities(root: JSONObject?): Map<Pair<Int, Int>, Pair<String, Int>> {
        val videos = root?.optJSONObject("meta")?.optJSONArray("videos")
        return (0 until (videos?.length() ?: 0)).mapNotNull { index ->
            val row = videos?.optJSONObject(index) ?: return@mapNotNull null
            val season = row.optInt("season", -1)
            val episode = row.optInt("episode", row.optInt("number", -1))
            val kitsu = row.optString("kitsu_id").toLongOrNull()?.takeIf { it > 0 }?.toString()
            val local = row.optInt("kitsuEpisode")
            if (season <= 0 || episode <= 0 || kitsu == null || local <= 0) null
            else (season to episode) to (kitsu to local)
        }.groupBy({ it.first }, { it.second }).mapNotNull { (key, values) ->
            values.distinct().singleOrNull()?.let { key to it }
        }.toMap()
    }

    private suspend fun franchiseEpisode(seed: String, tvdb: String, seedSeason: Int?,
        season: Int, episode: Int, feature: String): VerifiedEpisode? {
        val preferred = when {
            seedSeason != null && season > seedSeason -> "Sequel"
            seedSeason != null && season < seedSeason -> "Prequel"
            else -> null
        }
        val visited = mutableSetOf(seed)
        var frontier = listOf(seed)
        for (depth in 0..5) {
            val links = mutableListOf<Pair<String, String>>()
            val matches = mutableListOf<VerifiedEpisode>()
            for (id in frontier) {
                val meta = kitsuApiMeta(id) ?: continue
                if (depth > 0) {
                    val candidate = resolve("kitsu", id)
                    val local = if (candidate != null && candidate.kitsu == id &&
                        candidate.tvdb == tvdb && candidate.tvdbSeason == season &&
                        candidate.tvdbAbsoluteOrder == false)
                        (episode - (candidate.tvdbFromEpisode ?: 1) + 1).takeIf { it > 0 }
                        else null
                    if (local != null && hasLocal(meta, id, local))
                        matches.add(VerifiedEpisode(candidate!!, local, "KITSU_API_FRANCHISE"))
                }
                if (depth == 5) continue
                val array = meta.optJSONArray("links") ?: continue
                for (index in 0 until array.length()) {
                    val link = array.optJSONObject(index) ?: continue
                    if (!link.optString("category").equals("Franchise", true)) continue
                    val relation = when {
                        link.optString("name").startsWith("Sequel:", true) -> "Sequel"
                        link.optString("name").startsWith("Prequel:", true) -> "Prequel"
                        else -> continue
                    }
                    val next = link.optString("url").removePrefix("stremio:///detail/series/kitsu:")
                    if (!link.optString("url").startsWith("stremio:///detail/series/kitsu:") ||
                        next.toLongOrNull()?.let { it > 0 } != true) continue
                    links.add(next to relation)
                }
            }
            if (matches.size > 1) {
                return null
            }
            if (matches.size == 1) return matches.single()
            if (depth == 5) break
            val next = mutableListOf<String>()
            for ((id, _) in (if (preferred == null) links else
                links.sortedBy { if (it.second == preferred) 0 else 1 })) {
                if (id in visited) continue
                if (visited.size >= 12) {
                    return null
                }
                visited.add(id)
                next.add(id)
            }
            if (next.isEmpty()) break
            frontier = next
        }
        return null
    }

    /** Keep only fields read by the episode and franchise mapping paths. */
    private fun compactKitsuApiResponse(root: JSONObject, imdb: Boolean): JSONObject {
        val result = JSONObject()
        if (root.optString("err") == "not found") result.put("err", "not found")
        val meta = root.optJSONObject("meta") ?: return result
        val compact = JSONObject()
        fun copyFields(from: JSONObject, to: JSONObject, fields: List<String>) {
            for (field in fields) {
                val value = from.opt(field)
                if (value is String || value is Number) to.put(field, value)
            }
        }
        if (!imdb) copyFields(meta, compact, listOf("id", "kitsu_id", "year", "releaseInfo", "released", "startDate"))
        val fields = if (imdb)
            listOf("season", "episode", "number", "kitsu_id", "kitsuEpisode", "absoluteEpisode", "released", "firstAired", "airdate")
        else listOf("id", "season", "episode", "number", "absoluteEpisode", "released", "firstAired", "airdate")
        val videos = meta.optJSONArray("videos")
        if (videos != null) {
            val rows = JSONArray()
            for (i in 0 until videos.length()) {
                val video = videos.optJSONObject(i) ?: continue
                rows.put(JSONObject().also { copyFields(video, it, fields) })
            }
            compact.put("videos", rows)
        }
        if (!imdb) {
            val links = meta.optJSONArray("links")
            val related = JSONArray()
            for (i in 0 until (links?.length() ?: 0)) {
                val link = links?.optJSONObject(i) ?: continue
                if (!link.optString("category").equals("Franchise", true)) continue
                val relation = when {
                    link.optString("name").startsWith("Sequel:", true) -> "Sequel:"
                    link.optString("name").startsWith("Prequel:", true) -> "Prequel:"
                    else -> continue
                }
                val url = link.optString("url")
                val prefix = "stremio:///detail/series/kitsu:"
                if (!url.startsWith(prefix) ||
                    url.removePrefix(prefix).toLongOrNull()?.let { it > 0 } != true) continue
                related.put(JSONObject().put("category", "Franchise")
                    .put("name", relation).put("url", url))
            }
            if (related.length() > 0) compact.put("links", related)
        }
        return result.put("meta", compact)
    }

    /** Cache only mapping fields, not the full source metadata. */
    private suspend fun kitsuApiRoot(key: String): JSONObject? {
        val imdb = key.matches(Regex("tt[0-9]+"))
        if (!imdb && key.toLongOrNull()?.let { it > 0 } != true) return null
        val flight = synchronized(kitsuApiCache) {
            kitsuApiCache[key]?.takeIf { System.currentTimeMillis() - it.at in 0 until it.ttl }?.let {
                return it.root
            }
            kitsuApiFlights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                ElevateMetadataDiskCache.read("kitsuapi", key)?.let { disk ->
                    runCatching { compactKitsuApiResponse(JSONObject(disk.body), imdb) }.getOrNull()?.let { root ->
                        val body = root.toString()
                        if (body != disk.body)
                            ElevateMetadataDiskCache.write("kitsuapi", key, body, disk.ttlMs, disk.at)
                        synchronized(kitsuApiCache) {
                            kitsuApiCache[key] = KitsuApiEntry(root, disk.at, disk.ttlMs)
                        }
                        return@async root
                    }
                }
                try {
                    withTimeoutOrNull(10_000L) {
                        val source = if (imdb) key else "kitsu:$key"
                        val response = kitsuLimiter.withPermit {
                            limiter.withPermit {
                                app.get("https://anime-kitsu.strem.fun/meta/series/$source.json", timeout = 8L)
                            }
                        }
                        val root = compactKitsuApiResponse(JSONObject(response.text), imdb)
                        val body = root.toString()
                        val missing = response.code in setOf(200, 404) && root.optString("err") == "not found"
                        if (response.code != 200 && !missing) {
                            return@withTimeoutOrNull null
                        }
                        val meta = root.optJSONObject("meta")
                        val videos = meta?.optJSONArray("videos")
                        val matchedId = meta?.optString("id") == "kitsu:$key" ||
                            meta?.optString("kitsu_id") == key
                        val useful = (0 until (videos?.length() ?: 0)).any { index ->
                            val v = videos?.optJSONObject(index) ?: return@any false
                            val number = v.optInt("episode", v.optInt("number"))
                            number > 0 && if (imdb) {
                                v.optInt("season", -1) >= 0 &&
                                    (v.optInt("absoluteEpisode") > 0 ||
                                        (v.optString("kitsu_id").toLongOrNull()?.let { it > 0 } == true &&
                                            v.optInt("kitsuEpisode") > 0))
                            } else v.optInt("absoluteEpisode") > 0 ||
                                (matchedId && v.optString("id") == "kitsu:$key:$number" &&
                                    v.optInt("season", 1) > 0)
                        } || (!imdb && matchedId && (meta?.optJSONArray("links")?.length() ?: 0) > 0)
                        val ttl = when {
                            useful -> POSITIVE_TTL
                            missing -> MISSING_TTL
                            else -> 0L
                        }
                        if (ttl > 0L) {
                            if (body.toByteArray(Charsets.UTF_8).size <= 2 * 1024 * 1024) {
                                synchronized(kitsuApiCache) {
                                    kitsuApiCache[key] = KitsuApiEntry(root, System.currentTimeMillis(), ttl)
                                }
                                ElevateMetadataDiskCache.write("kitsuapi", key, body, ttl)
                            }
                        }
                        root
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) {
                      null
                  }
            }.also { task ->
                kitsuApiFlights[key] = task
                task.invokeOnCompletion {
                    synchronized(kitsuApiCache) {
                        if (kitsuApiFlights[key] === task) kitsuApiFlights.remove(key)
                    }
                }
            }
        }
        flight.start()
        return flight.await()
    }

    /** Kitsu Stremio metadata exposes per-episode absoluteEpisode; never infer offsets. */
    suspend fun kitsuApiAbsoluteEpisodes(
        rawId: String?, trace: String? = null
    ): Map<Int, Int> {
        val id = rawId?.removePrefix("kitsu:")?.substringBefore(':')
            ?.toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return emptyMap()
        val videos = kitsuApiRoot(id)?.optJSONObject("meta")?.optJSONArray("videos")
            ?: return emptyMap()
        return buildMap {
            for (n in 0 until videos.length()) {
                val video = videos.optJSONObject(n) ?: continue
                val local = video.optInt("episode").takeIf { it > 0 } ?: continue
                val absolute = video.optInt("absoluteEpisode").takeIf { it > 0 } ?: continue
                put(local, absolute)
            }
        }
    }

    /** IMDb-form Kitsu metadata preserves the addon season/episode alongside absoluteEpisode. */
    suspend fun kitsuApiImdbAbsolutes(imdb: String): Map<Pair<Int, Int>, Int> {
        if (!imdb.matches(Regex("tt[0-9]+"))) return emptyMap()
        val videos = kitsuApiRoot(imdb)?.optJSONObject("meta")?.optJSONArray("videos")
            ?: return emptyMap()
        return buildMap {
            for (i in 0 until videos.length()) {
                val video = videos.optJSONObject(i) ?: continue
                val season = video.optInt("season").takeIf { it >= 0 } ?: continue
                val number = video.optInt("episode", video.optInt("number"))
                    .takeIf { it > 0 } ?: continue
                val absolute = video.optInt("absoluteEpisode").takeIf { it > 0 } ?: continue
                put(season to number, absolute)
            }
        }
    }

    private suspend fun resolveByField(
        field: String, id: String, season: Int?, allowTrackerOnly: Boolean = false,
        trace: String? = null, allowSplitSeasons: Boolean = false, episode: Int? = null, cacheOnly: Boolean = false
    ): Mapping? {
        val queryKey = field + ":" + id + (season?.let { ":$it" } ?: "") +
            (episode?.let { ":episode=$it" } ?: "")
        val key = queryKey + (if (allowTrackerOnly) ":watch-history" else "") +
            (if (allowSplitSeasons) ":episode-mapping" else "")
        val now = System.currentTimeMillis()
        val flightKey = if (cacheOnly) "$key:cache-only" else key

        synchronized(cache) {
            cache[key]?.takeIf {
                 now - it.first in 0 until (if (it.second == null) MISSING_TTL else POSITIVE_TTL)
            }?.let {
                return it.second
            }
        }
        val flight = synchronized(cache) {
            cache[key]?.takeIf {
                
                    System.currentTimeMillis() - it.first in 0 until
                    (if (it.second == null) MISSING_TTL else POSITIVE_TTL)
            }?.let {

                return it.second
            }
            flights[flightKey] ?: scope.async(start = CoroutineStart.LAZY) {
                val raw = synchronized(rawMappings) {
                    rawMappings[queryKey]?.takeIf { System.currentTimeMillis() - it.at in 0 until POSITIVE_TTL }
                }
                val shared = raw ?: ElevateMetadataDiskCache.read("anime_mapping", queryKey)
                // Existing policy-specific files remain readable; new positive
                // source responses use a single query key.
                val disk = shared?.takeUnless { it.body == "null" && key != queryKey }
                    ?: if (key != queryKey) ElevateMetadataDiskCache.read("anime_mapping", key) else shared
                if (disk?.body == "null") {
                    synchronized(cache) { cache[key] = disk.at to null }
                    return@async null
                }
                val diskRoot = disk?.let { runCatching { JSONObject(it.body) }.getOrNull() }
                if (cacheOnly && diskRoot == null) return@async null
                var noMapping = false
                var acceptedBody: String? = null
                var acceptedAt = 0L
                val found = try {
            withTimeoutOrNull(15_000L) {
                limiter.withPermit {
                    var result: Mapping? = null
                    for (host in (if (diskRoot != null) listOf("DISK") else emptyList()) + if (cacheOnly) emptyList() else hosts) {
                        val url = "https://" + host + "/api/v1/anime?idType=" + field +
                            "&idValue=" + id + (season?.let { "&season=$it" } ?: "") +
                            (episode?.let { "&episode=$it" } ?: "")

                        val root = if (host == "DISK" && diskRoot != null) diskRoot else try {
                            val (code, body) = mappingHttp(url)
                            if (code !in 200..299) {
                                continue
                            }
                            JSONObject(body)
                        } catch (e: CancellationException) { throw e }
                          catch (ex: Exception) {
                              continue
                          }
                        if (!root.optBoolean("success") ||
                            root.optString("detail") != "OK") {
                            continue
                        }
                        if (root.opt("success") == true && root.has("data") && root.isNull("data") &&
                            root.has("error") && root.isNull("error")) {
                            if (host == "DISK") continue
                            noMapping = true
                            break
                        }
                        val data = root.optJSONObject("data")
                        if (data == null) {
                            continue
                        }
                        val ids = data.optJSONObject("mappings")
                        if (ids == null || ids.length() == 0) {
                            continue
                        }
                        // An OK response ends host retries; mismatched IDs cannot be used.
                        if (ids.optString(field) != id) {
                            if (host == "DISK") continue
                            break
                        }
                        val tvdbRanges = data.optJSONArray("episodeMappings")?.let { entries ->
                            (0 until entries.length()).mapNotNull { index ->
                                val row = entries.optJSONObject(index) ?: return@mapNotNull null
                                val seasonNumber = row.optInt("tvdbSeason").takeIf { it > 0 }
                                    ?: return@mapNotNull null
                                val start = row.optInt("start").takeIf { it > 0 }
                                    ?: return@mapNotNull null
                                val end = row.optInt("end").takeIf { it >= start }
                                val offset = row.optInt("offset").takeIf { row.has("offset") &&
                                    !row.isNull("offset") } ?: return@mapNotNull null
                                TvdbRange(seasonNumber, start, end, offset)
                            }
                        }.orEmpty()
                        val ranges = data.optJSONArray("episodeMappings")?.let { entries ->
                            (0 until entries.length()).mapNotNull { index ->
                                val row = entries.optJSONObject(index) ?: return@mapNotNull null
                                val tmdbSeason = row.optInt("tmdbSeason").takeIf { it > 0 }
                                    ?: return@mapNotNull null
                                val start = row.optInt("start").takeIf { it > 0 }
                                    ?: return@mapNotNull null
                                val end = row.optInt("end").takeIf { it >= start }
                                TmdbRange(tmdbSeason, start, end)
                            }
                        }.orEmpty()
                        val mappedSeason = if (field == "imdbId" && season != null && season > 1)
                            ElevateWatchHistoryRules.preferredSeason(
                                listOf("imdb", "tvdb", "trakt", "tmdb").map { source ->
                                    data.optJSONObject(source)?.optInt("seasonNumber")
                                        ?.takeIf { it > 0 }
                                }) else null
                        val seasonMismatch = field == "imdbId" && season != null &&
                            season > 1 && mappedSeason != season
                        if (seasonMismatch) {
                            if (!allowSplitSeasons) {
                                if (host == "DISK") continue
                                break
                            }
                        }
                        fun positive(name: String): String? = ids.optString(name)
                            .toLongOrNull()?.takeIf { it > 0L }?.toString()
                        val kitsu = positive("kitsuId")
                        val mal = positive("malId")
                        val anilist = positive("anilistId")
                        val hasAnimeIds = kitsu != null || mal != null || anilist != null
                        val hasTrackingIds = positive("simklId") != null ||
                            positive("thetvdbId") != null
                        if (!hasAnimeIds && !(allowTrackerOnly && hasTrackingIds)) {
                            if (host == "DISK") continue
                            break
                        }
                        val episodeInfo = listOf("imdb", "tvdb", "trakt", "tmdb")
                            .mapNotNull(data::optJSONObject).firstOrNull {
                                season == null || it.optInt("seasonNumber") == season
                            }

                        result = Mapping(
                            kitsu, mal, anilist,
                            ids.optString("imdbId").takeIf { it.matches(Regex("tt[0-9]+")) },
                            positive("themoviedbId"),
                            episodeInfo?.optInt("fromEpisode")?.takeIf { it > 0 },
                            positive("simklId"), positive("thetvdbId"),
                            data.optJSONObject("tvdb")?.optInt("seasonNumber")?.takeIf { it > 0 },
                            data.optJSONObject("tmdb")?.optInt("seasonNumber")?.takeIf {
                                it > 0 && !seasonMismatch
                            },
                            data.optJSONObject("trakt")?.optInt("seasonNumber")?.takeIf { it > 0 },
                            data.optJSONObject("imdb")?.optInt("seasonNumber")?.takeIf { it > 0 },
                            data.optJSONObject("tmdb")?.optInt("fromEpisode")?.takeIf {
                                it > 0 && !seasonMismatch
                            },
                            ranges,
                            data.optJSONObject("tvdb")?.optInt("fromEpisode")?.takeIf { it > 0 },
                            data.optJSONObject("tvdb")?.let { tvdb ->
                                if (tvdb.has("absoluteOrder") && !tvdb.isNull("absoluteOrder"))
                                    tvdb.optBoolean("absoluteOrder") else null
                            },
                            tvdbRanges,
                            data.optJSONObject("imdb")?.optInt("fromEpisode")?.takeIf { it > 0 },
                            data.optJSONObject("trakt")?.optInt("fromEpisode")?.takeIf { it > 0 },
                            data.optJSONObject("imdb")?.optString("id")?.takeIf { it.matches(Regex("tt[0-9]+")) },
                            animeYear = data.optJSONObject("animeSeason")?.optInt("year")?.takeIf { it in 1800..2100 },
                            title = data.optString("title").takeIf { it.isNotBlank() },
                            synonyms = data.optJSONArray("synonyms")?.let { arr ->
                                (0 until minOf(arr.length(), 48)).mapNotNull { i ->
                                    arr.optString(i).takeIf { it.isNotBlank() }
                                }
                            }.orEmpty()
                        )
                        acceptedAt = if (host == "DISK") disk?.at ?: System.currentTimeMillis() else System.currentTimeMillis()
                        if (host != "DISK") acceptedBody = root.toString()
                        break
                    }
                    result
                }
            }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { null }
                if (found != null || noMapping) {
                    synchronized(cache) {
                        cache[key] = (if (found != null) acceptedAt else System.currentTimeMillis()) to found
                    }
                    if (noMapping) ElevateMetadataDiskCache.write("anime_mapping", key, "null", MISSING_TTL)
                    else {
                        val body = acceptedBody ?: disk?.body
                        if (body != null && body != "null" && body.length <= 16 * 1024) {
                            synchronized(rawMappings) {
                                rawMappings[queryKey] = ElevateMetadataDiskCache.Entry(body, acceptedAt, POSITIVE_TTL)
                                if (rawMappings.size > 8) rawMappings.remove(rawMappings.keys.first())
                            }
                        }
                        acceptedBody?.let { ElevateMetadataDiskCache.write("anime_mapping", queryKey, it, POSITIVE_TTL) }
                    }
                }
                found
            }.also { task ->
                flights[flightKey] = task
                task.invokeOnCompletion {
                    synchronized(cache) { if (flights[flightKey] === task) flights.remove(flightKey) }
                }
            }
        }

        flight.start()
        val result = flight.await()
        return result
    }
}
