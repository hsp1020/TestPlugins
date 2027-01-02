package com.hsp1020.elevate

import android.content.Context
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleSearch

/** Common identity for all external subtitle sources. Presentation never changes playback identity. */
internal object SubtitleMediaResolver {
    data class Media(
        val title: String, val display: String?, val offlineApi: String?, val row: ResultEpisode?,
        val type: TvType?, val movie: Boolean, val sync: Map<String, String>, val ids: ElevateMediaIdentity.Ids,
        val season: Int?, val episode: Int?, val sourceSeason: Int?, val seasonYear: Int?, val firstYear: Int?,
        val cachedAnime: Boolean
    ) {
        val english get() = sync["metadata_swap_english_title"]?.takeIf(String::isNotBlank) ?: title
        val original get() = sync["metadata_swap_original_title"]?.takeIf(String::isNotBlank)
        // A season-level identity stays stable across source changes and episode IDs.
        fun packScope(year: Int?): OnlineSubtitleResolver.PackScope? {
            if (movie || episode == null) return null
            val localSeason = season ?: sourceSeason ?: if (ids.animeIds) 1 else return null
            val work = listOf("kitsu" to ids.kitsu, "anilist" to ids.anilist, "mal" to ids.mal,
                "tmdb" to ids.tmdb, "imdb" to ids.imdb).firstOrNull { !it.second.isNullOrBlank() }
                ?.let { "${it.first}:${it.second}" }
                ?: year?.let { "title:${english.trim().lowercase(java.util.Locale.ROOT)}:$it" }
                ?: return null
            val key = SubtitleArchiveResolver.digest("$work|$localSeason|${sourceSeason ?: localSeason}".toByteArray())
            return OnlineSubtitleResolver.PackScope(key,episode,localSeason)
        }
        fun query(language: String?, year: Int?) = SubtitleSearch(query = english, lang = language,
            imdbId = ids.imdb, tmdbId = ids.tmdb?.toIntOrNull(), malId = ids.mal?.toIntOrNull(),
            aniListId = ids.anilist?.toIntOrNull(),
            seasonNumber = if (movie) null else sourceSeason,
            epNumber = if (movie) null else ids.imdbEpisode ?: episode, year = year)
        suspend fun resolvedQuery(language: String?, year: Int?): OnlineSubtitleResolver.Query {
            val base = query(language,year)
            val scope = packScope(year)
            if (!ids.animeIds || (base.imdbId != null && (movie || ids.imdbEpisode != null)))
                return OnlineSubtitleResolver.Query(base,original,season,episode,scope)
            val candidates = listOf("kitsu" to ids.kitsu,"anilist" to ids.anilist,"mal" to ids.mal)
            var resolvedMapping: ElevateAnimeIdResolver.Mapping? = ElevateMediaIdentity.seasonMapping(sync,ids,sourceSeason)
            for ((source,id) in candidates) {
                if(resolvedMapping!=null) break
                if(id==null) continue
                resolvedMapping=ElevateAnimeIdResolver.resolve(source,id,"online-subtitles")
                if(resolvedMapping!=null) break
            }
            val mapping=resolvedMapping
            if (mapping==null) return OnlineSubtitleResolver.Query(base,original,season,episode,scope)
            if(movie) return OnlineSubtitleResolver.Query(base.copy(imdbId=base.imdbId ?: mapping.episodeImdb,
                tmdbId=base.tmdbId ?: mapping.tmdb?.toIntOrNull()),original)
            val local = episode ?: return OnlineSubtitleResolver.Query(base,original,scope=scope)
            val imdbCompatible=base.imdbId==null || base.imdbId==mapping.episodeImdb
            val imdbEpisode = ids.imdbEpisode ?: if(imdbCompatible)
                mapping.imdbFromEpisode?.let { it+local-1 } ?: local else base.epNumber ?: local
            // Multi-range mappings use the existing absolute-episode coordinate, not the local index.
            val absolute = ElevateEpisodeMapping.sourceEpisodeStatuses(sync)[(season ?: 1) to local]?.absolute
            val tmdbRange = absolute?.let { n -> mapping.tmdbRanges.singleOrNull { range ->
                n>=range.start && (range.end==null || n<=range.end)
            } }
            val tmdbCompatible=base.tmdbId==null || base.tmdbId.toString()==mapping.tmdb
            val tmdbEpisode = if(!tmdbCompatible) episode else if (tmdbRange != null) absolute else mapping.tmdbFromEpisode?.let { it+local-1 } ?: local
            val mappedImdb = mapping.episodeImdb?.takeIf { mapping.imdbSeason!=null }
            val mappedTmdb = mapping.tmdb?.toIntOrNull()?.takeIf { mapping.tmdbSeason!=null || tmdbRange!=null }
            val resolved = base.copy(imdbId=base.imdbId ?: mappedImdb,tmdbId=base.tmdbId ?: mappedTmdb,
                seasonNumber=ids.imdbSeason ?: mapping.imdbSeason?.takeIf { imdbCompatible } ?: base.seasonNumber,
                epNumber=imdbEpisode)
            return OnlineSubtitleResolver.Query(resolved, original,
                if(tmdbCompatible) tmdbRange?.season ?: mapping.tmdbSeason ?: season else season,tmdbEpisode,scope)
        }
    }
    fun resolve(vm: PlayerGeneratorViewModel, presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
        context: Context): Media? {
        val state = vm.state.generatorState
        return resolve(state?.meta as? ResultEpisode, state?.meta as? ExtractorUri,
            state?.response, state?.response?.let(presentation), context)
    }
    fun resolve(episode: ResultEpisode?, offline: ExtractorUri?, metadata: LoadResponse?,
        shown: ElevateMetadataSwap.PlayerPresentation?, context: Context?): Media? {
    val header = context?.let { ctx -> offline?.parentId?.let {
        ctx.getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, it.toString())
    } }
    val saved = context?.let { ctx -> offline?.let { ElevateOfflineMedia.identity(ctx, it) } }
    val titleIdentity = context?.let { ElevateOfflineMedia.titleIdentity(it, offline?.parentId) }
    val display = shown?.title?.takeIf(String::isNotBlank)
    val title = listOfNotNull(display, episode?.headerName, offline?.headerName, metadata?.name, header?.name)
        .firstOrNull(String::isNotBlank)
    if (title.isNullOrBlank()) return null
    val row = episode?.let { shown?.present(it) ?: it }
    val type = row?.tvType ?: offline?.tvType ?: metadata?.type ?: header?.type
    val movie = ElevateMediaIdentity.actualMovie(type?.isMovieType() == true ||
        (metadata == null && saved?.movie == true), metadata, episode?.data, shown?.sync)
    val sync = metadata?.syncData.orEmpty() + shown?.sync.orEmpty()
    val ids = ElevateMediaIdentity.collect(metadata, episodeData = episode?.data, extraSync = shown?.sync,
        urls = listOfNotNull(header?.url)).merge(saved?.let {
        ElevateMediaIdentity.Ids(it.imdb, it.tmdb, it.mal, it.anilist, it.kitsu, it.simkl, it.original,
            it.imdbSeason, it.imdbEpisode)
    } ?: ElevateMediaIdentity.Ids()).merge(titleIdentity?.let {
        ElevateMediaIdentity.Ids(it.imdb, it.tmdb, it.mal, it.anilist, it.kitsu, it.simkl, it.original)
    } ?: ElevateMediaIdentity.Ids())
    val season = if (movie) null else row?.season ?: offline?.season
    val number = if (movie) null else row?.episode ?: offline?.episode
    val sourceSeason = if (movie) null else ids.imdbSeason ?: season
    fun year(value: String?) = value?.take(4)?.toIntOrNull()?.takeIf { it in 1800..2100 }
    val seasonYear = sourceSeason?.let { sn ->
        runCatching { org.json.JSONObject(sync["metadata_season_years"].orEmpty()).optInt(sn.toString()) }
            .getOrNull()?.takeIf { it in 1800..2100 }
    }
    val firstYear = sourceSeason?.let { sn ->
        year(ElevateEpisodeMapping.sourceEpisodeStatuses(sync)[sn to 1]?.date)
            ?: ElevateMediaIdentity.episodes(metadata).filter { (it.season ?: 1) == sn && it.episode == 1 }
                .mapNotNull { ep -> ep.date?.let { date ->
                    java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                        timeInMillis = date
                    }.get(java.util.Calendar.YEAR).takeIf { it in 1800..2100 }
                } }.distinct().singleOrNull()
    }
    return Media(title, display, header?.apiName, row, type, movie, sync, ids,
        season, number, sourceSeason, seasonYear, firstYear,
        saved?.anime == true || titleIdentity?.anime == true)
    }
}
