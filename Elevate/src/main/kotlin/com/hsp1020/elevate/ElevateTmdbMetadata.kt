package com.hsp1020.elevate

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import android.content.Context
import android.icu.util.ULocale
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

private val iso639Languages = Locale.getISOLanguages().toSet()

/** Derive a TMDB language-region tag from Android's CLDR locale data, without a language map. */
internal fun tmdbLanguage(context: Context): String? =
    tmdbLocaleTag(Locale.forLanguageTag(getCurrentLocale(context).replace('_', '-')))

internal fun tmdbLocaleTag(locale: Locale): String? {
    val language = locale.language
    if (language !in iso639Languages) return null
    val region = locale.country.ifBlank {
        // CloudStream distinguishes pt (Portugal) from pt-BR (Brazil).
        if (language == "pt") "PT"
        else ULocale.addLikelySubtags(ULocale.forLocale(locale)).country
    }
    return if (region.length == 2) "${language}-${region}" else language
}

internal fun tmdbAppLocale(context: Context): String =
    tmdbLanguage(context) ?: getCurrentLocale(context).replace('_', '-')

/** Shared work-level TMDB language and credits cache, independent of providers. */
internal object ElevateTmdbMetadata {
    private const val TTL = 24L * 60 * 60 * 1000
    private const val SEASON_TTL = 12L * 60 * 60 * 1000
    private data class Entry(
        val languageAt: Long, val detailLoaded: Boolean, val originalLanguage: String?,
        val creditsLocale: String?, val credits: JSONObject?,
        val detailLocale: String?, val details: JSONObject?,
        val creditsAt: Long = 0L, val detailAt: Long = 0L
    ) {
        fun fresh(now: Long): Entry = copy(
            detailLoaded = detailLoaded && now - detailAt in 0 until TTL,
            originalLanguage = originalLanguage?.takeIf { now - languageAt in 0 until TTL },
            credits = credits?.takeIf { now - creditsAt in 0 until TTL },
            details = details?.takeIf { now - detailAt in 0 until TTL }
        )
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = LinkedHashMap<String, Entry>(256, 0.75f, true)
    private val flights = mutableMapOf<String, Deferred<Entry?>>()
    private val animationCache = LinkedHashMap<String, Pair<Long, Boolean>>(128, .75f, true)
    private val originLogoCache = LinkedHashMap<String, Pair<Long, JSONArray>>(128, 0.75f, true)
    private val originLogoFlights = mutableMapOf<String, Deferred<JSONArray?>>()
    private val seasonCache = LinkedHashMap<String, Pair<Long, JSONObject>>(128, 0.75f, true)
    private val seasonFlights = mutableMapOf<String, Deferred<JSONObject?>>()

    private fun language(raw: String?): String? {
        val value = raw?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT) ?: return null
        return value.takeIf {
            it.matches(Regex("[a-z]{2,3}(-[a-z]{2})?")) &&
                it.substringBefore('-') !in setOf("und", "zxx")
        }
    }

    /** A /find response already contains original_language; reuse it. */
    fun rememberOriginalLanguage(id: String, movie: Boolean, value: String?) {
        val number = id.toLongOrNull()?.takeIf { it > 0 } ?: return
        val original = language(value) ?: return
        val key = "${if (movie) "movie" else "tv"}:$number"
        synchronized(cache) {
            val now = System.currentTimeMillis()
            val previous = cache[key]?.fresh(now)
            cache[key] = Entry(now, previous?.detailLoaded == true,
                original, previous?.creditsLocale, previous?.credits,
                previous?.detailLocale, previous?.details,
                previous?.creditsAt ?: 0L, previous?.detailAt ?: 0L)
            if (cache.size > 256) cache.remove(cache.keys.first())
        }
    }

    fun animationFromGenres(genres: JSONArray?, objects: Boolean = true): Boolean? {
        if (genres == null) return null
        val ids = (0 until genres.length()).mapNotNull { i ->
            (if (objects) genres.optJSONObject(i)?.optInt("id") else genres.optInt(i))
                ?.takeIf { it > 0 }
        }
        return if (ids.isEmpty()) null else 16 in ids
    }

    fun rememberAnimation(id: String, movie: Boolean, animation: Boolean?, at: Long = System.currentTimeMillis()) {
        if (animation == null) return
        val key = "${if (movie) "movie" else "tv"}:$id"
        synchronized(cache) {
            animationCache[key] = at to animation
            if (animationCache.size > 128) animationCache.remove(animationCache.keys.first())
        }
    }

    // Only reuse already fetched TMDB genres; never issue a classification request.
    suspend fun cachedAnimation(id: String, movie: Boolean, locale: String): Boolean? {
        val key = "${if (movie) "movie" else "tv"}:$id"
        synchronized(cache) {
            animationCache[key]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }
                ?.let { return it.second }
            cache[key]?.fresh(System.currentTimeMillis())?.details?.let {
                animationFromGenres(it.optJSONArray("genres"))?.let { return it }
            }
        }
        val disk = ElevateMetadataDiskCache.read("tmdb_detail",
            key + ":" + locale.lowercase(Locale.ROOT) + (if (movie) "" else ":seasons")) ?: return null
        val value = runCatching { animationFromGenres(JSONObject(disk.body).optJSONArray("genres")) }.getOrNull()
        rememberAnimation(id, movie, value, disk.at)
        return value
    }

    suspend fun originalLanguage(
        id: String, movie: Boolean, locale: String, includeCredits: Boolean = false
    ): String? = resolve(id, movie, locale, needsDetails = false,
        needsCredits = false, prefetchCredits = includeCredits)
        ?.originalLanguage

    suspend fun credits(id: String, movie: Boolean, locale: String): JSONObject? =
        resolve(id, movie, locale, needsDetails = false,
            needsCredits = true, prefetchCredits = false)?.credits

    /** Reuse the shared credits cache with a distinct key for each aggregate response. */
    suspend fun aggregateCredits(id: String, season: Int?, locale: String): JSONObject? {
        if (season != null && season < 0) return null
        return resolve(id, false, locale, needsDetails = false, needsCredits = true,
            prefetchCredits = false, aggregate = true, season = season)?.credits
    }

    /** Full detail from the same response as /credits; no second TMDB request on cache hits. */
    suspend fun details(id: String, movie: Boolean, locale: String,
        includeCredits: Boolean = false, requireCreators: Boolean = false): JSONObject? =
        resolve(id, movie, locale, needsDetails = true,
            needsCredits = includeCredits, prefetchCredits = includeCredits,
            requireCreators = requireCreators)?.details

    /** Series creators are work-level; cast and writer fallback retain their existing credit scope. */
    fun representativeCrew(credits: JSONObject?, creators: JSONArray?, movie: Boolean,
        aggregate: Boolean): List<Pair<JSONObject, String>> {
        fun rows(array: JSONArray?) = (0 until (array?.length() ?: 0)).mapNotNull { i ->
            array?.optJSONObject(i)?.takeIf {
                it.optInt("id") > 0 && creditPersonName(it) != null
            }
        }
        fun jobs(person: JSONObject) = if (!aggregate) listOf(person.optString("job"))
            else rowsOfJobs(person.optJSONArray("jobs"))
        val primary = if (movie) rows(credits?.optJSONArray("crew"))
            .filter { person -> jobs(person).any { it.equals("Director", ignoreCase = true) } }
            else rows(creators)
        val role = if (movie) "Director" else "Creator"
        if (primary.isNotEmpty()) return primary.distinctBy { it.optInt("id") }.map { it to role }
        return rows(credits?.optJSONArray("crew")).filter { person ->
            jobs(person).any { it.contains("writer", ignoreCase = true) || it.contains("screenplay", ignoreCase = true) }
        }.distinctBy { it.optInt("id") }.map { it to "Writer" }
    }

    private fun rowsOfJobs(jobs: JSONArray?) = (0 until (jobs?.length() ?: 0))
        .mapNotNull { jobs?.optJSONObject(it)?.optString("job") }

    /** Second request only when preferred-language and English logos are absent. */
    suspend fun originalLogos(id: String, movie: Boolean, original: String): JSONArray? {
        val number = id.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val language = language(original)?.substringBefore('-') ?: return null
        val kind = if (movie) "movie" else "tv"
        val key = "$kind:$number:$language"
        val now = System.currentTimeMillis()
        val task = synchronized(originLogoCache) {
            originLogoCache[key]?.takeIf {
                 now - it.first in 0 until TTL
            }
                ?.let {
                    return it.second
                }
            originLogoFlights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                try {
                    ElevateMetadataDiskCache.read("tmdb_logo", key)?.let { entry ->
                        runCatching { JSONArray(entry.body) }.getOrNull()?.let { logos ->
                            synchronized(originLogoCache) {
                                originLogoCache[key] = entry.at to logos
                                if (originLogoCache.size > 128)
                                    originLogoCache.remove(originLogoCache.keys.first())
                            }
                            return@async logos
                        }
                    }
                    val apiKey = ElevateIdResolver.tmdbApiKey() ?: return@async null
                    val response = app.get(
                        "https://api.themoviedb.org/3/$kind/$number/images",
                        params = mapOf("api_key" to apiKey, "include_image_language" to language),
                        
                        timeout = 12L
                    )
                    if (response.code !in 200..299) return@async null
                    JSONObject(response.text).optJSONArray("logos")?.also { logos ->
                        synchronized(originLogoCache) {
                            originLogoCache[key] = System.currentTimeMillis() to logos
                            if (originLogoCache.size > 128)
                                originLogoCache.remove(originLogoCache.keys.first())
                        }
                        ElevateMetadataDiskCache.write("tmdb_logo", key, logos.toString(), TTL)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                  catch (_: Exception) { null }
            }.also { active ->
                originLogoFlights[key] = active
                active.invokeOnCompletion {
                    synchronized(originLogoCache) {
                        if (originLogoFlights[key] === active) originLogoFlights.remove(key)
                    }
                }
            }
        }
        task.start()
        return MetaTrace.timed("TMDB_LOGO_AWAIT", key) { task.await() }
    }

    /** Reuse a season without initiating a new HTTP request. */
    suspend fun cachedSeason(id: String, season: Int, locale: String): JSONObject? {
        val number = id.toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (season !in 0..99) return null
        val key = "$number:$season:${locale.lowercase(Locale.ROOT)}"
        MetaTrace.log("TMDB_SEASON_CACHE_ONLY", "key=$key origin=${MetaTrace.caller()} event=START")
        val flight = synchronized(seasonCache) {
            seasonCache[key]?.takeIf {
                System.currentTimeMillis() - it.first in 0 until SEASON_TTL
            }?.let { MetaTrace.log("TMDB_SEASON_CACHE_ONLY", "key=$key state=RAM"); return it.second }
            seasonFlights[key]
        }
        if (flight != null) {
            MetaTrace.log("TMDB_SEASON_CACHE_ONLY", "key=$key state=JOIN")
            flight.start()
            return flight.await()
        }
        val entry = ElevateMetadataDiskCache.read("tmdb_season", key)
        MetaTrace.log("TMDB_SEASON_CACHE_ONLY", "key=$key state=${if (entry == null) "MISS" else "DISK"}")
        if (entry == null) return null
        return runCatching { JSONObject(entry.body) }.getOrNull()
    }

    /** Shared season response, cached by title, season and locale. */
    suspend fun season(id: String, season: Int, locale: String, origin: String = MetaTrace.caller(),
        sourceSync: Map<String, String>? = null): JSONObject? {
        val number = id.toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (season !in 0..99) return null
        val key = "$number:$season:${locale.lowercase(Locale.ROOT)}"
        val callStarted = SystemClock.elapsedRealtime()
        MetaTrace.log("TMDB_SEASON_REQUEST", "key=$key origin=$origin event=START")
        val now = System.currentTimeMillis()
        val task = synchronized(seasonCache) {
            seasonCache[key]?.takeIf {
                 now - it.first in 0 until SEASON_TTL
            }?.let {
                Log.i("ElevateMetaTiming", "phase=TMDB_SEASON id=$number season=$season cache=RAM origin=$origin elapsedMs=${SystemClock.elapsedRealtime() - callStarted} success=true")
                return it.second
            }
            seasonFlights[key]?.also { MetaTrace.log("TMDB_SEASON_CACHE", "key=$key origin=$origin state=JOIN flight=${System.identityHashCode(it)}") } ?: scope.async(start = CoroutineStart.LAZY) {
                val requestStarted = SystemClock.elapsedRealtime()
                var cacheSource = "MISS"
                var httpMs = -1L
                var status = "EMPTY"
                try {
                    ElevateMetadataDiskCache.read("tmdb_season", key)?.let { entry ->
                        runCatching { JSONObject(entry.body) }.getOrNull()?.let { json ->
                            synchronized(seasonCache) {
                                seasonCache[key] = entry.at to json
                                if (seasonCache.size > 128)
                                    seasonCache.remove(seasonCache.keys.first())
                            }
                            cacheSource = "DISK"
                            MetaTrace.log("TMDB_SEASON_CACHE", "key=$key origin=$origin state=DISK")
                            status = "OK"
                            return@async json
                        }
                    }
                    ElevateMetadataDiskCache.readSourceSeason(sourceSync, number.toString(), season, locale)?.let { entry ->
                        val json = runCatching { JSONObject(entry.body) }.getOrNull()
                        if (json != null && json.optInt("season_number", -1) == season &&
                            json.optJSONArray("episodes") != null) {
                            synchronized(seasonCache) {
                                seasonCache[key] = entry.at to json
                                if (seasonCache.size > 128) seasonCache.remove(seasonCache.keys.first())
                            }
                            cacheSource = "SOURCE"
                            status = "OK"
                            MetaTrace.log("TMDB_SEASON_CACHE", "key=$key origin=$origin state=SOURCE")
                            return@async json
                        }
                    }
                    val apiKey = ElevateIdResolver.tmdbApiKey() ?: return@async null
                    MetaTrace.log("TMDB_SEASON_CACHE", "key=$key origin=$origin state=MISS")
                    val httpStarted = SystemClock.elapsedRealtime()
                    val response = try {
                        app.get("https://api.themoviedb.org/3/tv/$number/season/$season",
                            params = mapOf("api_key" to apiKey, "language" to locale),
                             timeout = 12L)
                    } finally {
                        httpMs = SystemClock.elapsedRealtime() - httpStarted
                    }
                    if (response.code !in 200..299) {
                        status = "HTTP_${response.code}"
                        return@async null
                    }
                    JSONObject(response.text).also { json ->
                        synchronized(seasonCache) {
                            seasonCache[key] = System.currentTimeMillis() to json
                            if (seasonCache.size > 128) seasonCache.remove(seasonCache.keys.first())
                        }
                        ElevateMetadataDiskCache.write("tmdb_season", key, json.toString(), SEASON_TTL)
                        status = "OK"
                    }
                } catch (cancelled: CancellationException) {
                    status = "CANCELLED"
                    throw cancelled
                } catch (error: Exception) {
                    status = error.javaClass.simpleName
                    null
                } finally {
                    Log.i("ElevateMetaTiming",
                        "phase=TMDB_SEASON_REQUEST id=$number season=$season cache=$cacheSource httpMs=$httpMs elapsedMs=${SystemClock.elapsedRealtime() - requestStarted} status=$status")
                }
            }.also { active ->
                seasonFlights[key] = active
                active.invokeOnCompletion {
                    synchronized(seasonCache) {
                        if (seasonFlights[key] === active) seasonFlights.remove(key)
                    }
                }
            }
        }
        task.start()
        val result = task.await()
        Log.i("ElevateMetaTiming",
            "phase=TMDB_SEASON_AWAIT id=$number season=$season origin=$origin elapsedMs=${SystemClock.elapsedRealtime() - callStarted} success=${result != null}")
        return result
    }

    private suspend fun resolve(
        id: String, movie: Boolean, locale: String,
        needsDetails: Boolean, needsCredits: Boolean, prefetchCredits: Boolean,
        aggregate: Boolean = false, season: Int? = null, requireCreators: Boolean = false
    ): Entry? {
        val number = id.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val kind = if (movie) "movie" else "tv"
        val normalizedLocale = locale.lowercase(Locale.ROOT)
        val key = if (aggregate) "$kind:$number:aggregate:${season ?: "all"}:$normalizedLocale"
            else "$kind:$number"
        val detailDiskKey = key + ":" + normalizedLocale + (if (movie) "" else ":seasons")
        if ( needsDetails && synchronized(cache) {
                cache[key]?.fresh(System.currentTimeMillis())
                    ?.let { it.detailLocale == normalizedLocale && it.details != null } != true
            }) {
            ElevateMetadataDiskCache.read("tmdb_detail", detailDiskKey)
                ?.let { disk ->
                    runCatching { JSONObject(disk.body) }.getOrNull()?.let { detail ->
                        synchronized(cache) {
                            val previous = cache[key]?.fresh(System.currentTimeMillis())
                            if (previous?.detailLocale != normalizedLocale || previous?.details == null) {
                                val diskLanguage = language(detail.optString("original_language"))
                                val useDiskLanguage = diskLanguage != null &&
                                    (previous?.originalLanguage == null || disk.at >= (previous?.languageAt ?: 0L))
                                cache[key] = Entry(if (useDiskLanguage) disk.at else previous?.languageAt ?: 0L, true,
                                    if (useDiskLanguage) diskLanguage else previous?.originalLanguage,
                                    previous?.creditsLocale, previous?.credits,
                                    normalizedLocale, detail, previous?.creditsAt ?: 0L, disk.at)
                                if (cache.size > 256) cache.remove(cache.keys.first())
                            }
                        }
                    }
                }
        }
        while (true) {
            val (job, joining) = synchronized(cache) {
                val now = System.currentTimeMillis()
                val previous = cache[key]?.fresh(now)
                val hasDetails = aggregate || previous?.detailLoaded == true || previous?.originalLanguage != null
                val hasCredits = previous?.creditsLocale == normalizedLocale && previous?.credits != null
                val hasFullDetails = previous?.detailLocale == normalizedLocale && previous?.details != null &&
                    (!requireCreators || previous.details.has("created_by"))
                if (hasDetails && (!needsCredits || hasCredits) &&
                    (!needsDetails || hasFullDetails)) {
                    MetaTrace.log("TMDB_DETAIL_CACHE", "key=$key state=RAM details=$needsDetails credits=$needsCredits")
                    return previous
                }
                val active = flights[key]
                MetaTrace.log("TMDB_DETAIL_CACHE", "key=$key state=${if (active != null) "JOIN" else "MISS"} details=$needsDetails credits=$needsCredits")
                if (active != null) active to true
                else {
                    val fetchDetails = !hasDetails || needsDetails && !hasFullDetails
                    val fetchCredits = (needsCredits || prefetchCredits && fetchDetails) && !hasCredits
                    val task = scope.async(start = CoroutineStart.LAZY) {
                        try {
                            val apiKey = ElevateIdResolver.tmdbApiKey() ?: return@async null
                            val endpoint = "https://api.themoviedb.org/3/$kind/$number" +
                                when {
                                    aggregate -> if (season == null) "/aggregate_credits"
                                        else "/season/$season/aggregate_credits"
                                    fetchDetails -> ""
                                    else -> "/credits"
                                }
                            val params = mutableMapOf("api_key" to apiKey, "language" to locale)
                            if (fetchDetails && needsDetails) {
                                params["append_to_response"] = (listOf(
                                    "images", "videos", "translations",
                                    if (movie) "release_dates" else "content_ratings"
                                ) + if (fetchCredits) listOf("credits") else emptyList()).joinToString(",")
                                params["include_image_language"] = listOf(
                                    locale.substringBefore('-').lowercase(Locale.ROOT), "en"
                                ).distinct().joinToString(",")
                                params["include_video_language"] = listOf(
                                    locale, locale.substringBefore('-'), "en"
                                ).distinct().joinToString(",")
                            } else if (fetchDetails && fetchCredits) {
                                params["append_to_response"] = "credits"
                            }
                            val response = app.get(endpoint, params = params,
                                 timeout = 12L)
                            if (response.code !in 200..299) return@async null
                            val json = MetaTrace.timed("TMDB_DETAIL_JSON", key) { JSONObject(response.text) }
                            if (fetchDetails) rememberAnimation(id, movie, animationFromGenres(json.optJSONArray("genres")))
                            val original = if (fetchDetails) language(json.optString("original_language"))
                                else null
                            // Keep only display fields; don't retain the full appended credits tree twice.
                            val foundDetail = if (fetchDetails && needsDetails) JSONObject().apply {
                                for (field in listOf("name", "title", "overview", "poster_path",
                                    "backdrop_path", "genres", "vote_average", "release_date",
                                    "first_air_date", "runtime", "episode_run_time",
                                    "status", "seasons", "images", "videos", "release_dates",
                                    "content_ratings", "translations", "original_language",
                                    "original_title", "original_name", "created_by")) {
                                    if (json.has(field)) put(field, json.get(field))
                                }
                                if (!movie && !has("created_by")) put("created_by", JSONArray())
                            } else null
                            val foundCredits = if (fetchCredits) {
                                if (fetchDetails) json.optJSONObject("credits") else json
                            } else null
                            if (aggregate) {
                                val cast = foundCredits?.optJSONArray("cast") ?: return@async null
                                if ((0 until cast.length()).none { index ->
                                    cast.optJSONObject(index)?.let {
                                        it.optInt("id") > 0 && creditPersonName(it) != null
                                    } == true
                                }) return@async null
                            }
                            if (foundDetail != null) {
                                ElevateMetadataDiskCache.write("tmdb_detail",
                                    detailDiskKey, foundDetail.toString(), TTL)
                            }
                            synchronized(cache) {
                                val now = System.currentTimeMillis()
                                val current = cache[key]?.fresh(now)
                                val entry = Entry(if (original != null) now else current?.languageAt ?: 0L,
                                    (fetchDetails && needsDetails) || current?.detailLoaded == true,
                                    original ?: current?.originalLanguage,
                                    if (fetchCredits) normalizedLocale else current?.creditsLocale,
                                    if (fetchCredits) foundCredits else current?.credits,
                                    if (fetchDetails && needsDetails) normalizedLocale else current?.detailLocale,
                                    if (fetchDetails && needsDetails) foundDetail else current?.details,
                                    if (fetchCredits && foundCredits != null) now else current?.creditsAt ?: 0L,
                                    if (foundDetail != null) now else current?.detailAt ?: 0L)
                                cache[key] = entry
                                if (cache.size > 256) cache.remove(cache.keys.first())
                                entry
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) { null }
                    }
                    flights[key] = task
                    task.invokeOnCompletion {
                        synchronized(cache) { if (flights[key] === task) flights.remove(key) }
                    }
                    task to false
                }
            }
            job.start()
            val result = MetaTrace.timed("TMDB_DETAIL_AWAIT", key) { job.await() }
            if (!joining || result == null) return result
            // A concurrent request may have fetched only the language; fetch missing credits.
        }
    }
}
