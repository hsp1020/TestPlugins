package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.navigation.NavOptions
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import android.view.ViewTreeObserver
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    private val pluginResources: android.content.res.Resources? = null,
    private val onPlotReady: (Fragment) -> Unit = {}
) :
    Application.ActivityLifecycleCallbacks {

    private data class EpisodeMeta(
        val name: String?, val description: String?, val poster: String?,
        val date: String?, val runTime: Int?, val rating: Double?,
        val realName: String? = name
    ) {
        fun withFallback(other: EpisodeMeta?): EpisodeMeta = EpisodeMeta(
            name ?: other?.name, description ?: other?.description,
            poster ?: other?.poster, date ?: other?.date,
            runTime ?: other?.runTime, rating ?: other?.rating,
            realName ?: other?.realName
        )
    }

    private data class EpisodeTextGap(
        val key: Pair<Int, Int>, val number: Int,
        val title: Boolean, val plot: Boolean
    )

    private data class AddonLink(val name: String, val category: String, val url: String)

    private data class AioVideo(
        val season: Int?, val number: Int?,
        val meta: EpisodeMeta, val id: String?, val imdbId: String?,
        val imdbSeason: Int?, val imdbEpisode: Int?, val streams: JSONArray?,
        val absoluteEpisode: Int? = null,
        val explicitSeason: Boolean = true
    )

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
        val links: List<AddonLink> = emptyList(),
        val aioTmdbId: String? = null,
        val aioLocale: String? = null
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
                tmdbSeasons = tmdbSeasons.ifEmpty { other.tmdbSeasons },
                links = links.ifEmpty { other.links }
            )
        }

        fun toPage(original: ResultData, movie: Boolean, includeActors: Boolean): ResultData {
            val sync = HashMap(original.syncData)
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
            originalTitle?.let { sync["metadata_swap_original_title"] = it }
            englishTitle?.let { sync["metadata_swap_english_title"] = it }
            return original.copy(
                syncData = sync,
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

    private fun JSONObject.string(vararg names: String): String? =
        names.firstNotNullOfOrNull { key ->
            optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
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

    private fun JSONObject.episodeMeta(tmdb: Boolean): EpisodeMeta {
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
                ep.has("season") && !ep.isNull("season"))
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

    private fun addonLinks(meta: JSONObject): List<AddonLink> {
        val values = meta.optJSONArray("links") ?: return emptyList()
        return (0 until values.length()).mapNotNull { index ->
            val item = values.optJSONObject(index) ?: return@mapNotNull null
            val category = item.string("category") ?: return@mapNotNull null
            if (!category.equals("prequel", true) && !category.equals("sequel", true))
                return@mapNotNull null
            val url = item.string("url")?.takeIf { it.startsWith("stremio:///") }
                ?: return@mapNotNull null
            AddonLink(item.string("name") ?: return@mapNotNull null, category, url)
        }.distinctBy { it.category to it.url }
    }

    private fun addonActors(meta: JSONObject, locale: String, preserveCrew: Boolean): Pair<List<ActorData>?, String?> {
        val extra = meta.optJSONObject("app_extras") ?: return null to null
        val rows = ArrayList<ActorData>()
        val refs = JSONArray()
        val crew = linkedMapOf<String, Pair<JSONObject, MutableList<String>>>()
        for ((field, job) in listOf("directors" to "Director", "writers" to "Writer")) {
            val people = extra.optJSONArray(field) ?: continue
            for (i in 0 until people.length()) {
                val person = people.optJSONObject(i) ?: continue
                val name = (if (preserveCrew) person.string("name") else creditPersonName(person, locale)) ?: continue
                val id = person.optInt("tmdbId").takeIf { it > 0 }
                val key = id?.let { "id:$it" } ?: name.trim().lowercase(Locale.ROOT)
                crew.getOrPut(key) { person to mutableListOf() }.second.add(job)
            }
        }
        for ((_, value) in crew) {
            val person = value.first
            val name = (if (preserveCrew) person.string("name") else creditPersonName(person, locale)) ?: continue
            rows += ActorData(Actor(name, person.string("photo")),
                roleString = value.second.distinct().joinToString(", "))
            refs.put(JSONObject().put("name", name)
                .put("id", person.optInt("tmdbId").takeIf { it > 0 } ?: JSONObject.NULL)
                .put("crew", true))
        }
        extra.optJSONArray("cast")?.let { cast ->
            for (i in 0 until cast.length()) {
                val person = cast.optJSONObject(i) ?: continue
                val name = (if (preserveCrew) person.string("name") else creditPersonName(person, locale)) ?: continue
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
                    select(MetaTrace.timed("SWAP_ORIGINAL_LOGO", "$id:$lang") { ElevateTmdbMetadata.originalLogos(id, movie, lang) }, lang)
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
        val (logo, foreign) = MetaTrace.timed("SWAP_LOGO_TOTAL", id) { tmdbLogo(json, id, movie, locale, addonLogoPreferred) }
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
        val (actors, people) = if (includeActors) addonActors(meta, locale, preserveCrew) else null to null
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
            links = addonLinks(meta),
            aioTmdbId = meta.string("_tmdbId")?.takeIf {
                meta.string("_metaProvider").equals("tmdb", true)
            },
            aioLocale = meta.string("locale"))
    }

    private val prefs = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val seasonRequests = Semaphore(10)
    private val screens = mutableMapOf<Fragment, Screen>()
    private var host: FragmentActivity? = null
    private val responseField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("currentResponse").apply { isAccessible = true }
    }.getOrNull()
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
    private val hostEpisodesField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("currentEpisodes").apply { isAccessible = true }
    }.getOrNull()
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


    /** Uses the existing Elevate resolver; no StremioC class or preference dependency. */
    private fun sourceFallbackSkips(syncData: Map<String, String>?): Set<Pair<Int, Int>> {
        val rows = syncData?.get("metadata_episode_source_status")?.let {
            runCatching { JSONArray(it) }.getOrNull()
        }
        return (0 until (rows?.length() ?: 0)).mapNotNull { index ->
            val row = rows?.optJSONObject(index) ?: return@mapNotNull null
            val season = row.optInt("s", -1)
            val number = row.optInt("e", -1)
            if (season < 0 || number <= 0 || !row.has("released")) null else
                (season to number) to (row.opt("available") == false || row.isNull("released"))
        }.groupBy({ it.first }, { it.second }).filterValues { values -> values.all { it } }.keys
    }

    private suspend fun tmdbId(ids: ElevateMediaIdentity.Ids, movie: Boolean): String? {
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

    private fun tmdbActors(credits: JSONObject?, creators: JSONArray?, movie: Boolean,
        preserveCrew: Boolean, locale: String): Pair<List<ActorData>?, String?> {
        if (credits == null) return null to null
        val actors = ArrayList<ActorData>()
        val people = JSONArray()
        fun append(item: JSONObject, role: String?, crew: Boolean) {
            val name = (if (preserveCrew) item.string("name") else creditPersonName(item, locale)) ?: return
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
        } else for ((item, job) in ElevateTmdbMetadata.representativeCrew(credits, creators, movie, false, locale))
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

    /** Apply labels after representative selection; keep rows and person references aligned. */
    private fun presentActors(value: Metadata, locale: String): Metadata {
        val actors = value.actors ?: return value
        val refs = value.people?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return value
        if (refs.length() != actors.size) return value
        val labels = creditRoleLabels(pluginResources, locale)
        val seen = HashSet<Pair<Int, String>>()
        val displayed = ArrayList<ActorData>(actors.size)
        val people = JSONArray()
        actors.forEachIndexed { index, actor ->
            val ref = refs.optJSONObject(index) ?: return value
            val id = ref.optInt("id").takeIf { it > 0 }
            val crew = ref.optBoolean("crew")
            if (!crew && id != null && !seen.add(id to creditRoleKey(actor.roleString))) return@forEachIndexed
            val role = actor.roleString
            if (crew && role != null) ref.put("role", role)
            displayed += if (crew && role != null) labels[role]?.let { actor.copy(roleString = it) } ?: actor
                else actor
            people.put(ref)
        }
        return value.copy(actors = displayed, people = people.toString())
    }

    private fun directAnimeLookup(ids: ElevateMediaIdentity.Ids): Pair<String, String>? {
        val direct = ids.original?.let { raw ->
            val kind = raw.substringBefore(':')
            if (kind in setOf("anilist", "mal", "kitsu"))
                kind to raw.substringAfter(':').substringBefore(':')
            else null
        }
        return direct ?: listOfNotNull(
            ids.anilist?.let { "anilist" to it },
            ids.mal?.let { "mal" to it },
            ids.kitsu?.let { "kitsu" to it }
        ).firstOrNull()
    }

    private data class SeasonMappingPlan(
        val imdb: String,
        val seasons: List<Int>,
        val numbers: Map<Int, List<Int>>,
        val absolutes: Map<Pair<Int, Int>, Int>,
        val skipped: Set<Int>
    )

    private suspend fun initialMappings(plan: SeasonMappingPlan, traceKey: Int?): Map<Int, ElevateAnimeIdResolver.Mapping?> =
        withContext(Dispatchers.IO) {
            val firstSeason = plan.seasons.firstOrNull { it !in plan.skipped }
            val first = firstSeason?.let { season ->
                MetaTrace.timed("SWAP_FIRST_MAPPING", "$traceKey:$season") {
                    ElevateAnimeIdResolver.resolveImdbSeason(plan.imdb, season)
                }
            }
            plan.seasons.map { season ->
                async {
                    val value = if (season == firstSeason) first else first?.takeIf { item ->
                        val absolute = plan.numbers[season].orEmpty()
                            .mapNotNull { plan.absolutes[season to it] }
                        absolute.isNotEmpty() && absolute.size == plan.numbers[season]?.size &&
                            absolute.all { n -> item.tmdbRanges.any { r ->
                                n >= r.start && (r.end == null || n <= r.end)
                            } }
                    } ?: if (season in plan.skipped) {
                        ElevateAnimeIdResolver.cachedImdbSeason(plan.imdb, season).also { cached ->
                            MetaTrace.log("SWAP_BASIC_MAPPING_SKIP", "key=$traceKey season=$season cached=${cached != null} reason=SOURCE_UNAVAILABLE")
                        }
                    } else MetaTrace.timed("SWAP_OTHER_MAPPING", "$traceKey:$season") {
                        ElevateAnimeIdResolver.resolveImdbSeason(plan.imdb, season)
                    }
                    season to value
                }
            }.awaitAll().toMap()
        }

    private fun logicalEpisodes(base: List<ResultEpisode>): List<ResultEpisode> =
        base.sortedWith(compareBy<ResultEpisode> { it.seasonIndex ?: it.season ?: 0 }
            .thenBy { it.episode }).distinctBy { Triple(it.seasonIndex, it.season, it.episode) }

    private fun nativeSeasonNumbers(base: List<ResultEpisode>): Map<Int, List<Int>> =
        base.mapNotNull { ep ->
            val season = ep.seasonIndex?.takeIf { it in 0..99 && it == ep.season }
                ?: return@mapNotNull null
            ep.episode.takeIf { it > 0 }?.let { season to it }
        }.groupBy({ it.first }, { it.second })

    private fun fillAbsoluteNumbers(numbersBySeason: Map<Int, List<Int>>,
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

    private fun unavailableSeasons(seasons: List<Int>, numbers: Map<Int, List<Int>>,
        skipped: Set<Pair<Int, Int>>): Set<Int> = seasons.filter { season ->
        val episodes = numbers[season].orEmpty()
        episodes.isNotEmpty() && episodes.all { (season to it) in skipped }
    }.toSet()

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
            if (response.url != page.url || response.type !in setOf(TvType.Anime, TvType.OVA)) return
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
            if (regular.isEmpty()) return
            val skipped = unavailableSeasons(seasons, numbers, sourceFallbackSkips(page.syncData))
            if (regular.all { it in skipped }) return
            val absolutes = mutableMapOf<Pair<Int, Int>, Int>()
            fillAbsoluteNumbers(numbers, absolutes)
            val plan = SeasonMappingPlan(imdb, regular, numbers, absolutes.toMap(), skipped)
            seasonPrefetch = plan to scope.async(Dispatchers.IO) {
                MetaTrace.timed("SWAP_SEASON_PREFETCH", page.url.hashCode().toString()) {
                    initialMappings(plan, page.url.hashCode())
                }
            }
        }
        private val relationChips = mutableListOf<Chip>()
        private var linksWatching = false
        private val linksLayoutListener = ViewTreeObserver.OnGlobalLayoutListener { bindLinks() }

        private fun clearLinks() {
            if (linksWatching) {
                fragment.view?.viewTreeObserver?.takeIf { it.isAlive }
                    ?.removeOnGlobalLayoutListener(linksLayoutListener)
                linksWatching = false
            }
            relationChips.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
            relationChips.clear()
        }

        private fun activateLinks() {
            if (metadata?.source != "AIO" || metadata?.links.isNullOrEmpty()) return
            fragment.view?.viewTreeObserver?.addOnGlobalLayoutListener(linksLayoutListener)
            linksWatching = true
            fragment.view?.post { bindLinks() }
        }

        private fun followLink(link: AddonLink) {
            val uri = Uri.parse(link.url)
            val parts = uri.pathSegments
            if (uri.scheme != "stremio" || !uri.host.isNullOrEmpty() ||
                parts.size != 3 || parts[0] != "detail" ||
                parts[1] !in setOf("movie", "series")) return

            // Confirm the provider can load the target rather than guessing from its class.
            fragment.viewLifecycleOwner.lifecycleScope.launch {
                val provider = model.currentRepo?.api
                val pageUrl = original?.url.orEmpty()
                val base = pageUrl.substringBefore("/meta/", "").trimEnd('/')
                val linkedId = parts[2]
                val source = linkedId.substringBefore(':')
                val animeId = linkedId.substringAfter(':', "").toLongOrNull()
                    ?.takeIf { it > 0L }
                val canProbe = provider != null && pageUrl.contains("/meta/") &&
                    base.isNotEmpty() && source in setOf("kitsu", "mal", "anilist") &&
                    animeId != null
                val verified = if (canProbe && provider != null) withContext(Dispatchers.IO) {
                    withTimeoutOrNull(9_000L) {
                        suspend fun tryId(id: String): String? {
                            val url = "${base}/meta/${parts[1]}/${Uri.encode(id)}.json"
                            val loaded = try { provider.load(url) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { null }
                            return url.takeIf { loaded != null }
                        }
                        tryId(linkedId) ?: ElevateAnimeIdResolver.resolve(source, animeId.toString())
                            ?.let { mapped ->
                                listOfNotNull(mapped.imdb, mapped.tmdb?.let { "tmdb:$it" })
                                    .firstNotNullOfOrNull { tryId(it) }
                            }
                    }
                } else null
                if (!fragment.isAdded) return@launch
                if (verified != null && provider != null) {
                    fragment.activity?.loadResult(verified, provider.name, link.name)
                    return@launch
                }

                // Actor-information fallback: unsupported routes open native global search.
                val activity = fragment.activity ?: return@launch
                val searchId = activity.resources.getIdentifier(
                    "navigation_search", "id", activity.packageName)
                if (searchId == 0) return@launch
                val enter = activity.resources.getIdentifier("enter_anim", "anim", activity.packageName)
                val exit = activity.resources.getIdentifier("exit_anim", "anim", activity.packageName)
                activity.navigate(searchId, Bundle().apply {
                    putString("search_query", link.name)
                    putBoolean("global_detail_search", true)
                }, NavOptions.Builder().setEnterAnim(enter).setExitAnim(exit)
                    .setPopEnterAnim(enter).setPopExitAnim(exit).build())
            }
        }

        private fun bindLinks() {
            val links = metadata?.takeIf { it.source == "AIO" }?.links.orEmpty()
            val group = fragment.view?.findViewById<ChipGroup>(R.id.result_tag) ?: return
            if (links.isEmpty()) return
            // Keep the host's existing genre chips and click handlers untouched.
            val shortcuts = links.take(12)
            if (relationChips.size != shortcuts.size ||
                relationChips.any { it.parent !== group }) {
                relationChips.forEach { (it.parent as? android.view.ViewGroup)?.removeView(it) }
                relationChips.clear()
                for (link in shortcuts) {
                    val chip = Chip(group.context).apply {
                        text = "${link.category.replaceFirstChar { it.uppercase() }} · ${link.name}"
                        isCheckable = false
                        isFocusable = true
                        setOnClickListener { followLink(link) }
                    }
                    group.addView(chip)
                    relationChips.add(chip)
                }
            }
        }

        private fun publishSwap(page: ResultData) {
            if (page.contentRatingText != null) {
                fragment.view?.findViewById<android.widget.TextView>(R.id.result_meta_content_rating)
                    ?.takeIf { it.minWidth == 0 && it.maxWidth == 0 }
                    ?.maxWidth = Int.MAX_VALUE
            }
            nativePage(model, page)
        }

        private var serial = 0
        private val observer = Observer<Resource<ResultData>?> { state ->
            when (state) {
                is Resource.Loading -> if (state !== pendingPage) {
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
                    clearLinks()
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
                            val movie = nativeResponse?.type in setOf(TvType.Movie, TvType.AnimeMovie)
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
            if (list === suppressedTrailers) return@Observer
            nativeTrailerBackup = list
            if (metadata != null && swapped != null) suppressNativeTrailers()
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
                        traceEpisodeIndices("REBUILT", list)
                        swappedEpisodes = list
                        return@Observer
                    }
                    traceEpisodeIndices("ORIGINAL", list)
                    originalEpisodes = if (hostEpisodeOriginals.isEmpty()) list
                    else list.map { episode ->
                        hostEpisodeOriginals[episode.id to episode.data]?.let {
                            episode.withPresentation(it)
                        } ?: episode
                    }
                    if ((pendingPage != null || metadata != null) &&
                        resolvedHostResult == null) {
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

        private fun traceEpisodeIndices(stage: String, items: List<ResultEpisode>) {
            val pageKey = original?.url?.hashCode()
            items.forEachIndexed { index, episode ->
                if ((episode.seasonIndex ?: -1) >= 21)
                    Log.i("StremioSourceTrace",
                        "phase=ELEVATE_EPISODE_INDEX stage=$stage page=$pageKey" +
                        " index=$index season=${episode.season} seasonIndex=${episode.seasonIndex}" +
                        " episode=${episode.episode}")
            }
        }

        private fun ResultEpisode.withPresentation(source: ResultEpisode): ResultEpisode =
            copy(name = source.name, description = source.description, poster = source.poster,
                score = source.score, airDate = source.airDate, runTime = source.runTime)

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
            }.onFailure { Log.w("ElevateMetaTiming", "Host episode presentation update failed", it) }
        }

        private fun allHostEpisodes(visible: List<ResultEpisode>): List<ResultEpisode> {
            if (visible.isEmpty()) return visible
            val response = responseField?.get(model) as? LoadResponse ?: return visible
            if (response.url != original?.url) return visible
            @Suppress("UNCHECKED_CAST")
            val indexed = runCatching {
                hostEpisodesField?.get(model) as? Map<Any, List<ResultEpisode>>
            }.getOrNull() ?: return visible
            val all = indexed.values.flatten()
            val keys = all.mapTo(HashSet()) { it.id to it.data }
            // Ignore an index left over from a previous response.
            if (all.isEmpty() || visible.any { (it.id to it.data) !in keys }) return visible
            return if (hostEpisodeResponse !== response || hostEpisodeOriginals.isEmpty()) all
            else all.map { episode ->
                hostEpisodeOriginals[episode.id to episode.data]?.let {
                    episode.withPresentation(it)
                } ?: episode
            }
        }

        private fun publishHostEpisodes(items: Map<Pair<Int, String>, ResultEpisode>) {
            MetaTrace.timed("SWAP_HOST_INDEX_UPDATE", original?.url?.hashCode().toString()) { applyHostEpisodePresentation(items) }
            // Preserve the host's current page, season, sort order and watch state.
            val visible = originalEpisodes.orEmpty().map { episode ->
                items[episode.id to episode.data]?.let { episode.withPresentation(it) } ?: episode
            }
            swappedEpisodes = visible
            traceEpisodeIndices("SWAPPED", visible)
            nativeEpisodes(visible)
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

        private fun suppressNativeTrailers() {
            if (model.trailers.value !== suppressedTrailers)
                nativeTrailers(suppressedTrailers)
        }

        private fun restoreNativeTrailers() {
            val backup = nativeTrailerBackup
            if (model.trailers.value === suppressedTrailers && backup != null)
                nativeTrailers(backup)
        }

        fun start() {
            model.page.observe(fragment.viewLifecycleOwner, observer)
            model.episodes.observe(fragment.viewLifecycleOwner, episodeObserver)
            model.trailers.observe(fragment.viewLifecycleOwner, trailerObserver)
        }

        private fun update(page: ResultData) {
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
            clearLinks()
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
            if (!featureOn || policy == "false") {
                if (provider == "AIO") Log.i("ElevateAioTrace",
                    "phase=SKIP key=${page.url.hashCode()} reason=${if (!featureOn) "DISABLED" else "POLICY"}")
                if (previous != null &&
                    (model.page.value as? Resource.Success<ResultData>)?.value === previous)
                    nativePage(model, page)
                if (previous != null) originalEpisodes?.let { nativeEpisodes(it) }
                return
            }
            val manifest = prefs.getString(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "").orEmpty()
            if (provider == "AIO" && manifest.isBlank()) {
                Log.i("ElevateAioTrace",
                    "phase=SKIP key=${page.url.hashCode()} reason=NO_MANIFEST_SETTING")
                if (previous != null &&
                    (model.page.value as? Resource.Success<ResultData>)?.value === previous)
                    nativePage(model, page)
                if (previous != null) originalEpisodes?.let { nativeEpisodes(it) }
                return
            }
            nativePageLoading(page)
            val swapStarted = SystemClock.elapsedRealtime()
            val traceKey = page.url.hashCode()
            Log.i("ElevateMetaTiming",
                "phase=SWAP_START key=$traceKey provider=$provider")
            if (provider == "AIO") Log.i("ElevateAioTrace",
                "phase=START key=$traceKey provider=${model.currentRepo?.api?.name}" +
                    " responseType=${nativeResponse?.type}" +
                    " responseClass=${nativeResponse?.javaClass?.simpleName}" +
                    " policy=$policy")
            job = scope.launch {
                val currentResponse = runCatching { responseField?.get(model) as? LoadResponse }.getOrNull()
                val response = currentResponse?.takeIf { it.url == page.url }
                val ids = ElevateMediaIdentity.collect(
                    response, extraSync = page.syncData, urls = listOf(page.url))
                val movie = response?.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
                    runCatching { JSONObject(page.url).optString("type") == "movie" }.getOrDefault(false)
                val locale = tmdbAppLocale(fragment.requireContext())
                val preserveCrew = response?.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
                    ids.animeIds
                if (provider == "TMDB" && !movie && response?.type in setOf(TvType.Anime, TvType.OVA)) {
                    directAnimeLookup(ids)?.let { key ->
                        directPrefetch = key to scope.async(Dispatchers.IO) {
                            MetaTrace.timed("SWAP_DIRECT_PREFETCH", "$traceKey:${key.first}:${key.second}") {
                                ElevateAnimeIdResolver.resolve(key.first, key.second)
                            }
                        }
                    }
                    maybePrefetchSeasons()
                }
                // For native episode presentation, the first verified IMDb season
                // mapping is independent of work-level metadata. The resolver's
                // existing flight/cache joins the later episode mapping request.
                val unavailable = if (provider == "TMDB") sourceFallbackSkips(page.syncData) else emptySet()
                val firstNativeSeason = (response as? TvSeriesLoadResponse)?.episodes
                    ?.mapNotNull { ep -> ep.season?.takeIf { it > 0 && (ep.episode ?: 0) > 0 &&
                        (it to (ep.episode ?: 0)) !in unavailable } }

                    ?.minOrNull()
                if (seasonPrefetch == null && !movie && (provider == "TMDB" || policy != "true") &&
                    firstNativeSeason != null && ids.imdb != null &&
                    ElevateMediaIdentity.anime(response, originalEpisodes?.firstOrNull(), ids) &&
                    !ElevateMediaIdentity.confirmedNonAnimation(response, page.syncData,
                        ids.tmdb, ids.imdb, movie, locale)) {
                    val imdb = ids.imdb
                    launch(Dispatchers.IO) {
                        try {
                            MetaTrace.timed("SWAP_FIRST_SEASON_PREFETCH", "$traceKey:$firstNativeSeason") {
                                ElevateAnimeIdResolver.resolveImdbSeason(imdb, firstNativeSeason)
                            }
                        } catch (e: CancellationException) { throw e }
                          catch (_: Exception) { }
                    }
                }
                if (provider == "AIO") Log.i("ElevateAioTrace",
                    "phase=IDS key=$traceKey responseMatched=${response != null}" +
                        " ignoreNative=${ElevateMediaIdentity.ignoreNativeAnimeIds(response)}" +
                        " original=${ids.original} imdb=${ids.imdb} tmdb=${ids.tmdb}" +
                        " mal=${ids.mal} anilist=${ids.anilist} kitsu=${ids.kitsu}" +
                        " simkl=${ids.simkl} movie=$movie locale=$locale")
                var aioPlot = false
                var tmdbPlot = false
                val resolved = try {
                    withContext(Dispatchers.IO) {
                        val aioIds = if (provider == "AIO" &&
                            ids.original == null && ids.imdb == null && ids.tmdb == null &&
                            !ids.animeIds && ids.simkl != null)
                            ElevateMediaIdentity.enrichSimkl(ids, movie) else ids
                        if (provider == "AIO" && aioIds != ids) Log.i("ElevateAioTrace",
                            "phase=ENRICH key=$traceKey original=${aioIds.original}" +
                                " imdb=${aioIds.imdb} tmdb=${aioIds.tmdb}" +
                                " mal=${aioIds.mal} anilist=${aioIds.anilist}" +
                                " kitsu=${aioIds.kitsu}")
                        val aioTask = if (provider == "AIO") async {
                            val raw = MetaTrace.timed("SWAP_AIO_LOAD", traceKey.toString()) { Addon.load(
                                manifest, movie, aioIds, page.url, locale, policy == "true", traceKey) }
                            raw to MetaTrace.timed("SWAP_AIO_PARSE", traceKey.toString()) {
                                raw?.let { metadataFromAddon(it, includeActors, locale, preserveCrew) }
                            }
                        } else null
                        val idStarted = SystemClock.elapsedRealtime()
                        MetaTrace.log("SWAP_ID_INPUT", "key=$traceKey tmdb=${aioIds.tmdb} imdb=${aioIds.imdb} mal=${aioIds.mal} anilist=${aioIds.anilist} kitsu=${aioIds.kitsu} simkl=${aioIds.simkl}")
                        val hint = page.syncData["metadata_tmdb_id"]?.takeIf {
                            it.toLongOrNull()?.let { number -> number > 0 } == true &&
                                page.syncData["metadata_tmdb_type"] == (if (movie) "movie" else "tv")
                        }
                        val id = aioIds.tmdb ?: hint ?: tmdbId(aioIds, movie)
                        if (hint != null && aioIds.tmdb == null)
                            MetaTrace.log("SWAP_ID_HINT", "key=$traceKey id=$hint")
                        Log.i("ElevateMetaTiming",
                            "phase=ID_RESOLVE key=$traceKey id=${id ?: "NONE"} elapsedMs=${SystemClock.elapsedRealtime() - idStarted}")
                        val detailStarted = SystemClock.elapsedRealtime()
                        val tmdbTask = async {
                            MetaTrace.timed("SWAP_TMDB_RAW", traceKey.toString()) {
                                id?.let { ElevateTmdbMetadata.details(it, movie, locale,
                                    includeCredits = includeActors,
                                    requireCreators = includeActors && !movie && !preserveCrew) }
                            }
                        }
                        val aioResult = aioTask?.await()
                        val aioRaw = aioResult?.first
                        val aio = aioResult?.second
                        if (provider == "AIO") Log.i("ElevateAioTrace",
                            "phase=PARSE key=$traceKey response=${aioRaw != null}" +
                                " parsed=${aio != null} plotChars=${aio?.overview?.length ?: 0}" +
                                " title=${!aio?.title.isNullOrBlank()}" +
                                " poster=${!aio?.poster.isNullOrBlank()}" +
                                " logo=${!aio?.logo.isNullOrBlank()}" +
                                " videos=${aio?.videos?.size ?: 0}" +
                                " episodePairs=${aio?.episodes?.size ?: 0}")
                        val tmdb = id?.let { key ->
                            tmdbTask.await()?.let { json ->
                                MetaTrace.timed("SWAP_TMDB_PARSE", traceKey.toString()) {
                                    metadataFromTmdb(json, key, movie, locale,
                                        addonLogoPreferred = provider == "AIO" && !aio?.logo.isNullOrBlank())
                                }.let { details ->
                                    if (details == null || !includeActors) details else {
                                        val (actors, people) = tmdbActors(
                                            MetaTrace.timed("SWAP_CREDITS", traceKey.toString()) {
                                                ElevateTmdbMetadata.credits(key, movie, locale)
                                            }, json.optJSONArray("created_by"), movie, preserveCrew, locale)
                                        details.copy(actors = actors, people = people)
                                    }
                                }
                            }
                        }
                        Log.i("ElevateMetaTiming",
                            "phase=TMDB_DETAIL key=$traceKey id=${id ?: "NONE"} elapsedMs=${SystemClock.elapsedRealtime() - detailStarted} success=${tmdb != null}")
                        aioPlot = !aio?.overview.isNullOrBlank()
                        tmdbPlot = !tmdb?.overview.isNullOrBlank()
                        if (provider == "AIO") Log.i("ElevateAioTrace",
                            "phase=MERGE key=$traceKey aio=${aio != null}" +
                                " tmdb=${tmdb != null} aioPlotChars=${aio?.overview?.length ?: 0}" +
                                " tmdbPlotChars=${tmdb?.overview?.length ?: 0}" +
                                " plotSource=${if (aioPlot) "AIO" else if (tmdbPlot) "TMDB" else "EMPTY"}")
                        (if (provider == "AIO") aio?.withFallback(tmdb)?.let { merged ->
                            if (includeActors && !preserveCrew) representativeAddonActors(merged, tmdb, movie)
                            else merged
                        } else tmdb)?.let { value ->
                            if (includeActors && !preserveCrew) presentActors(value, locale) else value
                        } to id
                    }
                } catch (cancelled: CancellationException) {
                    Log.i("ElevateMetaTiming",
                        "phase=SWAP_CANCEL key=$traceKey elapsedMs=${SystemClock.elapsedRealtime() - swapStarted}")
                    throw cancelled
                } catch (error: Exception) {
                    Log.i("ElevateMetaTiming",
                        "phase=SWAP_ERROR key=$traceKey error=${error.javaClass.simpleName}")
                    null to null
                }
                Log.i("ElevateMetaTiming",
                    "phase=SWAP_RESOLVED key=$traceKey elapsedMs=${SystemClock.elapsedRealtime() - swapStarted} success=${resolved.first != null}")
                val current = resolved.first
                if (current == null) {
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
                    if (generationMatches && originalMatches) resetMappingPrefetch()
                    if (provider == "AIO") Log.i("ElevateAioTrace",
                        "phase=PUBLISH_SKIP key=$traceKey generation=$generationMatches" +
                            " original=$originalMatches fragment=$fragmentReady" +
                            " feature=$featureStillOn provider=$providerMatches" +
                            " manifest=$manifestMatches")
                    return@launch
                }
                metadata = current
                detailId = resolved.second
                detailLocale = locale
                swapped = MetaTrace.timed("SWAP_BUILD_PAGE", traceKey.toString()) { current.toPage(page, movie, includeActors) }
                pendingPage = null
                MetaTrace.timed("SWAP_PUBLISH_PAGE", traceKey.toString()) { swapped?.let(::publishSwap) }
                if (provider == "AIO") Log.i("ElevateAioTrace",
                    "phase=PAGE key=$traceKey source=${current.source}" +
                        " plotChars=${current.overview?.length ?: 0}" +
                        " pagePlot=${swapped?.plotText != null}" +
                        " originalPlot=${page.plotText != null}" +
                        " poster=${!current.poster.isNullOrBlank()}" +
                        " videos=${current.videos.size}")
                activateLinks()
                suppressNativeTrailers()
                val publishedPlotSource = when {
                    current.overview.isNullOrBlank() -> "NATIVE_FALLBACK"
                    provider == "AIO" && aioPlot -> "AIO"
                    tmdbPlot -> "TMDB"
                    else -> "UNKNOWN"
                }
                Log.i("ElevateMetaTiming",
                    "phase=SWAP_PUBLISHED key=$traceKey elapsedMs=${SystemClock.elapsedRealtime() - swapStarted}" +
                        " aioPlot=$aioPlot tmdbPlot=$tmdbPlot publishedPlotSource=$publishedPlotSource")
                updateEpisodes()
            }
        }

        /** Match original text only by unique, explicit episode identity, never display numbering. */
        private fun originalEpisodeText(response: TvSeriesLoadResponse, videos: List<AioVideo>):
            Map<Int, Episode> {
            val episodeId = Regex("(?:tt[0-9]+:[0-9]+:[1-9][0-9]*|(?:mal|anilist|kitsu):[0-9]+:(?:[0-9]+:)?[1-9][0-9]*|tmdb:[0-9]+:[0-9]+:[1-9][0-9]*)")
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
            tmdb: Map<Pair<Int, Int>, EpisodeMeta>
        ): TvSeriesLoadResponse {
            val path = response.url.substringBefore('?').substringAfter("/meta/", "")
            val type = path.substringBefore('/')
            val originalId = Uri.decode(path.substringAfterLast('/').removeSuffix(".json"))
            val addonUrl = response.url.substringBefore("/meta/", "")
            val specialSeason = if (source.videos.any { it.season == 0 })
                (source.videos.mapNotNull { it.season?.takeIf { n -> n > 0 } }
                    .maxOrNull() ?: 0) + 1 else null
            val needsOriginalText = source.videos.any { video ->
                val key = video.season?.let { season -> video.number?.let { season to it } }
                val info = video.meta.withFallback(key?.let(tmdb::get))
                info.realName.isNullOrBlank() || info.description.isNullOrBlank()
            }
            val originalText = if (needsOriginalText) originalEpisodeText(response, source.videos)
                else emptyMap()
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
                val info = video.meta.withFallback(key?.let(tmdb::get))
                val fallback = originalText[index]
                val originalName = fallback?.name?.takeIf(String::isNotBlank)
                val name = info.realName
                    ?: originalName?.takeUnless {
                        TmdbEpisodeName.isDefault(it, fallback?.episode ?: -1)
                    }
                    ?: info.name ?: originalName
                val description = info.description?.takeIf(String::isNotBlank)
                    ?: fallback?.description?.takeIf(String::isNotBlank)
                info.name?.let { payload.put("embeddedStreamTitle", it) }
                @Suppress("DEPRECATION_ERROR")
                val episode = Episode(payload.toString())
                episode.season = season
                episode.episode = number
                episode.name = name ?: "Episode $number"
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
        private suspend fun verifiedAddonEpisodes(
            base: List<ResultEpisode>, source: Metadata,
            mappings: Map<Int, ElevateAnimeIdResolver.Mapping?>,
            imdb: String?, anime: Boolean, specialSeason: Int?, traceKey: Int?
        ): Map<Pair<Int, Int>, EpisodeMeta> {
            val videos = source.videos.withIndex().filter { (_, video) ->
                (video.season ?: -1) >= 0 && (video.number ?: 0) > 0 &&
                    (video.season != 0 || video.explicitSeason)
            }
            if (videos.isEmpty()) {
                Log.i("ElevateAioTrace",
                    "phase=EP_MATCH key=$traceKey reason=NO_VALID_VIDEO total=${source.videos.size}")
                return emptyMap()
            }
            val byPair = videos.groupBy { it.value.season!! to it.value.number!! }
            val byImdb = videos.filter {
                it.value.imdbSeason != null && it.value.imdbEpisode != null
            }.groupBy { it.value.imdbSeason!! to it.value.imdbEpisode!! }
            val byAbsolute = videos.filter {
                it.value.absoluteEpisode != null
            }.groupBy { it.value.absoluteEpisode!! }
            val dateParser = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                isLenient = false
                timeZone = TimeZone.getTimeZone("UTC")
            }
            fun day(raw: String?): Long? = raw?.take(10)?.let {
                runCatching { dateParser.parse(it)?.time?.div(86_400_000L) }.getOrNull()
            }
            val dates = videos.associate { it.index to day(it.value.meta.date) }
            val byDay = videos.filter { dates[it.index] != null }
                .groupBy { dates[it.index]!! }
            val nativeDate = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
            val kitsuAbsolute = if (anime && imdb != null && byAbsolute.isNotEmpty())
                ElevateAnimeIdResolver.kitsuImdbAbsolutes(imdb) else emptyMap()
            val used = mutableSetOf<Int>()
            val mappedEpisodes = LinkedHashMap<Pair<Int, Int>, EpisodeMeta>()
            val lastBySeason = mutableMapOf<Pair<String, Int>, Int>()
            val imdbIdPattern = Regex("tt[0-9]+")
            var misses = 0
            val routes = mutableMapOf<String, Int>()
            val failed = ArrayList<String>(6)
            for (episode in base) {
                val season = episode.seasonIndex?.takeIf {
                    it == episode.season && it in 0..99 && episode.episode > 0
                } ?: continue
                val key = season to episode.episode
                val special = season == specialSeason
                val day = episode.airDate?.let {
                    day(nativeDate.format(java.util.Date(it)))
                }
                val raw = if (byImdb.isNotEmpty()) runCatching {
                    JSONObject(episode.data)
                }.getOrNull() else null
                val explicitSeason = raw?.let { json ->
                    json.optInt("imdbSeason").takeIf {
                        json.has("imdbSeason") && !json.isNull("imdbSeason") && it >= 0
                    }
                }
                val rawId = raw?.optString("id").orEmpty().substringBefore(':')
                val originalImdbSeason = explicitSeason
                    ?: season.takeIf { rawId.matches(imdbIdPattern) }
                val originalImdbEpisode = raw?.optInt("imdbEpisode")?.takeIf { it > 0 }
                    ?: episode.episode
                val imdbPair = originalImdbSeason?.let { it to originalImdbEpisode }
                fun eligible(candidate: IndexedValue<AioVideo>): Boolean {
                    if (candidate.index in used || (candidate.value.season == 0) != special)
                        return false
                    if (imdbPair != null && candidate.value.imdbSeason != null &&
                        candidate.value.imdbEpisode != null &&
                        (candidate.value.imdbSeason to candidate.value.imdbEpisode) != imdbPair)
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
                val absolute = kitsuAbsolute[key]
                val range = absolute?.let { n -> mapping?.tmdbRanges?.singleOrNull {
                    n >= it.start && (it.end == null || n <= it.end)
                } }
                val target = range?.let { it.season to absolute!! }
                    ?: mapping?.tmdbSeason?.let { it to (fromEpisode + episode.episode - 1) }

                val exact = imdbPair?.let { unique(byImdb[it].orEmpty()) }
                val mapped = target?.let { unique(byPair[it].orEmpty()) }
                val kitsu = absolute?.let { unique(byAbsolute[it].orEmpty()) }
                val direct = unique(byPair[key].orEmpty(), requireDate = anime)
                val airDate = day?.let { d -> unique((-1L..1L).flatMap {
                    byDay[d + it].orEmpty()
                }, requireDate = true) }
                val selected = exact ?: mapped ?: kitsu ?: direct ?: airDate
                if (selected != null) {
                    val route = when (selected) {
                        exact -> "IMDB"
                        mapped -> "AIOSTREAMS"
                        kitsu -> "KITSU"
                        direct -> "SAME_NUMBER_DATE"
                        else -> "AIRDATE"
                    }
                    routes[route] = (routes[route] ?: 0) + 1
                    used += selected.index
                    mappedEpisodes[key] = selected.value.meta
                    if (offsetKey != null && target ==
                        (selected.value.season to selected.value.number))
                        lastBySeason[offsetKey] = maxOf(
                            lastBySeason[offsetKey] ?: 0, selected.value.number!!
                        )
                } else {
                    misses++
                    if (failed.size < 6) failed +=
                        "S$season:E${episode.episode}(nativeDate=${day != null}," +
                            "same=${byPair[key]?.size ?: 0}," +
                            "dated=${byPair[key].orEmpty().count { dates[it.index] != null }}," +
                            "imdb=${imdbPair != null},mapping=${target != null}," +
                            "kitsu=${absolute != null})"
                }
            }
            Log.i("ElevateAioTrace",
                "phase=EP_MATCH key=$traceKey native=${base.size} aio=${source.videos.size}" +
                    " eligible=${videos.size} matched=${mappedEpisodes.size}" +
                    " missed=$misses routes=$routes failed=${failed.joinToString(";")}")
            return mappedEpisodes
        }

        private fun updateEpisodes() {
            val source = metadata ?: return
            val baseRef = originalEpisodes
            val completeAio = source.source == "AIO" && source.videos.isNotEmpty() &&
                original?.syncData?.get("metadata_swap_allowed") == "true"
            if (source.source == "AIO" && source.videos.isEmpty()) {
                Log.i("ElevateAioTrace",
                    "phase=EP_SKIP key=${original?.url?.hashCode()} reason=NO_AIO_VIDEOS")
                originalEpisodes?.let { nativeEpisodes(it) }
                return
            }
            if (!completeAio && baseRef == null) {
                if (source.source == "AIO") Log.i("ElevateAioTrace",
                    "phase=EP_SKIP key=${original?.url?.hashCode()} reason=NO_NATIVE_EPISODES")
                return
            }
            val base = if (completeAio) baseRef.orEmpty() else allHostEpisodes(baseRef.orEmpty())
            if (!completeAio) {
                val cached = resolvedHostResult
                if (resolvedHostBase == base && cached != null) {
                    MetaTrace.log("SWAP_EP_REUSE", "key=${original?.url?.hashCode()} state=READY count=${cached.size}")
                    publishHostEpisodes(cached)
                    return
                }
                if (pendingHostBase == base && episodeJob?.isActive == true) {
                    MetaTrace.log("SWAP_EP_REUSE", "key=${original?.url?.hashCode()} state=INFLIGHT")
                    return
                }
                resolvedHostBase = null
                resolvedHostResult = null
                pendingHostBase = base
            }
            val generation = serial
            episodeJob?.cancel()
            episodeJob = scope.launch {
                val episodeStarted = SystemClock.elapsedRealtime()
                val traceKey = original?.url?.hashCode()
                // Pure sorting/deduplication, with the original stable selection order.
                val mappingBase = if (completeAio) base else withContext(Dispatchers.Default) {
                    logicalEpisodes(base)
                }
                if (generation != serial || metadata !== source) return@launch
                MetaTrace.log("SWAP_EP_JOB", "key=$traceKey event=START generation=$generation count=${base.size}")
                val ids = ElevateMediaIdentity.collect(nativeResponse,
                    extraSync = original?.syncData, urls = listOfNotNull(original?.url))
                val nativeAnime = nativeResponse?.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
                val confirmedNonAnimation = !nativeAnime && (source.tmdbNonAnimation ||
                    (!source.tmdbAnimation && ElevateMediaIdentity.confirmedNonAnimation(nativeResponse,
                        original?.syncData, ids.tmdb, ids.imdb, false,
                        fragment.context?.let(::tmdbAppLocale).orEmpty())))
                val anime = !confirmedNonAnimation && (ElevateMediaIdentity.anime(nativeResponse, base.firstOrNull(), ids) ||
                    (source.originalLanguage.equals("ja", true) && source.tmdbAnimation))
                if (source.source == "AIO") Log.i("ElevateAioTrace",
                    "phase=EP_INPUT key=$traceKey mode=${if (completeAio) "FULL" else "GENERAL"}" +
                        " native=${base.size} videos=${source.videos.size}" +
                        " anime=$anime nativeDated=${base.count { it.airDate != null }}" +
                        " aioDated=${source.videos.count { !it.meta.date.isNullOrBlank() }}" +
                        " nativeSeasons=${base.mapNotNull { it.seasonIndex }.distinct().take(8)}" +
                        " aioSeasons=${source.videos.mapNotNull { it.season }.distinct().take(8)}")
                val animeLookup = if (anime) directAnimeLookup(ids) else null
                val directMapping = animeLookup?.let { key ->
                    val prefetched = directPrefetch?.takeIf { it.first == key }?.second
                    if (prefetched != null) {
                        MetaTrace.timed("SWAP_DIRECT_PREFETCH_WAIT", "$traceKey:${key.first}:${key.second}") {
                            prefetched.await()
                        }
                    } else MetaTrace.timed("SWAP_DIRECT_MAPPING", "$traceKey:${key.first}:${key.second}") {
                        ElevateAnimeIdResolver.resolve(key.first, key.second)
                    }
                }
                val aioBySeason = if (completeAio)
                    source.videos.groupBy { it.season ?: 0 } else emptyMap()
                val seasons = if (completeAio) aioBySeason.keys.toList()
                else mappingBase.mapNotNull { episode ->
                    episode.seasonIndex?.takeIf {
                        it == episode.season && it in 0..99 && episode.episode > 0
                    }
                }.distinct()
                val mappedImdb = if (source.source == "TMDB") directMapping?.takeIf {
                    it.tmdb == null || it.tmdb == detailId
                }?.imdb else null
                val imdb = if (anime) (ids.imdb ?: mappedImdb
                    ?: detailId?.takeIf { source.source == "TMDB" }
                        ?.let { MetaTrace.timed("SWAP_EP_IMDB_RESOLVE", "$traceKey:$it") { ElevateIdResolver.imdbForTmdb(it, false) } })
                    ?.takeIf { it.matches(Regex("tt[0-9]+")) } else null
                // StremioC already exposes Season S as its sole named season.
                val specialSeason = if (completeAio || 0 in seasons) 0 else
                    (nativeResponse as? TvSeriesLoadResponse)?.seasonNames
                        ?.singleOrNull()?.season?.takeIf {
                            original?.syncData?.get("metadata_swap_allowed") == "true"
                        }
                val numbersBySeason = if (completeAio)
                    source.videos.mapNotNull { v ->
                        val season = v.season?.takeIf { it >= 0 } ?: return@mapNotNull null
                        val number = v.number?.takeIf { it > 0 } ?: return@mapNotNull null
                        season to number
                    }.groupBy({ it.first }, { it.second })
                else nativeSeasonNumbers(mappingBase)
                val absoluteByEpisode = mutableMapOf<Pair<Int, Int>, Int>()
                if (completeAio) source.videos.forEach { video ->
                    val season = video.season
                    val number = video.number
                    val absolute = video.absoluteEpisode
                    if (season != null && number != null && absolute != null && absolute > 0)
                        absoluteByEpisode[season to number] = absolute
                }
                fillAbsoluteNumbers(numbersBySeason, absoluteByEpisode)
                val skipFallback = if (!completeAio && anime && source.source == "TMDB")
                    sourceFallbackSkips(original?.syncData) else emptySet()
                val skipSeasons = unavailableSeasons(seasons, numbersBySeason, skipFallback)
                if (skipFallback.isNotEmpty()) MetaTrace.log("SWAP_FALLBACK_SKIP",
                    "key=$traceKey episodes=${skipFallback.size} seasons=$skipSeasons")
                val mappingStarted = SystemClock.elapsedRealtime()
                val activeSeasonRequests = java.util.concurrent.atomic.AtomicInteger(0)
                // Specials always request the work's exact TMDB season 0, independent of anime mappings.
                // Use the same request filter as the final batch and never query a known empty skipped season.
                val specialTarget = detailId?.takeIf {
                    source.source == "TMDB" && !completeAio && specialSeason != null && specialSeason in seasons &&
                        (if (specialSeason in skipSeasons) source.tmdbSeasons
                         else source.tmdbSeasons.filterValues { count -> count > 0 }).let { known ->
                            known.isEmpty() || (0 in known && (known[0] != 0 || specialSeason !in skipSeasons))
                        }
                }
                val specialPrefetch = specialTarget?.let { id ->
                    val locale = detailLocale
                    async(Dispatchers.IO) {
                        MetaTrace.timed("SWAP_TMDB_SPECIAL_PREFETCH", "$traceKey:$id:0") {
                            seasonRequests.withPermit {
                                activeSeasonRequests.incrementAndGet()
                                try {
                                    withTimeoutOrNull(10_000L) { ElevateTmdbMetadata.season(id, 0, locale) }
                                } finally { activeSeasonRequests.decrementAndGet() }
                            }
                        }
                    }
                }
                val regularSeasons = seasons.filter { it > 0 }
                val initialSeasonMappings = if (imdb != null && regularSeasons.isNotEmpty()) {
                    val plan = SeasonMappingPlan(imdb, regularSeasons, numbersBySeason,
                        absoluteByEpisode.toMap(), skipSeasons)
                    val prefetched = seasonPrefetch?.takeIf { it.first == plan }?.second
                    if (prefetched != null) MetaTrace.timed("SWAP_SEASON_PREFETCH_WAIT", traceKey.toString()) {
                        prefetched.await()
                    } else initialMappings(plan, traceKey)
                } else emptyMap()
                // A paged S1 feed may carry absolute numbers without E1 in the page.
                // Only trust them when AIOStreams identifies the exact range.
                if (source.source == "TMDB" && !completeAio && anime &&
                    seasons.size == 1 && seasons[0] == 1) {
                    val ranges = initialSeasonMappings[1]?.tmdbRanges.orEmpty()
                        .ifEmpty { directMapping?.tmdbRanges.orEmpty() }
                    for (number in numbersBySeason[1].orEmpty()) {
                        if (ranges.singleOrNull { number >= it.start &&
                                (it.end == null || number <= it.end) } != null)
                            absoluteByEpisode.putIfAbsent(1 to number, number)
                    }
                }
                val seasonMappings = if (imdb != null && anime && regularSeasons.isNotEmpty()) {
                    // Keep verified AIO ranges. Retry only seasons without a reliable
                    // season/range claim, with bounded concurrent fallback lookups.
                    val fallbackLimiter = Semaphore(4)
                    regularSeasons.map { season ->
                        async(Dispatchers.IO) {
                            val initial = initialSeasonMappings[season]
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
                                    MetaTrace.timed("SWAP_VERIFY_MAPPING", "$traceKey:$season:$probe") {
                                        fallbackLimiter.withPermit {
                                            ElevateAnimeIdResolver.verifiedEpisode(imdb, season,
                                                probe, feature = "TMDB_SWAP")?.mapping
                                        }
                                    }
                                }
                            }
                            Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=SEASON_MAPPING" +
                                " season=$season status=${if (selected != null) "MATCH" else "UNVERIFIED"}" +
                                " via=${if (rangeVerified) "AIO_RANGE" else if (seasonVerified) "AIO_SEASON" else if (season in skipSeasons) "SOURCE_UNAVAILABLE" else "VERIFIED_FALLBACK"}" +
                                " kitsu=${selected?.kitsu} tmdb=${selected?.tmdb}:" +
                                "${selected?.tmdbSeason} ranges=${selected?.tmdbRanges?.size}")
                            season to selected
                        }
                    }.awaitAll().toMap()
                } else initialSeasonMappings
                Log.i("ElevateMetaTiming",
                    "phase=SEASON_MAPPING key=$traceKey seasons=${seasons.size} mapped=${seasonMappings.values.count { it != null }} elapsedMs=${SystemClock.elapsedRealtime() - mappingStarted}")
                val verifiedAddon = if (!completeAio && source.source == "AIO")
                    verifiedAddonEpisodes(mappingBase, source, seasonMappings, imdb, anime,
                        specialSeason, traceKey)
                else emptyMap()
                if (source.source == "AIO") Log.i("ElevateAioTrace",
                    "phase=EP_VERIFY key=$traceKey full=$completeAio" +
                        " mappedSeasons=${seasonMappings.values.count { it != null }}" +
                        " matched=${verifiedAddon.size}")
                val seasonStarted = SystemClock.elapsedRealtime()
                val tmdbEpisodes = withContext(Dispatchers.IO) {
                    val dateParser = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                        isLenient = false
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    val nativeDate = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
                    val parsedDays = HashMap<String, Long?>()
                    fun dayOf(raw: String?): Long? {
                        val date = raw?.take(10) ?: return null
                        if (parsedDays.containsKey(date)) return parsedDays[date]
                        return runCatching { dateParser.parse(date)?.time?.div(86_400_000L) }
                            .getOrNull().also { parsedDays[date] = it }
                    }
                    fun EpisodeMeta.hasNonText() = poster != null && date != null &&
                        runTime != null && rating != null
                    fun EpisodeMeta.isComplete() = realName != null && description != null && hasNonText()
                    val completeSourceSeasons = if (source.source == "AIO")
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
                    val textOnlySeasons = if (completeAio && !anime && sameAioLocale &&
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
                        val isSpecial = sourceSeason == specialSeason
                        val titleSeason = ids.original?.substringBefore(':') in
                            setOf("kitsu", "mal", "anilist") &&
                            seasons.size == 1 && sourceSeason == 1
                        val direct = directMapping?.takeIf {
                            titleSeason || it.matchesSeason(sourceSeason)
                        }
                        val mapping = direct ?: seasonMappings[sourceSeason]
                        val id = if (isSpecial) detailId else
                            mapping?.tmdb?.takeIf { mapping.tmdbSeason != null ||
                                mapping.tmdbRanges.isNotEmpty() } ?: detailId
                        if (id == null) {
                            if (sourceSeason >= 21) Log.i("MetaEpisodeMap",
                                "phase=TMDB_SEASON_SKIP appSeason=$sourceSeason reason=NO_TMDB_ID")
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
                        val actual = if (!isSpecial && anime && known.isNotEmpty() &&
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
                        targets.filter { known.isEmpty() || (it in known &&
                            (known[it] != 0 || sourceSeason !in skipSeasons)) }.map {
                            Triple(sourceSeason, it, id)
                        }
                    }.distinct()
                    val seasonBatchStarted = MetaTrace.now()
                    MetaTrace.log("SWAP_SEASON_BATCH", "key=$traceKey event=START requests=${requests.size}")
                    val responses = requests.map { (appSeason, targetSeason, id) ->
                        async(Dispatchers.IO) {
                            if (appSeason in completeSourceSeasons)
                                return@async Triple(appSeason, id to targetSeason,
                                    emptyMap<Int, EpisodeMeta>())
                            if (appSeason in textOnlySeasons && id == detailId && appSeason == targetSeason)
                                return@async Triple(appSeason, id to targetSeason,
                                    aioBySeason.getValue(appSeason).associate { it.number!! to it.meta })
                            val queuedAt = SystemClock.elapsedRealtime()
                            var queueMs = -1L
                            var concurrency = 0
                            val response = if (specialPrefetch != null && appSeason == specialSeason &&
                                targetSeason == 0 && id == specialTarget) {
                                queueMs = 0
                                MetaTrace.timed("SWAP_TMDB_SPECIAL_WAIT", "$traceKey:$id:0") { specialPrefetch.await() }
                            } else seasonRequests.withPermit {
                                queueMs = SystemClock.elapsedRealtime() - queuedAt
                                concurrency = activeSeasonRequests.incrementAndGet()
                                try {
                                    withTimeoutOrNull(10_000L) {
                                        ElevateTmdbMetadata.season(id, targetSeason, detailLocale)
                                    }
                                } finally { activeSeasonRequests.decrementAndGet() }
                            }
                            Log.i("ElevateMetaTiming", "phase=SEASON_WAIT id=$id season=$targetSeason sourceSeason=$appSeason queueMs=$queueMs concurrent=$concurrency elapsedMs=${SystemClock.elapsedRealtime() - queuedAt} success=${response != null}")
                            val values = response?.optJSONArray("episodes")
                            if (appSeason >= 21) Log.i("MetaEpisodeMap",
                                "phase=TMDB_SEASON appSeason=$appSeason tmdb=$id:$targetSeason" +
                                " apiEpisodes=${values?.length() ?: -1}" +
                                " reason=${if (response == null) "NO_RESPONSE" else if (values == null) "MISSING_EPISODES" else "OK"}")
                            val byNumber = if (values == null) emptyMap()
                                else (0 until values.length()).mapNotNull { index ->
                                    values.optJSONObject(index)?.let { ep ->
                                        ep.optInt("episode_number").takeIf { it > 0 }
                                            ?.let { it to ep.episodeMeta(true) }
                                    }
                                }.toMap()
                            if (appSeason >= 21) for ((n, fields) in byNumber) Log.i(
                                "MetaEpisodeMap", "phase=TMDB_SOURCE tmdb=S$targetSeason:E$n appSeason=$appSeason" +
                                    " thumb=${!fields.poster.isNullOrBlank()} plot=${!fields.description.isNullOrBlank()}" +
                                    " rating=${fields.rating} airDate=${fields.date}")
                            Triple(appSeason, id to targetSeason, byNumber)
                        }
                    }.awaitAll()
                    MetaTrace.log("SWAP_SEASON_BATCH", "key=$traceKey event=END ms=${MetaTrace.now() - seasonBatchStarted} results=${responses.size}")
                    val nativeByEpisode = buildMap<Triple<Int?, Int?, Int>, ResultEpisode> {
                        for (episode in mappingBase) {
                            putIfAbsent(Triple(episode.seasonIndex, episode.season, episode.episode), episode)
                        }
                    }
                    val aioByEpisode = buildMap<Pair<Int?, Int?>, AioVideo> {
                        for (video in source.videos) putIfAbsent(video.season to video.number, video)
                    }
                    val responsesByTarget = responses.groupBy { it.first to it.second.first }
                    val result = LinkedHashMap<Pair<Int, Int>, EpisodeMeta>()
                    val textGaps = linkedMapOf<Pair<String, Int>, MutableList<EpisodeTextGap>>()
                    fun record(key: Pair<Int, Int>, target: Triple<String, Int, Int>, data: EpisodeMeta) {
                        result[key] = data
                        val addon = if (completeAio) source.episodes[key] else verifiedAddon[key]
                        val title = addon?.realName == null && data.realName == null
                        val plot = addon?.description == null && data.description == null
                        if (title || plot)
                            textGaps.getOrPut(target.first to target.second) { ArrayList() }
                                .add(EpisodeTextGap(key, target.third, title, plot))
                    }
                    val used = mutableSetOf<Triple<String, Int, Int>>()
                    var imdbKitsuLoaded = false
                    var imdbKitsu = emptyMap<Pair<Int, Int>, Int>()
                    val titleKitsu = mutableMapOf<String, Map<Int, Int>>()
                    for (appSeason in seasons.sorted()) {
                        if (appSeason in completeSourceSeasons) {
                            Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=SEASON_RESULT" +
                                " season=$appSeason status=UNCHANGED reason=COMPLETE_SOURCE")
                            continue
                        }
                        val isSpecial = appSeason == specialSeason
                        val mapping = directMapping?.takeIf {
                            seasons.size == 1 && appSeason == 1
                        } ?: seasonMappings[appSeason]
                        val kitsuId = mapping?.kitsu ?: ids.kitsu
                        val targetId = if (isSpecial) detailId else
                            mapping?.tmdb?.takeIf {
                                mapping.tmdbSeason != null || mapping.tmdbRanges.isNotEmpty()
                            } ?: detailId
                        if (targetId == null) {
                            Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=SEASON_RESULT" +
                                " season=$appSeason status=FAILED reason=NO_TMDB_ID")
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
                        val sourceFromEpisode = mapping?.run {
                            when {
                                imdbSeason == appSeason && imdbFromEpisode != null -> imdbFromEpisode
                                tvdbSeason == appSeason && tvdbFromEpisode != null -> tvdbFromEpisode
                                traktSeason == appSeason && traktFromEpisode != null -> traktFromEpisode
                                tmdbSeason == appSeason && tmdbFromEpisode != null -> tmdbFromEpisode
                                else -> this.fromEpisode
                            }
                        } ?: 1
                        if (mappedTmdbSeason != null)
                            Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=OFFSET" +
                                " season=$appSeason tmdb=$targetId:S$mappedTmdbSeason" +
                                " given=${mapping?.tmdbFromEpisode} previousEnd=$priorEnd start=$fromEpisode")
                        val targets = responsesByTarget[appSeason to targetId].orEmpty()
                            .associate { it.second.second to it.third }
                        val targetsByDay by lazy(LazyThreadSafetyMode.NONE) {
                            targets.flatMap { (season, episodes) ->
                                episodes.mapNotNull { (number, value) ->
                                    dayOf(value.date)?.let { it to (season to number) }
                                }
                            }.groupBy({ it.first }, { it.second })
                        }
                        var matches = 0
                        var misses = 0
                        for (number in numbersBySeason[appSeason].orEmpty().distinct().sorted()) {
                            val key = appSeason to number
                            val sourceDate = if (completeAio)
                                aioByEpisode[appSeason to number]?.meta?.date
                            else nativeByEpisode[Triple(appSeason, appSeason, number)]
                                ?.airDate?.let { nativeDate.format(java.util.Date(it)) }
                            val originalDay = dayOf(sourceDate)
                            val absolute = absoluteByEpisode[key]
                            val range = absolute?.let { n ->
                                mapping?.tmdbRanges?.singleOrNull {
                                    n >= it.start && (it.end == null || n <= it.end)
                                }
                            }
                            val aioTarget = if (isSpecial) 0 to number else
                                range?.let { it.season to absolute!! }
                                ?: mapping?.tmdbSeason?.let {
                                    it to (fromEpisode + number - sourceFromEpisode)
                                }
                                ?: if (!anime) appSeason to number else null
                            val aioData = aioTarget?.let { targets[it.first]?.get(it.second) }
                            val dateDiff = originalDay?.let { date ->
                                dayOf(aioData?.date)?.let { kotlin.math.abs(date - it) }
                            }
                            val dateRejected = anime && dateDiff != null && dateDiff >= 30L
                            val aioKey = aioTarget?.takeIf {
                                aioData != null && !dateRejected &&
                                    Triple(targetId, it.first, it.second) !in used
                            }
                            var kitsuAbsolute: Int? = null
                            var kitsuKey: Pair<Int, Int>? = null
                            if (aioKey == null && anime) {
                                if (imdb != null && !imdbKitsuLoaded && key !in skipFallback) {
                                    imdbKitsu = MetaTrace.timed("SWAP_KITSU_IMDB", "$traceKey:$imdb") { ElevateAnimeIdResolver.kitsuImdbAbsolutes(imdb) }
                                    imdbKitsuLoaded = true
                                }
                                kitsuAbsolute = (if (imdb != null)
                                    imdbKitsu[if (isSpecial) 0 to number else key] else null)
                                    ?: if (seasons.size == 1 && kitsuId != null) {
                                        if (!titleKitsu.containsKey(kitsuId) && key !in skipFallback)
                                            titleKitsu[kitsuId] =
                                                MetaTrace.timed("SWAP_KITSU_TITLE", "$traceKey:$kitsuId") { ElevateAnimeIdResolver.kitsuAbsoluteEpisodes(kitsuId) }
                                        titleKitsu[kitsuId]?.get(number)
                                    } else null
                                val candidates = kitsuAbsolute?.let { n ->
                                    targets.flatMap { (season, episodes) ->
                                        if (episodes.containsKey(n)) listOf(season to n)
                                        else emptyList()
                                    }
                                }.orEmpty().filter { candidate ->
                                    val targetDay = dayOf(targets[candidate.first]?.get(candidate.second)?.date)
                                    Triple(targetId, candidate.first, candidate.second) !in used &&
                                        !(dateRejected && candidate == aioTarget) &&
                                        (originalDay == null || targetDay == null ||
                                            kotlin.math.abs(originalDay - targetDay) < 30L)
                                }
                                kitsuKey = candidates.singleOrNull()
                            }
                            val airDateCandidates = if (aioKey == null && kitsuKey == null &&
                                originalDay != null && anime) {
                                (-1L..1L).flatMap { delta ->
                                    targetsByDay[originalDay + delta].orEmpty()
                                }.distinct()
                            } else emptyList()
                            val airDateKey = airDateCandidates.singleOrNull()
                                ?.takeUnless { Triple(targetId, it.first, it.second) in used }
                            val mapped = aioKey ?: kitsuKey ?: airDateKey
                            if (mapped != null) {
                                val data = targets[mapped.first]?.get(mapped.second)
                                if (data != null) {
                                    used.add(Triple(targetId, mapped.first, mapped.second))
                                    matches++
                                    record(key, Triple(targetId, mapped.first, mapped.second), data)
                                }
                            }
                            if (mapped == null) misses++
                            Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=EPISODE" +
                                " app=S$appSeason:E$number targetId=$targetId" +
                                " target=$mapped aio=$aioTarget absolute=$absolute from=$fromEpisode" +
                                " dateDiff=$dateDiff" +
                                " method=${if (aioKey != null) "AIO" else if (kitsuKey != null) "KITSU" else if (airDateKey != null) "AIRDATE" else "NONE"}" +
                                " status=${if (mapped != null) "MATCH" else if (dateRejected) "REJECT_30D" else "MISS"}")
                            if (appSeason >= 21) Log.i("MetaEpisodeMap",
                                "phase=TMDB_MAP app=S$appSeason:E$number special=$isSpecial absolute=$absolute" +
                                    " aio=$aioTarget dateDiff=$dateDiff aioRejected30d=$dateRejected" +
                                    " kitsuAbsolute=$kitsuAbsolute kitsu=$kitsuKey" +
                                    " airdateCandidates=${airDateCandidates.size} selected=$mapped" +
                                    " via=${if (aioKey != null) "AIO" else if (kitsuKey != null) "KITSU" else if (airDateKey != null) "AIRDATE" else "MISS"}" +
                                    " reason=${if (mapped != null) "MATCH" else if (dateRejected) "AIRDATE_30D" else if (aioData == null) "AIO_MISSING" else "AMBIGUOUS_OR_DUPLICATE"}" +
                                    " sourceDate=$sourceDate tmdbDate=${mapped?.let { targets[it.first]?.get(it.second)?.date }}")
                        }
                        // Retry only episodes that the existing season-level mapping could not match.
                        val missing = if (anime && !isSpecial && imdb != null &&
                            initialSeasonMappings[appSeason]?.tvdb != null)
                            numbersBySeason[appSeason].orEmpty().distinct().sorted().filter {
                                result[appSeason to it] == null && (appSeason to it) !in skipFallback
                            } else emptyList()
                        if (missing.isNotEmpty()) {
                            val tvdbId = initialSeasonMappings[appSeason]!!.tvdb!!
                            val limit = Semaphore(4)
                            val retryStarted = MetaTrace.now()
                            MetaTrace.log("SWAP_TVDB_RETRY", "key=$traceKey season=$appSeason event=START count=${missing.size}")
                            val verified = withTimeoutOrNull(6_000L) {
                                missing.map { number ->
                                    async(Dispatchers.IO) {
                                        limit.withPermit {
                                            number to ElevateAnimeIdResolver.resolveTvdbEpisode(
                                                tvdbId, appSeason, number)
                                        }
                                    }
                                }.awaitAll()
                            }.orEmpty()
                            MetaTrace.log("SWAP_TVDB_RETRY", "key=$traceKey season=$appSeason event=END ms=${MetaTrace.now() - retryStarted} results=${verified.size}")
                            val additionalSeasons = targets.map { (season, episodes) ->
                                (targetId to season) to episodes
                            }.toMap().toMutableMap()
                            for ((number, exact) in verified) {
                                if (exact?.tvdbFromEpisode == null || exact.tmdb == null ||
                                    exact.tmdbSeason == null || exact.tmdbFromEpisode == null) continue
                                val mappedEpisode = exact.tmdbFromEpisode.toLong() +
                                    number - exact.tvdbFromEpisode
                                if (mappedEpisode !in 1L..Int.MAX_VALUE.toLong()) continue
                                val part = exact.tmdb to exact.tmdbSeason
                                val target = Triple(part.first, part.second, mappedEpisode.toInt())
                                if (target in used) continue
                                var episodes = additionalSeasons[part]
                                if (episodes == null) {
                                    val response = withTimeoutOrNull(10_000L) {
                                        seasonRequests.withPermit {
                                            MetaTrace.timed("SWAP_EXTRA_SEASON", "$traceKey:${part.first}:${part.second}") { ElevateTmdbMetadata.season(part.first, part.second, detailLocale) }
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
                                val sourceDate = if (completeAio)
                                    aioByEpisode[appSeason to number]?.meta?.date
                            else nativeByEpisode[Triple(appSeason, appSeason, number)]
                                    ?.airDate?.let { nativeDate.format(java.util.Date(it)) }
                                val sourceDay = dayOf(sourceDate)
                                val candidateDay = dayOf(candidate.date)
                                if (sourceDay != null && candidateDay != null &&
                                    kotlin.math.abs(sourceDay - candidateDay) >= 30L) continue
                                used.add(target)
                                record(appSeason to number, target, candidate)
                                matches++
                                misses--
                                Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=EPISODE" +
                                    " app=S$appSeason:E$number target=(${part.second},${mappedEpisode.toInt()})" +
                                    " method=AIO_EPISODE status=MATCH")
                            }
                        }
                        Log.i("ElevateSeasonAudit", "feature=TMDB_SWAP phase=SEASON_RESULT" +
                            " season=$appSeason targetId=$targetId matched=$matches missed=$misses" +
                            " status=${if (misses == 0) "SUCCESS" else if (matches > 0) "PARTIAL" else "FAILED"}")
                    }
                    // Group verified episode identities by target title and season.
                    // Split cours share requests; each language fills only missing text.
                    if (textGaps.isNotEmpty()) {
                        val appLanguage = Locale.forLanguageTag(detailLocale).language
                        val patches = textGaps.entries.groupBy { it.key.first }.map { (id, groups) ->
                            async {
                                val original = if (id == detailId) source.originalLanguage else
                                    seasonRequests.withPermit {
                                        withTimeoutOrNull(10_000L) {
                                            ElevateTmdbMetadata.originalLanguage(id, false, detailLocale)
                                        }
                                    }
                                val locales = listOfNotNull(
                                    original?.let { tmdbLocaleTag(Locale.forLanguageTag(it.replace('_', '-'))) },
                                    "en-US"
                                ).distinctBy { Locale.forLanguageTag(it).language }.filter {
                                    Locale.forLanguageTag(it).language != appLanguage
                                }
                                groups.map { (part, gaps) ->
                                    async {
                                        val changed = HashMap<Pair<Int, Int>, EpisodeMeta>()
                                        var pending: List<EpisodeTextGap> = gaps
                                        for (locale in locales) {
                                            if (pending.isEmpty()) break
                                            val response = seasonRequests.withPermit {
                                                withTimeoutOrNull(10_000L) {
                                                    ElevateTmdbMetadata.season(id, part.second, locale)
                                                }
                                            } ?: break // Server failure is not a missing translation.
                                            val values = response.optJSONArray("episodes") ?: break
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
                                                    val old = changed[gap.key] ?: result.getValue(gap.key)
                                                    val name = old.realName ?: title?.takeIf { gap.title }
                                                    val description = old.description ?: plot?.takeIf { gap.plot }
                                                    if (name != old.realName || description != old.description)
                                                        changed[gap.key] = old.copy(realName = name, description = description)
                                                }
                                            }
                                            pending = pending.filter { gap ->
                                                val value = changed[gap.key] ?: result.getValue(gap.key)
                                                (gap.title && value.realName == null) ||
                                                    (gap.plot && value.description == null)
                                            }
                                        }
                                        changed
                                    }
                                }.awaitAll()
                            }
                        }.awaitAll()
                        for (group in patches) for (patch in group) result.putAll(patch)
                    }
                    result
                }
                Log.i("ElevateMetaTiming",
                    "phase=SEASONS_DONE key=$traceKey seasons=${seasons.size} tmdbEpisodes=${tmdbEpisodes.size} elapsedMs=${SystemClock.elapsedRealtime() - seasonStarted}")
                if (generation != serial || metadata !== source || !fragment.isAdded ||
                    (completeAio && originalEpisodes !== baseRef) ||
                    (!completeAio && pendingHostBase != base)) {
                    return@launch
                }
                if (completeAio) {
                    val response = nativeSeries
                        ?: (runCatching { responseField?.get(model) as? TvSeriesLoadResponse }.getOrNull())
                    if (response != null && response.url == original?.url) {
                        val rebuilt = MetaTrace.timed("SWAP_BUILD_SERIES", traceKey.toString()) { buildAioSeries(response, source, tmdbEpisodes) }
                        if (nativeSeries == null) nativeSeries = response
                            rebuildingHost = true
                            rebuiltSeries = rebuilt
                            responseField?.set(model, rebuilt)
                            val published = MetaTrace.timed("SWAP_NATIVE_REBUILD", traceKey.toString()) { rebuildHostEpisodes(model, rebuilt) }
                            if (published) {
                                aioRebuilt = true
                            } else {
                                rebuiltSeries = null
                                responseField?.set(model, response)
                            }
                            rebuildingHost = false
                            if (published) {
                                onPlotReady(fragment)
                                Log.i("ElevateMetaTiming",
                                    "phase=EPISODES_DONE key=$traceKey mode=AIO totalMs=${SystemClock.elapsedRealtime() - episodeStarted}")
                                return@launch
                            }
                    }
                    // Do not publish a partial original/AIO episode merge.
                    val fallback = originalEpisodes.orEmpty()
                    swappedEpisodes = fallback
                    nativeEpisodes(fallback)
                    Log.i("ElevateMetaTiming",
                        "phase=EPISODES_DONE key=$traceKey mode=FALLBACK episodes=${fallback.size} totalMs=${SystemClock.elapsedRealtime() - episodeStarted}")
                    return@launch
                }
                var appliedAio = 0
                var appliedTmdb = 0
                var keptNative = 0
                var changedPlots = 0
                val indexedResult = withContext(Dispatchers.Default) {
                    val result = base.map { episode ->
                        val season = episode.seasonIndex?.takeIf {
                            it == episode.season && it in 0..99 && episode.episode > 0
                        }
                        val key = season?.let { it to episode.episode }
                        val addon = key?.let { verifiedAddon[it] }
                        val tmdb = key?.let { tmdbEpisodes[it] }
                        val info = (if (source.source == "AIO") addon?.withFallback(tmdb) ?: tmdb
                            else tmdb)
                        if (source.source == "AIO") {
                            when {
                                addon != null -> appliedAio++
                                tmdb != null -> appliedTmdb++
                                else -> keptNative++
                            }
                            if (info?.description != null &&
                                info.description != episode.description) changedPlots++
                        }
                        if ((season ?: -1) >= 21) Log.i("MetaEpisodeMap",
                            "phase=TMDB_APPLY app=S$season:E${episode.episode} found=${info != null}" +
                                " beforeThumb=${!episode.poster.isNullOrBlank()} beforePlot=${!episode.description.isNullOrBlank()}" +
                                " beforeRating=${episode.score != null} beforeAirDate=${episode.airDate != null}" +
                                " tmdbThumb=${!tmdb?.poster.isNullOrBlank()} tmdbPlot=${!tmdb?.description.isNullOrBlank()}" +
                                " tmdbRating=${tmdb?.rating} tmdbAirDate=${tmdb?.date}" +
                                " finalThumb=${!info?.poster.isNullOrBlank() || !episode.poster.isNullOrBlank()}" +
                                " finalPlot=${!info?.description.isNullOrBlank() || !episode.description.isNullOrBlank()}" +
                                " finalRating=${info?.rating ?: episode.score} finalAirDate=${info?.date ?: episode.airDate}")
                        if (info == null) return@map episode
                        // Keep the original field whenever the TMDB value is missing.
                        episode.copy(
                            name = info.realName
                                ?: episode.name?.takeIf(String::isNotBlank)?.takeUnless {
                                    TmdbEpisodeName.isDefault(it, episode.episode)
                                }
                                ?: info.name ?: episode.name,
                            description = info.description ?: episode.description,
                            poster = info.poster ?: episode.poster,
                            score = info.rating?.let { Score.from10(it) } ?: episode.score,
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
                MetaTrace.timed("SWAP_EPISODE_PUBLISH", traceKey.toString()) { publishHostEpisodes(indexedResult) }
                if (source.source == "AIO") Log.i("ElevateAioTrace",
                    "phase=EP_PUBLISHED key=$traceKey total=${base.size}" +
                        " aio=$appliedAio tmdb=$appliedTmdb native=$keptNative" +
                        " changedPlots=$changedPlots")
                Log.i("ElevateMetaTiming",
                    "phase=EPISODES_DONE key=$traceKey mode=TMDB episodes=${base.size} tmdbEpisodes=${tmdbEpisodes.size} totalMs=${SystemClock.elapsedRealtime() - episodeStarted}")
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
            clearLinks()
            job?.cancel()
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
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { fragment ->
                fragment.view?.let { callbacks.onFragmentViewCreated(manager, fragment, it, null) }
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun detach(restoreOriginal: Boolean = false) {
        screens.values.toList().forEach { it.stop(restoreOriginal) }
        screens.clear()
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        host = null
    }

    fun plotReady(fragment: Fragment, episodes: Boolean): Boolean =
        screens[fragment]?.plotReady(episodes) ?: false

    fun refresh() = screens.values.toList().forEach { it.refresh() }
    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        (com.lagradost.cloudstream3.CommonActivity.activity as? MainActivity)?.let(::attach)
    }
    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        detach(restoreOriginal = true)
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
            traceKey: Int,
            request: suspend () -> Fetched?
        ): JSONObject? {
            val now = System.currentTimeMillis()
            val ram = synchronized(cache) {
                cache[key]?.takeIf { now >= it.at && now - it.at < it.ttlMs }?.bytes
            }
            if (ram != null) runCatching { JSONObject(String(ram, Charsets.UTF_8)) }
                .getOrNull()?.let {
                    Log.i("ElevateAioTrace",
                        "phase=CACHE key=$traceKey kind=$kind via=RAM bytes=${ram.size}")
                    return it
                }
            val job = synchronized(cache) {
                flights[key]?.also {
                    Log.i("ElevateAioTrace",
                        "phase=CACHE key=$traceKey kind=$kind via=INFLIGHT")
                } ?: scope.async(start = CoroutineStart.LAZY) {
                    val disk = ElevateMetadataDiskCache.read(kind, key)
                    if (disk != null) {
                        val parsed = runCatching { JSONObject(disk.body) }.getOrNull()
                        if (parsed != null) {
                            Log.i("ElevateAioTrace",
                                "phase=CACHE key=$traceKey kind=$kind via=DISK" +
                                    " ttlMs=${disk.ttlMs} chars=${disk.body.length}")
                            remember(kind, cache, key, disk.at, disk.ttlMs,
                                disk.body.toByteArray(Charsets.UTF_8))
                            return@async parsed
                        }
                    }
                    Log.i("ElevateAioTrace",
                        "phase=CACHE key=$traceKey kind=$kind via=NETWORK")
                    val fetched = request()
                    Log.i("ElevateAioTrace",
                        "phase=CACHE_RESULT key=$traceKey kind=$kind success=${fetched != null}" +
                            " ttlMs=${fetched?.ttlMs ?: 0L}")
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

        private suspend fun request(url: String, movie: Boolean?, traceKey: Int): Fetched? = try {
            val started = SystemClock.elapsedRealtime()
            val response = app.get(url, timeout = 12L)
            Log.i("ElevateAioTrace",
                "phase=HTTP key=$traceKey kind=${if (movie == null) "MANIFEST" else "META"}" +
                    " host=${Uri.parse(url).host} status=${response.code}" +
                    " elapsedMs=${SystemClock.elapsedRealtime() - started}")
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
                    Log.i("ElevateAioTrace",
                        "phase=HTTP_META key=$traceKey wantType=$wantedType actualType=$foundType" +
                            " wantId=$wantedId actualId=$foundId idValid=$idValid" +
                            " typeValid=$typeValid transient=$transient ttlMs=$ttl" +
                            " videos=${meta.optJSONArray("videos")?.length() ?: 0}" +
                            " plotChars=${meta.optString("description").ifBlank {
                                meta.optString("overview")
                            }.length} payloadChars=${text.length}")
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
                        "original_language", "links", "_metaProvider", "_tmdbId", "locale")) {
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
            Log.i("ElevateAioTrace",
                "phase=HTTP_ERROR key=$traceKey error=${error.javaClass.simpleName}")
            null
        }

        suspend fun load(rawManifest: String, movie: Boolean, ids: ElevateMediaIdentity.Ids,
            sourceUrl: String, locale: String, stremioManaged: Boolean,
            traceKey: Int): JSONObject? {
            val manifest = manifestUrl(rawManifest)
            if (manifest == null) {
                Log.i("ElevateAioTrace", "phase=MANIFEST key=$traceKey reason=INVALID_URL")
                return null
            }
            val uri = manifest.toString()
            val definition = shared(uri, "manifest", manifests, manifestFlights, traceKey) {
                request(uri, null, traceKey)
            }
            if (definition == null) {
                Log.i("ElevateAioTrace",
                    "phase=MANIFEST key=$traceKey reason=NOT_LOADED host=${manifest.host}")
                return null
            }
            val resources = definition.optJSONArray("resources")
            if (resources == null) {
                Log.i("ElevateAioTrace", "phase=MANIFEST key=$traceKey reason=NO_RESOURCES")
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
                Log.i("ElevateAioTrace",
                    "phase=MANIFEST key=$traceKey reason=META_UNSUPPORTED")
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
            Log.i("ElevateAioTrace",
                "phase=TYPE key=$traceKey host=${manifest.host}" +
                    " version=${definition.optString("version").take(30)}" +
                    " allowed=${allowedTypes.take(12)} candidates=$candidates" +
                    " selected=$type source=$sourceType managed=$stremioManaged")
            if (type == null) {
                Log.i("ElevateAioTrace", "phase=SELECT_FAIL key=$traceKey reason=NO_TYPE")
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
            Log.i("ElevateAioTrace",
                "phase=ID_SELECT key=$traceKey prefixes=${prefixes.take(12)}" +
                    " candidates=$idCandidates selected=$id managed=$stremioManaged")
            if (id == null) {
                Log.i("ElevateAioTrace", "phase=SELECT_FAIL key=$traceKey reason=NO_ID")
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
            Log.i("ElevateAioTrace",
                "phase=META_REQUEST key=$traceKey host=${manifest.host}" +
                    " type=$type id=$id candidates=${idCandidates.size}")
            val result = shared(key, "meta", metadata, metaFlights, traceKey) {
                request(url, movie, traceKey)
            }
            val found = result?.optJSONObject("meta") != null
            Log.i("ElevateAioTrace",
                "phase=META_RESULT key=$traceKey found=$found reason=" +
                    (if (result == null) "NO_RESPONSE" else if (!found) "NO_META" else "OK"))
            if (found) return result
            return null
        }
    }
}
