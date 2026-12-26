package com.hsp1020.elevate

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone

internal fun JSONObject.string(vararg names: String): String? =
    names.firstNotNullOfOrNull { key ->
        optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }

internal class EpisodeDates {
    private val parser = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
        isLenient = false
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun day(raw: String?): Long? = raw?.take(10)?.let {
        runCatching { parser.parse(it)?.time?.div(86_400_000L) }.getOrNull()
    }

    fun mismatch(expected: String?, actual: String?): Long? {
        val first = day(expected) ?: return null
        val second = day(actual) ?: return null
        return kotlin.math.abs(first - second).takeIf { it >= 30 }
    }
}

/** Shared episode resolution. Consumers choose presentation independently. */
internal object ElevateEpisodeMapping {
    private val seasonRequests = Semaphore(10)
    data class EpisodeMeta(
        val name: String?, val description: String?, val poster: String?,
        val date: String?, val runTime: Int?, val rating: Double?,
        val realName: String? = name,
        val tmdbNumber: Int? = null
    ) {
        fun displayTitle(original: String?, episode: Int, mapped: Int?): String? =
            realName ?: original?.takeIf(String::isNotBlank)?.takeUnless {
                TmdbEpisodeName.isDefault(it, episode) ||
                    (mapped != null && TmdbEpisodeName.isDefault(it, mapped))
            } ?: name ?: original

        fun displayPlot(original: String?): String? = description?.takeIf(String::isNotBlank) ?: original

        fun withoutDefaultAt(number: Int?): EpisodeMeta =
            if (number != null && realName?.let { TmdbEpisodeName.isDefault(it, number) } == true)
                copy(realName = null) else this

        fun withFallback(other: EpisodeMeta?): EpisodeMeta = EpisodeMeta(
            name ?: other?.name, description ?: other?.description,
            poster ?: other?.poster, date ?: other?.date,
            runTime ?: other?.runTime, rating ?: other?.rating,
            realName ?: other?.realName, tmdbNumber ?: other?.tmdbNumber
        )
    }

    private data class EpisodeTextGap(
        val key: Pair<Int, Int>, val number: Int,
        val title: Boolean, val plot: Boolean, val unavailable: Boolean
    )

    data class AioVideo(
        val season: Int?, val number: Int?,
        val meta: EpisodeMeta, val id: String?, val imdbId: String?,
        val imdbSeason: Int?, val imdbEpisode: Int?, val streams: JSONArray?,
        val absoluteEpisode: Int? = null,
        val explicitSeason: Boolean = true,
        val available: Boolean? = null
    )

    private fun minutes(raw: String?): Int? {
        val value = raw?.trim() ?: return null
        value.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        val match = Regex("(?i)^(?:(\\d+)\\s*h(?:ours?|rs?)?\\s*)?(?:(\\d+)\\s*m(?:in(?:utes?)?)?\\s*)?$")
            .matchEntire(value) ?: return null
        if (match.groupValues[1].isEmpty() && match.groupValues[2].isEmpty()) return null
        val h = match.groupValues[1].ifEmpty { "0" }.toIntOrNull() ?: return null
        val m = match.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
        return (h.toLong() * 60 + m).takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
    }

    fun JSONObject.episodeMeta(tmdb: Boolean): EpisodeMeta {
        val still = if (tmdb) string("still_path")?.takeIf { it.startsWith("/") }
            ?.let { "https://image.tmdb.org/t/p/w500$it" } else string("thumbnail", "poster")
        val number = if (tmdb) optInt("episode_number", -1)
            else optInt("episode", optInt("number", -1))
        val name = string(if (tmdb) "name" else "title", "name")
        val realName = name?.takeUnless { TmdbEpisodeName.isDefault(it, number) }
            ?: if (!tmdb) string("name")?.takeUnless { TmdbEpisodeName.isDefault(it, number) }
                else null
        return EpisodeMeta(
            name,
            string("overview", "description"), still,
            string(if (tmdb) "air_date" else "firstAired", "released"),
            if (tmdb) optInt("runtime").takeIf { it > 0 } else minutes(string("runtime")),
            optDouble(if (tmdb) "vote_average" else "rating", Double.NaN)
                .takeIf { it.isFinite() && it > 0 && it <= 10 },
            realName
        )
    }

    /** Uses the existing Elevate resolver; no StremioC class or preference dependency. */
    data class SourceEpisodeStatus(
        val date: String?, val unavailable: Boolean, val absolute: Int? = null,
        val tmdbTarget: Pair<Int, Int>? = null, val episodeImdbId: String? = null
    )

    fun sourceEpisodeStatuses(syncData: Map<String, String>?): Map<Pair<Int, Int>, SourceEpisodeStatus> {
        val rows = syncData?.get("metadata_episode_source_status")?.let {
            runCatching { JSONArray(it) }.getOrNull()
        }
        val parsed = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
            val row = rows?.optJSONObject(index) ?: return@mapNotNull null
            val season = row.optInt("s", -1)
            val number = row.optInt("e", -1)
            if (season < 0 || number <= 0 || !row.has("released")) null else {
                val date = row.string("firstAired", "released")
                val targetSeason = row.optInt("tmdbSeason", -1).takeIf { it >= 0 }
                val targetEpisode = row.optInt("tmdbEpisode", -1).takeIf { it > 0 }
                (season to number) to SourceEpisodeStatus(date,
                    row.opt("available") == false || date == null,
                    row.optInt("absolute").takeIf { it > 0 },
                    if (targetSeason != null && targetEpisode != null) targetSeason to targetEpisode else null,
                    row.string("episodeImdbId")?.takeIf { it.matches(Regex("tt[0-9]{5,12}")) })
            }
        }
        val conflicting = parsed.mapNotNull { (key, status) -> status.episodeImdbId?.let { it to key } }
            .groupBy({ it.first }, { it.second }).filterValues { it.distinct().size > 1 }.keys
        return parsed.groupBy({ it.first }, { it.second }).mapValues { (_, values) ->
            val status = values.distinct().singleOrNull() ?: SourceEpisodeStatus(null, true)
            if (status.episodeImdbId in conflicting) status.copy(episodeImdbId = null) else status
        }
    }


    /** The same source status/season identities used by episode metadata, without
     * changing the player's local episode keys or issuing a second TMDB lookup. */
    data class SubtitleNumberInput(val season: Int?, val sourceSeason: Int?,
        val episode: Int?, val ids: ElevateMediaIdentity.Ids,
        val sourceTmdbId: String?, val statuses: Map<Pair<Int,Int>,SourceEpisodeStatus>,
        val locals: Set<Int>)

    fun subtitleNumberInput(sync: Map<String,String>, ids: ElevateMediaIdentity.Ids,
        season: Int?, sourceSeason: Int?, episode: Int?, available: Set<Int>): SubtitleNumberInput {
        val statuses = sourceEpisodeStatuses(sync)
        val local = statuses.keys.filter { it.first == season }.map { it.second }.toSet()
            .ifEmpty { available }.filter { it > 0 }.toSet()
        return SubtitleNumberInput(season, sourceSeason, episode, ids,
            sync["metadata_tmdb_id"]?.takeIf { sync["metadata_tmdb_type"] == "tv" && it == ids.tmdb },
            statuses, local)
    }

    private fun subtitleNumbers(input: SubtitleNumberInput, map: Map<Int,Int>, source: String):
        SubtitleEpisodeEvidence.Numbers? {
        val local = input.locals
        val checked = map.filterKeys { it in local }
        if (checked.isEmpty() || input.episode !in checked || checked.values.any { it <= 0 } ||
            checked.values.distinct().size != checked.size || checked.all { it.key == it.value }) return null
        return SubtitleEpisodeEvidence.Numbers(local, checked, source)
    }

    private fun subtitleTmdbNumbers(input: SubtitleNumberInput, targets: Map<Int,Pair<Int,Int>>,
        source: String): SubtitleEpisodeEvidence.Numbers? {
        val season = targets.values.map { it.first }.distinct().singleOrNull()?.takeIf { it > 0 } ?: return null
        val first = targets[1]?.second
        // An ordinary season's episode numbering is not an independent absolute
        // coordinate. A merged/split target must have an actual offset.
        if (season >= (input.season ?: 1) && (first == null || first <= 1)) return null
        return subtitleNumbers(input, targets.mapValues { it.value.second }, source)
    }

    fun suppliedSubtitleNumbers(input: SubtitleNumberInput,
        mapping: ElevateAnimeIdResolver.Mapping?): SubtitleEpisodeEvidence.Numbers {
        val fallback = SubtitleEpisodeEvidence.Numbers(input.locals)
        val season = input.season?.takeIf { it > 0 } ?: return fallback
        val source = input.statuses.filterKeys { it.first == season }.mapKeys { it.key.second }
        subtitleNumbers(input, source.mapNotNull { (n,s) -> s.absolute?.let { n to it } }.toMap(),
            "SOURCE_ABSOLUTE")?.let { return it }
        if (input.sourceTmdbId != null) {
            val unique = input.statuses.values.mapNotNull { it.tmdbTarget }.groupingBy { it }.eachCount()
            val targets = source.mapNotNull { (n,s) -> s.tmdbTarget?.takeIf { unique[it] == 1 }?.let { n to it } }.toMap()
            subtitleTmdbNumbers(input, targets, "SOURCE_TMDB")?.let { return it }
        }
        val m = mapping?.takeIf { it.tmdb != null && it.tmdb == input.ids.tmdb &&
            input.sourceSeason?.let(it::matchesSeason) == true &&
            (input.ids.imdb == null || it.episodeImdb == input.ids.imdb) } ?: return fallback
        val first = m.tmdbFromEpisode?.takeIf { it > 1 } ?: return fallback
        val targetSeason = m.tmdbSeason?.takeIf { it > 0 } ?: return fallback
        if (m.tmdbRanges.isNotEmpty() || input.locals.minOrNull() != 1) return fallback
        val targets = input.locals.mapNotNull { n ->
            (first.toLong() + n - 1).takeIf { it in 1L..Int.MAX_VALUE.toLong() }
                ?.let { n to (targetSeason to it.toInt()) }
        }.toMap()
        // Explicit source coordinates must not disagree with the season offset.
        if (input.sourceTmdbId != null && source.any { (n,status) ->
                status.tmdbTarget != null && targets[n] != null && status.tmdbTarget != targets[n]
            }) return fallback
        return subtitleTmdbNumbers(input, targets, "SEASON_MAPPING") ?: fallback
    }

    suspend fun resolveSubtitleNumbers(input: SubtitleNumberInput,
        mapping: ElevateAnimeIdResolver.Mapping?, online: Boolean): SubtitleEpisodeEvidence.Numbers {
        val supplied = suppliedSubtitleNumbers(input, mapping)
        if (supplied.alternate.isNotEmpty() || input.season == null || input.season <= 0 ||
            input.episode == null || input.locals.isEmpty()) return supplied
        val cached = if (mapping == null || mapping.tmdbFromEpisode == null)
            ElevateAnimeIdResolver.cachedSubtitleMapping(input.ids, input.sourceSeason, input.episode) else null
        if (cached != null) suppliedSubtitleNumbers(input, cached).takeIf { it.alternate.isNotEmpty() }?.let { return it }
        val imdb = input.ids.imdb
        val imdbLocal = input.sourceSeason == input.season &&
            (input.ids.imdbEpisode == null || input.ids.imdbEpisode == input.episode)
        if (imdb != null && imdbLocal) {
            val verified = input.locals.mapNotNull { n ->
                val hit = ElevateAnimeIdResolver.cachedVerifiedEpisode(imdb, input.season, n)
                    ?: return@mapNotNull null
                val m = hit.mapping
                if (m.tmdb != input.ids.tmdb || m.episodeImdb != imdb || m.tmdbSeason == null ||
                    m.tmdbFromEpisode == null || !m.matchesSeason(input.season)) return@mapNotNull null
                val target = m.tmdbFromEpisode.toLong() + hit.localEpisode - 1
                if (target !in 1L..Int.MAX_VALUE.toLong()) null else n to (m.tmdbSeason to target.toInt())
            }.toMap()
            subtitleTmdbNumbers(input, verified, "VERIFIED_EPISODE_CACHE")?.let { return it }
        }
        if (!online) return supplied
        // Already verified metadata wins; only use the existing shared Kitsu
        // lookup for unresolved later seasons, never a duplicate lookup path.
        if (imdb != null && input.season > 1 && imdbLocal) {
            val absolutes = try {
                withTimeoutOrNull(4_000L) { ElevateAnimeIdResolver.kitsuApiImdbAbsolutes(imdb) }.orEmpty()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (_: Exception) { emptyMap() }
            subtitleNumbers(input, absolutes.filterKeys { it.first == input.season }.mapKeys { it.key.second },
                "KITSU_ABSOLUTE")?.let { return it }
        }
        // The existing verifier already owns AIOStreams, Kitsu, TVDB and SIMKL
        // discovery/flight logic. Only unresolved coordinates enter that path.
        var verifiedMapping = mapping ?: cached
        if (imdb != null && imdbLocal && input.season > 1 &&
            input.statuses[input.season to input.episode]?.tmdbTarget == null) {
            val verified = try {
                ElevateAnimeIdResolver.verifiedEpisode(imdb, input.season, input.episode,
                    feature = "SUBTITLE_COORDINATES", provided = verifiedMapping)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (_: Exception) { null }
            if (verified != null && verified.localEpisode == input.episode) {
                suppliedSubtitleNumbers(input, verified.mapping).takeIf { it.alternate.isNotEmpty() }?.let { return it }
                if (verifiedMapping == null) verifiedMapping = verified.mapping
            }
        }
        // SeriesGraph is the final exact-episode fallback. Reuse the ratings/
        // episode mapping cache and its one-to-one tconst/target validation.
        val tmdb = input.ids.tmdb ?: return supplied
        val sameWork = input.sourceTmdbId == tmdb || verifiedMapping?.let {
            it.tmdb == tmdb && (input.ids.imdb == null || it.episodeImdb == input.ids.imdb) &&
                it.matchesSeason(input.sourceSeason ?: input.season)
        } == true
        if (!sameWork || input.statuses[input.season to input.episode]?.tmdbTarget ==
            (input.season to input.episode)) return supplied
        val exact = input.statuses.filterKeys { it.first == input.season }.mapNotNull { (key,status) ->
            status.episodeImdbId?.takeUnless { it == imdb }?.let { key.second to it }
        }.toMap()
        val mal = verifiedMapping?.takeIf { it.tmdb == tmdb && it.matchesSeason(input.sourceSeason ?: input.season) }?.mal
        if (exact.isEmpty() && mal == null) return supplied
        val graph = try {
            ElevateEpisodeRatings.graphSubtitleTargets(tmdb, exact, mal, input.locals)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (_: Exception) { emptyMap() }
        return subtitleTmdbNumbers(input, graph, "SERIESGRAPH_EXACT") ?: supplied
    }

    fun sourceTmdbTargets(syncData: Map<String, String>, detailId: String?,
        specialSeason: Int?, statuses: Map<Pair<Int, Int>, SourceEpisodeStatus>): Map<Pair<Int, Int>, Pair<Int, Int>> {
        if (detailId == null || syncData["metadata_tmdb_id"] != detailId ||
            syncData["metadata_tmdb_type"] != "tv") return emptyMap()
        return statuses.mapNotNull { (key, status) ->
            status.tmdbTarget?.takeIf { (it.first == 0) == (key.first == specialSeason) }
                ?.let { key to it }
        }.groupBy({ it.second }, { it.first }).mapNotNull { (target, keys) ->
            keys.singleOrNull()?.let { it to target }
        }.toMap()
    }

    fun exactSourceSeasons(numbers: Map<Int, List<Int>>,
        targets: Map<Pair<Int, Int>, Pair<Int, Int>>): Set<Int> =
        numbers.filter { (season, episodes) ->
            episodes.isNotEmpty() && episodes.all { (season to it) in targets }
        }.keys

    fun sourceAbsolutes(statuses: Map<Pair<Int, Int>, SourceEpisodeStatus>) =
        mutableMapOf<Pair<Int, Int>, Int>().apply {
            statuses.forEach { (key, status) -> status.absolute?.let { put(key, it) } }
        }

    fun sourceFallbackSkips(statuses: Map<Pair<Int, Int>, SourceEpisodeStatus>) =
        statuses.filterValues { it.unavailable }.keys

    fun titleScopedAnimeId(raw: String?): String? = raw?.takeIf {
        it.substringBefore(':') in ElevateMediaIdentity.animePrefixes &&
            it.substringAfter(':', "").substringBefore(':').toLongOrNull()?.let { n -> n > 0 } == true
    }

    suspend fun tmdbId(ids: ElevateMediaIdentity.Ids, movie: Boolean): String? {
        ids.tmdb?.let { return it }
        ids.imdb?.let { ElevateIdResolver.tmdbForImdb(it, movie) }?.let { return it }
        ids.simkl?.let { ElevateMediaIdentity.simklMapping(ids, movie)?.tmdb }?.let { return it }
        for ((source, value) in listOfNotNull(
            ids.mal?.let { "mal" to it },
            ids.anilist?.let { "anilist" to it },
            ids.kitsu?.let { "kitsu" to it })) {
            val mapped = ElevateAnimeIdResolver.resolve(source, value) ?: continue
            (mapped.tmdb ?: mapped.imdb?.let {
                ElevateIdResolver.tmdbForImdb(it, movie)
            })?.let { return it }
        }
        return null
    }

    fun directAnimeLookup(ids: ElevateMediaIdentity.Ids): Pair<String, String>? {
        val direct = ids.original?.let { raw ->
            val kind = raw.substringBefore(':')
            if (kind in ElevateMediaIdentity.animePrefixes)
                kind to raw.substringAfter(':').substringBefore(':')
            else null
        }
        return direct ?: listOfNotNull(
            ids.anilist?.let { "anilist" to it },
            ids.mal?.let { "mal" to it },
            ids.kitsu?.let { "kitsu" to it }
        ).firstOrNull()
    }

    data class SeasonMappingPlan(
        val imdb: String,
        val seasons: List<Int>,
        val numbers: Map<Int, List<Int>>,
        val absolutes: Map<Pair<Int, Int>, Int>,
        val skipped: Set<Int>,
        val provided: Map<Int, ElevateAnimeIdResolver.Mapping> = emptyMap(),
        val exactSeasons: Set<Int> = emptySet()
    )

    fun seasonPlan(imdb: String, regular: List<Int>, numbers: Map<Int, List<Int>>,
        absolute: Map<Pair<Int, Int>, Int>, skipped: Set<Int>, sync: Map<String, String>,
        ids: ElevateMediaIdentity.Ids, exact: Set<Int>) =
        SeasonMappingPlan(imdb, regular, numbers, absolute.toMap(), skipped,
            ElevateMediaIdentity.seasonMappings(sync, ids), exact)

    suspend fun initialMappings(plan: SeasonMappingPlan, origin: String = "SWAP_PREFETCH"): Map<Int, ElevateAnimeIdResolver.Mapping?> =
        withContext(Dispatchers.IO) {
            fun supplied(season: Int) = plan.provided[season]?.takeIf {
                it.imdb == plan.imdb && (it.tmdbSeason != null || it.tmdbRanges.isNotEmpty())
            }
            val firstSeason = plan.seasons.firstOrNull { it !in plan.skipped && it !in plan.exactSeasons }
            val first = firstSeason?.let { season ->
                supplied(season)
                    
                    ?: ElevateAnimeIdResolver.resolveImdbSeason(plan.imdb, season, origin)
            }
            plan.seasons.map { season ->
                async {

                    val value = if (season in plan.exactSeasons) {

                        plan.provided[season]?.takeIf { it.imdb == plan.imdb }
                    } else supplied(season)
                        ?: if (season == firstSeason) first else first?.takeIf { item ->
                        val absolute = plan.numbers[season].orEmpty()
                            .mapNotNull { plan.absolutes[season to it] }
                        absolute.isNotEmpty() && absolute.size == plan.numbers[season]?.size &&
                            absolute.all { n -> item.tmdbRanges.any { r ->
                                n >= r.start && (r.end == null || n <= r.end)
                            } }
                    } ?: if (season in plan.skipped) {

                        ElevateAnimeIdResolver.cachedImdbSeason(plan.imdb, season)
                    } else {

                        ElevateAnimeIdResolver.resolveImdbSeason(plan.imdb, season, origin)
                    }

                    season to value
                }
            }.awaitAll().toMap()
        }

    fun logicalEpisodes(base: List<ResultEpisode>): List<ResultEpisode> =
        base.sortedWith(compareBy<ResultEpisode> { it.seasonIndex ?: it.season ?: 0 }
            .thenBy { it.episode }).distinctBy { Triple(it.seasonIndex, it.season, it.episode) }

    fun nativeSeasonNumbers(base: List<ResultEpisode>): Map<Int, List<Int>> =
        base.mapNotNull { ep ->
            val season = ep.seasonIndex?.takeIf { it in 0..99 && it == ep.season }
                ?: return@mapNotNull null
            ep.episode.takeIf { it > 0 }?.let { season to it }
        }.groupBy({ it.first }, { it.second })

    fun fillAbsoluteNumbers(numbersBySeason: Map<Int, List<Int>>,
        absoluteByEpisode: MutableMap<Pair<Int, Int>, Int>) {
        var previous = 0
        var expectedSeason = 1
        for (season in numbersBySeason.keys.sorted()) {
            val numbers = numbersBySeason[season].orEmpty().distinct().sorted()
            if (season != expectedSeason || numbers.isEmpty() ||
                numbers != (1..numbers.size).toList()) break
            for (number in numbers)
                absoluteByEpisode.putIfAbsent(season to number, previous + number)
            previous += numbers.size
            expectedSeason++
        }
    }

    fun unavailableSeasons(seasons: List<Int>, numbers: Map<Int, List<Int>>,
        skipped: Set<Pair<Int, Int>>): Set<Int> = seasons.filter { season ->
        val episodes = numbers[season].orEmpty()
        episodes.isNotEmpty() && episodes.all { (season to it) in skipped }
    }.toSet()

    private suspend fun verifiedAddonEpisodes(
        base: List<ResultEpisode>, source: Source,
        mappings: Map<Int, ElevateAnimeIdResolver.Mapping?>,
        imdb: String?, anime: Boolean, specialSeason: Int?,
        sourceStatuses: Map<Pair<Int, Int>, SourceEpisodeStatus>, titleScoped: Boolean
    ): Map<Pair<Int, Int>, EpisodeMeta> {
        val videos = source.videos.withIndex().filter { (_, video) ->
            (video.season ?: -1) >= 0 && (video.number ?: 0) > 0 &&
                (video.season != 0 || video.explicitSeason)
        }
        if (videos.isEmpty()) {
            return emptyMap()
        }
        val byPair = videos.groupBy { it.value.season!! to it.value.number!! }
        fun addonImdbPair(video: AioVideo): Pair<Int, Int>? {
            if (video.imdbSeason != null && video.imdbEpisode != null &&
                (video.imdbId == null || video.imdbId == imdb))
                return video.imdbSeason to video.imdbEpisode
            val parts = video.id?.split(':') ?: return null
            if (parts.size != 3 || parts[0] != imdb) return null
            val season = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val number = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return season to number
        }
        val byImdb = videos.mapNotNull { row -> addonImdbPair(row.value)?.let { it to row } }
            .groupBy({ it.first }, { it.second })
        val byAbsolute = videos.filter {
            it.value.absoluteEpisode != null
        }.groupBy { it.value.absoluteEpisode!! }
        val dateParser = EpisodeDates()
        fun day(raw: String?) = dateParser.day(raw)
        val dates = videos.associate { it.index to day(it.value.meta.date) }
        val byDay = videos.filter { dates[it.index] != null }
            .groupBy { dates[it.index]!! }
        val nativeDate = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val kitsuAbsolutes = mutableMapOf<String, Map<Pair<Int, Int>, Int>>()
        val used = mutableSetOf<Int>()
        val mappedEpisodes = LinkedHashMap<Pair<Int, Int>, EpisodeMeta>()
        val lastBySeason = mutableMapOf<Pair<String, Int>, Int>()
        val imdbIdPattern = Regex("tt[0-9]+")
        for (episode in base) {
            val season = episode.seasonIndex?.takeIf {
                it == episode.season && it in 0..99 && episode.episode > 0
            } ?: continue
            val key = season to episode.episode
            val special = season == specialSeason
            val sourceDate = if (key in sourceStatuses) sourceStatuses[key]?.date
                else episode.airDate?.let { nativeDate.format(java.util.Date(it)) }
            val day = day(sourceDate)
            val raw = if (byImdb.isNotEmpty()) runCatching {
                JSONObject(episode.data)
            }.getOrNull() else null
            val explicitSeason = raw?.let { json ->
                json.optInt("imdbSeason").takeIf {
                    json.has("imdbSeason") && !json.isNull("imdbSeason") && it >= 0
                }
            }
            val rawId = raw?.optString("id").orEmpty().substringBefore(':')
            val embedded = raw?.optString("id")?.split(':')?.takeIf {
                it.size == 3 && it[0] == imdb
            }
            val originalImdbSeason = explicitSeason
                ?: embedded?.get(1)?.toIntOrNull()?.takeIf { it >= 0 }
                ?: season.takeIf { !titleScoped && rawId.matches(imdbIdPattern) }
            val originalImdbEpisode = raw?.optInt("imdbEpisode")?.takeIf { it > 0 }
                ?: embedded?.get(2)?.toIntOrNull()?.takeIf { it > 0 }
                ?: episode.episode
            val imdbPair = originalImdbSeason?.let { it to originalImdbEpisode }
            fun eligible(candidate: IndexedValue<AioVideo>): Boolean {
                if (candidate.index in used || (candidate.value.season == 0) != special)
                    return false
                val candidateImdb = addonImdbPair(candidate.value)
                if (imdbPair != null && candidateImdb != null && candidateImdb != imdbPair)
                    return false
                val candidateDay = dates[candidate.index]
                return day == null || candidateDay == null ||
                    kotlin.math.abs(day - candidateDay) < 30L
            }
            fun unique(options: List<IndexedValue<AioVideo>>, requireDate: Boolean = false)
                : IndexedValue<AioVideo>? = options.filter { candidate ->
                eligible(candidate) && (!requireDate || day != null &&
                    dates[candidate.index]?.let {
                        kotlin.math.abs(day - it) <= 1L
                    } == true)
            }.singleOrNull()

            val mapping = mappings[season]
            val offsetKey = mapping?.tmdbSeason?.let { mapping.tmdb.orEmpty() to it }
            val fromEpisode = mapping?.tmdbFromEpisode
                ?: offsetKey?.let { lastBySeason[it]?.plus(1) } ?: 1
            val episodeImdb = if (titleScoped) mapping?.episodeImdb ?: imdb else imdb
            val imdbSeason = if (titleScoped) mapping?.imdbSeason?.takeIf {
                mapping.episodeImdb == episodeImdb
            } else season
            val imdbNumber = episode.episode +
                (if (titleScoped) (mapping?.imdbFromEpisode ?: 1) - 1 else 0)
            val absolute = sourceStatuses[key]?.absolute ?: if (anime && episodeImdb != null &&
                imdbSeason != null && byAbsolute.isNotEmpty()) {
                if (!kitsuAbsolutes.containsKey(episodeImdb))
                    kitsuAbsolutes[episodeImdb] = ElevateAnimeIdResolver.kitsuApiImdbAbsolutes(episodeImdb)
                kitsuAbsolutes[episodeImdb]?.get(imdbSeason to imdbNumber)
                    ?.takeIf { it != episode.episode || !titleScoped && season == 1 }
            } else null
            val range = absolute?.let { n -> mapping?.tmdbRanges?.singleOrNull {
                n >= it.start && (it.end == null || n <= it.end)
            } }
            val target = range?.let { it.season to absolute!! }
                ?: mapping?.tmdbSeason?.let { it to (fromEpisode + episode.episode - 1) }

            val exact = imdbPair?.let { unique(byImdb[it].orEmpty()) }
            val mapped = target?.let { unique(byPair[it].orEmpty(),
                requireDate = anime && (source.aioTmdbId == null || source.aioTmdbId != mapping?.tmdb)) }
            val kitsu = absolute?.let { unique(byAbsolute[it].orEmpty(),
                requireDate = anime && titleScoped && it == episode.episode) }
            val direct = unique(byPair[key].orEmpty(), requireDate = anime)
            val airDate = day?.let { d -> unique((-1L..1L).flatMap {
                byDay[d + it].orEmpty()
            }, requireDate = true) }
            val selected = exact ?: mapped ?: kitsu ?: direct ?: airDate
            if (selected != null) {
                used += selected.index
                mappedEpisodes[key] = selected.value.meta
                if (offsetKey != null && target ==
                    (selected.value.season to selected.value.number))
                    lastBySeason[offsetKey] = maxOf(
                        lastBySeason[offsetKey] ?: 0, selected.value.number!!
                    )
            }
        }
        return mappedEpisodes
    }

    data class Source(val source: String = "TMDB",
        val originalLanguage: String? = null, val tmdbAnimation: Boolean = false,
        val tmdbNonAnimation: Boolean = false, val tmdbSeasons: Map<Int, Int> = emptyMap(),
        val aioTmdbId: String? = null, val aioLocale: String? = null, val aioId: String? = null,
        val videos: List<AioVideo> = emptyList(), val episodes: Map<Pair<Int, Int>, EpisodeMeta> = emptyMap())

    data class Input(val source: Source, val base: List<ResultEpisode>, val nativeResponse: LoadResponse?,
        val syncData: Map<String, String>, val url: String, val detailId: String?,
        val detailLocale: String, val classificationLocale: String, val completeAio: Boolean,
        val episodeOnlyDetail: Boolean = false)

    data class Match(val target: Triple<String, Int, Int>, val date: String?, val score: Double?,
        val exactEpisodeImdbId: String? = null)
    data class Reference(val data: String, val season: Int, val number: Int)
    data class Resolution(val tmdbEpisodes: Map<Pair<Int, Int>, EpisodeMeta>,
        val verifiedAddon: Map<Pair<Int, Int>, EpisodeMeta>, val matches: Map<Pair<Int, Int>, Match>,
        val ids: ElevateMediaIdentity.Ids, val localTitle: String?,
        val mappings: List<ElevateAnimeIdResolver.Mapping>, val anime: Boolean,
        val nativeAnime: Boolean, val specialSeason: Int?, val resolvedImdb: String?,
        val sourceExactSeasons: Set<Int> = emptySet(),
        val sourceVerifiedAnimeSeasons: Set<Int> = emptySet()) {
        fun references(base: List<ResultEpisode>): List<Reference> = base.mapNotNull { ep ->
            val season = ep.seasonIndex?.takeIf { it == ep.season }
                ?: 1.takeIf { nativeAnime && localTitle != null && ep.season in listOf(null, 1) }
                ?: return@mapNotNull null
            Reference(ep.data, season, ep.episode)
        }
    }

    // Only the currently published mapping for each live detail model. Not an API cache.
    data class Published(val response: LoadResponse, val input: Input, val resolution: Resolution,
        val references: List<Reference>, val originalToRebuilt: Map<String, String> = emptyMap()) {
        private val keys = if (input.completeAio)
            ElevateMediaIdentity.episodes(response).mapTo(HashSet()) { it.data }
        else input.base.mapTo(HashSet()) { it.data }
        fun covers(visible: List<ResultEpisode>) = visible.all { it.data in keys }
    }
    private val published = java.util.WeakHashMap<ResultViewModel2, Published>()
    fun publish(model: ResultViewModel2, value: Published) { synchronized(published) {
        published[model] = value
    } }
    fun clear(model: ResultViewModel2) { synchronized(published) { published.remove(model) } }
    fun published(model: ResultViewModel2, response: LoadResponse, visible: List<ResultEpisode>): Published? =
        synchronized(published) {
            published[model]?.takeIf { it.response === response && it.covers(visible) }
        }

    private val hostEpisodesField get() = ElevateHostAccess.episodes

    fun hostEpisodes(model: ResultViewModel2, visible: List<ResultEpisode>): List<ResultEpisode> {
        if (visible.isEmpty()) return visible
        @Suppress("UNCHECKED_CAST")
        val indexed = runCatching {
            hostEpisodesField?.get(model) as? Map<Any, List<ResultEpisode>>
        }.getOrNull() ?: return visible
        val all = indexed.values.flatten()
        val keys = all.mapTo(HashSet()) { it.id to it.data }
        return if (all.isEmpty() || visible.any { (it.id to it.data) !in keys }) visible else all
    }

    suspend fun nativeInput(response: LoadResponse, syncData: Map<String, String>,
        base: List<ResultEpisode>, locale: String): Input {
        val ids = ElevateMediaIdentity.collect(response, extraSync = syncData, urls = listOf(response.url))
        val hint = syncData["metadata_tmdb_id"]?.takeIf {
            it.toLongOrNull()?.let { number -> number > 0 } == true &&
                syncData["metadata_tmdb_type"] == "tv"
        }
        val standardId = ids.tmdb ?: hint ?: tmdbId(ids, false)
        val standardDetails = standardId?.let { ElevateTmdbMetadata.details(it, false, locale) }
        val verifiedId = if (standardDetails == null && syncData.containsKey("metadata_kitsu_imdb_episodes")) {
            nativeSeasonNumbers(base).entries.sortedBy { it.key }.firstNotNullOfOrNull { (season, numbers) ->
                ElevateMediaIdentity.verifiedSourceAnimeSeason(response, syncData, ids, season, numbers, locale)?.tmdb
            }?.takeUnless { it == standardId }
        } else null
        val verifiedDetails = verifiedId?.let { ElevateTmdbMetadata.details(it, false, locale) }
        val useVerified = verifiedDetails != null &&
            ElevateTmdbMetadata.animationFromGenres(verifiedDetails.optJSONArray("genres")) != false
        val id = if (useVerified) verifiedId else standardId
        val details = if (useVerified) verifiedDetails else standardDetails
        val animation = ElevateTmdbMetadata.animationFromGenres(details?.optJSONArray("genres"))
        val seasons = details?.optJSONArray("seasons")?.let { rows ->
            (0 until rows.length()).mapNotNull { i ->
                rows.optJSONObject(i)?.let { row ->
                    val season = row.optInt("season_number", -1)
                    val count = row.optInt("episode_count", -1)
                    if (season >= 0 && count >= 0) season to count else null
                }
            }.toMap()
        }.orEmpty()
        return Input(Source(originalLanguage = details?.string("original_language"),
            tmdbAnimation = animation == true, tmdbNonAnimation = animation == false,
            tmdbSeasons = seasons), base, response, syncData, response.url, id, locale, locale, false,
            episodeOnlyDetail = useVerified)
    }

    suspend fun resolve(input: Input, includeOmitted: Boolean = false, includeText: Boolean = true,
        directPrefetch: Pair<Pair<String, String>, Deferred<ElevateAnimeIdResolver.Mapping?>>? = null,
        seasonPrefetch: Pair<SeasonMappingPlan, Deferred<Map<Int, ElevateAnimeIdResolver.Mapping?>>>? = null,
        previous: Resolution? = null): Resolution = coroutineScope {
        val (source, base, nativeResponse, syncData, url, detailId, detailLocale,
            classificationLocale, completeAio, episodeOnlyDetail) = input
        val origin = if (includeOmitted) "EPISODE_RATINGS" else "METADATA_SWAP"
        // Pure sorting/deduplication, with the original stable selection order.
        val mappingBase = if (completeAio) base else withContext(Dispatchers.Default) {
            logicalEpisodes(base)
        }
        val ids = ElevateMediaIdentity.collect(nativeResponse,
            extraSync = syncData, urls = listOf(url))
        val nativeAnime = nativeResponse?.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
        val confirmedNonAnimation = !nativeAnime && (source.tmdbNonAnimation ||
            (!source.tmdbAnimation && ElevateMediaIdentity.confirmedNonAnimation(nativeResponse,
                syncData, ids.tmdb, ids.imdb, false,
                classificationLocale)))
        val classifiedAnime = ElevateMediaIdentity.anime(nativeResponse, base.firstOrNull(), ids,
            sync = syncData, animation = if (confirmedNonAnimation) false else source.tmdbAnimation.takeIf { it },
            originalLanguage = source.originalLanguage, traceFeature = "EPISODE_MAPPING")
        val trace = "feature=$origin ctx=${url.hashCode()} imdb=${ElevateAnimeTrace.id(ids.imdb)} tmdb=$detailId"
        val aioBySeason = if (completeAio)
            source.videos.groupBy { it.season ?: 0 } else emptyMap()
        val seasons = if (completeAio) aioBySeason.keys.toList()
        else mappingBase.mapNotNull { episode ->
            episode.seasonIndex?.takeIf {
                it == episode.season && it in 0..99 && episode.episode > 0
            }
        }.distinct()
        // StremioC already exposes Season S as its sole named season.
        val specialSeason = if (completeAio || 0 in seasons) 0 else
            (nativeResponse as? TvSeriesLoadResponse)?.seasonNames
                ?.singleOrNull()?.season?.takeIf {
                    syncData?.get("metadata_swap_allowed") == "true"
                }
        val numbersBySeason = if (completeAio)
            source.videos.mapNotNull { v ->
                val season = v.season?.takeIf { it >= 0 } ?: return@mapNotNull null
                val number = v.number?.takeIf { it > 0 } ?: return@mapNotNull null
                season to number
            }.groupBy({ it.first }, { it.second })
        else nativeSeasonNumbers(mappingBase)
        val sourceVerifiedAnime = if ((!classifiedAnime || episodeOnlyDetail) && !confirmedNonAnimation && !completeAio &&
            detailId != null && syncData.containsKey("metadata_kitsu_imdb_episodes")) {
            seasons.filter { it > 0 && it != specialSeason }.map { season ->
                async(Dispatchers.IO) {
                    ElevateMediaIdentity.verifiedSourceAnimeSeason(nativeResponse, syncData, ids, season,
                        numbersBySeason[season].orEmpty(), classificationLocale)?.takeIf { it.tmdb == detailId }
                        ?.let { season to it }
                }
            }.awaitAll().filterNotNull().toMap()
        } else emptyMap()
        val anime = classifiedAnime || sourceVerifiedAnime.isNotEmpty()
        fun animeSeason(season: Int) = classifiedAnime && !episodeOnlyDetail || season in sourceVerifiedAnime
        android.util.Log.i("ElevateAnimeTrace", "stage=EPISODE_CLASSIFY $trace nativeType=${nativeResponse?.type} nativeAnime=$nativeAnime anime=$anime confirmedNonAnimation=$confirmedNonAnimation animeIds=${ids.animeIds} suppliedKitsu=${syncData.containsKey("metadata_kitsu_imdb_episodes")} base=${mappingBase.size}")
        val titleId = titleScopedAnimeId(ids.original)
            ?: if (completeAio) titleScopedAnimeId(source.aioId) else null
        val animeLookup = if (classifiedAnime) titleId?.let {
            it.substringBefore(':') to it.substringAfter(':').substringBefore(':')
        } ?: directAnimeLookup(ids) else null
        val directMapping = animeLookup?.let { key ->
            val prefetched = directPrefetch?.takeIf { it.first == key }?.second
            if (prefetched != null) {
                prefetched.await()
            } else ElevateAnimeIdResolver.resolve(key.first, key.second, origin)
        }
        val mappedImdb = if (source.source == "TMDB" || includeOmitted) directMapping?.takeIf {
            it.tmdb == null || it.tmdb == detailId
        }?.imdb else null
        val imdb = if (anime) (ids.imdb ?: mappedImdb
            ?: detailId?.takeIf { source.source == "TMDB" || includeOmitted }
                ?.let { ElevateIdResolver.imdbForTmdb(it, false, if (includeOmitted) "EPISODE_RATINGS" else "METADATA_SWAP") })
            ?.takeIf { it.matches(Regex("tt[0-9]+")) } else null
        // Native anime providers often expose tracker IDs in syncData
        // instead of a Stremio-style original ID or JSON episode payload.
        val nativeLocalTitle = if (
            nativeAnime && seasons.none { it > 1 } && ids.original?.startsWith("tt") != true &&
            directMapping != null
        ) animeLookup?.let { (kind, id) ->
            val mappedId = when (kind) {
                "kitsu" -> directMapping.kitsu
                "mal" -> directMapping.mal
                "anilist" -> directMapping.anilist
                else -> null
            }
            if (mappedId == id) "$kind:$id" else null
        } else null
        val sourceStatuses = if (completeAio) emptyMap() else sourceEpisodeStatuses(syncData)
        val sourceTmdbId = syncData["metadata_tmdb_id"]?.takeIf {
            syncData["metadata_tmdb_type"] == "tv" && it == detailId
        }
        // Reuse only confirmed, one-to-one source targets for the same TMDB work.
        val suppliedTargets = sourceTmdbTargets(syncData, detailId, specialSeason, sourceStatuses)
        // Reuse verified native title identity only for a title-local season, not
        // source-owned episode targets or a rebuilt AIO series.
        val nativeTitleScoped = !completeAio && ids.original == null &&
            !syncData.containsKey("metadata_swap_allowed") &&
            suppliedTargets.isEmpty() && nativeLocalTitle != null &&
            detailId != null && directMapping?.tmdb == detailId
        val titleScoped = classifiedAnime && (titleId != null || nativeTitleScoped) &&
            seasons.filter { it > 0 } == listOf(1)
        android.util.Log.i("ElevateAnimeTrace", "stage=EPISODE_AXIS $trace titleScoped=$titleScoped nativeTitleScoped=$nativeTitleScoped direct=${directMapping != null} suppliedTargets=${suppliedTargets.size} seasons=$seasons")
        // AIO video matching still needs its own provider identity. Do not skip it.
        val exactSeasons = if (source.source == "TMDB" && !titleScoped)
            exactSourceSeasons(numbersBySeason, suppliedTargets).filterTo(mutableSetOf()) { season ->
                directMapping?.takeIf { it.matchesSeason(season) }?.tmdb
                    ?.let { it == sourceTmdbId } != false
            } else emptySet()
        val sourceSeasonData by lazy {
            syncData["metadata_tmdb_episode_data"]?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()
            }?.takeIf { it.optString("id") == sourceTmdbId }
        }
        suspend fun seasonData(id: String, season: Int, locale: String, requestOrigin: String): JSONObject? {
            if (id != sourceTmdbId || !syncData.containsKey("metadata_tmdb_episode_data"))
                return ElevateTmdbMetadata.season(id, season, locale, requestOrigin)
            ElevateTmdbMetadata.cachedSeason(id, season, locale)?.let { return it }
            val payload = sourceSeasonData?.takeIf {
                id == sourceTmdbId && it.optString("locale").equals(locale, true)
            }?.optJSONObject("seasons")?.optJSONObject(season.toString())
            val stamp = payload?.optLong("at", -1) ?: -1
            val rows = payload?.optJSONArray("episodes")
            if (payload != null && rows != null && rows.length() > 0 && payload.optInt("count", -1) == rows.length() &&
                stamp > 0 && System.currentTimeMillis() - stamp in 0 until ElevateTmdbMetadata.SEASON_TTL) {
                val numbers = (0 until rows.length()).mapNotNull { i ->
                    rows.optJSONObject(i)?.optInt("episode_number", -1)?.takeIf { it > 0 }
                }
                if (numbers.size == rows.length() && numbers.distinct().size == rows.length()) {
                    android.util.Log.i("ElevateAnimeTrace", "stage=TMDB_SOURCE_ROWS $trace tmdb=$id season=$season count=${rows.length()}")
                    return payload
                }
            }
            return ElevateTmdbMetadata.season(id, season, locale, requestOrigin)
        }
        val explicitAbsolutes = if (completeAio) mutableMapOf<Pair<Int, Int>, Int>() else sourceAbsolutes(sourceStatuses)
        if (completeAio) source.videos.forEach { video ->
            val season = video.season
            val number = video.number
            val absolute = video.absoluteEpisode
            if (season != null && number != null && absolute != null && absolute > 0)
                explicitAbsolutes[season to number] = absolute
        }
        val absoluteByEpisode = explicitAbsolutes.toMutableMap()
        if (!titleScoped) fillAbsoluteNumbers(numbersBySeason, absoluteByEpisode)
        val skipFallback = if (!anime) emptySet() else if (completeAio)
            source.videos.mapNotNull { video ->
                if (video.available != false && video.meta.date != null) null
                else video.season?.let { s -> video.number?.let { n -> s to n } }
            }.toSet()
        else sourceFallbackSkips(sourceStatuses).filter { animeSeason(it.first) }.toSet()
        val skipSeasons = unavailableSeasons(seasons, numbersBySeason, skipFallback)
        // Specials always request the work's exact TMDB season 0, independent of anime mappings.
        // Use the same request filter as the final batch and never query a known empty skipped season.
        val specialTarget = detailId?.takeIf {
            !episodeOnlyDetail && source.source == "TMDB" && !completeAio && specialSeason != null && specialSeason in seasons &&
                (previous == null || numbersBySeason[specialSeason].orEmpty().any {
                    (specialSeason to it) !in previous.matches
                }) &&
                (if (specialSeason in skipSeasons) source.tmdbSeasons
                 else source.tmdbSeasons.filterValues { count -> count > 0 }).let { known ->
                    known.isEmpty() || (0 in known && (known[0] != 0 || specialSeason !in skipSeasons))
                }
        }
        val specialPrefetch = specialTarget?.let { id ->
            val locale = detailLocale
            async(Dispatchers.IO) {
                run {
                    seasonRequests.withPermit {
                        withTimeoutOrNull(10_000L) { seasonData(id, 0, locale, "$origin:SPECIAL") }
                    }
                }
            }
        }
        val regularSeasons = seasons.filter { it > 0 }
        val initialSeasonMappings = if (!classifiedAnime || episodeOnlyDetail) sourceVerifiedAnime
            else if (titleScoped) mapOf(1 to directMapping)
            else if (imdb != null && regularSeasons.isNotEmpty()) {
            val plan = seasonPlan(imdb, regularSeasons, numbersBySeason, absoluteByEpisode,
                skipSeasons, syncData, ids, exactSeasons)
            val prefetched = seasonPrefetch?.takeIf { it.first == plan }?.second
            if (prefetched != null) prefetched.await() else initialMappings(plan, origin)
        } else emptyMap()
        // A paged S1 feed may carry absolute numbers without E1 in the page.
        // Only trust them when AIOStreams identifies the exact range.
        if (source.source == "TMDB" && !completeAio && anime && !titleScoped &&
            seasons.size == 1 && seasons[0] == 1) {
            val ranges = initialSeasonMappings[1]?.tmdbRanges.orEmpty()
                .ifEmpty { directMapping?.tmdbRanges.orEmpty() }
            for (number in numbersBySeason[1].orEmpty()) {
                if (ranges.singleOrNull { number >= it.start &&
                        (it.end == null || number <= it.end) } != null)
                    absoluteByEpisode.putIfAbsent(1 to number, number)
            }
        }
        val seasonMappings = if (!classifiedAnime || episodeOnlyDetail) sourceVerifiedAnime
            else if (!titleScoped && imdb != null && regularSeasons.isNotEmpty()) {
            // Keep verified AIO ranges. Retry only seasons without a reliable
            // season/range claim, with bounded concurrent fallback lookups.
            val fallbackLimiter = Semaphore(5)
            regularSeasons.map { season ->
                async(Dispatchers.IO) {
                    val initial = initialSeasonMappings[season]
                    if (season in exactSeasons) {
                        return@async season to initial
                    }
                    val absolutes = numbersBySeason[season].orEmpty()
                        .mapNotNull { absoluteByEpisode[season to it] }
                    val rangeVerified = initial != null && absolutes.isNotEmpty() &&
                        absolutes.size == numbersBySeason[season]?.size &&
                        absolutes.all { value -> initial.tmdbRanges.any { range ->
                            value >= range.start &&
                                (range.end == null || value <= range.end)
                        } }
                    val seasonVerified = initial != null &&
                        ElevateWatchHistoryRules.verifiedSeason(season,
                            listOf(initial.imdbSeason, initial.tvdbSeason,
                                initial.traktSeason, initial.tmdbSeason),
                            seasons.size > 1)
                    val selected = if (rangeVerified || seasonVerified) initial else {
                        val probe = numbersBySeason[season].orEmpty()
                            .filterNot { (season to it) in skipFallback }.minOrNull()
                        if (probe == null) null else withTimeoutOrNull(8_000L) {
                            fallbackLimiter.withPermit {
                                ElevateAnimeIdResolver.verifiedEpisode(imdb, season,
                                    probe, feature = "TMDB_SWAP")?.mapping
                            }
                        }
                    }
                    season to selected
                }
            }.awaitAll().toMap()
        } else initialSeasonMappings
        val verifiedAddon = if (!completeAio && source.source == "AIO")
            verifiedAddonEpisodes(mappingBase, source, seasonMappings, imdb, anime,
                specialSeason, sourceStatuses, titleScoped)
        else emptyMap()
        val targetsByEpisode = previous?.matches?.toMutableMap() ?: mutableMapOf<Pair<Int, Int>, Match>()
        val tmdbEpisodes = withContext(Dispatchers.IO) {
            val dateParser = EpisodeDates()
            val nativeDate = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
            val parsedDays = HashMap<String, Long?>()
            fun dayOf(raw: String?): Long? {
                val date = raw?.take(10) ?: return null
                if (parsedDays.containsKey(date)) return parsedDays[date]
                return dateParser.day(date).also { parsedDays[date] = it }
            }
            fun EpisodeMeta.hasNonText() = poster != null && date != null &&
                runTime != null && rating != null
            fun EpisodeMeta.isComplete() = realName != null && description != null && hasNonText() &&
                (!anime || TmdbEpisodeName.defaultNumber(realName) == null)
            val completeSourceSeasons = if (source.source == "AIO" && !includeOmitted)
                seasons.filter { appSeason ->
                    if (completeAio) aioBySeason[appSeason]?.let { list ->
                        list.isNotEmpty() && list.all { it.meta.isComplete() }
                    } == true else numbersBySeason[appSeason].orEmpty().distinct()
                        .takeIf { it.isNotEmpty() }?.all { number ->
                            verifiedAddon[appSeason to number]?.isComplete() == true
                        } == true
                }.toSet() else emptySet()
            // Configured addons do not necessarily use the app language.
            // Only skip local lookup with explicit locale and exact TMDB identity.
            val sameAioLocale = source.aioLocale?.let {
                Locale.forLanguageTag(it.replace('_', '-')).toLanguageTag()
                    .equals(Locale.forLanguageTag(detailLocale).toLanguageTag(), true)
            } == true
            val textOnlySeasons = if (completeAio && !includeOmitted && !anime && sameAioLocale &&
                detailId != null && source.aioTmdbId == detailId)
                seasons.filter { appSeason ->
                    aioBySeason[appSeason]?.let { list ->
                        list.isNotEmpty() && list.all {
                            it.explicitSeason && (it.number ?: 0) > 0 && it.meta.hasNonText()
                        } && list.map { it.number }.distinct().size == list.size
                    } == true
                }.toSet() else emptySet()
            // The TMDB season counts select request candidates only, never
            // establish an episode match without existing date/Kitsu checks.
            val cumulativeFallback = if (source.source == "TMDB" &&
                !completeAio && anime && seasons.size == 1 && seasons[0] == 1 &&
                source.tmdbSeasons.count { it.key > 0 && it.value > 0 } > 1) {
                val numbers = numbersBySeason[1].orEmpty().distinct()
                val candidates = mutableMapOf<Int, Int>()
                var previous = 0
                for ((season, count) in source.tmdbSeasons.toSortedMap()) {
                    if (season <= 0 || count <= 0) continue
                    val end = previous + count
                    if (season > 1) for (number in numbers) {
                        if (number > previous && number <= end)
                            candidates[number] = season
                    }
                    previous = end
                }
                candidates
            } else emptyMap()
            val requests = seasons.flatMap { sourceSeason ->
                if (episodeOnlyDetail && sourceSeason !in sourceVerifiedAnime) return@flatMap emptyList()
                if (sourceSeason in exactSeasons && sourceTmdbId != null) {
                    return@flatMap suppliedTargets.filterKeys { it.first == sourceSeason }.values
                        .map { it.first }.distinct().map { Triple(sourceSeason, it, sourceTmdbId) }
                }
                val isSpecial = sourceSeason == specialSeason
                val direct = directMapping?.takeIf {
                    titleScoped && sourceSeason == 1 || !titleScoped && it.matchesSeason(sourceSeason)
                }
                val mapping = direct ?: seasonMappings[sourceSeason]
                val id = if (isSpecial) detailId else
                    mapping?.tmdb?.takeIf { mapping.tmdbSeason != null ||
                        mapping.tmdbRanges.isNotEmpty() } ?: detailId
                if (id == null) {
                    return@flatMap emptyList<Triple<Int, Int, String>>()
                }
                val requested = if (isSpecial) 0 else mapping?.tmdbSeason ?: sourceSeason
                val known = if (id == detailId) {
                    // Zero-count seasons prevent speculative fallback only for
                    // source-unavailable episodes; normal split-season rules stay intact.
                    if (sourceSeason in skipSeasons) source.tmdbSeasons
                    else source.tmdbSeasons.filterValues { it > 0 }
                } else emptyMap()
                val only = known.filter { it.key > 0 && it.value > 0 }.keys.singleOrNull()
                val actual = if (!isSpecial && animeSeason(sourceSeason) && known.isNotEmpty() &&
                    requested !in known && only != null && sourceSeason !in skipSeasons) only else requested
                val absolutes = numbersBySeason[sourceSeason].orEmpty()
                    .mapNotNull { absoluteByEpisode[sourceSeason to it] }
                val ranges = if (isSpecial) emptyList() else mapping?.tmdbRanges.orEmpty()
                val mappedSeasons = ranges.filter { range ->
                    absolutes.any { it >= range.start &&
                        (range.end == null || it <= range.end) }
                }.map { it.season }.distinct()
                val fullyMapped = absolutes.isNotEmpty() &&
                    absolutes.size == numbersBySeason[sourceSeason]?.size &&
                    absolutes.all { n -> ranges.any { r ->
                        n >= r.start && (r.end == null || n <= r.end)
                    } }
                val fallbackSeasons = if (!isSpecial && id == detailId &&
                    sourceSeason == 1 && cumulativeFallback.isNotEmpty())
                    numbersBySeason[sourceSeason].orEmpty().mapNotNull { number ->
                        val absolute = absoluteByEpisode[sourceSeason to number] ?: number
                        cumulativeFallback[number]?.takeIf {
                            ranges.none { range ->
                                absolute >= range.start &&
                                    (range.end == null || absolute <= range.end)
                            }
                        }
                    }.distinct() else emptyList()
                val covered = fallbackSeasons.isNotEmpty() &&
                    numbersBySeason[sourceSeason].orEmpty().all { number ->
                        val absolute = absoluteByEpisode[sourceSeason to number] ?: number
                        cumulativeFallback[number] != null || ranges.any { range ->
                            absolute >= range.start &&
                                (range.end == null || absolute <= range.end)
                        }
                    }
                val targets = if (isSpecial) listOf(0)
                    else if (fullyMapped && mappedSeasons.isNotEmpty() &&
                        fallbackSeasons.isEmpty()) mappedSeasons
                    else if (covered) (mappedSeasons + fallbackSeasons).distinct()
                    else (mappedSeasons + actual + fallbackSeasons).distinct()
                val suppliedSeasons = if (id == sourceTmdbId)
                    suppliedTargets.filterKeys { it.first == sourceSeason }.values.map { it.first }
                    else emptyList()
                (targets + suppliedSeasons).distinct().filter { known.isEmpty() || (it in known &&
                    (known[it] != 0 || sourceSeason !in skipSeasons)) }.map {
                    Triple(sourceSeason, it, id)
                }
            }.distinct()
            val responses = requests.map { (appSeason, targetSeason, id) ->
                async(Dispatchers.IO) {
                    if (appSeason in completeSourceSeasons || previous != null &&
                        numbersBySeason[appSeason].orEmpty().all { (appSeason to it) in previous.matches })
                        return@async Triple(appSeason, id to targetSeason,
                            emptyMap<Int, EpisodeMeta>())
                    if (appSeason in textOnlySeasons && id == detailId && appSeason == targetSeason)
                        return@async Triple(appSeason, id to targetSeason,
                            aioBySeason.getValue(appSeason).associate { it.number!! to it.meta })
                    val response = if (specialPrefetch != null && appSeason == specialSeason &&
                        targetSeason == 0 && id == specialTarget) {
                        specialPrefetch.await()
                    } else seasonRequests.withPermit {
                        withTimeoutOrNull(10_000L) {
                                seasonData(id, targetSeason, detailLocale, "$origin:PRIMARY")
                            }
                    }
                    val values = response?.optJSONArray("episodes")
                    val byNumber = if (values == null) emptyMap()
                        else (0 until values.length()).mapNotNull { index ->
                            values.optJSONObject(index)?.let { ep ->
                                ep.optInt("episode_number").takeIf { it > 0 }
                                    ?.let { it to ep.episodeMeta(true) }
                            }
                        }.toMap()
                    Triple(appSeason, id to targetSeason, byNumber)
                }
            }.awaitAll()
            val nativeByEpisode = buildMap<Triple<Int?, Int?, Int>, ResultEpisode> {
                for (episode in mappingBase) {
                    putIfAbsent(Triple(episode.seasonIndex, episode.season, episode.episode), episode)
                }
            }
            val aioByEpisode = buildMap<Pair<Int?, Int?>, AioVideo> {
                for (video in source.videos) putIfAbsent(video.season to video.number, video)
            }
            fun originalEpisodeDate(key: Pair<Int, Int>): String? =
                if (completeAio) aioByEpisode[key]?.meta?.date
                else if (key in sourceStatuses) sourceStatuses[key]?.date
                else nativeByEpisode[Triple(key.first, key.first, key.second)]
                    ?.airDate?.let { nativeDate.format(java.util.Date(it)) }
            val responsesByTarget = responses.groupBy { it.first to it.second.first }
            val result = LinkedHashMap<Pair<Int, Int>, EpisodeMeta>()
            val textGaps = linkedMapOf<Pair<String, Int>, MutableList<EpisodeTextGap>>()
            fun record(key: Pair<Int, Int>, target: Triple<String, Int, Int>, data: EpisodeMeta,
                exactEpisodeImdbId: String? = null) {
                result[key] = data.copy(tmdbNumber = target.third)
                if (key.first !in textOnlySeasons || target.first != detailId || target.second != key.first)
                    targetsByEpisode[key] = Match(target, data.date, data.rating, exactEpisodeImdbId)
                val addon = (if (completeAio) source.episodes[key] else verifiedAddon[key])
                    ?.withoutDefaultAt(target.third)
                val title = addon?.realName == null && data.realName == null
                val plot = addon?.description == null && data.description == null
                if (includeText && (title || plot))
                    textGaps.getOrPut(target.first to target.second) { ArrayList() }
                        .add(EpisodeTextGap(key, target.third, title, plot, key in skipFallback))
            }
            val textScope = this
            val originalLanguages = mutableMapOf<String, Deferred<String?>>()
            val textResponses = mutableMapOf<Triple<String, Int, String>, Deferred<JSONObject?>>()
            val earlyTextJobs = mutableListOf<Deferred<Map<Pair<Int, Int>, EpisodeMeta>>>()
            val appLanguage = Locale.forLanguageTag(detailLocale).language
            fun startTextPatch(part: Pair<String, Int>, gaps: List<EpisodeTextGap>):
                Deferred<Map<Pair<Int, Int>, EpisodeMeta>> {
                val snapshot = gaps.associate { it.key to result.getValue(it.key) }
                return textScope.async {
                    val id = part.first
                    val original = if (id == detailId) source.originalLanguage else
                        synchronized(originalLanguages) {
                            originalLanguages.getOrPut(id) {
                                textScope.async {
                                    seasonRequests.withPermit {
                                        withTimeoutOrNull(10_000L) {
                                            ElevateTmdbMetadata.originalLanguage(id, false, detailLocale)
                                        }
                                    }
                                }
                            }
                        }.await()
                    val locales = listOfNotNull(
                        original?.let { tmdbLocaleTag(Locale.forLanguageTag(it.replace('_', '-'))) },
                        "en-US"
                    ).distinctBy { Locale.forLanguageTag(it).language }.filter {
                        Locale.forLanguageTag(it).language != appLanguage
                    }
                    val changed = HashMap<Pair<Int, Int>, EpisodeMeta>()
                    var pending = gaps
                    for ((localeIndex, locale) in locales.withIndex()) {
                        if (pending.isEmpty()) break
                        // Preserve every possible title lookup. When only unavailable plots
                        // remain after the first language, reuse existing data without a new request.
                        val cachedOnly = localeIndex > 0 && pending.all { gap ->
                            gap.unavailable && (!gap.title ||
                                (changed[gap.key] ?: snapshot.getValue(gap.key)).realName != null)
                        }
                        val response = if (cachedOnly) {
                            val existing = synchronized(textResponses) {
                                textResponses[Triple(id, part.second, locale)]
                            }
                            if (existing != null) existing.await()
                            else ElevateTmdbMetadata.cachedSeason(id, part.second, locale)
                        } else synchronized(textResponses) {
                            textResponses.getOrPut(Triple(id, part.second, locale)) {
                                textScope.async {
                                    seasonRequests.withPermit {
                                        withTimeoutOrNull(10_000L) {
                                            seasonData(id, part.second, locale, "$origin:TEXT_FALLBACK")
                                        }
                                    }
                                }
                            }
                        }.await()
                        if (response == null) {
                            break
                        }
                        val values = response.optJSONArray("episodes")
                        if (values == null) {
                            break
                        }
                        val needed = pending.groupBy { it.number }
                        for (i in 0 until values.length()) {
                            val ep = values.optJSONObject(i) ?: continue
                            val number = ep.optInt("episode_number", -1)
                            val matches = needed[number] ?: continue
                            val title = ep.string("name")?.takeUnless {
                                TmdbEpisodeName.isDefault(it, number)
                            }
                            val plot = ep.string("overview")
                            for (gap in matches) {
                                val old = changed[gap.key] ?: snapshot.getValue(gap.key)
                                val name = old.realName ?: title?.takeIf { gap.title }
                                val description = old.description ?: plot?.takeIf { gap.plot }
                                if (name != old.realName || description != old.description)
                                    changed[gap.key] = old.copy(realName = name, description = description)
                            }
                        }
                        pending = pending.filter { gap ->
                            val value = changed[gap.key] ?: snapshot.getValue(gap.key)
                            (gap.title && value.realName == null) ||
                                (gap.plot && value.description == null)
                        }
                    }
                    changed
                }
            }
            // The mapping coroutine alone owns result, used and textGaps.
            // Workers receive immutable snapshots and share only read-only responses.
            fun scheduleTextPatches() {
                for ((part, gaps) in textGaps) {
                    if (gaps.isNotEmpty()) earlyTextJobs += startTextPatch(part, gaps.toList())
                }
                textGaps.clear()
            }
            val used = mutableSetOf<Triple<String, Int, Int>>()
            val reserved = previous?.matches?.values?.map { it.target }?.toSet().orEmpty()
            val sourceImdbClaims = sourceStatuses.values.mapNotNull { it.episodeImdbId }.groupingBy { it }.eachCount()
            val graphCache = mutableMapOf<String, Map<String, Pair<Int, Int>>>()
            val sourceOwners = if (sourceTmdbId == null) emptyMap() else
                suppliedTargets.filterKeys { it.first in exactSeasons }.entries.associate {
                    Triple(sourceTmdbId, it.value.first, it.value.second) to it.key
                }
            fun free(key: Pair<Int, Int>, target: Triple<String, Int, Int>) =
                target !in used && target !in reserved &&
                    (sourceOwners[target]?.let { it == key } != false)
            val imdbKitsu = mutableMapOf<String, Map<Pair<Int, Int>, Int>>()
            val titleKitsu = mutableMapOf<String, Map<Int, Int>>()
            for (appSeason in seasons.sorted()) {
                if (episodeOnlyDetail && appSeason !in sourceVerifiedAnime) continue
                if (appSeason in completeSourceSeasons) {
                    continue
                }
                val isSpecial = appSeason == specialSeason
                val isAnimeSeason = animeSeason(appSeason)
                val mapping = directMapping?.takeIf {
                    titleScoped && appSeason == 1 || !titleScoped && it.matchesSeason(appSeason)
                } ?: seasonMappings[appSeason]
                val kitsuId = mapping?.kitsu ?: ids.kitsu
                val targetId = if (isSpecial || appSeason in exactSeasons) detailId else
                    mapping?.tmdb?.takeIf {
                        mapping.tmdbSeason != null || mapping.tmdbRanges.isNotEmpty()
                    } ?: detailId
                if (targetId == null) {
                    continue
                }
                // When a later cour shares the same TMDB title/season and AIO has no
                // fromEpisode, continue after the last *verified* previous mapping.
                val mappedTmdbSeason = mapping?.tmdbSeason
                val priorEnd = if (mapping?.tmdbFromEpisode == null &&
                    mappedTmdbSeason != null)
                    used.asSequence().filter { it.first == targetId &&
                        it.second == mappedTmdbSeason }
                        .map { it.third }.maxOrNull() else null
                val fromEpisode = mapping?.tmdbFromEpisode ?: priorEnd?.plus(1) ?: 1
                val sourceFromEpisode = if (titleScoped) 1 else mapping?.run {
                    when {
                        episodeImdb == imdb && imdbSeason == appSeason && imdbFromEpisode != null -> imdbFromEpisode
                        tvdbSeason == appSeason && tvdbFromEpisode != null -> tvdbFromEpisode
                        traktSeason == appSeason && traktFromEpisode != null -> traktFromEpisode
                        tmdbSeason == appSeason && tmdbFromEpisode != null -> tmdbFromEpisode
                        else -> this.fromEpisode
                    }
                } ?: 1
                val targets = responsesByTarget[appSeason to targetId].orEmpty()
                    .associate { it.second.second to it.third }
                val targetsByDay by lazy(LazyThreadSafetyMode.NONE) {
                    targets.flatMap { (season, episodes) ->
                        episodes.mapNotNull { (number, value) ->
                            dayOf(value.date)?.let { it to (season to number) }
                        }
                    }.groupBy({ it.first }, { it.second })
                }
                for (number in numbersBySeason[appSeason].orEmpty().distinct().sorted()) {
                    val key = appSeason to number
                    val existing = previous?.matches?.get(key)
                    if (existing != null && previous != null) {
                        targetsByEpisode[key] = existing
                        previous.tmdbEpisodes[key]?.let { result[key] = it }
                        used.add(existing.target)
                        continue
                    }
                    val sourceDate = originalEpisodeDate(key)
                    val originalDay = dayOf(sourceDate)
                    val absolute = absoluteByEpisode[key]
                    val claimedRange = absolute?.let { n ->
                        mapping?.tmdbRanges?.singleOrNull {
                            n >= it.start && (it.end == null || n <= it.end)
                        }
                    }
                    val range = claimedRange?.takeIf { candidate ->
                        val targetDay = dayOf(targets[candidate.season]?.get(absolute!!)?.date)
                        (explicitAbsolutes[key] != null && (!titleScoped || absolute != number)) ||
                            originalDay != null && targetDay != null &&
                            kotlin.math.abs(originalDay - targetDay) <= 1L
                    }
                    val aioTarget = if (isSpecial) 0 to number else
                        range?.let { it.season to absolute!! }
                        ?: mapping?.tmdbSeason?.takeIf {
                            claimedRange == null || mapping.tmdbFromEpisode != null
                        }?.let {
                            it to (fromEpisode + number - sourceFromEpisode)
                        }
                        ?: if (!isAnimeSeason) appSeason to number else null
                    val aioData = aioTarget?.let { targets[it.first]?.get(it.second) }
                    val dateDiff = originalDay?.let { date ->
                        dayOf(aioData?.date)?.let { kotlin.math.abs(date - it) }
                    }
                    val dateRejected = isAnimeSeason && dateDiff != null && dateDiff >= 30L
                    val aioKey = aioTarget?.takeIf {
                        aioData != null && !dateRejected &&
                            (range != null || priorEnd == null ||
                                dateDiff != null && dateDiff <= 1L) &&
                            free(key, Triple(targetId, it.first, it.second))
                    }
                    val suppliedKey = if (targetId != sourceTmdbId ||
                        aioKey != null && appSeason !in exactSeasons) null else
                        suppliedTargets[key]?.takeIf { target ->
                            val data = targets[target.first]?.get(target.second)
                            val day = dayOf(data?.date)
                            data != null &&
                                (originalDay == null || day == null || kotlin.math.abs(originalDay - day) < 30L) &&
                                free(key, Triple(targetId, target.first, target.second))
                        }
                    var kitsuAbsolute: Int? = null
                    var kitsuKey: Pair<Int, Int>? = null
                    if (aioKey == null && suppliedKey == null && classifiedAnime && !episodeOnlyDetail) {
                        val episodeImdb = if (titleScoped && !isSpecial) mapping?.episodeImdb ?: imdb else imdb
                        val imdbSeason = if (isSpecial) 0 else if (titleScoped)
                            mapping?.imdbSeason?.takeIf { mapping.episodeImdb == episodeImdb } else appSeason
                        val imdbNumber = number + (if (titleScoped && !isSpecial)
                            (mapping?.imdbFromEpisode ?: 1) - 1 else 0)
                        val imdbAbsolute = if (explicitAbsolutes[key] == null &&
                            episodeImdb != null && imdbSeason != null) {
                            if (!imdbKitsu.containsKey(episodeImdb) && key !in skipFallback)
                                imdbKitsu[episodeImdb] = ElevateAnimeIdResolver.kitsuApiImdbAbsolutes(episodeImdb)
                            imdbKitsu[episodeImdb]?.get(imdbSeason to imdbNumber)
                        } else null
                        kitsuAbsolute = explicitAbsolutes[key] ?: imdbAbsolute
                            ?: if (seasons.count { it > 0 } == 1 && kitsuId != null && !isSpecial) {
                                if (!titleKitsu.containsKey(kitsuId) && key !in skipFallback)
                                    titleKitsu[kitsuId] =
                                        ElevateAnimeIdResolver.kitsuApiAbsoluteEpisodes(kitsuId)
                                titleKitsu[kitsuId]?.get(number)
                            } else null
                        val candidates = kitsuAbsolute?.let { n ->
                            targets.flatMap { (season, episodes) ->
                                if (episodes.containsKey(n)) listOf(season to n)
                                else emptyList()
                            }
                        }.orEmpty().filter { candidate ->
                            val targetDay = dayOf(targets[candidate.first]?.get(candidate.second)?.date)
                            val n = candidate.second
                            val verifiedAbsolute = n > number &&
                                (explicitAbsolutes[key] == n || imdbAbsolute == n ||
                                    mapping?.tmdbFromEpisode?.let { it + number - sourceFromEpisode == n } == true)
                            free(key, Triple(targetId, candidate.first, candidate.second)) &&
                                (candidate.first == 0) == isSpecial &&
                                !(dateRejected && candidate == aioTarget) &&
                                (originalDay != null && targetDay != null &&
                                    kotlin.math.abs(originalDay - targetDay) <= 1L ||
                                    verifiedAbsolute && (originalDay == null || targetDay == null ||
                                        kotlin.math.abs(originalDay - targetDay) < 30L))
                        }
                        kitsuKey = candidates.singleOrNull()
                    }
                    val airDateCandidates = if (aioKey == null && suppliedKey == null && kitsuKey == null &&
                        originalDay != null && isAnimeSeason) {
                        (-1L..1L).flatMap { delta ->
                            targetsByDay[originalDay + delta].orEmpty()
                        }.distinct()
                    } else emptyList()
                    val airDateKey = airDateCandidates.singleOrNull()
                        ?.takeIf { free(key, Triple(targetId, it.first, it.second)) }
                    val mapped = (if (appSeason in exactSeasons) suppliedKey ?: aioKey
                        else aioKey ?: suppliedKey) ?: kitsuKey ?: airDateKey
                    if (mapped != null) {
                        val data = targets[mapped.first]?.get(mapped.second)
                        if (data != null) {
                            used.add(Triple(targetId, mapped.first, mapped.second))
                            record(key, Triple(targetId, mapped.first, mapped.second), data)
                        }
                    }
                }
                // Only repair gaps; normal mapping and its date guards remain authoritative.
                // Use rows already fetched from this verified TMDB work/season, never a new target season.
                if (isAnimeSeason && !isSpecial && !completeAio && imdb == ids.imdb && imdb != null &&
                    (mapping?.takeIf { it.episodeImdb == imdb && it.imdbSeason == appSeason }?.tmdb == targetId ||
                        targetId == sourceTmdbId)) {
                    val pending = numbersBySeason[appSeason].orEmpty().distinct().mapNotNull { number ->
                        val key = appSeason to number
                        val status = sourceStatuses[key]
                        val episodeId = status?.episodeImdbId?.takeUnless { it == imdb }
                        if (result[key] != null || status == null || status.unavailable ||
                            episodeId == null || sourceImdbClaims[episodeId] != 1) null
                        else key to episodeId
                    }
                    if (pending.isNotEmpty()) {
                        val graph = graphCache[targetId] ?: ElevateEpisodeRatings.exactGraphTmdbTargets(targetId)
                            .also { graphCache[targetId] = it }
                        for ((key, episodeId) in pending) {
                            val coords = graph[episodeId] ?: continue
                            val exact = targets[coords.first]?.get(coords.second) ?: continue
                            val target = Triple(targetId, coords.first, coords.second)
                            if (!free(key, target) || suppliedTargets.any { it.key != key && it.value == coords &&
                                targetId == sourceTmdbId }) continue
                            used.add(target)
                            record(key, target, exact, episodeId)
                            android.util.Log.i("ElevateAnimeTrace", "stage=EPISODE_GRAPH_IMDB_EXACT $trace appSeason=$appSeason episode=${key.second} targetSeason=${coords.first} targetEpisode=${coords.second}")
                        }
                    }
                }
                // Retry only episodes that the existing season-level mapping could not match.
                val tvdbMapping = initialSeasonMappings[appSeason]
                val tvdbSeason = if (titleScoped) tvdbMapping?.tvdbSeason else appSeason
                val tvdbOffset = if (titleScoped) (tvdbMapping?.tvdbFromEpisode ?: 1) - 1 else 0
                val missing = if (classifiedAnime && !episodeOnlyDetail && !isSpecial && imdb != null &&
                    tvdbMapping?.tvdb != null && tvdbSeason != null)
                    numbersBySeason[appSeason].orEmpty().distinct().sorted().filter {
                        result[appSeason to it] == null && (appSeason to it) !in skipFallback
                    } else emptyList()
                if (missing.isNotEmpty()) {
                    scheduleTextPatches()
                    val tvdbId = tvdbMapping!!.tvdb!!
                    val limit = Semaphore(10)
                    val verified = withTimeoutOrNull(6_000L) {
                        missing.map { number ->
                            async(Dispatchers.IO) {
                                limit.withPermit {
                                    number to ElevateAnimeIdResolver.resolveTvdbEpisode(
                                        tvdbId, tvdbSeason!!, number + tvdbOffset, origin)
                                }
                            }
                        }.awaitAll()
                    }.orEmpty()
                    android.util.Log.i("ElevateAnimeTrace", "stage=TVDB_FALLBACK $trace appSeason=$appSeason tvdb=$tvdbId tvdbSeason=$tvdbSeason offset=$tvdbOffset requested=${missing.size} verified=${verified.count { it.second != null }}")
                    val additionalSeasons = targets.map { (season, episodes) ->
                        (targetId to season) to episodes
                    }.toMap().toMutableMap()
                    for ((number, exact) in verified) {
                        if (exact?.tvdbFromEpisode == null || exact.tmdb == null ||
                            exact.tmdbSeason == null || exact.tmdbFromEpisode == null) continue
                        if (titleScoped && mapping?.kitsu != null && exact.kitsu != mapping.kitsu)
                            continue
                        val mappedEpisode = exact.tmdbFromEpisode.toLong() +
                            number + tvdbOffset - exact.tvdbFromEpisode
                        if (mappedEpisode !in 1L..Int.MAX_VALUE.toLong()) continue
                        val part = exact.tmdb to exact.tmdbSeason
                        val target = Triple(part.first, part.second, mappedEpisode.toInt())
                        if (!free(appSeason to number, target)) continue
                        var episodes = additionalSeasons[part]
                        if (episodes == null) {
                            val response = withTimeoutOrNull(10_000L) {
                                seasonRequests.withPermit {
                                    seasonData(part.first, part.second, detailLocale, "$origin:TVDB_FALLBACK")
                                }
                            }
                            val values = response?.optJSONArray("episodes")
                            val fetched = if (values == null) emptyMap() else
                                (0 until values.length()).mapNotNull { index ->
                                    values.optJSONObject(index)?.let { ep ->
                                        ep.optInt("episode_number").takeIf { it > 0 }
                                            ?.let { it to ep.episodeMeta(true) }
                                    }
                                }.toMap()
                            additionalSeasons[part] = fetched
                            episodes = fetched
                        }
                        val candidate = episodes[mappedEpisode.toInt()] ?: continue
                        val sourceDate = originalEpisodeDate(appSeason to number)
                        val sourceDay = dayOf(sourceDate)
                        val candidateDay = dayOf(candidate.date)
                        if (sourceDay != null && candidateDay != null &&
                            kotlin.math.abs(sourceDay - candidateDay) >= 30L) continue
                        used.add(target)
                        record(appSeason to number, target, candidate)
                    }
                }
            }
            scheduleTextPatches()
            for (patch in earlyTextJobs.awaitAll()) result.putAll(patch)
            result
        }
        val mappings = (listOfNotNull(directMapping) +
            seasonMappings.values.filterNotNull() + previous?.mappings.orEmpty()).distinct()
        val localTitle = titleId?.takeIf { titleScoped } ?: nativeLocalTitle
        android.util.Log.i("ElevateAnimeTrace", "stage=EPISODE_MAPPING_RESULT $trace anime=$anime resolvedImdb=${ElevateAnimeTrace.id(imdb)} seasons=$seasons sourceExact=$exactSeasons mappings=${mappings.size} targets=${targetsByEpisode.size} tmdbRows=${tmdbEpisodes.size} addonRows=${verifiedAddon.size} specials=$specialSeason")
        Resolution(tmdbEpisodes, verifiedAddon, targetsByEpisode, ids, localTitle, mappings,
            anime, nativeAnime, specialSeason, imdb, exactSeasons + previous?.sourceExactSeasons.orEmpty(),
            if (!classifiedAnime || episodeOnlyDetail)
                sourceVerifiedAnime.keys + previous?.sourceVerifiedAnimeSeasons.orEmpty() else emptySet())
    }
}
