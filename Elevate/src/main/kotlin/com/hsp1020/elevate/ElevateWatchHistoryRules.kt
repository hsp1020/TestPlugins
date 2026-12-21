package com.hsp1020.elevate

/** Pure, deterministic safety rules shared by the season-history UI and JVM regression tests. */
internal object ElevateWatchHistoryRules {
    internal enum class MediaMode { MOVIE, GENERAL_SERIES, SINGLE_ANIME, SEASONAL_ANIME }
    val animePrefixes = ElevateMediaIdentity.animePrefixes

    fun mode(movie: Boolean, anime: Boolean, seasons: Int): MediaMode = when {
        movie -> MediaMode.MOVIE
        !anime -> MediaMode.GENERAL_SERIES
        seasons > 1 -> MediaMode.SEASONAL_ANIME
        else -> MediaMode.SINGLE_ANIME
    }

    /** Simkl's explicit non-anime result overrides speculative native anime IDs. */
    fun verifiedAnime(native: Boolean, speculative: Boolean, segment: String?,
        aioConfirmed: Boolean): Boolean =
        if (!speculative) native || segment == "anime" else when (segment) {
            "anime" -> true
            "tv", "movies" -> false
            else -> aioConfirmed
        }

    data class SourceKitsuHint(val imdb: String, val season: Int, val episode: Int, val kitsu: String) {
        // Match the independently resolved tracker mapping to the same IMDb axis and Kitsu title.
        // A page hint is not a tracker target or proof of episode coverage on its own.
        fun matches(mappedImdb: String?, mappedSeason: Int?, mappedStart: Int?, mappedKitsu: String?): Boolean =
            imdb == mappedImdb && season == mappedSeason && kitsu == mappedKitsu &&
                (mappedStart ?: 1) in 1..episode
    }

    fun sourceKitsuHint(imdb: String?, season: Int, episode: Int?,
        snapshot: Pair<String, Map<Pair<Int, Int>, Pair<String, Int>>>?): SourceKitsuHint? {
        if (snapshot == null || imdb == null || snapshot.first != imdb ||
            season <= 0 || episode == null || episode <= 0) return null
        val (kitsu, local) = snapshot.second[season to episode] ?: return null
        return kitsu.takeIf { local > 0 && (it.toLongOrNull() ?: 0L) > 0L }
            ?.let { SourceKitsuHint(imdb, season, episode, it) }
    }

    /** A reverse anime-ID lookup needs a separate IMDb/TMDB anchor and the selected season. */
    fun matchingAnimeIdentity(imdb: String?, tmdb: String?, mappedImdb: String?,
        mappedTmdb: String?, season: Int, seasonClaims: Collection<Int?>): Boolean {
        val matched = (imdb != null && imdb == mappedImdb) ||
            (tmdb != null && tmdb == mappedTmdb)
        return matched && (imdb == null || mappedImdb == null || imdb == mappedImdb) &&
            (tmdb == null || mappedTmdb == null || tmdb == mappedTmdb) &&
            consistentSeason(season, seasonClaims)
    }

    /** Never reuse a title-wide Simkl anime ID for another or an unverified season. */
    fun animeIdsForSeason(aio: Map<String, String>, simkl: Map<String, String>,
        multi: Boolean, season: Int): Map<String, String> = when {
        aio.isNotEmpty() -> aio
        !multi && season == 1 -> simkl
        else -> emptyMap()
    }

    /** Discard speculative native IDs before merging verified IDs into provider sync data. */
    fun verifiedSyncIds(raw: Map<String, String>, trusted: Map<String, String>,
        speculative: Boolean): Map<String, String> {
        if (!speculative) return raw
        return raw.filterKeys { it !in animePrefixes } +
            trusted.filterKeys { it in animePrefixes }
    }

    /** StremioC selects the first valid IMDb, TVDB, Trakt or TMDB season. */
    fun preferredSeason(claims: List<Int?>): Int? = claims.firstOrNull { it != null && it > 0 }

    /** StremioC accepts season 1 or any matching provider claim for later seasons. */
    fun consistentSeason(season: Int, claims: Collection<Int?>): Boolean =
        season > 0 && (season == 1 || claims.any { it == season })

    /** For multi-season pages, season-one claims must not silently accept a later cour. */
    fun verifiedSeason(season: Int, claims: Collection<Int?>, multi: Boolean): Boolean {
        val known = claims.filterNotNull().filter { it > 0 }
        return if (multi && season == 1) 1 in known
            else consistentSeason(season, claims)
    }

    /** A standalone MAL/Kitsu/AniList page is already a specific anime season. */
    fun originalSeasonId(original: String?, singleSeason: Boolean): Map<String, String> {
        if (!singleSeason) return emptyMap()
        val found = original?.let {
            Regex("^(${ElevateMediaIdentity.animePrefixPattern}):([0-9]+)$").matchEntire(it)
        } ?: return emptyMap()
        val id = found.groupValues[2].toLongOrNull()?.takeIf { it > 0L }
            ?: return emptyMap()
        return mapOf(found.groupValues[1] to id.toString())
    }

    fun selectedSeason(seasons: List<Int>, index: Int?, episodeBased: Boolean,
        allowSingleZeroAnime: Boolean = false): Int? {
        val selected = if (seasons.isNotEmpty()) index?.let { seasons.getOrNull(it) }
            else if (!episodeBased) 1 else null
        return selected?.takeIf { it > 0 ||
            (it == 0 && episodeBased && allowSingleZeroAnime && seasons.size == 1) }
    }

    /** Keep IDs found in this season even when another season shares them. */
    fun seasonIdsFor(season: Int, bySeason: Map<Int, Map<String, String>>)
        : Map<String, String> = bySeason[season].orEmpty().filterValues { it.isNotBlank() }

    fun specialSeasonLabel(label: String): Boolean =
        label.trim().let { it.equals("S", ignoreCase = true) || it.endsWith(" S") }

    fun canRemoveWholeSeries(
        clearSelectedSeason: Boolean, otherSeasons: Map<Int, Set<Int>>
    ): Boolean = clearSelectedSeason && otherSeasons.values.all { it.isEmpty() }

    /** Completion must use the selected provider's own title/season episode count. */
    fun verifiedCompletionEpisodes(provider: String, total: Int?, source: String): Int? =
        total?.takeIf { count ->
            count > 0 && when (provider) {
                "kitsu" -> source == "kitsu-episodeCount"
                "anilist" -> source == "provider-metadata" || source == "provider-status"
                else -> false
            }
        }

    fun removedLibraryEntryMatches(none: Boolean, watched: Int?): Boolean =
        none && (watched ?: 0) == 0

    fun completedReadbackMatches(total: Int?, completed: Boolean, watched: Int?): Boolean =
        total != null && total > 0 && completed && watched == total

    /** Preserve existing per-title prefix progress; modify only the requested delta. */
    fun splitProgress(counts: List<Int>, watched: List<Int>, desired: Int): List<Int>? {
        if (counts.isEmpty() || counts.size != watched.size ||
            counts.any { it <= 0 } || watched.indices.any { watched[it] !in 0..counts[it] } ||
            desired < 0 || desired.toLong() > counts.sumOf { it.toLong() }) return null
        val result = watched.toMutableList()
        var delta = desired.toLong() - watched.sumOf { it.toLong() }
        val order = if (delta >= 0) counts.indices else counts.indices.reversed()
        for (i in order) {
            if (delta == 0L) break
            val change = if (delta > 0) minOf(delta, (counts[i] - result[i]).toLong())
                else -minOf(-delta, result[i].toLong())
            result[i] += change.toInt()
            delta -= change
        }
        return result.takeIf { delta == 0L }
    }

    /** The returned delta consists exclusively of verified episode keys in the selected season. */
    fun episodeDelta(
        available: List<Int>, watched: Set<Int>, desiredWatched: Int
    ): List<Int>? {
        if (available.isEmpty() || available.any { it <= 0 } ||
            available.distinct().size != available.size ||
            watched.any { it !in available } || desiredWatched !in 0..available.size) return null
        val diff = desiredWatched - watched.size
        val delta = when {
            diff > 0 -> available.filterNot { it in watched }.take(diff)
            diff < 0 -> available.filter { it in watched }.takeLast(-diff)
            else -> emptyList()
        }
        return delta.takeIf { it.size == kotlin.math.abs(diff) }
    }
}
