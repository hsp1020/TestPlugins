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
import kotlinx.coroutines.CancellationException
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
    /**
     * A provider may expose a verified movie as a list of selectable files.
     * Keep that representation; only work-level queries use the verified type.
     * Reject conflicting title/episode evidence, never infer a type from file counts.
     */
    private fun verifiedMovieTmdbId(response: LoadResponse?, episodeData: String?,
        extraSync: Map<String, String>?, expectedTmdb: String? = null): String? {
        fun strictId(value: String?) = value?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.toString()
        fun claim(sync: Map<String, String>?): Pair<String, String>? {
            val id = strictId(sync?.get("metadata_tmdb_id")) ?: return null
            val type = sync?.get("metadata_tmdb_type")?.takeIf { it == "movie" || it == "tv" } ?: return null
            return id to type
        }
        fun payload(raw: String?) = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
        val row = payload(episodeData)
        val rowTmdb = strictId(row?.first("tmdbId"))
        val rowVerified = strictId(row?.first("verifiedStreamTmdbId"))
        val rowClaim = row?.first("metadataTmdbType")?.takeIf {
            rowTmdb != null && rowTmdb == rowVerified && (it == "movie" || it == "tv")
        }?.let { rowTmdb!! to it }
        if (row?.first("metadataTmdbType") != null && rowClaim == null) return null
        val claims = listOfNotNull(claim(response?.syncData), claim(extraSync), rowClaim).distinct()
        val (id, kind) = claims.singleOrNull() ?: return null
        if (kind != "movie") return null
        if (listOfNotNull(expectedTmdb, number(response?.getTMDbId(), "tmdb"),
                parseSync(response?.syncData).tmdb, parseSync(extraSync).tmdb, rowTmdb,
                parseUrl(response?.url).tmdb).any { it != id }) return null
        val parent = imdb(response?.getImdbId()) ?: parseSync(response?.syncData).imdb
            ?: parseSync(extraSync).imdb ?: imdb(row?.first("imdbId"))
        fun contradicts(item: JSONObject?): Boolean {
            if (item == null) return false
            if (item.first("type") == "series" || item.first("type") == "tv" ||
                item.first("metadataTmdbType") == "tv") return true
            val rawId = item.first("id")
            if (rawId?.matches(Regex("tt[0-9]+:[0-9]+:[0-9]+")) == true ||
                item.first("episodeImdbId") != null) return true
            // A source may have synthesized stream coordinates from its file
            // list. A tuple in the actual source ID is distinct evidence.
            val streamParent = imdb(item.first("streamImdbEpisodeId")?.substringBefore(':'))
            if (parent != null && listOfNotNull(imdb(rawId), imdb(item.first("imdbId")),
                    imdb(item.first("seriesImdbParent")), streamParent).any { it != parent }) return true
            if (item.first("metadataTmdbType") == "movie" &&
                (strictId(item.first("tmdbId")) != id || strictId(item.first("verifiedStreamTmdbId")) != id)) return true
            return number(item.first("tmdbId"), "tmdb")?.let { it != id } == true
        }
        if (contradicts(row)) return null
        if (episodeData == null && episodes(response).any { contradicts(payload(it.data)) }) return null
        return id
    }

    fun actualMovie(nativeMovie: Boolean, response: LoadResponse? = null,
        episodeData: String? = null, extraSync: Map<String, String>? = null): Boolean =
        nativeMovie || verifiedMovieTmdbId(response, episodeData, extraSync) != null

    fun collect(
        response: LoadResponse? = null, episodeData: String? = null,
        extraSync: Map<String, String>? = null, urls: List<String> = emptyList(),
        episodeFirst: Boolean = false, preserveUnverifiedAnimeIds: Boolean = false,
        mediaTypeHint: TvType? = null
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
        val verifiedMovie = verifiedMovieTmdbId(response, episodeData, extraSync, existing.tmdb)
        val mediaType = if (verifiedMovie != null) "movie" else when (response?.type ?: mediaTypeHint) {
            TvType.Movie, TvType.AnimeMovie -> "movie"
            TvType.TvSeries, TvType.Anime, TvType.OVA -> "tv"
            else -> null
        }
        val hint = sequenceOf(response?.syncData, extraSync).firstNotNullOfOrNull { sync ->
            number(sync?.get("metadata_tmdb_id"), "tmdb")?.takeIf {
                mediaType != null && sync?.get("metadata_tmdb_type") == mediaType
            }
        }
        return existing.copy(tmdb = existing.tmdb ?: verifiedMovie ?: hint,
            original = fromUrls.original ?: input.original)
    }
    /** Optional source-provided data, never a substitute for exact episode verification.
     * The same parser accepts any provider's metadata; no provider name or cache access. */
    private data class ParsedSeasonMappings(val raw: String, val imdb: String?, val tmdb: String?,
        val result: Map<Int, ElevateAnimeIdResolver.Mapping>)
    @Volatile private var parsedSeasonMappings: ParsedSeasonMappings? = null

    fun seasonMappings(sync: Map<String, String>?, identity: Ids):
        Map<Int, ElevateAnimeIdResolver.Mapping> {
        val raw = sync?.get("metadata_season_mappings") ?: run {
            return emptyMap()
        }
        val anchorTmdb = identity.tmdb ?: number(sync?.get("metadata_tmdb_id"), "tmdb")
        parsedSeasonMappings?.takeIf {
            it.raw == raw && it.imdb == identity.imdb && it.tmdb == anchorTmdb
        }?.let {
            return it.result
        }
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: run {
            return emptyMap()
        }
        val result = buildMap {
            for (key in root.keys()) {
                val season = key.toIntOrNull()?.takeIf { it > 0 } ?: run {
                    null
                } ?: continue
                val row = root.optJSONObject(key) ?: run {
                    null
                } ?: continue
                fun n(name: String) = row.optInt(name).takeIf { it > 0 }
                fun id(name: String) = row.optString(name).toLongOrNull()
                    ?.takeIf { it > 0 }?.toString()
                val imdb = imdb(row.optString("imdbId"))
                val tmdb = id("tmdbId")
                val claims = listOf(n("imdbSeason"), n("tvdbSeason"), n("traktSeason"), n("tmdbSeason"))
                if (!ElevateWatchHistoryRules.matchingAnimeIdentity(
                        identity.imdb, anchorTmdb, imdb, tmdb, season, claims) ||
                    ElevateWatchHistoryRules.preferredSeason(claims) != season) {
                    continue
                }
                val mal = id("malId")
                val anilist = id("aniListId") ?: id("anilistId")
                val kitsu = id("kitsuId")
                if (mal == null && anilist == null && kitsu == null) {
                    continue
                }
                fun <T> ranges(key: String, make: (JSONObject, Int, Int, Int?) -> T?): List<T> =
                    row.optJSONArray(key)?.let { array ->
                        (0 until array.length()).mapNotNull { i ->
                            val r = array.optJSONObject(i) ?: return@mapNotNull null
                            val sn = r.optInt("season").takeIf { it > 0 } ?: return@mapNotNull null
                            val start = r.optInt("start").takeIf { it > 0 } ?: return@mapNotNull null
                            val end = r.optInt("end").takeIf { it >= start }
                            if (r.has("end") && !r.isNull("end") && end == null) return@mapNotNull null
                            make(r, sn, start, end)
                        }
                    }.orEmpty()
                val tmdbRanges = ranges("tmdbRanges") { _, sn, start, end ->
                    ElevateAnimeIdResolver.TmdbRange(sn, start, end)
                }
                val tvdbRanges = ranges("tvdbRanges") { r, sn, start, end ->
                    r.opt("offset")?.toString()?.toIntOrNull()?.let { offset ->
                        ElevateAnimeIdResolver.TvdbRange(sn, start, end, offset)
                    }
                }
                // Reject malformed ranges rather than treating them as absent.
                if (row.optJSONArray("tmdbRanges")?.length()?.let { it != tmdbRanges.size } == true ||
                    row.optJSONArray("tvdbRanges")?.length()?.let { it != tvdbRanges.size } == true) {
                    continue
                }
                val alternate = row.optString("alternateImdbId").takeIf(imdbPattern::matches)
                val imdbFirst = n("alternateImdbFromEpisode")
                val first = listOf("imdb" to imdbFirst.takeIf { alternate == null || alternate == imdb }, "tvdb" to n("tvdbFromEpisode"),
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
                    traktFromEpisode = n("traktFromEpisode"), alternateImdbId = alternate,
                    animeYear = n("animeYear")?.takeIf { it in 1800..2100 },
                    title = row.optString("title").takeIf { it.isNotBlank() && it != "null" },
                    synonyms = row.optJSONArray("synonyms")?.let { arr ->
                        (0 until minOf(arr.length(), 48)).mapNotNull { i ->
                            arr.optString(i).takeIf { it.isNotBlank() }
                        }
                    }.orEmpty()))
            }
        }
        parsedSeasonMappings = ParsedSeasonMappings(raw, identity.imdb, anchorTmdb, result)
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
    fun anime(response: LoadResponse?, episode: ResultEpisode?, ids: Ids,
        sync: Map<String, String>? = null, extraType: TvType? = null,
        animation: Boolean? = null, originalLanguage: String? = null,
        cachedAnime: Boolean? = null, extraEpisodeData: String? = null,
        extraTags: List<String>? = null, traceFeature: String? = null,
        cachedSourceAnime: (() -> Boolean)? = null): Boolean {
        fun decision(anime: Boolean, reason: String, known: Boolean? = null): Boolean {
            ElevateAnimeTrace.emit(traceFeature, "CLASSIFY") {
                "imdb=${ElevateAnimeTrace.id(ids.imdb)} tmdb=${ElevateAnimeTrace.id(ids.tmdb)} " +
                    "s=${episode?.season ?: ids.imdbSeason} e=${episode?.episode ?: ids.imdbEpisode} " +
                    "native=${response?.type} row=${episode?.tvType ?: extraType} knownAnimation=$known " +
                    "animeIds=${ids.animeIds} simklAnime=${ids.simklAnime} anime=$anime reason=$reason"
            }
            return anime
        }
        val types = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
        if (response?.type in types || episode?.tvType in types || extraType in types)
            return decision(true, "NATIVE_ANIME_TYPE")
        val movie by lazy { actualMovie(
            response?.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
                extraType in setOf(TvType.Movie, TvType.AnimeMovie),
            response, episode?.data ?: extraEpisodeData, sync) }
        val known = animation ?: response?.syncData?.get("tmdb_animation")?.toBooleanStrictOrNull()
            ?: sync?.get("tmdb_animation")?.toBooleanStrictOrNull()
            ?: ids.tmdb?.let { ElevateTmdbMetadata.memoryAnimation(it, movie) }
        if (known == false) return decision(false, "EXPLICIT_NON_ANIMATION", false)
        val tags = (response?.tags.orEmpty() + extraTags.orEmpty()).map { it.lowercase() }
        val episodeFlag = (episode?.data ?: extraEpisodeData)?.let {
            runCatching { JSONObject(it).optBoolean("isAnime") }.getOrDefault(false)
        } == true
        val language = originalLanguage ?: sync?.get("original_language")
            ?: response?.syncData?.get("original_language")
            ?: ids.tmdb?.let { ElevateTmdbMetadata.memoryOriginalLanguage(it, movie) }
        return when {
            cachedAnime == true -> decision(true, "CACHED_ANIME", known)
            episodeFlag -> decision(true, "EPISODE_FLAG", known)
            tags.any { it == "anime" } -> decision(true, "ANIME_TAG", known)
            tags.contains("animation") && (tags.contains("japanese") || language.equals("ja", true)) ->
                decision(true, "JAPANESE_ANIMATION_TAGS", known)
            ids.animeIds -> decision(true, "ANIME_TRACKER_ID", known)
            ids.simklAnime -> decision(true, "SIMKL_ANIME", known)
            known == true && language.equals("ja", true) -> decision(true, "TMDB_JAPANESE_ANIMATION", known)
            cachedSourceAnime?.invoke() == true -> decision(true, "VERIFIED_SOURCE_KITSU_EPISODE", known)
            else -> decision(false, "NO_ANIME_EVIDENCE", known)
        }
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

    /**
     * Presentation-only fallback for an IMDb season. A portable Kitsu snapshot gates the
     * lookup, but the independently resolved season must agree at its exact anchor.
     * Do not promote a whole series or mutate its tracker/stream identity.
     */
    suspend fun verifiedSourceAnimeSeason(response: LoadResponse?, sync: Map<String, String>?,
        ids: Ids, nativeSeason: Int, episodeNumbers: Collection<Int>, locale: String
    ): ElevateAnimeIdResolver.Mapping? {
        val imdb = ids.imdb ?: return null
        if (nativeSeason <= 0 || episodeNumbers.isEmpty() ||
            response?.type !in setOf(TvType.TvSeries, TvType.Anime, TvType.OVA)) return null
        val source = ElevateAnimeIdResolver.sourceKitsuImdbIdentities(sync?.get("metadata_kitsu_imdb_episodes"))
            ?.takeIf { it.first == imdb }?.second ?: return null
        val available = episodeNumbers.filterTo(HashSet()) { it > 0 }
        if (available.none { source[nativeSeason to it]?.second == 1 } ||
            confirmedNonAnimation(response, sync, ids.tmdb, imdb, false, locale)) return null
        val mapped = try {
            ElevateAnimeIdResolver.resolveImdbSeason(imdb, nativeSeason, "VERIFIED_SOURCE_SEASON")
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        return mapped?.takeIf {
            val anchor = it.imdbFromEpisode
            val kitsu = it.kitsu
            it.episodeImdb == imdb && it.imdbSeason == nativeSeason &&
                anchor != null && anchor in available && kitsu != null &&
                source[nativeSeason to anchor] == (kitsu to 1) &&
                it.tmdb?.toLongOrNull()?.let { id -> id > 0 } == true &&
                (it.tmdbSeason?.let { season -> season > 0 } == true || it.tmdbRanges.isNotEmpty())
        }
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
