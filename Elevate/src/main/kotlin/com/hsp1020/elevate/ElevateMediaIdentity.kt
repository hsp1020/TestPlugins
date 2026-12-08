package com.hsp1020.elevate

import android.net.Uri
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.getAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.getKitsuId
import com.lagradost.cloudstream3.LoadResponse.Companion.readIdFromString
import com.lagradost.cloudstream3.SimklSyncServices
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import org.json.JSONObject

/** Common, validated identity input; each feature retains its own output-ID priority. */
internal object ElevateMediaIdentity {
    val animePrefixes = setOf("mal", "anilist", "kitsu")
    val animePrefixPattern = animePrefixes.joinToString("|")
    fun animeSourceField(source: String): String? = when (source) {
        "mal" -> "malId"
        "anilist" -> "anilistId"
        "kitsu" -> "kitsuId"
        else -> null
    }

    data class Ids(
        val imdb: String? = null, val tmdb: String? = null,
        val mal: String? = null, val anilist: String? = null,
        val kitsu: String? = null, val simkl: String? = null,
        val original: String? = null,
        val imdbSeason: Int? = null, val imdbEpisode: Int? = null,
        val simklAnime: Boolean = false
    ) {
        val animeIds: Boolean get() = mal != null || anilist != null || kitsu != null
        fun merge(fallback: Ids) = Ids(
            imdb ?: fallback.imdb, tmdb ?: fallback.tmdb,
            mal ?: fallback.mal, anilist ?: fallback.anilist,
            kitsu ?: fallback.kitsu, simkl ?: fallback.simkl,
            original ?: fallback.original,
            imdbSeason ?: fallback.imdbSeason, imdbEpisode ?: fallback.imdbEpisode,
            simklAnime || fallback.simklAnime
        )
        fun asMap(): Map<String, String> = buildMap {
            imdb?.let { put("imdb", it) }; tmdb?.let { put("tmdb", it) }
            mal?.let { put("mal", it) }; anilist?.let { put("anilist", it) }
            kitsu?.let { put("kitsu", it) }; simkl?.let { put("simkl", it) }
        }
    }

    private val imdbPattern = Regex("tt[0-9]+")
    private val originPattern = Regex("(?:tt[0-9]+|(?:${animePrefixPattern}|tmdb):[0-9]+)")
    private val metaPattern = Regex("/meta/(?:movie|series)/([^/?]+)\\.json")
    private val typedPattern = Regex("(?:tmdb:(?:tv:|movie:|series:)?|(?:${animePrefixPattern}):)[0-9]+")
    private val embeddedImdbPattern = Regex("tt[0-9]{5,10}")
    private val embeddedIdPattern = Regex("(?:tmdb:(?:tv:|movie:|series:)?|(?:${animePrefixPattern}):)[0-9]+")
    private fun imdb(value: String?): String? = value?.trim()?.takeIf(imdbPattern::matches)
    private fun number(value: String?, prefix: String): String? = value?.trim()
        ?.removePrefix("$prefix:")
        ?.let { if (prefix == "tmdb") it.removePrefix("tv:").removePrefix("movie:").removePrefix("series:") else it }
        ?.substringBefore(':')
        ?.toLongOrNull()?.takeIf { it > 0L }?.toString()
    private fun JSONObject.first(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        optString(key).trim().takeUnless { it.isBlank() || it == "null" }
    }
    private fun parseJson(value: String?): Ids {
        val obj = value?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return Ids()
        val nested = obj.optJSONObject("ids")
        fun field(vararg keys: String) = obj.first(*keys) ?: nested?.first(*keys)
        val raw = field("originalAnimeId") ?: field("id")
        val origin = raw?.takeIf { it.matches(originPattern) }
        fun positive(field: String) = obj.optInt(field).takeIf { it > 0 }
        // IMDb season zero is a real specials season, not an absent value.
        fun imdbSeason() = obj.optInt("imdbSeason").takeIf {
            obj.has("imdbSeason") && !obj.isNull("imdbSeason") && it >= 0
        }
        return Ids(
            imdb(field("imdbId", "imdb_id", "imdb")) ?: imdb(origin),
            number(field("tmdbId", "tmdb_id", "_tmdbId", "moviedb_id", "tmdb"), "tmdb")
                ?: number(origin?.takeIf { it.startsWith("tmdb:") }, "tmdb"),
            number(field("malId", "mal_id", "mal"), "mal")
                ?: number(origin?.takeIf { it.startsWith("mal:") }, "mal"),
            number(field("anilistId", "aniListId", "anilist_id", "anilist"), "anilist")
                ?: number(origin?.takeIf { it.startsWith("anilist:") }, "anilist"),
            number(field("kitsuId", "kitsu_id", "kitsu"), "kitsu")
                ?: number(origin?.takeIf { it.startsWith("kitsu:") }, "kitsu"),
            number(field("simklId", "simkl"), "simkl"), origin,
            imdbSeason(), positive("imdbEpisode")
        )
    }
    private fun parseSync(values: Map<String, String>?): Ids {
        if (values == null) return Ids()
        val saved = readIdFromString(values["simkl"])
        return Ids(
            imdb(values["imdb"]) ?: imdb(saved[SimklSyncServices.Imdb]),
            number(values["tmdb"], "tmdb") ?: number(saved[SimklSyncServices.Tmdb], "tmdb"),
            number(values["mal"], "mal") ?: number(saved[SimklSyncServices.Mal], "mal"),
            number(values["anilist"], "anilist") ?: number(saved[SimklSyncServices.AniList], "anilist"),
            number(values["kitsu"], "kitsu"),
            number(values["simkl"], "simkl") ?: number(saved[SimklSyncServices.Simkl], "simkl")
        )
    }
    private fun parseUrl(value: String?): Ids {
        if (value.isNullOrBlank()) return Ids()
        val raw = runCatching { Uri.decode(value) }.getOrDefault(value)
        val json = parseJson(raw)
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        val parts = uri?.pathSegments.orEmpty()
        val host = uri?.host?.lowercase()?.removePrefix("www.")
        val meta = metaPattern.find(raw)
            ?.groupValues?.getOrNull(1)?.let(Uri::decode)
        val direct = listOfNotNull(meta, raw.takeIf { '/' !in it }).firstOrNull { item ->
            item.matches(imdbPattern) || item.matches(typedPattern)
        }
        val embeddedImdb = embeddedImdbPattern.find(raw)?.value
        val embeddedId = embeddedIdPattern.find(raw)?.value
        fun fromDirect(key: String) = number(direct?.takeIf { it.startsWith("$key:") }, key)
        fun query(vararg names: String) = names.firstNotNullOfOrNull { name ->
            runCatching { uri?.getQueryParameter(name) }.getOrNull()
        }
        fun fromHost(name: String, section: String): String? =
            if (host == name && parts.size >= 2 && parts[0] == section)
                number(parts[1], "") else null
        return json.merge(Ids(
            imdb = imdb(direct) ?: imdb(embeddedImdb) ?: query("imdb", "imdb_id", "imdbId")?.let(::imdb),
            tmdb = fromDirect("tmdb") ?: number(embeddedId?.takeIf { it.startsWith("tmdb:") }, "tmdb")
                ?: fromHost("themoviedb.org", "tv")
                ?: fromHost("themoviedb.org", "movie") ?: number(query("tmdb", "tmdb_id", "tmdbId"), "tmdb"),
            mal = fromDirect("mal") ?: number(embeddedId?.takeIf { it.startsWith("mal:") }, "mal")
                ?: fromHost("myanimelist.net", "anime") ?: number(query("mal", "malId"), "mal"),
            anilist = fromDirect("anilist") ?: number(embeddedId?.takeIf { it.startsWith("anilist:") }, "anilist")
                ?: fromHost("anilist.co", "anime") ?: number(query("anilist", "anilistId"), "anilist"),
            kitsu = fromDirect("kitsu") ?: number(embeddedId?.takeIf { it.startsWith("kitsu:") }, "kitsu")
                ?: fromHost("kitsu.app", "anime") ?: fromHost("kitsu.io", "anime")
                ?: number(query("kitsu", "kitsuId"), "kitsu"),
            simkl = if (host == "simkl.com" && parts.size >= 2 &&
                parts[0] in setOf("anime", "movie", "movies", "tv", "show", "shows"))
                number(parts[1], "simkl") else number(query("simkl", "simklId"), "simkl"),
            original = direct
        ))
    }
    // TvSeries wrapped in AnimeLoadResponse may carry speculative native anime IDs.
    // Exclude unverified native/sync IDs; verified Simkl mapping supplies anime IDs later.
    fun ignoreNativeAnimeIds(response: LoadResponse?): Boolean =
        response is AnimeLoadResponse && response.type == TvType.TvSeries
    fun collect(
        response: LoadResponse? = null, episodeData: String? = null,
        extraSync: Map<String, String>? = null, urls: List<String> = emptyList(),
        episodeFirst: Boolean = false, preserveUnverifiedAnimeIds: Boolean = false
    ): Ids {
        val ignoreNativeAnimeIds = !preserveUnverifiedAnimeIds && ignoreNativeAnimeIds(response)
        val native = if (response == null) Ids() else Ids(
            imdb(response.getImdbId()), number(response.getTMDbId(), "tmdb"),
            if (ignoreNativeAnimeIds) null else number(response.getMalId(), "mal"),
            if (ignoreNativeAnimeIds) null else number(response.getAniListId(), "anilist"),
            if (ignoreNativeAnimeIds) null else number(response.getKitsuId(), "kitsu")
        )
        val episodeIds = parseJson(episodeData)
        val preferred = native.merge(episodeIds)
        val nativeSync = parseSync(response?.syncData)
        val additionalSync = parseSync(extraSync)
        val input = (if (episodeFirst) preferred.copy(
            mal = episodeIds.mal ?: native.mal,
            anilist = episodeIds.anilist ?: native.anilist,
            kitsu = episodeIds.kitsu ?: native.kitsu
        ) else preferred).merge(if (ignoreNativeAnimeIds) nativeSync.copy(
            mal = null, anilist = null, kitsu = null) else nativeSync)
            .merge(if (ignoreNativeAnimeIds) additionalSync.copy(
                mal = null, anilist = null, kitsu = null) else additionalSync)
        val fromUrls = (listOfNotNull(response?.url) + urls).fold(Ids()) { ids, url ->
            ids.merge(parseUrl(url))
        }
        val existing = input.merge(fromUrls)
        val mediaType = when (response?.type) {
            TvType.Movie, TvType.AnimeMovie -> "movie"
            TvType.TvSeries, TvType.Anime, TvType.OVA -> "tv"
            else -> null
        }
        val hint = sequenceOf(response?.syncData, extraSync).firstNotNullOfOrNull { sync ->
            number(sync?.get("metadata_tmdb_id"), "tmdb")?.takeIf {
                mediaType != null && sync?.get("metadata_tmdb_type") == mediaType
            }
        }
        return existing.copy(tmdb = existing.tmdb ?: hint,
            original = fromUrls.original ?: input.original)
    }
    /** Optional source-provided data, never a substitute for exact episode verification.
     * The same parser accepts any provider's metadata; no provider name or cache access. */
    private data class ParsedSeasonMappings(val raw: String, val imdb: String?, val tmdb: String?,
        val result: Map<Int, ElevateAnimeIdResolver.Mapping>, val rangeProof: String?)
    @Volatile private var parsedSeasonMappings: ParsedSeasonMappings? = null

    fun seasonMappings(sync: Map<String, String>?, identity: Ids, allowRangeReuse: Boolean = false):
        Map<Int, ElevateAnimeIdResolver.Mapping> {
        val raw = sync?.get("metadata_season_mappings") ?: run {
            MetaTrace.log("SOURCE_MAPPING", "imdb=${identity.imdb} tmdb=${identity.tmdb} result=ABSENT")
            return emptyMap()
        }
        val anchorTmdb = identity.tmdb ?: number(sync?.get("metadata_tmdb_id"), "tmdb")
        val rangeProof = if (allowRangeReuse) sync?.get("metadata_episode_source_status").orEmpty() else null
        val sourceStatuses by lazy { ElevateEpisodeMapping.sourceEpisodeStatuses(sync) }
        parsedSeasonMappings?.takeIf {
            it.raw == raw && it.imdb == identity.imdb && it.tmdb == anchorTmdb && it.rangeProof == rangeProof
        }?.let {
            MetaTrace.log("SOURCE_MAPPING", "imdb=${identity.imdb} tmdb=$anchorTmdb payload=${raw.hashCode()} result=RAM seasons=${it.result.keys}")
            return it.result
        }
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: run {
            MetaTrace.log("SOURCE_MAPPING", "imdb=${identity.imdb} tmdb=$anchorTmdb payload=${raw.hashCode()} result=INVALID_JSON")
            return emptyMap()
        }
        val result = buildMap {
            for (key in root.keys()) {
                val season = key.toIntOrNull()?.takeIf { it > 0 } ?: run {
                    MetaTrace.log("SOURCE_MAPPING", "payload=${raw.hashCode()} result=INVALID_SEASON")
                    null
                } ?: continue
                val row = root.optJSONObject(key) ?: run {
                    MetaTrace.log("SOURCE_MAPPING", "payload=${raw.hashCode()} season=$season result=INVALID_ROW")
                    null
                } ?: continue
                fun n(name: String) = row.optInt(name).takeIf { it > 0 }
                fun id(name: String) = row.optString(name).toLongOrNull()
                    ?.takeIf { it > 0 }?.toString()
                val imdb = imdb(row.optString("imdbId"))
                val tmdb = id("tmdbId")
                val claims = listOf(n("imdbSeason"), n("tvdbSeason"), n("traktSeason"), n("tmdbSeason"))
                val directMatch = ElevateWatchHistoryRules.matchingAnimeIdentity(
                    identity.imdb, anchorTmdb, imdb, tmdb, season, claims) &&
                    ElevateWatchHistoryRules.preferredSeason(claims) == season
                // Range-only reuse is for TMDB episode metadata, never tracker or cast IDs.
                val rangeCandidate = allowRangeReuse && !directMatch &&
                    imdb != null && imdb == identity.imdb && tmdb != null && tmdb == anchorTmdb &&
                    sync?.get("metadata_tmdb_id") == tmdb && sync?.get("metadata_tmdb_type") == "tv"
                if (!directMatch && !rangeCandidate) {
                    MetaTrace.log("SOURCE_MAPPING", "payload=${raw.hashCode()} season=$season result=IDENTITY_OR_SEASON_MISMATCH expectedImdb=${identity.imdb} expectedTmdb=$anchorTmdb rowImdb=$imdb rowTmdb=$tmdb claims=$claims preferred=${ElevateWatchHistoryRules.preferredSeason(claims)}")
                    continue
                }
                val mal = id("malId")
                val anilist = id("aniListId") ?: id("anilistId")
                val kitsu = id("kitsuId")
                if (!rangeCandidate && mal == null && anilist == null && kitsu == null) {
                    MetaTrace.log("SOURCE_MAPPING", "payload=${raw.hashCode()} season=$season result=NO_ANIME_IDS")
                    continue
                }
                val tmdbRanges = row.optJSONArray("tmdbRanges")?.let { array ->
                    (0 until array.length()).mapNotNull { i ->
                        val r = array.optJSONObject(i) ?: return@mapNotNull null
                        val sn = r.optInt("season").takeIf { it > 0 } ?: return@mapNotNull null
                        val start = r.optInt("start").takeIf { it > 0 } ?: return@mapNotNull null
                        val end = r.optInt("end").takeIf { it >= start }
                        if (r.has("end") && !r.isNull("end") && end == null) return@mapNotNull null
                        ElevateAnimeIdResolver.TmdbRange(sn, start, end)
                    }
                }.orEmpty()
                val tvdbRanges = row.optJSONArray("tvdbRanges")?.let { array ->
                    (0 until array.length()).mapNotNull { i ->
                        val r = array.optJSONObject(i) ?: return@mapNotNull null
                        val sn = r.optInt("season").takeIf { it > 0 } ?: return@mapNotNull null
                        val start = r.optInt("start").takeIf { it > 0 } ?: return@mapNotNull null
                        val end = r.optInt("end").takeIf { it >= start }
                        if (r.has("end") && !r.isNull("end") && end == null) return@mapNotNull null
                        val offset = r.opt("offset")?.toString()?.toIntOrNull() ?: return@mapNotNull null
                        ElevateAnimeIdResolver.TvdbRange(sn, start, end, offset)
                    }
                }.orEmpty()
                // Reject malformed ranges rather than treating them as absent.
                if (row.optJSONArray("tmdbRanges")?.length()?.let { it != tmdbRanges.size } == true ||
                    row.optJSONArray("tvdbRanges")?.length()?.let { it != tvdbRanges.size } == true) {
                    MetaTrace.log("SOURCE_MAPPING", "payload=${raw.hashCode()} season=$season result=INVALID_RANGES")
                    continue
                }
                if (rangeCandidate) {
                    val rows = sourceStatuses.filterKeys { it.first == season }.values
                    if (rows.isEmpty() || rows.any { status ->
                            val absolute = status.absolute
                            val target = status.tmdbTarget
                            absolute == null || target == null || target.second != absolute ||
                                tmdbRanges.singleOrNull { range ->
                                    absolute >= range.start && (range.end == null || absolute <= range.end)
                                }?.season != target.first
                        }) {
                        MetaTrace.log("SOURCE_MAPPING", "season=$season result=RANGE_NOT_PROVEN")
                        continue
                    }
                    // Preserve the original supplier claims and offsets. The map key
                    // is the app season, not a replacement for any supplier season.
                    MetaTrace.log("SOURCE_MAPPING", "season=$season result=RANGE_REUSE")
                }
                val alternate = row.optString("alternateImdbId").takeIf(imdbPattern::matches)
                val imdbFirst = n("alternateImdbFromEpisode").takeIf { alternate == null || alternate == imdb }
                val first = listOf("imdb" to imdbFirst, "tvdb" to n("tvdbFromEpisode"),
                    "trakt" to n("traktFromEpisode"), "tmdb" to n("tmdbFromEpisode"))
                    .firstOrNull { (prefix, _) -> n(prefix + "Season") == season }?.second
                put(season, ElevateAnimeIdResolver.Mapping(
                    kitsu = kitsu, mal = mal, anilist = anilist, imdb = imdb, tmdb = tmdb,
                    fromEpisode = first, simkl = id("simklId"), tvdb = id("tvdbId"),
                    tvdbSeason = n("tvdbSeason"), tmdbSeason = n("tmdbSeason"),
                    traktSeason = n("traktSeason"), imdbSeason = n("imdbSeason"),
                    tmdbFromEpisode = n("tmdbFromEpisode"), tmdbRanges = tmdbRanges,
                    tvdbFromEpisode = n("tvdbFromEpisode"),
                    tvdbAbsoluteOrder = row.opt("tvdbAbsoluteOrder") as? Boolean,
                    tvdbRanges = tvdbRanges,
                    imdbFromEpisode = imdbFirst,
                    traktFromEpisode = n("traktFromEpisode")))
            }
        }
        parsedSeasonMappings = ParsedSeasonMappings(raw, identity.imdb, anchorTmdb, result, rangeProof)
        MetaTrace.log("SOURCE_MAPPING", "imdb=${identity.imdb} tmdb=$anchorTmdb payload=${raw.hashCode()} result=PARSED supplied=${root.length()} accepted=${result.keys}")
        return result
    }

    fun seasonMapping(sync: Map<String, String>?, identity: Ids, season: Int?):
        ElevateAnimeIdResolver.Mapping? = season?.let { seasonMappings(sync, identity)[it] }

    fun episodes(response: LoadResponse?): List<Episode> = when (response) {
        is TvSeriesLoadResponse -> response.episodes
        is AnimeLoadResponse -> response.episodes.values.flatten()
        else -> emptyList()
    }

    fun fromMap(ids: Map<String, String>): Ids = parseSync(ids)
    fun anime(response: LoadResponse?, episode: ResultEpisode?, ids: Ids): Boolean {
        val type = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
        val tags = response?.tags.orEmpty().map { it.lowercase() }
        val episodeFlag = episode?.data?.let { runCatching { JSONObject(it).optBoolean("isAnime") }.getOrDefault(false) } == true
        return response?.type in type || episode?.tvType in type || episodeFlag ||
            tags.any { it == "anime" } ||
            (tags.contains("animation") && tags.contains("japanese")) ||
            ids.animeIds || ids.simklAnime
    }
    // Provider metadata is an input, not a shared StremioC cache or API dependency.
    suspend fun confirmedNonAnimation(response: LoadResponse?, sync: Map<String, String>?,
        tmdb: String?, imdb: String?, movie: Boolean, locale: String): Boolean {
        if (response?.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)) return false
        val provided = response?.syncData?.get("tmdb_animation")?.toBooleanStrictOrNull()
            ?: sync?.get("tmdb_animation")?.toBooleanStrictOrNull()
        if (provided != null) return !provided
        val id = tmdb ?: imdb?.let { ElevateIdResolver.cachedTmdbForImdb(it, movie) }
        val known = id?.let { ElevateTmdbMetadata.cachedAnimation(it, movie, locale) }
        return known == false
    }

    /** Reuse Elevate's exact Simkl mapping, even when only IMDb or TMDB is available. */
    suspend fun simklMapping(ids: Ids, movie: Boolean): ElevateIdResolver.Mapping? {
        val found = ids.simkl?.let { ElevateIdResolver.simkl(it, movie) } ?: run {
            val tmdb = ids.tmdb ?: ids.imdb?.let { ElevateIdResolver.tmdbForImdb(it, movie) }
            val (simklId, segment) = tmdb?.toIntOrNull()
                ?.let { ElevateIdResolver.simklForTmdb(it, movie) } ?: return null
            ElevateIdResolver.simkl(simklId, movie, segment)
        } ?: return null
        if (ids.imdb != null && found.imdb != null && ids.imdb != found.imdb) return null
        if (ids.tmdb != null && found.tmdb != null && ids.tmdb != found.tmdb) return null
        return found
    }

    suspend fun enrichSimkl(ids: Ids, movie: Boolean): Ids {
        val mapped = simklMapping(ids, movie) ?: return ids
        return ids.merge(Ids(mapped.imdb, mapped.tmdb, mapped.mal,
            mapped.anilist, mapped.kitsu, simklAnime = mapped.segment == "anime"))
    }
}
