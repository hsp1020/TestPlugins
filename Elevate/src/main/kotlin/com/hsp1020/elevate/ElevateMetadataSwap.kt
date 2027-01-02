package com.hsp1020.elevate

import com.hsp1020.homecompose.hero.HeroPresentation
import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import com.hsp1020.elevate.ElevateEpisodeMapping.EpisodeMeta
import com.hsp1020.elevate.ElevateEpisodeMapping.AioVideo
import com.hsp1020.elevate.ElevateEpisodeMapping.SeasonMappingPlan
import com.hsp1020.elevate.ElevateEpisodeMapping.episodeMeta
import com.hsp1020.elevate.ElevateEpisodeMapping.sourceFallbackSkips
import com.hsp1020.elevate.ElevateEpisodeMapping.titleScopedAnimeId
import com.hsp1020.elevate.ElevateEpisodeMapping.tmdbId
import com.hsp1020.elevate.ElevateEpisodeMapping.directAnimeLookup
import com.hsp1020.elevate.ElevateEpisodeMapping.initialMappings
import com.hsp1020.elevate.ElevateEpisodeMapping.logicalEpisodes
import com.hsp1020.elevate.ElevateEpisodeMapping.nativeSeasonNumbers
import com.hsp1020.elevate.ElevateEpisodeMapping.fillAbsoluteNumbers
import com.hsp1020.elevate.ElevateEpisodeMapping.unavailableSeasons
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ExtractedTrailerData
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.utils.txt
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.TimeZone
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import java.lang.reflect.InvocationTargetException

/** Metadata presentation only: playback, episode identity and sync data remain provider-owned. */
internal class ElevateMetadataSwap(
    private val application: Application,
    private val onPlayerTitlesChanged: () -> Unit = {},
    private val onPlotReady: (Fragment) -> Unit = {}
) :
    Application.ActivityLifecycleCallbacks {

    private data class Metadata(
        val title: String?, val overview: String?, val poster: String?,
        val background: String?, val logo: String?, val genres: List<String>,
        val year: String?, val rating: Double?, val duration: String?,
        val certification: String?, val ongoing: Boolean?,
        val trailers: List<TrailerChoice>, val episodes: Map<Pair<Int, Int>, EpisodeMeta>,
        val actors: List<ActorData>? = null, val people: String? = null,
        val logoForeign: Boolean = false, val source: String = "TMDB",
        val originalTitle: String? = null, val englishTitle: String? = null,
        val videos: List<AioVideo> = emptyList(),
        val originalLanguage: String? = null,
        val tmdbAnimation: Boolean = false,
        val tmdbNonAnimation: Boolean = false,
        val tmdbSeasons: Map<Int, Int> = emptyMap(),
        val aioTmdbId: String? = null,
        val aioLocale: String? = null,
        val aioId: String? = null,
        val episodeOnly: Boolean = false
    ) {
        fun withFallback(other: Metadata?): Metadata {
            if (other == null) return this
            // StremioC's normal-source rule: the addon's logo wins; the TMDB logo
            // language (including absence) still determines the title fallback.
            return copy(
                title = title ?: other.title, overview = overview ?: other.overview,
                poster = poster ?: other.poster, background = background ?: other.background,
                logo = logo ?: other.logo, genres = genres.ifEmpty { other.genres },
                year = year ?: other.year, rating = rating ?: other.rating,
                duration = duration ?: other.duration,
                certification = certification ?: other.certification,
                ongoing = ongoing ?: other.ongoing,
                trailers = other.trailers.ifEmpty { trailers },
                episodes = episodes, actors = actors ?: other.actors,
                people = people ?: other.people,
                logoForeign = (logo ?: other.logo) != null &&
                    (other.logo == null || other.logoForeign),
                originalTitle = originalTitle ?: other.originalTitle,
                englishTitle = englishTitle ?: other.englishTitle,
                originalLanguage = originalLanguage ?: other.originalLanguage,
                tmdbAnimation = tmdbAnimation || other.tmdbAnimation,
                tmdbNonAnimation = tmdbNonAnimation || other.tmdbNonAnimation,
                tmdbSeasons = tmdbSeasons.ifEmpty { other.tmdbSeasons }
            )
        }

        fun presentationData(providerTitle: String?): Map<String, String> {
            val sync = HashMap<String, String>()
            sync["metadata_swap_source"] = source
            sync["logo_expected"] = (!logo.isNullOrBlank()).toString()
            sync["logo_foreign_language"] = logoForeign.toString()
            sync["trailer_choices"] = JSONArray().apply {
                trailers.forEach { item ->
                    put(JSONObject().apply {
                        put("url", item.url)
                        put("title", item.title)
                        put("type", item.type)
                        item.language?.let { put("language", it) }
                    })
                }
            }.toString()
            people?.let { sync["tmdb_people"] = it }
            originalLanguage?.takeIf { it.matches(Regex("[a-zA-Z]{2,3}")) && !it.equals("und", true) }
                ?.let { sync["original_language"] = it.lowercase(Locale.ROOT) }
            providerTitle?.takeIf(String::isNotBlank)?.let { sync["metadata_swap_provider_title"] = it }
            originalTitle?.let { sync["metadata_swap_original_title"] = it }
            englishTitle?.let { sync["metadata_swap_english_title"] = it }
            return sync
        }

        fun toPage(original: ResultData, movie: Boolean, includeActors: Boolean): ResultData {
            return original.copy(
                syncData = HashMap(original.syncData),
                title = title ?: original.title, // Required identity label, not an artwork fallback.
                titleText = txt(title ?: original.title),
                plotText = overview?.takeIf(String::isNotBlank)?.let { txt(it) } ?: original.plotText,
                posterImage = poster, posterBackgroundImage = background,
                backgroundPosterUrl = background, logoUrl = logo,
                posterHeaders = null, tags = genres,
                yearText = year?.let { txt(it) },
                ratingText = rating?.let {
                    txt(R.string.rating_format, String.format(Locale.US, "%.1f", it))
                },
                durationText = if (movie) duration?.let { txt(it) } else null,
                contentRatingText = certification?.let { txt(it) },
                onGoingText = ongoing?.let {
                    txt(if (it) R.string.status_ongoing else R.string.status_completed)
                },
                actors = if (includeActors) actors else original.actors,
                actorsText = if (includeActors) null else original.actorsText
            )
        }
    }

    private fun JSONObject.names(key: String): List<String> =
        optJSONArray(key)?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                when (val item = array.opt(index)) {
                    is JSONObject -> item.string("name")
                    is String -> item.trim().takeIf(String::isNotEmpty)
                    else -> null
                }
            }.distinct()
        } ?: emptyList()

    private fun date(raw: String?): Long? {
        val value = raw?.take(10)?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
            ?: return null
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                isLenient = false
                timeZone = TimeZone.getDefault()
            }.parse(value)?.time
        }.getOrNull()
    }

    private fun addonVideos(meta: JSONObject): List<AioVideo> {
        val array = meta.optJSONArray("videos") ?: return emptyList()
        val parsed = (0 until array.length()).mapNotNull { i ->
            val ep = array.optJSONObject(i) ?: return@mapNotNull null
            val season = ep.optInt("season").takeIf { ep.has("season") && !ep.isNull("season") }
            val number = ep.optInt("episode", ep.optInt("number"))
                .takeIf { (ep.has("episode") && !ep.isNull("episode")) ||
                    (ep.has("number") && !ep.isNull("number")) }
            AioVideo(season, number, ep.episodeMeta(false), ep.string("id"),
                ep.string("imdb_id"), ep.optInt("imdbSeason").takeIf {
                    ep.has("imdbSeason") && !ep.isNull("imdbSeason") && it >= 0
                },
                ep.optInt("imdbEpisode").takeIf { it > 0 },
                ep.optJSONArray("streams")?.takeIf { it.length() > 0 },
                ep.optInt("absoluteEpisode").takeIf { it > 0 },
                ep.has("season") && !ep.isNull("season"), ep.opt("available") as? Boolean)
        }
        // Number missing/zero episodes after the last regular episode in each season.
        val grouped = parsed.groupBy { it.season ?: 0 }
        val lastSeason = (grouped.keys.filter { it > 0 }.maxOrNull() ?: 0) + 1
        return grouped.flatMap { (season, videos) ->
            val regular = videos.filter { (it.number ?: 0) > 0 }.sortedBy { it.number }
            var next = regular.maxOfOrNull { it.number ?: 0 } ?: 0
            val unnamed = videos.filter { (it.number ?: 0) <= 0 }
                .sortedBy { it.meta.name.orEmpty() }
                .map { it.copy(number = ++next) }
            (regular + unnamed).map { it.copy(season = season) }
        }.sortedWith(compareBy({ if (it.season == 0) lastSeason else it.season ?: 0 },
            { it.number ?: 0 }))
    }


    private fun addonActors(meta: JSONObject, preserveCrew: Boolean): Pair<List<ActorData>?, String?> {
        val extra = meta.optJSONObject("app_extras") ?: return null to null
        val rows = ArrayList<ActorData>()
        val refs = JSONArray()
        val crew = linkedMapOf<String, Pair<JSONObject, MutableList<String>>>()
        for ((field, job) in listOf("directors" to "Director", "writers" to "Writer")) {
            val people = extra.optJSONArray(field) ?: continue
            for (i in 0 until people.length()) {
                val person = people.optJSONObject(i) ?: continue
                val name = (if (preserveCrew) person.string("name") else creditPersonName(person)) ?: continue
                val id = person.optInt("tmdbId").takeIf { it > 0 }
                val key = id?.let { "id:$it" } ?: name.trim().lowercase(Locale.ROOT)
                crew.getOrPut(key) { person to mutableListOf() }.second.add(job)
            }
        }
        for ((_, value) in crew) {
            val person = value.first
            val name = (if (preserveCrew) person.string("name") else creditPersonName(person)) ?: continue
            rows += ActorData(Actor(name, person.string("photo")),
                roleString = value.second.distinct().joinToString(", "))
            refs.put(JSONObject().put("name", name)
                .put("id", person.optInt("tmdbId").takeIf { it > 0 } ?: JSONObject.NULL)
                .put("crew", true))
        }
        extra.optJSONArray("cast")?.let { cast ->
            for (i in 0 until cast.length()) {
                val person = cast.optJSONObject(i) ?: continue
                val name = (if (preserveCrew) person.string("name") else creditPersonName(person)) ?: continue
                rows += ActorData(Actor(name, person.string("photo")),
                    roleString = person.string("character"))
                refs.put(JSONObject().put("name", name)
                    .put("id", person.optInt("tmdbId").takeIf { it > 0 } ?: JSONObject.NULL)
                    .put("crew", false))
            }
        }
        return rows.takeIf { it.isNotEmpty() } to refs.takeIf { it.length() > 0 }?.toString()
    }

    private fun trailerUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return if (value.matches(Regex("[a-zA-Z0-9_-]{11}")))
            "https://www.youtube.com/watch?v=$value"
        else value.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    private fun addonTrailers(meta: JSONObject): List<TrailerChoice> {
        val streams = meta.optJSONArray("trailerStreams")
        val regular = meta.optJSONArray("trailers")
        val list = ArrayList<TrailerChoice>()
        for (array in listOfNotNull(streams, regular)) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val url = trailerUrl(item.string("ytId", "source", "url")) ?: continue
                val choice = TrailerChoice(url, item.string("title", "type") ?: "Trailer",
                    item.string("type") ?: "Trailer", item.string("language", "lang", "isoLanguage"))
                if (choice.youtubeId != null) list += choice
            }
            if (list.isNotEmpty()) break // Existing StremioC trailerStreams-first rule.
        }
        return list.distinctBy { it.youtubeId }.take(30)
    }

    /** StremioC trailer sorting: best available app-language tier, Trailer before Teaser. */
    private fun tmdbTrailers(json: JSONObject, locale: String): List<TrailerChoice> {
        val array = json.optJSONObject("videos")?.optJSONArray("results") ?: return emptyList()
        val language = locale.substringBefore('-').lowercase(Locale.ROOT)
        val ranked = ArrayList<Triple<Int, JSONObject, String>>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (!item.string("site").equals("YouTube", true)) continue
            if (item.string("type") !in listOf("Trailer", "Teaser")) continue
            val url = trailerUrl(item.string("key")) ?: continue
            val choice = TrailerChoice(url, item.string("name", "type") ?: "Trailer",
                item.string("type") ?: "Trailer", item.string("iso_639_1"))
            if (choice.youtubeId == null) continue
            val lang = item.string("iso_639_1")
            val rank = when {
                lang.equals(language, true) -> 0
                lang.equals("en", true) -> 1
                else -> continue
            }
            ranked += Triple(rank, item, url)
        }
        val rank = ranked.minOfOrNull { it.first } ?: return emptyList()
        return ranked.filter { it.first == rank }
            .sortedWith(compareBy<Triple<Int, JSONObject, String>>(
                { if (it.second.string("type") == "Trailer") 0 else 1 },
                { it.second.string("published_at") ?: "9999-12-31" }
            )).map { (_, item, url) ->
                TrailerChoice(url, item.string("name", "type") ?: "Trailer",
                    item.string("type") ?: "Trailer", item.string("iso_639_1"))
            }.distinctBy { it.youtubeId }.take(30)
    }

    private suspend fun tmdbLogo(
        json: JSONObject, id: String, movie: Boolean, locale: String,
        addonLogoPreferred: Boolean
    ): Pair<String?, Boolean> {
        val preferred = locale.substringBefore('-').lowercase(Locale.ROOT)
        fun select(array: JSONArray?, lang: String): JSONObject? {
            if (array == null) return null
            return (0 until array.length()).mapNotNull(array::optJSONObject)
                .filter { it.string("file_path")?.startsWith("/") == true &&
                    it.string("iso_639_1").equals(lang, true) }
                .maxByOrNull { it.optDouble("vote_average", 0.0) }
        }
        val logos = json.optJSONObject("images")?.optJSONArray("logos")
        val original = json.string("original_language")?.lowercase(Locale.ROOT)
        val preferredLogo = select(logos, preferred)
        val selected = if (addonLogoPreferred || preferredLogo != null) preferredLogo
            else select(logos, "en")
                ?: original?.takeIf { it != preferred && it != "en" }?.let { lang ->
                    select(ElevateTmdbMetadata.originalLogos(id, movie, lang), lang)
                }
        val path = selected?.string("file_path")
        return path?.let {
            "https://image.tmdb.org/t/p/w500${if (it.endsWith(".svg", true)) it.dropLast(4) + ".png" else it}"
        } to (selected != null && !selected.string("iso_639_1").equals(preferred, true))
    }

    private fun certification(json: JSONObject, movie: Boolean, locale: String): String? {
        val region = Locale.forLanguageTag(locale).country.ifBlank { "US" }
        val results = json.optJSONObject(if (movie) "release_dates" else "content_ratings")
            ?.optJSONArray("results") ?: return null
        fun from(country: String): String? {
            for (i in 0 until results.length()) {
                val entry = results.optJSONObject(i) ?: continue
                if (!entry.string("iso_3166_1").equals(country, true)) continue
                if (!movie) return entry.string("rating")
                val dates = entry.optJSONArray("release_dates") ?: continue
                for (j in 0 until dates.length()) {
                    dates.optJSONObject(j)?.string("certification")?.let { return it }
                }
            }
            return null
        }
        return from(region) ?: from("US")
    }

    private data class HeroSwapConfig(val provider: String, val manifest: String, val policy: String?)

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private fun heroSwapConfig(item: com.lagradost.cloudstream4.compose.ImmutableSearchResponse,
                               original: LoadResponse?): HeroSwapConfig? {
        if (!prefs.getBoolean(ElevateFeature.METADATA_SWAP.name, false)) return null
        val policy = original?.syncData?.get("metadata_swap_allowed") ?: item.syncData["metadata_swap_allowed"]
        if (policy == "false") return null
        val provider = prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB") ?: return null
        val manifest = prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "").orEmpty()
        if (provider !in setOf("TMDB", "AIO") || (provider == "AIO" && manifest.isBlank())) return null
        return HeroSwapConfig(provider, manifest, policy)
    }

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    fun shouldSwapComposeHero(item: com.lagradost.cloudstream4.compose.ImmutableSearchResponse,
                              original: LoadResponse?): Boolean = heroSwapConfig(item, original) != null

    /** Work-level hero presentation only. Reuse the same ID resolver, addon/TMDB
     * caches and metadata parser; no episode, actor or trailer playback work. */
    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    suspend fun swapComposeHero(
        item: com.lagradost.cloudstream4.compose.ImmutableSearchResponse,
        original: LoadResponse?
    ): HeroPresentation {
        val fallback = HeroPresentation(item, item.syncData["logo_foreign_language"] == "true", false)
        val (provider, manifest, policy) = heroSwapConfig(item, original) ?: return fallback
        val movie = ElevateMediaIdentity.actualMovie(
            (original?.type ?: item.type) in setOf(TvType.Movie, TvType.AnimeMovie) ||
                item.url.contains("/meta/movie/") ||
                runCatching { JSONObject(item.url).optString("type") == "movie" }.getOrDefault(false),
            original, extraSync = item.syncData)
        var ids = ElevateMediaIdentity.collect(original, extraSync = item.syncData,
            urls = listOf(item.url), mediaTypeHint = item.type)
        if (original == null && item.type == TvType.TvSeries)
            ids = ids.copy(mal = null, anilist = null, kitsu = null)
        val locale = tmdbAppLocale(application)
        val result = try {
            withContext(Dispatchers.IO) {
                val resolvedIds = if (provider == "AIO" && ids.original == null &&
                    ids.imdb == null && ids.tmdb == null && !ids.animeIds && ids.simkl != null)
                    ElevateMediaIdentity.enrichSimkl(ids, movie) else ids
                val addonTask = if (provider == "AIO") async {
                    Addon.load(manifest, movie, resolvedIds, item.url, locale, policy == "true")
                        ?.let { metadataFromAddon(it, false, locale, resolvedIds.animeIds) }
                } else null
                val id = resolvedIds.tmdb ?: tmdbId(resolvedIds, movie)
                val detailsTask = async { id?.let { ElevateTmdbMetadata.details(it, movie, locale) } }
                val addon = addonTask?.await()
                val details = detailsTask.await()
                val tmdb = if (id != null && details != null)
                    metadataFromTmdb(details, id, movie, locale, provider == "AIO" && !addon?.logo.isNullOrBlank())
                else null
                if (provider == "AIO") addon?.withFallback(tmdb) else tmdb
            }
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { null } ?: return fallback

        // Artwork and its request headers are a unit; never forward origin headers
        // to the metadata provider's artwork. Keep the old art if none was supplied.
        val art = listOf(result.poster, result.background, result.logo).any { !it.isNullOrBlank() }
        val display = item.copy(
            name = result.title ?: item.name,
            plot = result.overview?.takeIf(String::isNotBlank) ?: item.plot,
            posterUrl = if (art) result.poster else item.posterUrl,
            backgroundPosterUrl = if (art) result.background else item.backgroundPosterUrl,
            logoUrl = if (art) result.logo else item.logoUrl,
            posterHeaders = if (art) kotlinx.collections.immutable.persistentMapOf() else item.posterHeaders,
            tags = if (result.genres.isNotEmpty()) result.genres.toPersistentList() else item.tags,
            year = result.year?.toIntOrNull() ?: item.year,
            score = result.rating?.let { Score.from10(it) } ?: item.score,
            contentRating = result.certification ?: item.contentRating
        )
        return HeroPresentation(display, if (art) result.logoForeign else fallback.foreignLogo, false)
    }

    private suspend fun metadataFromTmdb(
        json: JSONObject, id: String, movie: Boolean, locale: String,
        addonLogoPreferred: Boolean
    ): Metadata? {
        val title = json.string("title", "name") ?: return null
        val overview = json.string("overview")
        val poster = json.string("poster_path")?.takeIf { it.startsWith("/") }
            ?.let { "https://image.tmdb.org/t/p/w780$it" }
        val backdrop = json.string("backdrop_path")?.takeIf { it.startsWith("/") }
            ?.let { "https://image.tmdb.org/t/p/original$it" }
        val (logo, foreign) = tmdbLogo(json, id, movie, locale, addonLogoPreferred)
        val year = json.string("release_date", "first_air_date")?.take(4)
            ?.takeIf { it.length == 4 && it.all(Char::isDigit) }
        val rating = json.optDouble("vote_average", Double.NaN).takeIf {
            it.isFinite() && it > 0.0
        }
        val minutes = json.optInt("runtime").takeIf { it > 0 }
            ?: json.optJSONArray("episode_run_time")?.optInt(0)?.takeIf { it > 0 }
        val status = json.string("status")?.let { value ->
            when (value.lowercase(Locale.ROOT)) {
                "returning series", "in production" -> true
                "ended", "canceled", "cancelled" -> false
                else -> null
            }
        }
        val originalName = json.string("original_title", "original_name")
        val english = json.optJSONObject("translations")?.optJSONArray("translations")
            ?.let { rows ->
                (0 until rows.length()).mapNotNull(rows::optJSONObject)
                    .firstOrNull {
                        it.string("iso_639_1") == "en" || it.string("iso_3166_1") == "US"
                    }?.optJSONObject("data")?.string("title", "name")
            } ?: if (json.string("original_language") == "en") originalName else null
        return Metadata(title, overview, poster, backdrop, logo, json.names("genres"),
            year, rating, minutes?.let { "$it mins" },
            certification(json, movie, locale), status, tmdbTrailers(json, locale),
            emptyMap(), logoForeign = foreign,
            originalTitle = originalName, englishTitle = english ?: originalName,
            originalLanguage = json.string("original_language"),
            tmdbAnimation = ElevateTmdbMetadata.animationFromGenres(json.optJSONArray("genres")) == true,
            tmdbNonAnimation = ElevateTmdbMetadata.animationFromGenres(json.optJSONArray("genres")) == false,
            tmdbSeasons = json.optJSONArray("seasons")?.let { seasons ->
                (0 until seasons.length()).mapNotNull { index ->
                    seasons.optJSONObject(index)?.let { row ->
                        val season = row.optInt("season_number", -1)
                        val count = row.optInt("episode_count", -1)
                        if (season >= 0 && count >= 0) season to count else null
                    }
                }.toMap()
            }.orEmpty())
    }

    private fun addonLogoUrl(url: String?): String? {
        val value = url?.takeIf { it.isNotBlank() } ?: return null
        val uri = runCatching { Uri.parse(value) }.getOrNull()
        val path = uri?.path ?: value.substringBefore('?')
        if (!path.endsWith(".svg", ignoreCase = true)) return value
        if (!uri?.host.equals("image.tmdb.org", ignoreCase = true)) return null
        return value.substringBefore('?').dropLast(4) + ".png" +
            (if ('?' in value) "?" + value.substringAfter('?') else "")
    }

    private fun metadataFromAddon(json: JSONObject, includeActors: Boolean, locale: String,
        preserveCrew: Boolean): Metadata? {
        val meta = json.optJSONObject("meta") ?: json
        val title = meta.string("name", "title")
        if (title == null && meta.string("description", "overview", "poster",
                "background", "backdrop", "logo", "logoUrl", "runtime",
                "imdbRating", "rating") == null &&
            meta.optJSONArray("videos") == null &&
            meta.optJSONObject("_providerArt")?.string("logo") == null) return null
        val year = meta.string("year", "releaseInfo", "released")?.take(4)
            ?.takeIf { it.length == 4 && it.all(Char::isDigit) }
        val rating = sequenceOf(meta.string("imdbRating"), meta.string("rating"))
            .mapNotNull { it?.toDoubleOrNull()?.takeIf { v -> v.isFinite() && v > 0 && v <= 10 } }
            .firstOrNull()
        val extra = meta.optJSONObject("app_extras")
        val region = Locale.forLanguageTag(locale).country.ifBlank { "US" }
        val certifications = extra?.optJSONObject("certifications")
        val age = extra?.string("certificationLocal")
            ?: certifications?.string(region, "US")
            ?: meta.string("contentRating", "certification")
        val status = meta.string("status")?.let { value ->
            when (value.lowercase(Locale.ROOT)) {
                "returning series", "in production" -> true
                "ended", "canceled", "cancelled" -> false
                else -> null
            }
        }
        val (actors, people) = if (includeActors) addonActors(meta, preserveCrew) else null to null
        val videos = addonVideos(meta)
        return Metadata(title, meta.string("description", "overview"),
            meta.string("poster"), meta.string("background", "backdrop"),
            sequenceOf(meta.string("logo"), meta.string("logoUrl"),
                meta.optJSONObject("_providerArt")?.string("logo"))
                .firstNotNullOfOrNull(::addonLogoUrl),
            meta.names("genres").ifEmpty { meta.names("genre") },
            year, rating, meta.string("runtime"), age, status,
            addonTrailers(meta), videos.mapNotNull { video ->
                val season = video.season
                val number = video.number
                if (season != null && number != null)
                    (season to number) to video.meta else null
            }.toMap(), actors, people, source = "AIO",
            originalTitle = meta.string("original_title", "originalTitle"),
            englishTitle = meta.string("english_title", "englishTitle"), videos = videos,
            originalLanguage = meta.string("original_language")
                ?: meta.optJSONObject("_providerArt")?.string("originalLanguage"),
            aioTmdbId = meta.string("_tmdbId")?.takeIf {
                meta.string("_metaProvider").equals("tmdb", true)
            },
            aioLocale = meta.string("locale"), aioId = meta.string("id"))
    }

    /** Presentation is not a tracker ID. Keep it outside ResultData.syncData. */
    companion object {
        private fun ResultEpisode.withPresentation(source: ResultEpisode): ResultEpisode =
            copy(name = source.name, description = source.description, poster = source.poster,
                score = source.score, airDate = source.airDate, runTime = source.runTime)

        private data class Presentation(val url: String, val data: Map<String, String>)
        private val presentations = java.util.WeakHashMap<ResultViewModel2, Presentation>()

        fun presentationValue(model: ResultViewModel2, page: ResultData?, key: String): String? {
            if (page == null) return null
            return synchronized(presentations) {
                presentations[model]?.takeIf { it.url == page.url }?.data?.get(key)
            } ?: page.syncData[key]
        }

        fun presentationSync(model: ResultViewModel2, page: ResultData?): Map<String, String> {
            if (page == null) return emptyMap()
            val extra = synchronized(presentations) {
                presentations[model]?.takeIf { it.url == page.url }?.data
            }
            return if (extra == null) page.syncData else page.syncData + extra
        }
    }

    private fun clearPresentation(model: ResultViewModel2, clearPlayer: Boolean) {
        val removed = synchronized(presentations) { presentations.remove(model) } ?: return
        if (clearPlayer && lastPlayerPresentation?.sync === removed.data) lastPlayerPresentation = null
    }

    private val prefs = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screens = mutableMapOf<Fragment, Screen>()
    // Keep only the last resolved work across the detail view's destruction on playback.
    internal data class PlayerPresentation(val url: String, val api: String, val locale: String,
        val provider: String, val manifest: String, val title: String, val text: String?,
        val sync: Map<String, String>,
        val episodes: Map<Pair<Int, String>, ResultEpisode> = emptyMap(),
        val genres: List<String>? = null, val characters: List<String>? = null,
        val specialSeasonIndex: Int? = null) {
        fun present(row: ResultEpisode): ResultEpisode {
            val source = episodes[row.id to row.data] ?: return row
            return if (row === source) row else row.withPresentation(source)
        }
    }
    private var lastPlayerPresentation: PlayerPresentation? = null
        set(value) {
            val titleChanged = field?.title != value?.title || field?.url != value?.url ||
                field?.sync?.get("metadata_swap_original_title") != value?.sync?.get("metadata_swap_original_title")
            val notifyAnissia = titleChanged &&
                ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES)
            if (notifyAnissia) {
                android.util.Log.i("ElevateAnissia", "TITLE_SNAPSHOT old=${AnissiaTrace.titleKey(field?.title)} " +
                    "new=${AnissiaTrace.titleKey(value?.title)} page=${SubtitleDiagnostics.key(value?.url ?: field?.url)} " +
                    "locale=${value?.locale} provider=${value?.provider}")
            }
            field = value
            if (notifyAnissia && value != null) onPlayerTitlesChanged()
        }

    private fun PlayerPresentation.matchesSettings() =
        prefs.getBoolean(ElevateFeature.METADATA_SWAP.name, false) &&
            locale == tmdbAppLocale(application) &&
            provider == prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB") &&
            manifest == prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "").orEmpty()

    fun playerPresentation(response: LoadResponse): PlayerPresentation? = lastPlayerPresentation?.takeIf {
        it.url == response.url && it.api == response.apiName && it.matchesSettings()
    }

    private var host: FragmentActivity? = null
    private val responseField = ElevateHostAccess.response
    private val currentIdField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("currentId").apply { isAccessible = true }
    }.getOrNull()
    private val rebuildMethod = ResultViewModel2::class.java.declaredMethods.firstOrNull {
        it.name == "postEpisodes" && it.parameterTypes.size == 4 &&
            it.parameterTypes[0] == LoadResponse::class.java
    }?.apply { isAccessible = true }
    private val trailerField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("_trailers").apply { isAccessible = true }
    }.getOrNull()
    private val hostEpisodesField get() = ElevateHostAccess.episodes
    private val generatorField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("generator").apply { isAccessible = true }
    }.getOrNull()
    private val episodeField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("_episodes").apply { isAccessible = true }
    }.getOrNull()
    private val pageField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("_page").apply { isAccessible = true }
    }.getOrNull()

    /** Re-run CloudStream's full season/range/index construction, not only _episodes UI. */
    private suspend fun rebuildHostEpisodes(model: ResultViewModel2, value: TvSeriesLoadResponse): Boolean {
        val method = rebuildMethod ?: return false
        val mainId = runCatching { currentIdField?.get(model) as? Int }.getOrNull()
            ?: return false
        return try {
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                try {
                    method.invoke(model, value, mainId, false, continuation)
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            false
        }
    }

    private fun nativePage(model: ResultViewModel2, page: ResultData) {
        @Suppress("UNCHECKED_CAST")
        val live = pageField?.get(model) as? MutableLiveData<Resource<ResultData>?> ?: return
        live.value = Resource.Success(page)
    }


    private fun tmdbActors(credits: JSONObject?, creators: JSONArray?, movie: Boolean,
        preserveCrew: Boolean): Pair<List<ActorData>?, String?> {
        if (credits == null) return null to null
        val actors = ArrayList<ActorData>()
        val people = JSONArray()
        fun append(item: JSONObject, role: String?, crew: Boolean) {
            val name = (if (preserveCrew) item.string("name") else creditPersonName(item)) ?: return
            val image = item.string("profile_path")?.takeIf { it.startsWith("/") }
                ?.let { "https://image.tmdb.org/t/p/w185$it" }
            actors += ActorData(Actor(name, image), roleString = role)
            people.put(JSONObject().put("name", name)
                .put("id", item.optInt("id").takeIf { it > 0 } ?: JSONObject.NULL)
                .put("crew", crew))
        }
        if (preserveCrew) {
            val crew = credits.optJSONArray("crew")
            for (i in 0 until (crew?.length() ?: 0)) {
                val item = crew?.optJSONObject(i) ?: continue
                val job = item.string("job")
                if (job in listOf("Director", "Writer")) append(item, job, true)
            }
        } else for ((item, job) in ElevateTmdbMetadata.representativeCrew(credits, creators, movie, false))
            append(item, job, true)
        val cast = credits.optJSONArray("cast")
        for (i in 0 until (cast?.length() ?: 0)) {
            val item = cast?.optJSONObject(i) ?: continue
            append(item, item.string("character"), false)
        }
        return actors.takeIf { it.isNotEmpty() } to
            people.takeIf { it.length() > 0 }?.toString()
    }

    /** Preserve the selected addon's cast; choose only its representative production credits. */
    private fun representativeAddonActors(merged: Metadata, tmdb: Metadata?, movie: Boolean): Metadata {
        fun rows(value: Metadata?): List<Pair<ActorData, JSONObject>> {
            val actors = value?.actors ?: return emptyList()
            val refs = value.people?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
            if (refs.length() != actors.size) return emptyList()
            return actors.mapIndexedNotNull { index, actor ->
                refs.optJSONObject(index)?.let { actor to it }
            }
        }
        val source = rows(merged)
        if (source.isEmpty()) return merged
        val fallback = rows(tmdb)
        val primary = if (movie) "Director" else "Creator"
        fun crew(rows: List<Pair<ActorData, JSONObject>>, role: String) =
            rows.filter { (actor, ref) ->
                ref.optBoolean("crew") && actor.roleString?.split(", ")?.contains(role) == true
            }.map { (actor, ref) -> actor.copy(roleString = role) to ref }
        val chosen = crew(source, primary).ifEmpty { crew(fallback, primary) }
            .ifEmpty { crew(source, "Writer") }.ifEmpty { crew(fallback, "Writer") }
        val selected = chosen + source.filter { !it.second.optBoolean("crew") }
        return merged.copy(actors = selected.map { it.first },
            people = JSONArray().apply { selected.forEach { put(it.second) } }.toString())
    }

    /** Deduplicate cast while keeping rows and person references aligned. */
    private fun dedupeActors(value: Metadata): Metadata {
        val actors = value.actors ?: return value
        val refs = value.people?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return value
        if (refs.length() != actors.size) return value
        val seen = HashSet<Pair<Int, String>>()
        val displayed = ArrayList<ActorData>(actors.size)
        val people = JSONArray()
        actors.forEachIndexed { index, actor ->
            val ref = refs.optJSONObject(index) ?: return value
            val id = ref.optInt("id").takeIf { it > 0 }
            val crew = ref.optBoolean("crew")
            if (!crew && id != null && !seen.add(id to creditRoleKey(actor.roleString))) return@forEachIndexed
            displayed += actor
            people.put(ref)
        }
        return value.copy(actors = displayed, people = people.toString())
    }

    private inner class Screen(private val fragment: Fragment) {
        private val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        private var pendingPage: Resource.Loading? = null
        private var nativeResponse: LoadResponse? = null
        private var original: ResultData? = null
        private var swapped: ResultData? = null
        private var originalEpisodes: List<ResultEpisode>? = null
        private var swappedEpisodes: List<ResultEpisode>? = null
        private var finalPlotEpisodes: List<ResultEpisode>? = null
        private val hostEpisodeOriginals = mutableMapOf<Pair<Int, String>, ResultEpisode>()
        private var hostEpisodeResponse: LoadResponse? = null
        private var pendingHostBase: List<ResultEpisode>? = null
        private var resolvedHostBase: List<ResultEpisode>? = null
        private var resolvedHostResult: Map<Pair<Int, String>, ResultEpisode>? = null
        private var nativeSeries: TvSeriesLoadResponse? = null
        private var rebuiltSeries: TvSeriesLoadResponse? = null
        private var aioRebuilt = false
        private var rebuildingHost = false
        private val suppressedTrailers = emptyList<ExtractedTrailerData>()
        private var nativeTrailerBackup: List<ExtractedTrailerData>? = null
        private var swappedNativeTrailers: List<ExtractedTrailerData>? = null
        private var trailerJob: Job? = null
        private var metadata: Metadata? = null
        private var detailId: String? = null
        private var detailLocale: String = ""
        private var job: Job? = null
        private var episodeJob: Job? = null
        private var directPrefetch: Pair<Pair<String, String>, Deferred<ElevateAnimeIdResolver.Mapping?>>? = null
        private var seasonPrefetch: Pair<SeasonMappingPlan, Deferred<Map<Int, ElevateAnimeIdResolver.Mapping?>>>? = null

        private fun resetMappingPrefetch() {
            directPrefetch?.second?.cancel()
            seasonPrefetch?.second?.cancel()
            directPrefetch = null
            seasonPrefetch = null
        }

        // Only prefetch when the host's logical episodes cover the native response.
        // A later consumer must have exactly the same mapping plan.
        private fun maybePrefetchSeasons() {
            if (seasonPrefetch != null || pendingPage == null || metadata != null ||
                prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB") != "TMDB") return
            val page = original ?: return
            val response = nativeResponse as? TvSeriesLoadResponse ?: return
            if (response.url != page.url || response.type !in setOf(TvType.Anime, TvType.OVA) ||
                ElevateMediaIdentity.actualMovie(false, response, extraSync = page.syncData)) return
            val visible = originalEpisodes ?: return
            val ids = ElevateMediaIdentity.collect(response, extraSync = page.syncData, urls = listOf(page.url))
            val imdb = ids.imdb?.takeIf { it.matches(Regex("tt[0-9]+")) } ?: return
            val numbers = nativeSeasonNumbers(logicalEpisodes(allHostEpisodes(visible)))
            val nativeKeys = response.episodes.mapNotNull { ep ->
                val season = ep.season?.takeIf { it in 0..99 } ?: return@mapNotNull null
                val number = ep.episode?.takeIf { it > 0 } ?: return@mapNotNull null
                season to number
            }.toSet()
            val hostKeys = numbers.flatMap { (season, episodes) -> episodes.map { season to it } }.toSet()
            if (nativeKeys.isEmpty() || nativeKeys != hostKeys) return
            val seasons = numbers.keys.toList()
            val regular = seasons.filter { it > 0 }
            if (regular.isEmpty() || (regular == listOf(1) &&
                    titleScopedAnimeId(ids.original) != null)) return
            val statuses = ElevateEpisodeMapping.sourceEpisodeStatuses(page.syncData)
            val special = if (0 in seasons) 0 else response.seasonNames?.singleOrNull()?.season
                ?.takeIf { page.syncData["metadata_swap_allowed"] == "true" }
            val sourceTargets = ElevateEpisodeMapping.sourceTmdbTargets(page.syncData, ids.tmdb, special, statuses)
            val exactSeasons = ElevateEpisodeMapping.exactSourceSeasons(numbers, sourceTargets)
            val skipped = unavailableSeasons(seasons, numbers, sourceFallbackSkips(statuses))
            if (regular.all { it in skipped || it in exactSeasons }) return
            val absolutes = ElevateEpisodeMapping.sourceAbsolutes(statuses)
            fillAbsoluteNumbers(numbers, absolutes)
            val plan = ElevateEpisodeMapping.seasonPlan(imdb, regular, numbers, absolutes,
                skipped, page.syncData, ids, exactSeasons)
            seasonPrefetch = plan to scope.async(Dispatchers.IO) {
                initialMappings(plan, "SWAP_PREFETCH")
            }
        }
        private fun publishSwap(page: ResultData) {
            val resolved = metadata ?: return
            val response = nativeResponse?.takeIf { it.url == page.url }
            val sync = resolved.presentationData(response?.name)
            // Only a republish by the same detail screen can reuse its episode index.
            val previous = synchronized(presentations) { presentations.put(model, Presentation(page.url, sync)) }
            lastPlayerPresentation = response?.let { source ->
                val episodes = playerPresentation(source)?.takeIf { it.sync === previous?.data }?.episodes
                PlayerPresentation(page.url, source.apiName, detailLocale,
                    prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB") ?: "TMDB",
                    prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "").orEmpty(),
                    page.title, resolved.overview?.takeIf(String::isNotBlank), sync, episodes.orEmpty(),
                    page.tags, SubtitleTranslationContext.characters(page.actors,
                        nativePeople = (if (resolved.actors != null) resolved.people else source.syncData["tmdb_people"])),
                    playerPresentation(source)?.specialSeasonIndex)
            }
            if (page.contentRatingText != null) {
                fragment.view?.findViewById<android.widget.TextView>(R.id.result_meta_content_rating)
                    ?.takeIf { it.minWidth == 0 && it.maxWidth == 0 }
                    ?.maxWidth = Int.MAX_VALUE
            }
            nativePage(model, page)
            onPlotReady(fragment)
        }

        private var serial = 0
        private val observer = Observer<Resource<ResultData>?> { state ->
            when (state) {
                is Resource.Loading -> if (state !== pendingPage) {
                    cancelTrailerPresentation()
                    if (swappedNativeTrailers != null && model.trailers.value === swappedNativeTrailers)
                        publishNativeTrailers(suppressedTrailers)
                    swappedNativeTrailers = null
                    nativeTrailerBackup = null
                    clearPresentation(model, clearPlayer = true)
                    job?.cancel()
                    resetMappingPrefetch()
                    episodeJob?.cancel()
                    serial++
                    restoreHostEpisodePresentation()
                    original = null
                    swapped = null
                    originalEpisodes = null
                    swappedEpisodes = null
                    finalPlotEpisodes = null
                    metadata = null
                    ElevateEpisodeMapping.clear(model)
                    pendingPage = null
                    nativeResponse = null
                    nativeSeries = null
                    rebuiltSeries = null
                    aioRebuilt = false
                }
                is Resource.Success -> {
                    val page = state.value
                    val response = runCatching { responseField?.get(model) as? LoadResponse }.getOrNull()
                    if (page === swapped) return@Observer
                    if (original?.url == page.url &&
                        response != null && (response === nativeResponse ||
                            response === rebuiltSeries)) {
                        val current = metadata
                        if (current != null && swapped != null) {
                            // setMeta() republishes the same LoadResponse. Keep its updated
                            // sync data, but reuse the swap fields already resolved.
                            val movie = ElevateMediaIdentity.actualMovie(
                                nativeResponse?.type in setOf(TvType.Movie, TvType.AnimeMovie),
                                nativeResponse, extraSync = page.syncData)
                            val refreshed = current.toPage(page, movie, !ElevateFeaturePrefs.enabled(
                                application, ElevateFeature.ACTOR_INFORMATION))
                            swapped = refreshed
                            publishSwap(refreshed)
                        } else if (pendingPage != null) {
                            // Do not reveal a prior provider's page while the new swap loads.
                            nativePageLoading(page)
                        }
                    } else update(page)
                }
                else -> Unit
            }
        }
        private val trailerObserver = Observer<List<ExtractedTrailerData>> { list ->
            if (list === suppressedTrailers || list === swappedNativeTrailers) return@Observer
            nativeTrailerBackup = list
            if (metadata != null && swapped != null) publishNativeTrailers(swappedNativeTrailers ?: suppressedTrailers)
        }
        private val episodeObserver = Observer<Resource<List<ResultEpisode>>?> { state ->
            when (state) {
                is Resource.Loading -> {
                    if (metadata != null && !rebuildingHost)
                        swappedEpisodes?.let { nativeEpisodes(it, it === finalPlotEpisodes) }
                }
                is Resource.Success -> {
                    val list = state.value
                    if (list === swappedEpisodes) return@Observer
                    if (rebuildingHost || aioRebuilt) {
                        // Preserve the host's rebuilt episode list across sync/PiP refreshes.
                        swappedEpisodes = list
                        return@Observer
                    }
                    originalEpisodes = if (hostEpisodeOriginals.isEmpty()) list
                    else list.map { episode ->
                        hostEpisodeOriginals[episode.id to episode.data]?.let {
                            episode.withPresentation(it)
                        } ?: episode
                    }
                    if ((pendingPage != null || metadata != null) && resolvedHostResult == null &&
                        !ElevateMediaIdentity.actualMovie(false, nativeResponse, extraSync = original?.syncData)) {
                        val masked = list.map { it.copy(poster = null) }
                        swappedEpisodes = masked
                        nativeEpisodes(masked, finalForTranslation = false)
                    }
                    maybePrefetchSeasons()
                    updateEpisodes()
                }
                else -> Unit
            }
        }

        private fun nativePageLoading(page: ResultData) {
            @Suppress("UNCHECKED_CAST")
            val live = pageField?.get(model) as? MutableLiveData<Resource<ResultData>?> ?: return
            val loading = Resource.Loading(page.url)
            pendingPage = loading
            live.value = loading
        }

        /** Update the host's complete index and its already-created playback generator.
         * Never replace episode identity, stream payload, ordering or watch state. */
        private fun updateHostEpisodePresentation(
            replacements: Map<Pair<Int, String>, ResultEpisode>,
            rememberOriginals: Boolean
        ) {
            if (replacements.isEmpty()) return
            val episodesField = hostEpisodesField ?: return
            val playbackField = generatorField ?: return
            runCatching {
                @Suppress("UNCHECKED_CAST")
                val indexed = episodesField.get(model) as? Map<Any, List<ResultEpisode>>
                    ?: return
                fun merge(episode: ResultEpisode): ResultEpisode {
                    val key = episode.id to episode.data
                    val replacement = replacements[key] ?: return episode
                    val updated = episode.withPresentation(replacement)
                    if (updated == episode) return episode
                    if (rememberOriginals) hostEpisodeOriginals.putIfAbsent(key, episode)
                    return updated
                }
                val updated = indexed.mapValues { (_, episodes) -> episodes.map(::merge) }
                val generator = playbackField.get(model) as? RepoLinkGenerator
                val videos = generator?.videos?.map(::merge)
                if (updated != indexed) episodesField.set(model, updated)
                if (generator != null && videos != null && videos != generator.videos) {
                    playbackField.set(model, RepoLinkGenerator(videos, page = generator.page))
                }
            }.onFailure { Log.w("ElevateMetadataSwap", "Host episode presentation update failed", it) }
        }

        private fun allHostEpisodes(visible: List<ResultEpisode>): List<ResultEpisode> {
            if (visible.isEmpty()) return visible
            val response = responseField?.get(model) as? LoadResponse ?: return visible
            if (response.url != original?.url) return visible
            val all = ElevateEpisodeMapping.hostEpisodes(model, visible)
            if (all === visible) return visible
            return if (hostEpisodeResponse !== response || hostEpisodeOriginals.isEmpty()) all
            else all.map { episode ->
                hostEpisodeOriginals[episode.id to episode.data]?.let {
                    episode.withPresentation(it)
                } ?: episode
            }
        }

        // Retain the same immutable index for a player opened before the swap finished.
        private fun publishPlayerEpisodes(items: Map<Pair<Int, String>, ResultEpisode>) {
            val response = nativeResponse ?: return
            val current = playerPresentation(response) ?: return
            if (current.episodes === items ||
                synchronized(presentations) { presentations[model]?.data !== current.sync }) return
            lastPlayerPresentation = current.copy(episodes = items,
                specialSeasonIndex = rebuiltSeries?.seasonNames?.firstOrNull {
                    it.displaySeason == null && it.name == "${fragment.getString(R.string.season)} S"
                }?.season)
            onPlotReady(fragment)
        }

        private fun publishHostEpisodes(items: Map<Pair<Int, String>, ResultEpisode>) {
            applyHostEpisodePresentation(items)
            // Preserve the host's current page, season, sort order and watch state.
            val visible = originalEpisodes.orEmpty().map { episode ->
                items[episode.id to episode.data]?.let { episode.withPresentation(it) } ?: episode
            }
            swappedEpisodes = visible
            nativeEpisodes(visible)
            publishPlayerEpisodes(items)
        }

        private fun applyHostEpisodePresentation(items: Map<Pair<Int, String>, ResultEpisode>) {
            val response = responseField?.get(model) as? LoadResponse ?: return
            if (response.url != original?.url) return
            if (hostEpisodeResponse !== response) {
                hostEpisodeOriginals.clear()
                hostEpisodeResponse = response
            }
            updateHostEpisodePresentation(items, true)
        }

        private fun restoreHostEpisodePresentation() {
            pendingHostBase = null
            resolvedHostBase = null
            resolvedHostResult = null
            if (hostEpisodeResponse != null && responseField?.get(model) === hostEpisodeResponse) {
                updateHostEpisodePresentation(hostEpisodeOriginals, false)
            }
            hostEpisodeOriginals.clear()
            hostEpisodeResponse = null
        }

        private fun nativeEpisodes(items: List<ResultEpisode>, finalForTranslation: Boolean = true) {
            val live = episodeField?.get(model) as?
                MutableLiveData<Resource<List<ResultEpisode>>?> ?: return
            finalPlotEpisodes = items.takeIf { finalForTranslation }
            live.value = Resource.Success(items)
        }

        fun plotReady(episodes: Boolean): Boolean {
            if (pendingPage != null) return false
            if (!episodes || metadata == null) return true
            if (rebuildingHost) return false
            if (aioRebuilt) return true
            val visible = (model.episodes.value as? Resource.Success<List<ResultEpisode>>)?.value
            return visible != null && visible === finalPlotEpisodes
        }

        @Suppress("UNCHECKED_CAST")
        private fun nativeTrailers(items: List<ExtractedTrailerData>) {
            val live = trailerField?.get(model) as? MutableLiveData<List<ExtractedTrailerData>>
                ?: return
            live.value = items
        }

        private fun publishNativeTrailers(items: List<ExtractedTrailerData>) {
            if (model.trailers.value !== items) nativeTrailers(items)
        }

        private fun cancelTrailerPresentation() {
            trailerJob?.cancel()
            trailerJob = null
        }

        fun refreshTrailerPresentation() {
            cancelTrailerPresentation()
            val resolved = metadata ?: return
            val page = swapped ?: return
            val generation = serial
            val artwork = ElevateFeaturePrefs.enabled(application, ElevateFeature.ARTWORK_TRAILERS)
            if (artwork || !LoadResponse.isTrailersEnabled) {
                swappedNativeTrailers = null
                publishNativeTrailers(suppressedTrailers)
                return
            }
            swappedNativeTrailers?.let {
                publishNativeTrailers(it)
                return
            }
            publishNativeTrailers(suppressedTrailers)
            val choices = resolved.trailers.distinctBy { it.url }.take(3)
            if (choices.isEmpty()) return
            trailerJob = scope.launch {
                val extracted = choices.map { choice ->
                    async {
                        try {
                            extractNativeTrailer(choice)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }
                }.awaitAll().filterNotNull().filter { it.mirros.isNotEmpty() }
                if (generation != serial || swapped !== page || metadata !== resolved ||
                    !fragment.isAdded || fragment.view == null ||
                    ElevateFeaturePrefs.enabled(application, ElevateFeature.ARTWORK_TRAILERS) ||
                    !LoadResponse.isTrailersEnabled) return@launch
                swappedNativeTrailers = extracted
                publishNativeTrailers(extracted)
            }
        }

        private fun restoreNativeTrailers() {
            cancelTrailerPresentation()
            val owned = model.trailers.value === suppressedTrailers ||
                model.trailers.value === swappedNativeTrailers
            val backup = nativeTrailerBackup
            swappedNativeTrailers = null
            if (owned) nativeTrailers(backup ?: emptyList())
        }

        fun start() {
            model.page.observe(fragment.viewLifecycleOwner, observer)
            model.episodes.observe(fragment.viewLifecycleOwner, episodeObserver)
            model.trailers.observe(fragment.viewLifecycleOwner, trailerObserver)
        }

        private fun update(page: ResultData) {
            // A fresh detail load can reuse the same URL after the old model was destroyed.
            cancelTrailerPresentation()
            if (swappedNativeTrailers != null && model.trailers.value === swappedNativeTrailers)
                publishNativeTrailers(suppressedTrailers)
            swappedNativeTrailers = null
            clearPresentation(model, clearPlayer = false)
            lastPlayerPresentation = null
            restoreHostEpisodePresentation()
            if (original?.url != page.url) {
                originalEpisodes = null
                swappedEpisodes = null
                nativeSeries = null
                rebuiltSeries = null
                aioRebuilt = false
            }
            val previous = swapped
            finalPlotEpisodes = null
            original = page
            swapped = null
            metadata = null
            ElevateEpisodeMapping.clear(model)
            detailId = null
            nativeResponse = runCatching { responseField?.get(model) as? LoadResponse }.getOrNull()
            pendingPage = null
            job?.cancel()
            resetMappingPrefetch()
            episodeJob?.cancel()
            val generation = ++serial
            val featureOn = prefs.getBoolean(ElevateFeature.METADATA_SWAP.name, false)
            val policy = page.syncData["metadata_swap_allowed"]
            val provider = prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB")
            val includeActors = !ElevateFeaturePrefs.enabled(
                application, ElevateFeature.ACTOR_INFORMATION)
            val trace = "ctx=${page.url.hashCode()} gen=$generation"
            val safeProvider = provider?.takeIf { it == "TMDB" || it == "AIO" } ?: "OTHER"
            val safePolicy = policy?.takeIf { it == "true" || it == "false" } ?: "unset"
            Log.i("ElevateAnimeTrace", "feature=SWAP stage=POLICY $trace enabled=$featureOn policy=$safePolicy provider=$safeProvider nativeType=${nativeResponse?.type}")
            if (!featureOn || policy == "false") {
                Log.i("ElevateAnimeTrace", "feature=SWAP stage=SKIP $trace reason=${if (!featureOn) "FEATURE_OFF" else "PROVIDER_POLICY_DENIED"}")
                if (previous != null &&
                    (model.page.value as? Resource.Success<ResultData>)?.value === previous)
                    nativePage(model, page)
                if (previous != null) originalEpisodes?.let { nativeEpisodes(it) }
                return
            }
            val manifest = prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "").orEmpty()
            if (provider == "AIO" && manifest.isBlank()) {
                Log.i("ElevateAnimeTrace", "feature=SWAP stage=SKIP $trace reason=AIO_MANIFEST_MISSING")
                if (previous != null &&
                    (model.page.value as? Resource.Success<ResultData>)?.value === previous)
                    nativePage(model, page)
                if (previous != null) originalEpisodes?.let { nativeEpisodes(it) }
                return
            }
            nativePageLoading(page)
            job = scope.launch {
                val currentResponse = runCatching { responseField?.get(model) as? LoadResponse }.getOrNull()
                val response = currentResponse?.takeIf { it.url == page.url }
                val ids = ElevateMediaIdentity.collect(
                    response, extraSync = page.syncData, urls = listOf(page.url))
                val movie = ElevateMediaIdentity.actualMovie(
                    response?.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
                        runCatching { JSONObject(page.url).optString("type") == "movie" }.getOrDefault(false),
                    response, extraSync = page.syncData)
                val locale = tmdbAppLocale(fragment.requireContext())
                val preserveCrew = response?.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
                    ids.animeIds
                if (provider == "TMDB" && !movie && response?.type in setOf(TvType.Anime, TvType.OVA)) {
                    directAnimeLookup(ids)?.let { key ->
                        directPrefetch = key to scope.async(Dispatchers.IO) {
                            ElevateAnimeIdResolver.resolve(key.first, key.second)
                        }
                    }
                    maybePrefetchSeasons()
                }
                // For native episode presentation, the first verified IMDb season
                // mapping is independent of work-level metadata. The resolver's
                // existing flight/cache joins the later episode mapping request.
                val statuses = if (provider == "TMDB") ElevateEpisodeMapping.sourceEpisodeStatuses(page.syncData)
                    else emptyMap()
                val unavailable = sourceFallbackSkips(statuses)
                val nativeNumbers = (response as? TvSeriesLoadResponse)?.episodes.orEmpty()
                    .mapNotNull { ep ->
                        val season = ep.season ?: return@mapNotNull null
                        val number = ep.episode?.takeIf { it > 0 } ?: return@mapNotNull null
                        season to number
                    }.groupBy({ it.first }, { it.second })
                val exactNativeSeasons = if (provider == "TMDB") {
                    val special = if (0 in nativeNumbers) 0 else
                        (response as? TvSeriesLoadResponse)?.seasonNames?.singleOrNull()?.season
                            ?.takeIf { page.syncData["metadata_swap_allowed"] == "true" }
                    ElevateEpisodeMapping.exactSourceSeasons(nativeNumbers,
                        ElevateEpisodeMapping.sourceTmdbTargets(page.syncData, ids.tmdb, special, statuses))
                } else emptySet()
                val firstNativeSeason = nativeNumbers.keys.filter { season ->
                    season > 0 && season !in exactNativeSeasons &&
                        nativeNumbers[season].orEmpty().any { (season to it) !in unavailable }
                }.minOrNull()
                if (seasonPrefetch == null && !movie && (provider == "TMDB" || policy != "true") &&
                    firstNativeSeason != null && ids.imdb != null &&
                    titleScopedAnimeId(ids.original) == null &&
                    ElevateMediaIdentity.anime(response, originalEpisodes?.firstOrNull(), ids, traceFeature = "SWAP") &&
                    !ElevateMediaIdentity.confirmedNonAnimation(response, page.syncData,
                        ids.tmdb, ids.imdb, movie, locale)) {
                    val imdb = ids.imdb
                    launch(Dispatchers.IO) {
                        try {
                            ElevateMediaIdentity.seasonMapping(page.syncData, ids, firstNativeSeason)
                                ?.takeIf { it.imdb == imdb && (it.tmdbSeason != null || it.tmdbRanges.isNotEmpty()) }
                                ?: ElevateAnimeIdResolver.resolveImdbSeason(imdb, firstNativeSeason)
                        } catch (e: CancellationException) { throw e }
                          catch (_: Exception) { }
                    }
                }
                val resolved = try {
                    withContext(Dispatchers.IO) {
                        val aioIds = if (provider == "AIO" &&
                            ids.original == null && ids.imdb == null && ids.tmdb == null &&
                            !ids.animeIds && ids.simkl != null)
                            ElevateMediaIdentity.enrichSimkl(ids, movie) else ids
                        val aioTask = if (provider == "AIO") async {
                            val raw = run { Addon.load(
                                manifest, movie, aioIds, page.url, locale, policy == "true") }
                            raw to run {
                                raw?.let { metadataFromAddon(it, includeActors, locale, preserveCrew) }
                            }
                        } else null
                        val hint = page.syncData["metadata_tmdb_id"]?.takeIf {
                            it.toLongOrNull()?.let { number -> number > 0 } == true &&
                                page.syncData["metadata_tmdb_type"] == (if (movie) "movie" else "tv")
                        }
                        val directId = aioIds.tmdb ?: hint ?: tmdbId(aioIds, movie)
                        Log.i("ElevateAnimeTrace", "feature=SWAP stage=LOOKUP $trace imdb=${ElevateAnimeTrace.id(aioIds.imdb)} tmdb=$directId nativeTmdb=${ElevateAnimeTrace.id(aioIds.tmdb)} hint=$hint movie=$movie responseMatch=${response != null} nativeAnimeIds=${ids.animeIds} suppliedSeasonMap=${page.syncData.containsKey("metadata_season_mappings")} suppliedKitsu=${page.syncData.containsKey("metadata_kitsu_imdb_episodes")}")
                        val tmdbTask = async {
                            directId?.let { ElevateTmdbMetadata.details(it, movie, locale,
                                includeCredits = includeActors,
                                requireCreators = includeActors && !movie && !preserveCrew) }
                        }
                        val aioResult = aioTask?.await()
                        val aio = aioResult?.second
                        val directDetails = tmdbTask.await()
                        // A franchise-level season bridge is not an exact work-level swap.
                        // Keep the native page (including title rating), but map its episodes.
                        if (provider == "TMDB" && !movie && directDetails == null &&
                            firstNativeSeason != null) {
                            val verified = ElevateMediaIdentity.verifiedSourceAnimeSeason(response,
                                page.syncData, ids, firstNativeSeason,
                                nativeNumbers[firstNativeSeason].orEmpty(), locale)
                            val scopedId = verified?.tmdb
                            val scoped = scopedId?.takeUnless { it == directId }?.let {
                                ElevateTmdbMetadata.details(it, false, locale)
                            }
                            if (scoped != null && scopedId != null &&
                                ElevateTmdbMetadata.animationFromGenres(scoped.optJSONArray("genres")) != false) {
                                val context = metadataFromTmdb(scoped, scopedId, false, locale, addonLogoPreferred = false)
                                if (context != null) {
                                    Log.i("ElevateAnimeTrace", "feature=SWAP stage=EPISODE_ONLY $trace tmdb=$scopedId")
                                    return@withContext context.copy(episodeOnly = true) to scopedId
                                }
                            }
                        }
                        val id = directId
                        val tmdb = id?.let { key ->
                            directDetails?.let { json ->
                                metadataFromTmdb(json, key, movie, locale,
                                    addonLogoPreferred = provider == "AIO" &&
                                        !aio?.logo.isNullOrBlank()).let { details ->
                                    if (details == null || !includeActors) details else {
                                        val (actors, people) = tmdbActors(
                                            ElevateTmdbMetadata.credits(key, movie, locale), json.optJSONArray("created_by"), movie, preserveCrew)
                                        details.copy(actors = actors, people = people)
                                    }
                                }
                            }
                        }
                        Log.i("ElevateAnimeTrace", "feature=SWAP stage=DETAIL_RESULT $trace tmdb=$id tmdbDetails=${tmdb != null} aioDetails=${aio != null}")
                        (if (provider == "AIO") aio?.withFallback(tmdb)?.let { merged ->
                            if (includeActors && !preserveCrew) representativeAddonActors(merged, tmdb, movie)
                            else merged
                        } else tmdb)?.let { value ->
                            if (includeActors && !preserveCrew) dedupeActors(value) else value
                        } to id
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.i("ElevateAnimeTrace", "feature=SWAP stage=ERROR $trace exception=${error.javaClass.simpleName}")
                    null to null
                }
                val current = resolved.first
                if (current == null) {
                    Log.i("ElevateAnimeTrace", "feature=SWAP stage=SKIP $trace reason=NO_METADATA tmdb=${resolved.second}")
                    if (generation == serial && original === page) resetMappingPrefetch()
                    if (generation != serial || original !== page || !fragment.isAdded) {
                        return@launch
                    }
                    pendingPage = null
                    nativePage(model, page)
                    originalEpisodes?.let { nativeEpisodes(it) }
                    return@launch
                }
                val generationMatches = generation == serial
                val originalMatches = original === page
                val fragmentReady = fragment.isAdded && fragment.view != null
                val featureStillOn = prefs.getBoolean(ElevateFeature.METADATA_SWAP.name, false)
                val providerMatches = prefs.getString(
                    ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB") == provider
                val manifestMatches = provider != "AIO" || prefs.getString(
                    ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "") == manifest
                if (!generationMatches || !originalMatches || !fragmentReady ||
                    !featureStillOn || !providerMatches || !manifestMatches) {
                    Log.i("ElevateAnimeTrace", "feature=SWAP stage=SKIP $trace reason=STALE generation=$generationMatches page=$originalMatches fragment=$fragmentReady enabled=$featureStillOn provider=$providerMatches manifest=$manifestMatches")
                    if (generationMatches && originalMatches) resetMappingPrefetch()
                    return@launch
                }
                metadata = current
                detailId = resolved.second
                detailLocale = locale
                swapped = if (current.episodeOnly) null else current.toPage(page, movie, includeActors)
                pendingPage = null
                Log.i("ElevateAnimeTrace", "feature=SWAP stage=APPLY $trace provider=$safeProvider tmdb=$detailId episodeOnly=${current.episodeOnly}")
                if (current.episodeOnly) {
                    nativePage(model, page)
                } else {
                    swapped?.let(::publishSwap)
                    refreshTrailerPresentation()
                }
                updateEpisodes()
            }
        }

        /** Match original text only by unique, explicit episode identity, never display numbering. */
        private fun originalEpisodeText(response: TvSeriesLoadResponse, videos: List<AioVideo>):
            Map<Int, Episode> {
            val episodeId = Regex("(?:tt[0-9]+:[0-9]+:[1-9][0-9]*|(?:${ElevateMediaIdentity.animePrefixPattern}):[0-9]+:(?:[0-9]+:)?[1-9][0-9]*|tmdb:[0-9]+:[0-9]+:[1-9][0-9]*)")
            val imdbId = Regex("tt[0-9]+")
            val seriesImdb = response.syncData["imdb"]?.takeIf(imdbId::matches)
            val sourceId = Uri.decode(response.url.substringBefore('?')
                .substringAfterLast('/').removeSuffix(".json"))
            fun keys(id: String?, imdb: String?, season: Int?, number: Int?): Set<String> {
                val explicit = id?.takeIf(episodeId::matches)
                val exactImdb = explicit?.takeIf { it.startsWith("tt") }
                val alias = if (exactImdb == null && seriesImdb != null && imdb == seriesImdb &&
                    season != null && season >= 0 && number != null && number > 0)
                    "$seriesImdb:$season:$number" else null
                return setOfNotNull(explicit, alias)
            }
            val native = response.episodes.flatMap { ep ->
                val raw = runCatching { JSONObject(ep.data) }.getOrNull()
                    ?: return@flatMap emptyList()
                keys(raw.string("id"), raw.string("imdbId"),
                    raw.optInt("imdbSeason", -1), raw.optInt("imdbEpisode", -1))
                    .map { it to ep }
            }.groupBy({ it.first }, { it.second })
            val candidates = videos.map { video ->
                val imdb = video.imdbId ?: sourceId.takeIf { it == seriesImdb }
                val ids = keys(video.id, imdb, video.imdbSeason, video.imdbEpisode)
                // A duplicate identifier is ambiguous even if another alias happens to match.
                if (ids.any { (native[it]?.size ?: 0) > 1 }) null
                else ids.flatMap { native[it].orEmpty() }.distinctBy { it.data }.singleOrNull()
            }
            val counts = candidates.filterNotNull().groupingBy { it.data }.eachCount()
            return candidates.mapIndexedNotNull { index, ep ->
                ep?.takeIf { counts[it.data] == 1 }?.let { index to it }
            }.toMap()
        }

        private fun buildAioSeries(
            response: TvSeriesLoadResponse,
            source: Metadata,
            tmdb: Map<Pair<Int, Int>, EpisodeMeta>,
            originalText: Map<Int, Episode>
        ): TvSeriesLoadResponse {
            val path = response.url.substringBefore('?').substringAfter("/meta/", "")
            val type = path.substringBefore('/')
            val originalId = Uri.decode(path.substringAfterLast('/').removeSuffix(".json"))
            val addonUrl = response.url.substringBefore("/meta/", "")
            val specialSeason = if (source.videos.any { it.season == 0 })
                (source.videos.mapNotNull { it.season?.takeIf { n -> n > 0 } }
                    .maxOrNull() ?: 0) + 1 else null
            val episodes = source.videos.mapIndexed { index, video ->
                val season = if (video.season == 0) specialSeason else video.season
                val number = video.number ?: index + 1
                val payload = JSONObject().put("type", type)
                    .put("id", video.id ?: originalId)
                    .put("season", video.season ?: season).put("episode", number)
                    .put("addonUrl", addonUrl)
                    .put("isAnime", response.type == TvType.Anime)
                    .put("watchProgressAllowed",
                        response.syncData["watch_progress_allowed"] == "true")
                    .put("watchProgressPreferKitsu",
                        response.syncData["watch_progress_prefer_kitsu"] == "true")
                response.syncData["imdb"]?.let { payload.put("imdbId", it) }
                response.syncData["tmdb"]?.toIntOrNull()?.let { payload.put("tmdbId", it) }
                response.syncData["mal"]?.toIntOrNull()?.let { payload.put("malId", it) }
                response.syncData["anilist"]?.toIntOrNull()?.let { payload.put("anilistId", it) }
                response.syncData["kitsu"]?.let { payload.put("kitsuId", it) }
                if (originalId.startsWith("mal:") || originalId.startsWith("kitsu:") ||
                    originalId.startsWith("anilist:"))
                    payload.put("originalAnimeId", originalId)
                (video.imdbSeason ?: video.season?.takeIf {
                    it == 0 && (video.id ?: originalId).substringBefore(':')
                        .matches(Regex("tt[0-9]+"))
                })?.let { payload.put("imdbSeason", it) }
                video.imdbEpisode?.let { payload.put("imdbEpisode", it) }
                video.imdbId?.let { payload.put("imdbId", it) }
                video.streams?.let { payload.put("embeddedStreams", it.toString()) }
                val key = video.season?.let { s -> video.number?.let { n -> s to n } }
                val target = key?.let(tmdb::get)
                val info = video.meta.withoutDefaultAt(target?.tmdbNumber).withFallback(target)
                val fallback = originalText[index]
                val originalName = fallback?.name?.takeIf(String::isNotBlank)
                val name = info.displayTitle(originalName, fallback?.episode ?: -1, target?.tmdbNumber)
                val description = info.displayPlot(fallback?.description?.takeIf(String::isNotBlank))
                info.name?.let { payload.put("embeddedStreamTitle", it) }
                @Suppress("DEPRECATION_ERROR")
                val episode = Episode(payload.toString())
                episode.season = season
                episode.episode = number
                episode.name = name
                episode.posterUrl = info.poster
                episode.description = description
                episode.score = info.rating?.let { Score.from10(it) }
                episode.date = date(info.date)
                episode.runTime = info.runTime
                episode
            }
            val names = source.videos.mapNotNull { it.season }.distinct()
                .sortedBy { if (it == 0) specialSeason ?: 0 else it }.map { season ->
                if (season == 0) SeasonData(specialSeason ?: 0,
                    "${fragment.getString(R.string.season)} S")
                else SeasonData(season, displaySeason = season)
            }
            return response.copy(episodes = episodes, seasonNames = names, comingSoon = false)
        }

        private fun restoreNativeSeries() {
            val base = nativeSeries
            val changed = rebuiltSeries
            aioRebuilt = false
            rebuildingHost = false
            nativeSeries = null
            rebuiltSeries = null
            if (base != null && changed != null && responseField?.get(model) === changed) {
                responseField.set(model, base)
                scope.launch { rebuildHostEpisodes(model, base) }
            }
        }


        /** Match addon artwork/metadata without altering provider-owned episode identities. */
        private fun updateEpisodes() {
            val source = metadata ?: return
            val baseRef = originalEpisodes
            // Work-level movie metadata must never rebuild a provider's file picker as episodes.
            if (ElevateMediaIdentity.actualMovie(false, nativeResponse, extraSync = original?.syncData)) {
                baseRef?.let { items ->
                    swappedEpisodes = items
                    val visible = (model.episodes.value as? Resource.Success<List<ResultEpisode>>)?.value
                    if (visible !== items) nativeEpisodes(items) else finalPlotEpisodes = items
                }
                return
            }
            val completeAio = source.source == "AIO" && source.videos.isNotEmpty() &&
                original?.syncData?.get("metadata_swap_allowed") == "true"
            if (source.source == "AIO" && source.videos.isEmpty()) {
                ElevateAnimeTrace.emit("SWAP", "EPISODE_SKIP") { "ctx=${original?.url?.hashCode()} reason=AIO_NO_VIDEO_ROWS" }
                originalEpisodes?.let { nativeEpisodes(it) }
                return
            }
            if (!completeAio && baseRef == null) {
                ElevateAnimeTrace.emit("SWAP", "EPISODE_WAIT") { "ctx=${original?.url?.hashCode()} reason=NATIVE_EPISODES_PENDING" }
                return
            }
            val base = if (completeAio) baseRef.orEmpty() else allHostEpisodes(baseRef.orEmpty())
            if (!completeAio) {
                val cached = resolvedHostResult
                if (resolvedHostBase == base && cached != null) {
                    publishHostEpisodes(cached)
                    return
                }
                if (pendingHostBase == base && episodeJob?.isActive == true) return
                ElevateEpisodeMapping.clear(model)
                resolvedHostBase = null
                resolvedHostResult = null
                pendingHostBase = base
            }
            val generation = serial
            episodeJob?.cancel()
            val input = ElevateEpisodeMapping.Input(
                ElevateEpisodeMapping.Source(source.source, source.originalLanguage, source.tmdbAnimation,
                    source.tmdbNonAnimation, source.tmdbSeasons, source.aioTmdbId, source.aioLocale,
                    source.aioId, source.videos, source.episodes),
                base, nativeResponse, original?.syncData.orEmpty(), original?.url.orEmpty(),
                detailId, detailLocale, fragment.context?.let(::tmdbAppLocale).orEmpty(), completeAio,
                episodeOnlyDetail = source.episodeOnly)
            episodeJob = scope.launch {
                val resolution = try {
                    ElevateEpisodeMapping.resolve(input, directPrefetch = directPrefetch, seasonPrefetch = seasonPrefetch)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    ElevateAnimeTrace.emit("SWAP", "EPISODE_ERROR") { "ctx=${input.url.hashCode()} gen=$generation exception=${e.javaClass.simpleName}" }
                    throw e
                }
                val tmdbEpisodes = resolution.tmdbEpisodes
                val verifiedAddon = resolution.verifiedAddon
                Log.i("ElevateAnimeTrace", "feature=SWAP stage=EPISODE_RESULT ctx=${input.url.hashCode()} gen=$generation base=${base.size} tmdbRows=${tmdbEpisodes.size} addonRows=${verifiedAddon.size} completeAio=$completeAio anime=${resolution.anime}")
                if (generation != serial || metadata !== source || !fragment.isAdded ||
                    (completeAio && originalEpisodes !== baseRef) ||
                    (!completeAio && pendingHostBase != base)) {
                    ElevateAnimeTrace.emit("SWAP", "EPISODE_SKIP") { "ctx=${input.url.hashCode()} gen=$generation reason=STALE_MAPPING" }
                    return@launch
                }
                val preserveSourceRating = source.source == "TMDB" &&
                    original?.syncData?.containsKey("metadata_swap_allowed") == true
                if (completeAio) {
                    val response = nativeSeries
                        ?: (runCatching { responseField?.get(model) as? TvSeriesLoadResponse }.getOrNull())
                    if (response != null && response.url == original?.url) {
                        // A player opened during an AIO rebuild retains its original payloads.
                        // Reuse the same unambiguous ID matches as the episode text fallback.
                        val oldRows = runCatching { (generatorField?.get(model) as? RepoLinkGenerator)?.videos }.getOrNull()
                        val originals = withContext(Dispatchers.Default) {
                            originalEpisodeText(response, source.videos)
                        }
                        if (generation != serial || metadata !== source || !fragment.isAdded ||
                            originalEpisodes !== baseRef || response.url != original?.url) return@launch
                        val rebuilt = buildAioSeries(response, source, tmdbEpisodes, originals)
                        val aliases = originals.entries.associate { (index, ep) ->
                            ep.data to rebuilt.episodes[index].data
                        }
                        if (nativeSeries == null) nativeSeries = response
                        rebuildingHost = true
                        rebuiltSeries = rebuilt
                        responseField?.set(model, rebuilt)
                        val references = source.videos.zip(rebuilt.episodes).mapNotNull { (video, ep) ->
                            val season = video.season ?: return@mapNotNull null
                            val number = video.number ?: return@mapNotNull null
                            ElevateEpisodeMapping.Reference(ep.data, season, number)
                        }
                        ElevateEpisodeMapping.publish(model,
                            ElevateEpisodeMapping.Published(rebuilt, input, resolution, references, aliases))
                        val published = rebuildHostEpisodes(model, rebuilt)
                        if (published) {
                            aioRebuilt = true
                        } else {
                            rebuiltSeries = null
                            ElevateEpisodeMapping.clear(model)
                            responseField?.set(model, response)
                        }
                        rebuildingHost = false
                        if (published) {
                            val generator = runCatching { generatorField?.get(model) as? RepoLinkGenerator }.getOrNull()
                            if (generator == null) onPlotReady(fragment)
                            else {
                                val rows = withContext(Dispatchers.Default) {
                                    val result = generator.videos.associateByTo(mutableMapOf()) { it.id to it.data }
                                    val byData = generator.videos.associateBy { it.data }
                                    for (old in oldRows.orEmpty()) {
                                        val data = aliases[old.data] ?: continue
                                        val match = byData[data] ?: continue
                                        result.putIfAbsent(old.id to old.data, match)
                                    }
                                    result
                                }
                                if (generation == serial && metadata === source && rebuiltSeries === rebuilt)
                                    publishPlayerEpisodes(rows)
                            }
                            return@launch
                        }
                    }
                    // Do not publish a partial original/AIO episode merge.
                    ElevateAnimeTrace.emit("SWAP", "EPISODE_SKIP") { "ctx=${input.url.hashCode()} gen=$generation reason=AIO_REBUILD_NOT_APPLIED" }
                    val fallback = originalEpisodes.orEmpty()
                    swappedEpisodes = fallback
                    nativeEpisodes(fallback)
                    return@launch
                }
                val indexedResult = withContext(Dispatchers.Default) {
                    val result = base.map { episode ->
                        val season = episode.seasonIndex?.takeIf {
                            it == episode.season && it in 0..99 && episode.episode > 0
                        }
                        val key = season?.let { it to episode.episode }
                        val tmdb = key?.let { tmdbEpisodes[it] }
                        val addon = key?.let { verifiedAddon[it] }?.withoutDefaultAt(tmdb?.tmdbNumber)
                        val info = (if (source.source == "AIO") addon?.withFallback(tmdb) ?: tmdb
                            else tmdb)
                        if (info == null) return@map episode
                        // Keep the original field whenever the TMDB value is missing.
                        episode.copy(
                            name = info.displayTitle(episode.name, episode.episode, tmdb?.tmdbNumber),
                            description = info.displayPlot(episode.description),
                            poster = info.poster ?: episode.poster,
                            score = if (preserveSourceRating) episode.score
                                else info.rating?.let { Score.from10(it) } ?: episode.score,
                            airDate = date(info.date) ?: episode.airDate,
                            runTime = info.runTime ?: episode.runTime
                        )
                    }
                    result.associateBy { it.id to it.data }
                }
                if (generation != serial || metadata !== source || !fragment.isAdded ||
                    pendingHostBase != base) return@launch
                pendingHostBase = null
                resolvedHostBase = base
                resolvedHostResult = indexedResult
                nativeResponse?.let { response ->
                    ElevateEpisodeMapping.publish(model, ElevateEpisodeMapping.Published(
                        response, input, resolution, resolution.references(base)))
                }
                ElevateAnimeTrace.emit("SWAP", "EPISODE_APPLY") {
                    "ctx=${input.url.hashCode()} gen=$generation indexed=${indexedResult.size} resolved=${resolution.matches.size} preserveSourceRating=$preserveSourceRating"
                }
                publishHostEpisodes(indexedResult)
            }
        }

        fun refresh() {
            val current = original ?: return
            job?.cancel()
            resetMappingPrefetch()
            episodeJob?.cancel()
            serial++
            metadata = null
            detailId = null
            restoreHostEpisodePresentation()
            restoreNativeSeries()
            restoreNativeTrailers()
            val visibleEpisodes = (model.episodes.value as?
                Resource.Success<List<ResultEpisode>>)?.value
            if (visibleEpisodes === swappedEpisodes) swappedEpisodes = null
            update(current)
        }

        fun stop(restoreOriginal: Boolean = false) {
            clearPresentation(model, clearPlayer = restoreOriginal)
            ElevateEpisodeMapping.clear(model)
            job?.cancel()
            cancelTrailerPresentation()
            resetMappingPrefetch()
            episodeJob?.cancel()
            serial++
            model.page.removeObserver(observer)
            model.episodes.removeObserver(episodeObserver)
            model.trailers.removeObserver(trailerObserver)
            restoreHostEpisodePresentation()
            if (restoreOriginal) {
                restoreNativeSeries()
                restoreNativeTrailers()
                if ((model.episodes.value as? Resource.Success<List<ResultEpisode>>)
                        ?.value === swappedEpisodes)
                    originalEpisodes?.let { nativeEpisodes(it) }
                val visible = (model.page.value as? Resource.Success<ResultData>)?.value
                if (visible === swapped) original?.let { nativePage(model, it) }
            }
            swapped = null
            original = null
            originalEpisodes = null
            swappedEpisodes = null
            finalPlotEpisodes = null
            nativeSeries = null
            rebuiltSeries = null
            metadata = null
        }
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, fragment: Fragment,
            view: android.view.View, savedInstanceState: Bundle?) {
            if (fragment !is ResultFragmentPhone && fragment !is ResultFragmentTv) return
            if (screens.containsKey(fragment)) return
            screens[fragment] = Screen(fragment).also { it.start() }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            screens.remove(fragment)?.stop()
        }
    }

    private fun attach(activity: FragmentActivity) {
        if (host === activity) return
        detach()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
        activity.supportFragmentManager.visitElevateViews { manager, fragment, view ->
            callbacks.onFragmentViewCreated(manager, fragment, view, null)
        }
    }

    private fun detach(restoreOriginal: Boolean = false) {
        screens.values.toList().forEach { it.stop(restoreOriginal) }
        screens.clear()
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        host = null
    }

    fun plotReady(fragment: Fragment, episodes: Boolean): Boolean =
        screens[fragment]?.plotReady(episodes) ?: false

    fun refreshTrailerPresentation() {
        screens.values.toList().forEach { it.refreshTrailerPresentation() }
    }

    fun refresh() {
        if (lastPlayerPresentation?.matchesSettings() == false) lastPlayerPresentation = null
        screens.values.toList().forEach { it.refresh() }
    }
    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        (com.lagradost.cloudstream3.CommonActivity.activity as? MainActivity)?.let(::attach)
    }
    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        detach(restoreOriginal = true)
        lastPlayerPresentation = null
        scope.cancel()
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) {
        (activity as? MainActivity)?.let(::attach)
    }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        if (activity === host) detach()
    }

    /** Stremio manifest/meta contract, using the configured addon, not the StremioC provider. */
    private object Addon {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private data class Cached(val at: Long, val ttlMs: Long, val bytes: ByteArray)
        private const val META_MAX_ITEMS = 48
        private const val META_MAX_BYTES = 12L * 1024 * 1024
        private const val MAX_RAW_BYTES = 2 * 1024 * 1024
        private var metaBytes = 0L
        private val versions = mutableMapOf<String, String>()
        private data class Fetched(val json: JSONObject, val ttlMs: Long)
        private val manifests = LinkedHashMap<String, Cached>(16, 0.75f, true)
        private val metadata = LinkedHashMap<String, Cached>(48, 0.75f, true)
        private val manifestFlights = mutableMapOf<String, Deferred<JSONObject?>>()
        private val metaFlights = mutableMapOf<String, Deferred<JSONObject?>>()

        private fun manifestUrl(raw: String): Uri? {
            val url = raw.trim().replace("stremio://", "https://")
            val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return null
            if (parsed.scheme !in listOf("http", "https") || parsed.host.isNullOrBlank() ||
                parsed.authority.orEmpty().contains('@')) return null
            val path = parsed.encodedPath.orEmpty().trimEnd('/')
            return parsed.buildUpon().encodedPath(
                if (path.endsWith("/manifest.json")) path else "$path/manifest.json"
            ).fragment(null).build()
        }

        private fun remember(
            kind: String, cache: LinkedHashMap<String, Cached>,
            key: String, at: Long, ttlMs: Long, bytes: ByteArray
        ) {
            if (bytes.size > MAX_RAW_BYTES) return
            synchronized(cache) {
                cache.remove(key)?.let { if (kind == "meta") metaBytes -= it.bytes.size }
                cache[key] = Cached(at, ttlMs, bytes)
                if (kind == "meta") metaBytes += bytes.size
                val limit = if (kind == "meta") META_MAX_ITEMS else 100
                val iterator = cache.entries.iterator()
                while ((cache.size > limit ||
                        (kind == "meta" && metaBytes > META_MAX_BYTES)) && iterator.hasNext()) {
                    val old = iterator.next().value
                    if (kind == "meta") metaBytes -= old.bytes.size
                    iterator.remove()
                }
            }
        }

        private suspend fun shared(
            key: String, kind: String, cache: LinkedHashMap<String, Cached>,
            flights: MutableMap<String, Deferred<JSONObject?>>,
            request: suspend () -> Fetched?
        ): JSONObject? {
            val now = System.currentTimeMillis()
            val ram = synchronized(cache) {
                cache[key]?.takeIf { now >= it.at && now - it.at < it.ttlMs }?.bytes
            }
            if (ram != null) runCatching { JSONObject(String(ram, Charsets.UTF_8)) }
                .getOrNull()?.let {
                    return it
                }
            val job = synchronized(cache) {
                flights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                    val disk = ElevateMetadataDiskCache.read(kind, key)
                    if (disk != null) {
                        val parsed = runCatching { JSONObject(disk.body) }.getOrNull()
                        if (parsed != null) {
                            remember(kind, cache, key, disk.at, disk.ttlMs,
                                disk.body.toByteArray(Charsets.UTF_8))
                            return@async parsed
                        }
                    }
                    val fetched = request()
                    if (fetched != null && fetched.ttlMs > 0L) {
                        val body = fetched.json.toString()
                        val raw = body.toByteArray(Charsets.UTF_8)
                        if (raw.size <= MAX_RAW_BYTES) {
                            remember(kind, cache, key, System.currentTimeMillis(), fetched.ttlMs, raw)
                            scope.launch {
                                ElevateMetadataDiskCache.write(kind, key, body, fetched.ttlMs)
                            }
                        }
                    }
                    fetched?.json
                }.also { active ->
                    flights[key] = active
                    active.invokeOnCompletion {
                        synchronized(cache) { if (flights[key] === active) flights.remove(key) }
                    }
                }
            }
            job.start()
            val result = job.await()
            return result
        }

        private fun cacheTtl(
            headers: List<Pair<String, String>>, payload: JSONObject, movie: Boolean?
        ): Long {
            fun header(name: String): String? =
                headers.firstOrNull { it.first.equals(name, true) }?.second
            val directives = header("Cache-Control").orEmpty()
                .lowercase(Locale.ROOT).split(',').map { it.trim() }
            if (directives.any {
                it == "no-store" || it == "no-cache" || it == "private" ||
                    it == "max-age=0" || it == "s-maxage=0"
            }) return 0L
            if (header("Vary").orEmpty().split(',').any {
                    it.trim().isNotEmpty() && !it.trim().equals("Accept-Encoding", true)
                }) return 0L
            val max = 7L * 24 * 60 * 60 * 1000
            val age = header("Age")?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val maxAge = directives.firstOrNull { it.startsWith("max-age=") }
                ?.substringAfter('=')?.trim('"', ' ')?.toLongOrNull()
            if (maxAge != null) return (maxAge - age).coerceIn(0L, max / 1000L) * 1000L
            val expires = header("Expires")
            if (!expires.isNullOrBlank()) {
                fun parseDate(value: String?): Long? = runCatching {
                    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                        .parse(value ?: "")?.time
                }.getOrNull()
                parseDate(expires)?.let {
                    return (it - (parseDate(header("Date")) ?: System.currentTimeMillis()) -
                        age * 1000L).coerceIn(0L, max)
                }
            }
            payload.optLong("cacheMaxAge", -1L).takeIf { it >= 0L }?.let {
                return (it - age).coerceIn(0L, max / 1000L) * 1000L
            }
            return when (movie) {
                null -> 3_600_000L
                true -> 3L * 24 * 60 * 60 * 1000
                false -> 12L * 60 * 60 * 1000
            }
        }

        private suspend fun request(url: String, movie: Boolean?): Fetched? = try {
            val response = app.get(url, timeout = 12L)
            if (response.code !in 200..299) null else {
                val text = response.text
                val raw = JSONObject(text)
                val meta = if (movie == null) null else raw.optJSONObject("meta") ?: raw
                var ttl = cacheTtl(response.headers.toList(), raw, movie)
                if (meta != null) {
                    val wantedType = url.substringAfter("/meta/").substringBefore('/')
                    val wantedId = Uri.decode(url.substringBefore('?')
                        .substringAfterLast('/').removeSuffix(".json"))
                    val foundId = meta.optString("id").trim()
                    val foundType = meta.optString("type").trim()
                    val idValid = wantedId == foundId ||
                        (wantedId.startsWith("mal:") || wantedId.startsWith("kitsu:") ||
                            wantedId.startsWith("anilist:")) &&
                        (foundId.matches(Regex("tt[0-9]+")) || foundId.startsWith("tmdb:"))
                    val typeValid = wantedType == foundType ||
                        (wantedType == "tv" && foundType == "series")
                    val transient = meta.has("streams") || meta.optString("url").isNotBlank() ||
                        (meta.optJSONArray("videos")?.let { videos ->
                            (0 until videos.length()).any { i ->
                                val video = videos.optJSONObject(i)
                                video != null && listOf("streams", "sources", "stream", "url")
                                    .any { video.has(it) }
                            }
                        } == true)
                    if (!idValid || !typeValid || transient ||
                        text.contains("data:image/", true)) {
                        ttl = 0L
                    }
                }
                val result = if (meta == null) raw else {
                    val data = meta
                    val slim = JSONObject()
                    for (field in listOf("id", "type", "name", "title", "description",
                        "overview", "poster", "background", "backdrop", "logo", "logoUrl",
                        "genres", "genre", "year", "releaseInfo", "released", "imdbRating",
                        "rating", "runtime", "status", "contentRating", "certification",
                        "app_extras", "trailers", "trailerStreams", "_providerArt",
                        "original_title", "originalTitle", "english_title", "englishTitle",
                        "original_language", "_metaProvider", "_tmdbId", "locale")) {
                        if (data.has(field)) slim.put(field, data.get(field))
                    }
                    data.optJSONArray("videos")?.let { videos ->
                        slim.put("videos", JSONArray().apply {
                            for (i in 0 until videos.length()) {
                                val video = videos.optJSONObject(i) ?: continue
                                put(JSONObject().apply {
                                    for (field in listOf("season", "episode", "number", "id",
                                        "absoluteEpisode", "imdb_id", "imdbSeason", "imdbEpisode", "tvdb_id",
                                        "streams", "title", "name", "overview", "description",
                                        "thumbnail", "poster", "released", "firstAired",
                                        "runtime", "rating")) {
                                        if (video.has(field)) put(field, video.get(field))
                                    }
                                })
                            }
                        })
                    }
                    JSONObject().put("meta", slim)
                }
                Fetched(result, ttl)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            null
        }

        suspend fun load(rawManifest: String, movie: Boolean, ids: ElevateMediaIdentity.Ids,
            sourceUrl: String, locale: String, stremioManaged: Boolean): JSONObject? {
            val manifest = manifestUrl(rawManifest)
            if (manifest == null) {
                return null
            }
            val uri = manifest.toString()
            val definition = shared(uri, "manifest", manifests, manifestFlights) {
                request(uri, null)
            }
            if (definition == null) {
                return null
            }
            val resources = definition.optJSONArray("resources")
            if (resources == null) {
                return null
            }
            val supportsMeta = (0 until resources.length()).any {
                when (val item = resources.opt(it)) {
                    is String -> item == "meta"
                    is JSONObject -> item.optString("name") == "meta"
                    else -> false
                }
            }
            if (!supportsMeta) {
                return null
            }
            val allowedTypes = definition.optJSONArray("types")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val sourceMetaPath = sourceUrl.substringBefore('?').substringAfter("/meta/", "")
            val sourceType = sourceMetaPath.takeIf { it.contains('/') }
                ?.substringBefore('/')?.takeIf(String::isNotBlank)
            val candidates = if (movie) listOf("movie") else listOf("series")
            val type = if (stremioManaged) sourceType?.takeIf { it in allowedTypes }
                else candidates.firstOrNull { it in allowedTypes }
            if (type == null) {
                return null
            }
            val sourceId = sourceMetaPath.takeIf { it.contains('/') }
                ?.substringAfter('/', "")?.removeSuffix(".json")
                ?.takeIf(String::isNotBlank)?.let(Uri::decode)
            val prefixes = definition.optJSONArray("idPrefixes")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()
            val idCandidates = listOfNotNull(
                ids.original, ids.imdb, ids.tmdb?.let { "tmdb:$it" },
                ids.mal?.let { "mal:$it" }, ids.anilist?.let { "anilist:$it" },
                ids.kitsu?.let { "kitsu:$it" }
            ).distinct()
            val id = if (stremioManaged) sourceId else idCandidates.firstOrNull { candidate ->
                prefixes.isEmpty() || prefixes.any { candidate.startsWith(it, true) }
            }
            if (id == null) {
                return null
            }
            val version = definition.optString("version").trim()
            synchronized(metadata) {
                val last = versions.put(uri, version)
                if (last != null && last != version) {
                    val base = uri.removeSuffix("/manifest.json")
                    val entries = metadata.entries.iterator()
                    while (entries.hasNext()) {
                        val item = entries.next()
                        if (item.key.contains("|$base/meta/")) {
                            metaBytes -= item.value.bytes.size
                            entries.remove()
                        }
                    }
                }
            }
            val url = manifest.buildUpon().encodedPath(
                manifest.encodedPath.orEmpty().removeSuffix("/manifest.json") +
                    "/meta/$type/${Uri.encode(id)}.json"
            ).build().toString()
            // New metadata schema retains absoluteEpisode; bypass old slim disk entries.
            val key = "absolute-v2|" + version + "|" + locale.lowercase(Locale.ROOT) + "|" + url
            val result = shared(key, "meta", metadata, metaFlights) {
                request(url, movie)
            }
            val found = result?.optJSONObject("meta") != null
            if (found) return result
            return null
        }
    }
}
