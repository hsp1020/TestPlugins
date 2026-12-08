package com.hsp1020.elevate

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.content.Intent
import android.net.Uri
import androidx.core.text.HtmlCompat
import org.jsoup.Jsoup
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewTreeObserver
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import androidx.cardview.widget.CardView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import androidx.core.view.doOnAttach
import androidx.appcompat.app.AppCompatDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.navigation.fragment.NavHostFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.navigation.NavOptions
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchHelper
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withContext
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

internal data class ElevateActorPersonRef(
    val id: Int?,
    val name: String,
    val photo: String?,
    val preferCrew: Boolean,
    val source: ElevateActorSource = ElevateActorSource.TMDB,
    val voiceId: Int? = null
)

internal object ElevateActorInformation {
    private var descriptionTranslator: ElevateTranslation? = null
    private val descriptionRefresh = linkedSetOf<() -> Unit>()

    internal fun setDescriptionTranslator(value: ElevateTranslation?) {
        if (descriptionTranslator === value) return
        descriptionTranslator = value
        descriptionRefresh.toList().forEach { it() }
    }
    // Keep only active detail handoffs, isolated by Activity and original back-stack entry.
    private val retained = WeakHashMap<FragmentActivity, MutableMap<String, Controller>>()
    private val responseField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("currentResponse").apply { isAccessible = true }
    }.getOrNull()

    internal fun controllerFor(fragment: Fragment): Controller {
        val activity = fragment.activity as? FragmentActivity
        val entry = runCatching { fragment.findNavController().currentBackStackEntry?.id }.getOrNull()
        val previous = if (activity != null && entry != null) synchronized(retained) {
            val entries = retained[activity]
            val found = entries?.remove(entry)
            if (entries?.isEmpty() == true) retained.remove(activity)
            found
        } else null
        return (previous?.takeIf { it.canReuse() } ?: Controller(fragment)).also {
            it.rebind(fragment)
        }
    }

    private fun retainController(activity: FragmentActivity, entry: String, controller: Controller) {
        val replaced = synchronized(retained) {
            retained.getOrPut(activity) { mutableMapOf() }.put(entry, controller)
        }
        if (replaced !== controller) replaced?.stop()
    }

    private fun forgetController(activity: FragmentActivity, entry: String?, controller: Controller) {
        if (entry == null) return
        synchronized(retained) {
            val entries = retained[activity] ?: return@synchronized
            if (entries[entry] === controller) entries.remove(entry)
            if (entries.isEmpty()) retained.remove(activity)
        }
    }

    internal fun releaseRetained(activity: FragmentActivity, clearSavedState: Boolean = false) {
        val sessions = synchronized(retained) { retained.remove(activity)?.values?.toList().orEmpty() }
        sessions.forEach { it.stop(clearSavedState = clearSavedState) }
    }

    private data class CacheEntry(val bytes: ByteArray, val time: Long)
    private val cache = LinkedHashMap<String, CacheEntry>(50, 0.75f, true)
    private var cacheBytes = 0L
    private const val MAX_CACHE_ENTRIES = 50
    private const val MAX_CACHE_BYTES = 8L * 1024 * 1024
    private val flights = mutableMapOf<String, Deferred<JSONObject>>()
    private val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val TTL = 12L * 60 * 60 * 1000

    private fun configuration(context: Context): Pair<String, String> =
        ElevateIdResolver.tmdbApiKey().orEmpty() to tmdbAppLocale(context)

    private suspend fun request(
        personId: Int, endpoint: String, language: String, apiKey: String
    ): JSONObject {
        if (apiKey.isBlank()) throw IllegalStateException("TMDB API key is not configured")
        val url = android.net.Uri.parse("https://api.themoviedb.org/3/person/" + personId + endpoint)
            .buildUpon().appendQueryParameter("language", language)
            .appendQueryParameter("api_key", apiKey).build().toString()
        val response = app.get(url, timeout = 15L)
        if (response.code !in 200..299) {
            throw IllegalStateException(when (response.code) {
                401 -> "TMDB API key was rejected (401)"
                429 -> "TMDB rate limit reached (429). Retry later"
                else -> "TMDB HTTP " + response.code
            })
        }
        return JSONObject(response.text)
    }

    private fun cacheKey(personId: Int, endpoint: String, lang: String, apiKey: String,
        source: ElevateActorSource): String =
        source.name + "|" + personId + "|" + endpoint + "|" +
            (if (source == ElevateActorSource.TMDB) lang else "") + "|" + apiKey +
            if (source != ElevateActorSource.TMDB && endpoint.isEmpty()) "|html-photo" else ""

    private fun readCache(cacheKey: String): JSONObject? {
        val hit = synchronized(cache) {
            val entry = cache[cacheKey]
            if (entry != null && System.currentTimeMillis() - entry.time < TTL) {
                entry.bytes
            } else {
                cache.remove(cacheKey)?.let { cacheBytes -= it.bytes.size.toLong() }
                null
            }
        }
        if (hit != null) {
            runCatching { JSONObject(String(hit, Charsets.UTF_8)) }.getOrNull()?.let {
                return it
            }
            synchronized(cache) {
                cache.remove(cacheKey)?.let { cacheBytes -= it.bytes.size.toLong() }
            }
        }
        return null
    }

    private fun writeCache(cacheKey: String, result: JSONObject) {
        val bytes = result.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > MAX_CACHE_BYTES) return
        synchronized(cache) {
            cache.remove(cacheKey)?.let { cacheBytes -= it.bytes.size.toLong() }
            cache[cacheKey] = CacheEntry(bytes, System.currentTimeMillis())
            cacheBytes += bytes.size.toLong()
            val iterator = cache.entries.iterator()
            while ((cache.size > MAX_CACHE_ENTRIES || cacheBytes > MAX_CACHE_BYTES) && iterator.hasNext()) {
                cacheBytes -= iterator.next().value.bytes.size.toLong()
                iterator.remove()
            }
        }
    }

    private suspend fun cached(personId: Int, endpoint: String, lang: String, apiKey: String,
        source: ElevateActorSource = ElevateActorSource.TMDB): JSONObject {
        val cacheKey = cacheKey(personId, endpoint, lang, apiKey, source)
        val traceKey = "$source:$personId:$endpoint"
        MetaTrace.timed("ACTOR_CACHE_READ", traceKey) { readCache(cacheKey) }?.let {
            MetaTrace.log("ACTOR_CACHE", "key=$traceKey state=RAM")
            return it
        }
        val task = synchronized(flights) {
            MetaTrace.log("ACTOR_CACHE", "key=$traceKey state=${if (flights[cacheKey] != null) "JOIN" else "MISS"}")
            flights[cacheKey] ?: sharedScope.async(start = CoroutineStart.LAZY) {
                // Recheck after acquiring the flight in case another request just populated the cache.
                readCache(cacheKey)?.let {
                    return@async it
                }
                val result = when {
                    source == ElevateActorSource.TMDB -> request(personId, endpoint, lang, apiKey)
                    endpoint == "/initial" -> ElevateAniListActors.initial(personId, source)
                    endpoint.isEmpty() -> ElevateAniListActors.profile(personId, source)
                    else -> ElevateAniListActors.credits(personId, source, endpoint.substringAfterLast(':').toInt(),
                        when (endpoint.substringBefore(':')) {
                            "/popular_credits" -> 0
                            "/latest_credits" -> 1
                            else -> null
                        })
                }
                if (endpoint == "/initial") {
                    result.optJSONObject("profile")?.let {
                        writeCache(cacheKey(personId, "", lang, "", source), it)
                    }
                    result.optJSONObject("credits")?.let {
                        writeCache(cacheKey(personId, "/combined_credits:1", "", "", source), it)
                    }
                } else writeCache(cacheKey, result)
                result
            }.also { flight ->
                flights[cacheKey] = flight
                flight.invokeOnCompletion {
                    synchronized(flights) {
                        if (flights[cacheKey] === flight) flights.remove(cacheKey)
                    }
                }
            }
        }
        task.start()
        return MetaTrace.timed("ACTOR_FETCH_AWAIT", traceKey) { task.await() }
    }

    private suspend fun initialAniList(personId: Int, language: String,
        source: ElevateActorSource): Result<JSONObject>? {
        val profileKey = cacheKey(personId, "", language, "", source)
        val creditsKey = cacheKey(personId, "/combined_credits:1", "", "", source)
        if (readCache(profileKey) != null || readCache(creditsKey) != null ||
            synchronized(flights) { profileKey in flights || creditsKey in flights }) return null
        return try { Result.success(cached(personId, "/initial", "", "", source)) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }

    /** Resolve a credit against the current load URL, without provider-specific routes. */
    private suspend fun creditRoute(
        provider: MainAPI, url: String, response: LoadResponse?,
        sync: Map<String, String>, credit: Credit
    ): String? {
        val movie = credit.media == "movie"
        suspend fun official(name: SyncIdName, id: String): String? = try {
            provider.getLoadUrl(name, id)?.takeIf { it.isNotBlank() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        val json = runCatching { JSONObject(url) }.getOrNull()
        val uri = if (json == null) Uri.parse(url) else null
        val parts = uri?.pathSegments.orEmpty()
        val urlIds = ElevateMediaIdentity.collect(urls = listOf(url)).asMap()
        val raw = json?.opt("id")
        val token = raw?.toString() ?: parts.firstOrNull {
            val value = it.removeSuffix(".json")
            urlIds.any { (kind, id) -> value == id || value == "$kind:$id" ||
                value == "tmdb:tv:$id" && kind == "tmdb" ||
                value == "tmdb:movie:$id" && kind == "tmdb" ||
                value == "tmdb:series:$id" && kind == "tmdb" }
        }?.removeSuffix(".json")
        val typed = token?.let { value ->
            when {
                value.matches(Regex("tt[0-9]+")) -> "imdb"
                ':' in value -> value.substringBefore(':').takeIf { it in urlIds }
                else -> null
            }
        }
        val sourceIds = ElevateMediaIdentity.collect(response, extraSync = sync)
        val known = sourceIds.asMap().toMutableMap()
        if (json != null && typed == null && token?.toLongOrNull()?.let { it > 0 } == true &&
            known["tmdb"] == null) {
            val imdb = sourceIds.imdb
            val sourceMovie = response?.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
                json.optString("type") == "movie"
            val mapped = if (imdb != null) ElevateIdResolver.tmdbForImdb(imdb, sourceMovie)
                else sourceIds.anilist?.let { ElevateAnimeIdResolver.resolve("anilist", it)?.tmdb }
            if (mapped != null) known["tmdb"] = mapped
        }
        val kind = typed ?: token?.let { value ->
            val ids = if (json != null) known else urlIds
            ids.filterValues { it == value }.keys.singleOrNull()
        }
        // If the current URL exposes no reliable ID, only the official interface can supply a route.
        if (kind == null) {
            if (credit.anilist && SyncIdName.Anilist in provider.supportedSyncNames)
                return official(SyncIdName.Anilist, "https://anilist.co/anime/${credit.id}")
            return null
        }
        if (token == null) return null
        val originalId = urlIds[kind] ?: known[kind] ?: return null
        if (token != originalId && token != "$kind:$originalId" &&
            !(kind == "tmdb" && token in setOf("tmdb:tv:$originalId", "tmdb:movie:$originalId",
                "tmdb:series:$originalId"))) return null

        val selected = credit.id.toString()
        val mapping = if (credit.anilist && kind != "anilist")
            ElevateAnimeIdResolver.resolve("anilist", selected)?.takeIf { it.anilist == selected }
            else null
        val simkl = if (kind == "simkl") {
            if (credit.anilist) {
                val exact = mapping ?: return null
                val id = exact.simkl ?: return null
                val checked = ElevateIdResolver.simkl(id, movie, "anime") ?: return null
                val matches = when {
                    checked.anilist != null -> checked.anilist == selected
                    checked.mal != null && exact.mal != null && checked.mal != exact.mal -> false
                    checked.kitsu != null && exact.kitsu != null && checked.kitsu != exact.kitsu -> false
                    else -> (checked.mal != null && checked.mal == exact.mal) ||
                        (checked.kitsu != null && checked.kitsu == exact.kitsu)
                }
                if (checked.movie != movie || checked.segment != "anime" || !matches) return null
                id to checked.segment
            } else ElevateIdResolver.simklForTmdb(credit.id, movie) ?: return null
        } else null
        val target = when (kind) {
            "anilist" -> selected.takeIf { credit.anilist }
            "tmdb" -> if (credit.anilist) mapping?.tmdb else selected
            "imdb" -> if (credit.anilist) mapping?.imdb
                else ElevateIdResolver.imdbForTmdb(selected, movie, "ACTOR_CREDIT_NAVIGATION")
            "kitsu" -> mapping?.kitsu
            "mal" -> mapping?.mal
            "simkl" -> simkl?.first
            else -> null
        } ?: return null
        val replacement = token.removeSuffix(originalId) + target
        val syncName = when (kind) {
            "anilist" -> SyncIdName.Anilist
            "imdb" -> SyncIdName.Imdb
            "kitsu" -> SyncIdName.Kitsu
            "mal" -> SyncIdName.MyAnimeList
            "simkl" -> SyncIdName.Simkl
            else -> null
        }
        if (syncName != null && syncName in provider.supportedSyncNames) {
            val input = if (uri != null && kind in setOf("anilist", "mal") &&
                parts.firstOrNull() == "anime" && parts.getOrNull(1) == originalId)
                uri.buildUpon().path("/anime/$target").clearQuery().fragment(null).build().toString()
                else target
            official(syncName, input)?.let { return it }
        }
        if (json != null) {
            if (json.keys().asSequence().any {
                    it !in setOf("id", "type", "addonUrl") && !json.isNull(it)
                }) return null
            val type = json.optString("type")
            if (type !in setOf("movie", "tv", "series")) return null
            val nextType = if (movie) "movie" else if (type != "movie") type
                else if (kind == "tmdb" && raw is Number && !json.has("addonUrl")) "tv" else "series"
            val nextId = if (kind == "tmdb" && token.startsWith("tmdb:") && token.count { it == ':' } == 2)
                "tmdb:${if (movie) "movie" else if (token.startsWith("tmdb:series:")) "series" else "tv"}:$target"
                else replacement
            return JSONObject().put("id", if (raw is Number) nextId.toLongOrNull() ?: return null else nextId)
                .put("type", nextType).apply {
                    if (json.has("addonUrl")) put("addonUrl", json.get("addonUrl"))
                }.toString()
        }
        if (uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() ||
            uri.query != null || uri.fragment != null) return null
        val positions = parts.indices.filter { parts[it].removeSuffix(".json") == token }
        val index = positions.singleOrNull() ?: return null
        val route = when {
            index == 1 && parts[0] in setOf("anime", "movie", "movies", "tv", "show", "shows") -> {
                val section = simkl?.second ?: when (kind) {
                    "anilist", "mal", "kitsu" -> if (credit.anilist) parts[0] else return null
                    "tmdb" -> if (movie) "movie" else "tv"
                    else -> return null
                }
                listOf(section, target)
            }
            index == parts.lastIndex && index >= 2 && parts[index - 2] == "meta" &&
                parts[index - 1] in setOf("movie", "series") && parts[index].endsWith(".json") ->
                parts.take(index - 1) + (if (movie) "movie" else "series") + "$replacement.json"
            else -> return null
        }
        return uri.buildUpon().path("/" + route.joinToString("/")).build().toString()
    }

    private data class Credit(
        val id: Int,
        val media: String,
        val title: String,
        val poster: String?,
        val date: String?,
        val popularity: Double,
        val anilist: Boolean = false,
        val role: String? = null,
        val status: String? = null,
        val people: Map<Int, String> = emptyMap(),
        val workTitles: List<String> = emptyList()
    )
    private fun creditPage(items: JSONArray, popularMore: Boolean, latestMore: Boolean): JSONObject =
        JSONObject().put("cast", items).put("hasNextPage", popularMore || latestMore)
            .put("popularHasNext", popularMore).put("latestHasNext", latestMore)

    private fun creditEndpoint(order: Int, page: Int) =
        (if (order == 0) "/popular_credits:" else "/latest_credits:") + page

    private fun creditMoreKey(order: Int) = if (order == 0) "popularHasNext" else "latestHasNext"

    private fun credits(json: JSONObject, preferCrew: Boolean, anilist: Boolean = false,
        order: Int? = null): List<Credit> {
        val primary = json.optJSONArray(if (preferCrew) "crew" else "cast") ?: JSONArray()
        val fallback = json.optJSONArray(if (preferCrew) "cast" else "crew") ?: JSONArray()
        val selected = if (primary.length() > 0) primary else fallback
        val unique = LinkedHashMap<String, Credit>()
        for (i in 0 until selected.length()) {
            val value = selected.optJSONObject(i) ?: continue
            if (order != null && value.optInt("credit_order", -1) != order) continue
            val id = value.optInt("id")
            val media = value.optString("media_type")
            if (id <= 0 || media != "movie" && media != "tv") continue
            val title = value.optString(if (media == "movie") "title" else "name")
                .ifBlank { value.optString(if (media == "movie") "original_title" else "original_name") }
            if (title.isBlank()) continue
            val poster = value.optString("poster_path").takeIf {
                if (anilist) it.startsWith("https://") else it.startsWith("/")
            }
            val date = value.optString(if (media == "movie") "release_date" else "first_air_date")
                .takeIf { if (anilist) it.matches(Regex("[0-9]{4}(-[0-9]{2}){0,2}"))
                    else it.length == 10 && it[4] == '-' && it[7] == '-' }
            val people = if (anilist) buildMap {
                val names = value.optJSONArray("credit_people")
                if (names != null) for (n in 0 until names.length()) {
                    val person = names.optJSONObject(n) ?: continue
                    val personId = person.optInt("id").takeIf { it > 0 } ?: continue
                    val name = person.optString("name").takeIf { it.isNotBlank() && it != "null" } ?: continue
                    put(personId, name)
                }
            } else emptyMap()
            val credit = Credit(id, media, title, poster, date, value.optDouble("popularity", 0.0),
                anilist, value.optString("credit_role").takeIf { it.isNotBlank() && it != "null" },
                if (anilist) value.optString("status").takeIf { it.isNotBlank() && it != "null" } else null,
                people, if (anilist) translationContextNames(title, value.optString("original_title"),
                    value.optString("english_title"), value.optString("romaji_title")) else emptyList())
            val k = media + ":" + id
            val previous = unique[k]
            if (previous == null) unique[k] = credit
            else if (anilist) unique[k] =
                (if (credit.popularity > previous.popularity) credit else previous).copy(
                    poster = previous.poster ?: credit.poster,
                    role = listOfNotNull(previous.role, credit.role).flatMap { it.split(", ") }
                        .distinct().joinToString(", ").takeIf(String::isNotBlank),
                    people = previous.people + credit.people,
                    workTitles = translationContextNames(*(previous.workTitles + credit.workTitles).toTypedArray()))
            else if (credit.popularity > previous.popularity) unique[k] = credit
        }
        return unique.values.toList()
    }


    private data class BiographyParts(val body: CharSequence, val spoilers: Map<Int, CharSequence> = emptyMap()) {
        fun visible(revealed: Set<Int>): CharSequence {
            if (revealed.isEmpty() || spoilers.isEmpty()) return body
            val text = SpannableStringBuilder(body)
            val inserted = mutableSetOf<Int>()
            while (true) {
                val links = text.getSpans(0, text.length, ElevateBiographyLink::class.java)
                    .filter { it.spoilerIndex in revealed && it.spoilerIndex !in inserted }
                    .sortedByDescending { text.getSpanStart(it) }
                if (links.isEmpty()) break
                var changed = false
                for (link in links) {
                    val id = link.spoilerIndex ?: continue
                    val content = spoilers[id] ?: continue
                    val start = text.getSpanStart(link)
                    val end = text.getSpanEnd(link)
                    if (start < 0 || end <= start) continue
                    inserted.add(id)
                    changed = true
                    text.removeSpan(link)
                    text.replace(start, end, content)
                }
                // Every replacement consumes a unique spoiler; malformed links must not loop.
                if (!changed) break
            }
            return text
        }
    }

    /** Parse all spoiler contents once, without exposing them in the rendered body. */
    private fun anilistBiography(
        html: String, linkColor: Int, openInternal: (Uri, View) -> Boolean,
        reveal: (Int) -> Unit
    ): BiographyParts {
        val document = Jsoup.parseBodyFragment(html.replace(
            Regex("~!([\\s\\S]*?)!~"), "<span class=\"markdown_spoiler\">$1</span>"),
            "https://anilist.co")
        document.select("script, style, iframe, video, img").remove()
        document.select("a[href]").forEach { link ->
            link.absUrl("href").takeIf(String::isNotBlank)?.let { link.attr("href", it) }
        }
        fun render(fragmentHtml: String): CharSequence {
            val text = SpannableStringBuilder(HtmlCompat.fromHtml(
                fragmentHtml, HtmlCompat.FROM_HTML_MODE_LEGACY))
            while (text.isNotEmpty() && text.last().isWhitespace()) text.delete(text.length - 1, text.length)
            for (link in text.getSpans(0, text.length, URLSpan::class.java)) {
                val start = text.getSpanStart(link)
                val end = text.getSpanEnd(link)
                val target = link.url
                val spoiler = target.takeIf { it.startsWith("elevate-spoiler:") }
                    ?.substringAfter(':')?.toIntOrNull()
                val uri = Uri.parse(target)
                text.removeSpan(link)
                if (start >= end || (spoiler == null &&
                        (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https") ||
                            uri.host.isNullOrBlank()))) continue
                text.setSpan(object : ElevateBiographyLink(spoiler != null, spoiler) {
                    override fun onClick(widget: View) {
                        if (spoiler != null) {
                            reveal(spoiler)
                            return
                        }
                        if (openInternal(uri, widget)) return
                        try {
                            widget.context.startActivity(Intent(Intent.ACTION_VIEW, uri)
                                .addCategory(Intent.CATEGORY_BROWSABLE))
                        } catch (_: android.content.ActivityNotFoundException) {
                            com.lagradost.cloudstream3.CommonActivity.showToast("No app to open link",
                                android.widget.Toast.LENGTH_SHORT)
                        } catch (_: SecurityException) { }
                    }
                    override fun updateDrawState(ds: TextPaint) {
                        ds.color = linkColor
                        ds.isUnderlineText = false
                    }
                }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return text
        }
        val spoilers = linkedMapOf<Int, CharSequence>()
        // Inner spoilers become placeholders before extracting their outer container.
        val elements = document.select(".markdown_spoiler, [rel=spoiler]").toList()
        for ((index, element) in elements.withIndex().toList().asReversed()) {
            if (element.parent() == null) continue
            spoilers[index] = render(element.html())
            element.clearAttributes()
            element.tagName("a").attr("href", "elevate-spoiler:$index")
                .text("Spoiler (click to view)")
        }
        return BiographyParts(render(document.body().html()), spoilers)
    }

    internal class Controller(initialFragment: Fragment) {
        private var fragment = initialFragment
        private var model = ViewModelProvider(initialFragment)[ResultViewModel2::class.java]
        private var observing = false
        private var originEntryId: String? = null

        internal fun canReuse(): Boolean = !closed && dialog != null

        internal fun rebind(owner: Fragment) {
            if (fragment === owner) return
            fragment = owner
            model = ViewModelProvider(owner)[ResultViewModel2::class.java]
            originActorFocus = null // The previous result item view is no longer valid.
            originState = runCatching {
                owner.findNavController().currentBackStackEntry?.savedStateHandle
            }.getOrNull() ?: originState
        }
        private val stateKey = "elevate_actor_info_return"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main +
            CoroutineExceptionHandler { _, error ->
                Unit
            })
        private var dialog: AppCompatDialog? = null
        private var originActorFocus: View? = null
        private var originActorPosition: Int? = null
        private var focusedCreditKey: String? = null
        private var detailHandoff: ElevateActorHandoff? = null
        private var creditClickInFlight = false
        private var originState: androidx.lifecycle.SavedStateHandle? = null
        private var requestJob: kotlinx.coroutines.Job? = null
        private var preserve = false
        private var currentPerson: ElevateActorPersonRef? = null
        private var currentSource: String? = null
        private var currentOrigin: String? = null
        private var currentWorkTitles: List<String> = emptyList()
        private var scroll: ScrollView? = null
        private var bioExpanded = false
        private val creditScroll = mutableMapOf<String, Int>()
        private val aniCreditPages = intArrayOf(1, 1)
        private val actorHistory = ArrayList<JSONObject>()
        private var contentToken: Any? = null
        private var releaseContent: (() -> Unit)? = null
        private var linkJob: kotlinx.coroutines.Job? = null
        private var closed = false
        private val resumeObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) maybeRestore()
        }
        private val pageObserver = Observer<Resource<ResultData>?> { maybeRestore() }

        fun start() {
            if (closed || observing) return
            observing = true
            fragment.viewLifecycleOwner.lifecycle.addObserver(resumeObserver)
            model.page.observe(fragment.viewLifecycleOwner, pageObserver)
        }

        private fun detachObservers() {
            if (!observing) return
            observing = false
            runCatching { fragment.viewLifecycleOwner.lifecycle.removeObserver(resumeObserver) }
            model.page.removeObserver(pageObserver)
        }

        fun click(person: ElevateActorPersonRef, originCard: View? = null) {
            val page = (model.page.value as? Resource.Success<ResultData>)?.value ?: return
            originActorFocus = if (isLayout(TV)) originCard else null
            originActorPosition = if (isLayout(TV)) originCard?.let { card ->
                fragment.view?.findViewById<androidx.recyclerview.widget.RecyclerView>(
                    R.id.result_cast_items)?.let { list ->
                    list.findContainingItemView(card)?.let { list.getChildAdapterPosition(it) }?.takeIf { it >= 0 }
                }
            } else null
            actorHistory.clear()
            resetActorPosition()
            val workTitles = if (person.source == ElevateActorSource.ANILIST_CHARACTER) {
                val rows = (model.episodes.value as? Resource.Success<List<ResultEpisode>>)?.value
                val movieData = if (rows.isNullOrEmpty()) runCatching {
                    (responseField?.get(model) as? MovieLoadResponse)?.takeIf { it.url == page.url }?.dataUrl
                }.getOrNull() else null
                translationWorkTitles(page.title, ElevateMetadataSwap.presentationSync(model, page),
                    rows?.firstOrNull()?.data ?: movieData)
            } else emptyList()
            show(null, person, page.url, workTitles = workTitles)
        }

        private fun state(): androidx.lifecycle.SavedStateHandle? =
            originState ?: runCatching {
                fragment.findNavController().currentBackStackEntry?.savedStateHandle
            }.getOrNull()

        private fun resetActorPosition() {
            focusedCreditKey = null
            bioExpanded = false
            creditScroll.clear()
            aniCreditPages.fill(1)
        }

        private fun snapshot(): JSONObject? {
            val actor = currentPerson ?: return null
            val origin = currentOrigin ?: return null
            return JSONObject().apply {
                put("origin", origin)
                put("source", currentSource)
                put("id", actor.id)
                put("name", actor.name)
                put("photo", actor.photo)
                put("crew", actor.preferCrew)
                put("actorSource", actor.source.name)
                if (currentWorkTitles.isNotEmpty()) put("workTitles", JSONArray(currentWorkTitles))
                put("aniPopularPage", aniCreditPages[0])
                put("aniLatestPage", aniCreditPages[1])
                put("scroll", scroll?.scrollY ?: 0)
                put("creditScroll", JSONObject(creditScroll.toMap()))
                put("creditFocus", focusedCreditKey)
                put("expanded", bioExpanded)
            }
        }

        private fun save() {
            val current = snapshot() ?: return
            current.put("history", JSONArray(actorHistory))
            state()?.set(stateKey, current.toString())
        }

        private fun clearState() {
            state()?.remove<String>(stateKey)
        }

        private fun maybeRestore() {
            if (closed || dialog?.isShowing == true || detailHandoff?.isActive == true ||
                !fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            val page = (model.page.value as? Resource.Success<ResultData>)?.value ?: return
            val raw = state()?.get<String>(stateKey) ?: return
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
            if (obj.optString("origin") != page.url) return
            actorHistory.clear()
            obj.optJSONArray("history")?.let { history ->
                for (index in 0 until history.length()) history.optJSONObject(index)?.let(actorHistory::add)
            }
            restoreActor(obj)
        }

        private fun restoreActor(obj: JSONObject) {
            val ref = ElevateActorPersonRef(
                obj.optInt("id").takeIf { it > 0 },
                obj.optString("name"),
                obj.optString("photo").takeIf { it.isNotBlank() && it != "null" },
                obj.optBoolean("crew"),
                runCatching { ElevateActorSource.valueOf(obj.optString("actorSource")) }
                    .getOrDefault(ElevateActorSource.TMDB).let {
                        if (it == ElevateActorSource.ANILIST_STAFF && !obj.optBoolean("crew"))
                            ElevateActorSource.ANILIST_VOICE else it
                    }
            )
            aniCreditPages[0] = obj.optInt("aniPopularPage", obj.optInt("aniCreditPage", 1)).coerceAtLeast(1)
            aniCreditPages[1] = obj.optInt("aniLatestPage", obj.optInt("aniCreditPage", 1)).coerceAtLeast(1)
            bioExpanded = obj.optBoolean("expanded")
            focusedCreditKey = obj.optString("creditFocus").takeIf {
                it.isNotBlank() && it != "null"
            }
            creditScroll.clear()
            obj.optJSONObject("creditScroll")?.let { saved ->
                saved.keys().forEach { name -> creditScroll[name] = saved.optInt(name) }
            }
            val titles = obj.optJSONArray("workTitles")
            val workTitles = if (titles != null && ref.source == ElevateActorSource.ANILIST_CHARACTER)
                translationContextNames(*(0 until titles.length()).map { titles.optString(it) }.toTypedArray())
            else emptyList()
            show(obj.optString("source").takeIf { it.isNotBlank() && it != "null" },
                ref, obj.optString("origin"), obj.optInt("scroll"), workTitles)
        }

        private fun dp(n: Int): Int = (n * fragment.resources.displayMetrics.density).toInt()
        private fun label(text: String, size: Float = 15f, strong: Boolean = false,
            isolateTouch: Boolean = false) =
            (if (isolateTouch) object : TextView(fragment.requireContext()) {
                override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                    super.onTouchEvent(event)
                    return true // Never hand name-label taps to the enclosing work card.
                }
            } else TextView(fragment.requireContext())).apply {
                this.text = text
                textSize = size
                setTextColor(fragment.requireContext().colorFromAttribute(R.attr.textColor))
                if (strong) applyElevateNativeFont(bold = true)
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }

        private fun column() = LinearLayout(fragment.requireContext()).apply {
            orientation = LinearLayout.VERTICAL
        }

        private fun show(originProvider: String?, actor: ElevateActorPersonRef, origin: String, resumeY: Int = 0,
            workTitles: List<String> = emptyList()) {
            if (!fragment.isAdded || closed) return
            if (dialog?.isShowing == true && currentPerson == actor && currentSource == originProvider) return
            val activity = fragment.activity ?: return
            val previous = dialog
            val reuse = previous?.isShowing == true
            val token = Any()
            contentToken = token
            val originEntry = runCatching {
                fragment.findNavController().currentBackStackEntry
            }.getOrNull()
            originState = originEntry?.savedStateHandle
            originEntryId = originEntry?.id
            requestJob?.cancel()
            requestJob = null
            linkJob?.cancel()
            linkJob = null
            releaseContent?.invoke()
            releaseContent = null
            detailHandoff = null
            preserve = true
            if (!reuse) previous?.dismiss()
            currentPerson = actor
            currentSource = originProvider
            currentOrigin = origin
            currentWorkTitles = if (actor.source == ElevateActorSource.ANILIST_CHARACTER) workTitles else emptyList()
            preserve = false

            // Keep the same opaque window when following an actor link or returning to its parent.
            val windowDialog = if (reuse) previous!! else object : AppCompatDialog(activity, R.style.DialogFullscreen) {
                override fun dismiss() {
                    if (dialog === this && !preserve && !closed && actorHistory.isNotEmpty() &&
                        detailHandoff?.isActive != true) {
                        restoreActor(actorHistory.removeAt(actorHistory.lastIndex))
                        return
                    }
                    super.dismiss()
                }
            }
            fun isCurrent() = dialog === windowDialog && contentToken === token
            // Decode a TMDB credit poster once for every Popular/Latest occurrence.
            // Each card retains its own ImageView, focus and custom-poster overlay.
            val nativePosterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val nativePosterFlights = mutableMapOf<String, Deferred<coil3.Image?>>()
            val nativePrefetched = HashSet<String>()
            val customPrefetched = HashSet<String>()
            fun nativePosterUrl(credit: Credit): String? =
                if (credit.anilist) credit.poster else credit.poster?.takeIf { it.startsWith("/") }
                    ?.let { "https://image.tmdb.org/t/p/w600_and_h900_bestv2$it" }
            fun requestNativePoster(url: String): Deferred<coil3.Image?> =
                nativePosterFlights[url] ?: nativePosterScope.async(Dispatchers.IO) {
                    val request = ImageRequest.Builder(activity.applicationContext)
                        .data(url).size(dp(114), dp(180))
                        .httpHeaders(NetworkHeaders.Builder().apply {
                            this["User-Agent"] = USER_AGENT
                        }.build()).build()
                    val result = MetaTrace.timed("ACTOR_POSTER_DECODE", url.hashCode().toString()) { SingletonImageLoader.get(activity.applicationContext)
                        .execute(request) as? SuccessResult }
                    result?.image
                }.also { flight ->
                    nativePosterFlights[url] = flight
                    flight.invokeOnCompletion {
                        nativePosterScope.launch {
                            if (nativePosterFlights[url] === flight) nativePosterFlights.remove(url)
                        }
                    }
                }
            fun prefetchNative(entries: List<Credit>, end: Int) {
                entries.take(end).forEach { credit ->
                    nativePosterUrl(credit)?.let { url ->
                        if (nativePrefetched.add(url)) nativePosterScope.launch {
                            try { requestNativePoster(url).await() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* An on-screen card can retry. */ }
                        }
                    }
                }
            }
            suspend fun posterIds(credit: Credit): PosterIds {
                val movie = credit.media == "movie"
                if (!credit.anilist) return PosterIds(tmdb = credit.id.toString()).preferImdb(movie, "ACTOR_CREDIT_POSTER")
                val id = credit.id.toString()
                val mapped = ElevateAnimeIdResolver.resolve("anilist", id)
                return PosterIds(imdb = mapped?.imdb, tmdb = mapped?.tmdb,
                    mal = mapped?.mal, anilist = id, kitsu = mapped?.kitsu).preferImdb(movie, "ACTOR_CREDIT_POSTER")
            }

            fun ImageView.loadSharedNativePoster(url: String?, credit: Credit) {
                setImageResource(R.drawable.default_cover)
                val image = this
                val initial = drawable
                if (!url.isNullOrBlank()) nativePrefetched.add(url)
                // A cached decode can finish before the card is attached to its strip.
                // Start display work only after attachment, including duplicate credit cards.
                image.doOnAttach {
                    val flight = url?.let(::requestNativePoster)
                    nativePosterScope.launch {
                        try {
                            val decoded = flight?.await()
                            if (decoded != null && isCurrent() &&
                                image.drawable === initial && image.isAttachedToWindow)
                                image.setImageDrawable(decoded.asDrawable(resources))
                        } catch (cancelled: CancellationException) { throw cancelled }
                          catch (_: Exception) { /* Keep native placeholder on failure. */ }

                        // Custom Posters is independent of the Actor Information toggle.
                        if (!isCurrent() || !image.isAttachedToWindow ||
                            !ElevateFeaturePrefs.enabled(activity, ElevateFeature.LIBRARY_POSTERS))
                            return@launch
                        val config = LibraryPosterPrefs.get(activity)
                        if (!config.ready) return@launch
                        val movie = credit.media == "movie"
                        val version = if (config.service == PosterService.XRDB)
                            withContext(Dispatchers.IO) { ElevateXrdbVersion.resolve(config) }
                        else null
                        suspend fun display(poster: String): Boolean {
                            val result = PosterWipe.load(image, poster) {
                                isCurrent() && image.isAttachedToWindow &&
                                    ElevateFeaturePrefs.enabled(activity, ElevateFeature.LIBRARY_POSTERS) &&
                                    LibraryPosterPrefs.get(activity) == config
                            }
                            return result.success || result.error == "stale"
                        }
                        val direct = if (credit.anilist && config.service == PosterService.XRDB)
                            config.image(PosterIds(anilist = credit.id.toString()), movie, version,
                                "anilist:${credit.id}") else null
                        if (direct != null && display(direct)) return@launch
                        val ids = withContext(Dispatchers.IO) { posterIds(credit) }
                        val primary = config.image(ids, movie, version)
                        val fallback = if (ids.imdb != null)
                            config.image(ids.copy(imdb = null), movie, version)
                        else null
                        for (poster in listOfNotNull(primary, fallback).distinct()) {
                            if (poster != direct && display(poster)) break
                        }
                    }
                }
            }
            val scrollListeners = mutableListOf<Pair<View, ViewTreeObserver.OnScrollChangedListener>>()
            var focusedCreditView: View? = null
            val navigation = (activity.supportFragmentManager
                .findFragmentById(R.id.nav_host_fragment) as? NavHostFragment)?.navController
            val handoff = ElevateActorHandoff(
                activity, windowDialog, navigation,
                onLeave = {
                    if (isCurrent()) {
                        actorHistory.clear()
                        preserve = false
                        windowDialog.dismiss()
                    }
                },
                onReturnStart = {
                    // hide() does not necessarily reset isShowing; always call show() to unhide.
                    if (!closed && isCurrent()) windowDialog.show()
                },
                onReturn = {
                    if (!isCurrent()) Unit
                    else if (closed) {
                        preserve = true
                        windowDialog.dismiss()
                    } else {
                        windowDialog.show()
                        focusedCreditView?.takeIf { it.isAttachedToWindow }?.let { focus ->
                            focus.post {
                                if (isCurrent() && windowDialog.isShowing &&
                                    focus.isAttachedToWindow && focus.isShown)
                                    focus.requestFocus()
                            }
                        }
                    }
                },
                onReady = {
                    if (closed && isCurrent()) {
                        preserve = true
                        windowDialog.dismiss()
                    }
                },
                preserveNestedNavigation = true
            )
            detailHandoff = handoff
            val originalBack = fragment.view?.findViewById<View>(R.id.result_back)
                ?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
            val backScreen = originalBack?.let { original ->
                IntArray(2).also { original.getLocationOnScreen(it) }
            }
            val root = column().apply {
                setBackgroundColor(activity.colorFromAttribute(R.attr.primaryBlackBackground))
                setPadding(0, 0, 0, dp(20))
            }
            val heading = FrameLayout(activity)
            val back = ImageView(activity).apply {
                setImageResource(R.drawable.ic_baseline_arrow_back_24)
                imageTintList = ColorStateList.valueOf(activity.colorFromAttribute(R.attr.white))
                contentDescription = activity.getString(R.string.go_back)
                isFocusable = true
                isClickable = true
                val ripple = TypedValue()
                if (activity.theme.resolveAttribute(
                        android.R.attr.selectableItemBackgroundBorderless, ripple, true
                    ) && ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
                if (isLayout(TV)) foreground = elevateActorOutlinedForeground(this, null)
                setOnClickListener { windowDialog.dismiss() }
            }
            heading.addView(back, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.START))
            root.addView(heading, LinearLayout.LayoutParams(-1, dp(50)))

            val scroller = ScrollView(activity).apply {
                isFillViewport = true
                setPadding(dp(10), 0, dp(10), 0)
            }
            scroll = scroller
            val wide = fragment.resources.configuration.screenWidthDp >= 900
            val body = LinearLayout(activity).apply {
                orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            val bodyFrame = FrameLayout(activity)
            bodyFrame.addView(body, FrameLayout.LayoutParams(-1, -2))
            val skeleton = ElevateActorLoading(activity, 3)
            bodyFrame.addView(skeleton, FrameLayout.LayoutParams(-1, -1))
            body.visibility = View.INVISIBLE
            skeleton.loading(true)
            scroller.addView(bodyFrame)
            root.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
            fun revealBody() {
                body.doOnPreDraw {
                    if (isCurrent()) {
                        body.visibility = View.VISIBLE
                        skeleton.loading(false)
                        if (isLayout(TV)) focusedCreditView?.takeIf {
                            it.isAttachedToWindow && it.isShown
                        }?.requestFocus()
                    }
                }
            }
            val profileRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            val portraitHolder = CardView(activity).apply {
                radius = dp(35).toFloat()
                setCardBackgroundColor(activity.colorFromAttribute(R.attr.primaryGrayBackground))
                addView(ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    foreground = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(dp(2), androidx.core.content.ContextCompat.getColor(
                            activity, R.color.white_attr_20))
                    }
                    actor.photo?.let { loadImage(it) }
                }, ViewGroup.LayoutParams(-1, -1))
            }

            profileRow.addView(portraitHolder, LinearLayout.LayoutParams(dp(70), dp(70)).apply {
                topMargin = dp(12)
            })
            fun fact(text: String) = label(text, 16f).apply {
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }
            val details = column()

            val actorNameLabel = label(actor.name, 24f, true)
            details.addView(actorNameLabel)
            profileRow.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
            var profileLoaded = false
            var extraProfileFacts = 0
            details.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (!profileLoaded || !isCurrent()) return@addOnLayoutChangeListener

                val maxDiameter = (profileRow.width - dp(140)).coerceAtLeast(dp(70))

                val lastCoreFact = details.getChildAt((details.childCount - 1 - extraProfileFacts).coerceAtLeast(0))
                val lastPadding = (lastCoreFact as? TextView)?.paddingBottom ?: 0
                val coreHeight = if (extraProfileFacts == 0) details.height else lastCoreFact?.bottom ?: details.height
                val diameter = (coreHeight - dp(12) - lastPadding)
                    .coerceIn(dp(70), maxDiameter)
                val params = portraitHolder.layoutParams
                if (params.width != diameter || params.height != diameter) {
                    params.width = diameter
                    params.height = diameter
                    portraitHolder.layoutParams = params
                    portraitHolder.radius = diameter / 2f
                }
            }
            val aboutPane = column()
            aboutPane.addView(profileRow)
            val biography = label("Loading biography…")
            val toggle = label("More", 13f, true).apply {
                visibility = View.GONE
                isClickable = true
                isFocusable = true
                foreground = elevateActorOutlinedForeground(this)
            }

            var biographyReady = false
            fun updateBiographyToggle() {
                if (!biographyReady || !isCurrent()) return
                val contentWidth = biography.width - biography.compoundPaddingLeft -
                    biography.compoundPaddingRight
                if (contentWidth <= 0) return
                val text = biography.text
                val fullLines = StaticLayout.Builder.obtain(
                    text, 0, text.length, biography.paint, contentWidth
                ).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(biography.includeFontPadding)
                    .setLineSpacing(biography.lineSpacingExtra, biography.lineSpacingMultiplier)
                    .setBreakStrategy(biography.breakStrategy)
                    .setHyphenationFrequency(biography.hyphenationFrequency)
                    .build().lineCount
                val configuration = fragment.resources.configuration
                val collapsedLines = if (
                    configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
                    configuration.smallestScreenWidthDp < 600 && !isLayout(TV or EMULATOR)
                ) 8 else 20
                val truncated = fullLines > collapsedLines
                if (!truncated) bioExpanded = false
                biography.maxLines = if (truncated && !bioExpanded) collapsedLines else Int.MAX_VALUE
                toggle.visibility = if (truncated) View.VISIBLE else View.GONE
                toggle.text = if (bioExpanded) "Less" else "More"
            }
            biography.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft) updateBiographyToggle()
            }
            toggle.setOnClickListener {
                bioExpanded = !bioExpanded
                updateBiographyToggle()
                save()
            }
            aboutPane.addView(biography)
            aboutPane.addView(toggle)

            body.addView(aboutPane, if (wide) LinearLayout.LayoutParams(0, -2, 1f)
                else LinearLayout.LayoutParams(-1, -2))
            val filmArea = column()
            body.addView(filmArea, if (wide) LinearLayout.LayoutParams(0, -2, 3f)
                else LinearLayout.LayoutParams(-1, -2))
            root.doOnPreDraw {
                if (!isCurrent()) return@doOnPreDraw
                val rootScreen = IntArray(2).also { root.getLocationOnScreen(it) }
                val left = backScreen?.get(0)?.minus(rootScreen[0])?.coerceAtLeast(0) ?: dp(15)
                val statusTop = ViewCompat.getRootWindowInsets(root)
                    ?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
                val safeTop = (statusTop - rootScreen[1]).coerceAtLeast(0)
                val top = (backScreen?.get(1)?.minus(rootScreen[1])
                    ?: safeTop + dp(8)).coerceAtLeast(safeTop)
                (back.layoutParams as FrameLayout.LayoutParams).apply {
                    leftMargin = left
                    topMargin = top
                    back.layoutParams = this
                }
                (heading.layoutParams as LinearLayout.LayoutParams).apply {
                    height = (top + dp(42)).coerceAtLeast(dp(50))
                    heading.layoutParams = this
                }
            }
            if (!reuse) windowDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            var descriptionJob: kotlinx.coroutines.Job? = null
            var refreshDescription: (() -> Unit)? = null
            fun clearDescription() {
                descriptionJob?.cancel()
                descriptionJob = null
                refreshDescription?.let { descriptionRefresh.remove(it) }
                refreshDescription = null
            }
            val pageJobs = arrayOfNulls<kotlinx.coroutines.Job>(2)
            fun cancelPages() {
                pageJobs.forEach { it?.cancel() }
                pageJobs.fill(null)
            }
            releaseContent = {
                clearDescription()
                cancelPages()
                scrollListeners.forEach { (view, listener) ->
                    view.viewTreeObserver.takeIf { it.isAlive }?.removeOnScrollChangedListener(listener)
                }
                scrollListeners.clear()
                nativePosterScope.cancel()
                handoff.close()
                if (detailHandoff === handoff) detailHandoff = null
                skeleton.loading(false)
            }
            windowDialog.setOnDismissListener {
                if (!isCurrent()) return@setOnDismissListener
                forgetController(activity, originEntryId, this@Controller)
                contentToken = null
                releaseContent?.invoke()
                releaseContent = null
                requestJob?.cancel()
                requestJob = null
                linkJob?.cancel()
                linkJob = null
                dialog = null
                scroll = null
                if (!preserve && !closed) {
                    clearState()
                    val focusTarget = originActorFocus?.takeIf { it.isAttachedToWindow }
                        ?: originActorPosition?.let { position ->
                            fragment.view?.findViewById<androidx.recyclerview.widget.RecyclerView>(
                                R.id.result_cast_items)
                                ?.findViewHolderForAdapterPosition(position)?.itemView?.let { card ->
                                    if (actor.source == ElevateActorSource.TMDB) card
                                    else card.findViewById<View>(R.id.voice_actor_image_holder2)
                                }
                        }
                    focusTarget?.let { focus ->
                        focus.post {
                            if (fragment.isResumed && dialog == null &&
                                navigation?.currentDestination?.id == R.id.navigation_results_tv &&
                                focus.isAttachedToWindow && focus.isShown && focus.isFocusable)
                                focus.requestFocus()
                        }
                    }
                    originActorFocus = null
                    originActorPosition = null
                }
            }
            dialog = windowDialog
            windowDialog.setContentView(root)
            if (!reuse) windowDialog.show()
            windowDialog.window?.setLayout(-1, -1)
            if (isLayout(TV)) back.requestFocus()
            save()
            scroller.post { scroller.scrollTo(0, resumeY) }
            val scrollerListener = ViewTreeObserver.OnScrollChangedListener {
                if (isCurrent()) save()
            }
            scroller.viewTreeObserver.addOnScrollChangedListener(scrollerListener)
            scrollListeners.add(scroller to scrollerListener)

            val anilist = actor.source != ElevateActorSource.TMDB
            if (actor.id == null) {
                biography.text = "Person ID unavailable for this actor."
                revealBody()
                return
            }
            val (key, language) = configuration(fragment.requireContext())
            if (!anilist && key.isBlank()) {
                biography.text = "CloudStream TMDB API key is unavailable."
                revealBody()
                return
            }
            fun showError(target: LinearLayout?, message: String, retry: () -> Unit) {
                val container = target ?: body
                container.addView(label(message))
                container.addView(label("Retry", 15f, true).apply {
                    isClickable = true
                    isFocusable = true
                    foreground = elevateActorOutlinedForeground(this)
                    setOnClickListener { retry() }
                })
            }
            var ticket = 0
            fun begin() {
                requestJob?.cancel()
                clearDescription()
                cancelPages()
                // Remove obsolete strip observers only on a full retry, not on pagination.
                val iterator = scrollListeners.iterator()
                while (iterator.hasNext()) {
                    val (view, listener) = iterator.next()
                    if (view !== scroller) {
                        view.viewTreeObserver.takeIf { it.isAlive }?.removeOnScrollChangedListener(listener)
                        iterator.remove()
                    }
                }
                ticket++
                val generation = ticket
                var creditsInsertAt = 1
                profileLoaded = false
                extraProfileFacts = 0
                skeleton.loading(true)
                body.visibility = View.INVISIBLE
                details.removeViews(1, details.childCount - 1)
                biographyReady = false
                biography.text = "Loading biography…"
                toggle.visibility = View.GONE
                filmArea.removeAllViews()
                filmArea.tag = null
                filmArea.addView(label("Loading credits…"))
                requestJob = scope.launch {
                    val personTrace = "${actor.source}:${actor.id}:$generation"
                    MetaTrace.log("ACTOR_DIALOG", "key=$personTrace event=START")
                    val initial = if (anilist) MetaTrace.timed("ACTOR_INITIAL", personTrace) { initialAniList(actor.id, language, actor.source) } else null
                    suspend fun loadProfile(initialResult: Result<JSONObject>? = null): Result<JSONObject> {
                        return try {
                            val first = if (initialResult != null)
                                initialResult.getOrThrow().optJSONObject("profile")
                                    ?: error("AniList profile unavailable")
                            else cached(actor.id, "", language, if (anilist) "" else key, actor.source)
                            val bio = first.optString("biography")
                            if (!anilist && bio.isBlank() && !language.startsWith("en", true)) {
                                val english = runCatching { cached(actor.id, "", "en-US", key) }.getOrNull()
                                if (english != null && english.optString("biography").isNotBlank())
                                    first.put("biography", english.optString("biography"))
                            }
                            Result.success(first)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Result.failure<JSONObject>(e) }
                    }
                    suspend fun loadWork(initialResult: Result<JSONObject>? = null): Result<JSONObject> {
                        return try {
                            if (!anilist) Result.success(cached(actor.id, "/combined_credits", language, key))
                            else {
                                val first = if (initialResult != null)
                                    initialResult.getOrThrow().optJSONObject("credits")
                                        ?: error("AniList credits unavailable")
                                else cached(actor.id, "/combined_credits:1", "", "", actor.source)
                                val merged = first.optJSONArray("cast") ?: JSONArray()
                                val more = BooleanArray(2) { first.optBoolean(creditMoreKey(it)) }
                                for (order in 0..1) {
                                    val target = aniCreditPages[order]
                                    for (page in 2..target) {
                                        if (!more[order]) break
                                        val chunk = cached(actor.id, creditEndpoint(order, page), "", "", actor.source)
                                        val items = chunk.optJSONArray("cast") ?: JSONArray()
                                        for (n in 0 until items.length()) merged.put(items.get(n))
                                        more[order] = chunk.optBoolean(creditMoreKey(order))
                                    }
                                }
                                Result.success(creditPage(merged, more[0], more[1]))
                            }
                        }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Result.failure<JSONObject>(e) }
                    }
                    val profile = async(Dispatchers.IO) { loadProfile(initial) }
                    val work = async(Dispatchers.IO) { loadWork(initial) }
                    var summaryView: TextView? = null
                    fun renderProfile(personResult: Result<JSONObject>) {
                        clearDescription()
                        val summary = summaryView
                        details.removeViews(1, details.childCount - 1)
                        personResult.onSuccess { info ->
                            actorNameLabel.text = creditPersonName(info) ?: actor.name
                            if (anilist && actor.photo.isNullOrBlank()) {
                                info.optString("photo").takeIf { it.isNotBlank() && it != "null" }?.let { photo ->
                                    (portraitHolder.getChildAt(0) as? ImageView)?.loadImage(photo)
                                    currentPerson = currentPerson?.copy(photo = photo)
                                }
                            }
                            val birth = info.optString("birthday").takeIf { it.isNotBlank() && it != "null" }
                            val death = info.optString("deathday").takeIf { it.isNotBlank() && it != "null" }
                            val place = info.optString("place_of_birth").takeIf { it.isNotBlank() && it != "null" }
                            val known = info.optString("known_for_department").takeIf { it.isNotBlank() && it != "null" }
                            creditsInsertAt = if (known != null) 2 else 1
                            val age = if (anilist) info.optString("age").takeIf { it.isNotBlank() && it != "null" } else null
                            listOfNotNull(known?.let { "Known for: " + it },
                                birth?.let { "Born: " + it + (if (anilist) age?.let { a -> " ($a)" }.orEmpty() else ageText(it, death)) },
                                death?.let { "Died: " + it },
                                place).forEach { details.addView(fact(it)) }
                            if (anilist) {
                                val extras = listOfNotNull(age?.takeIf { birth == null }?.let { "Age: $it" },
                                    info.optString("blood_type").takeIf { it.isNotBlank() && it != "null" }?.let { "Blood type: $it" },
                                    info.optString("years_active").takeIf { it.isNotBlank() && it != "null" }?.let { "Years active: $it" })
                                extraProfileFacts = extras.size
                                extras.forEach { details.addView(fact(it)) }
                            }
                            profileLoaded = true
                            val rawAbout = info.optString("biography").takeIf { it.isNotBlank() && it != "null" }
                            val about = rawAbout ?: "No biography available."
                            val translateAbout = rawAbout != null
                            val revealed = mutableSetOf<Int>()
                            lateinit var displayBiography: () -> Unit
                            val original = if (anilist) anilistBiography(about,
                                activity.colorFromAttribute(R.attr.colorPrimary),
                                { uri, view -> openAniListLink(uri, view) }) { index ->
                                if (revealed.add(index)) displayBiography()
                            } else BiographyParts(about)
                            var displayed = original
                            displayBiography = {
                                if (isCurrent() && generation == ticket) {
                                    biography.text = displayed.visible(revealed)
                                    updateBiographyToggle()
                                }
                            }
                            if (anilist) biography.movementMethod = LinkMovementMethod.getInstance()
                            fun renderBiography() {
                                descriptionJob?.cancel()
                                descriptionJob = null
                                if (!isCurrent() || generation != ticket) return
                                displayed = original
                                displayBiography()
                                if (!translateAbout) return
                                val translator = descriptionTranslator ?: return
                                val target = translator.targetLanguage() ?: return
                                val reference = if (translator.usesContext) TranslationContext(
                                    workTitles = currentWorkTitles,
                                    personNames = translationContextNames(actor.name, creditPersonName(info),
                                        info.optString("name"), info.optString("original_name"), info.optString("originalName"),
                                        info.optString("full_name")),
                                    personType = when (actor.source) {
                                        ElevateActorSource.ANILIST_CHARACTER -> "character"
                                        ElevateActorSource.ANILIST_VOICE -> "voice_actor"
                                        ElevateActorSource.ANILIST_STAFF -> "staff"
                                        ElevateActorSource.TMDB -> if (actor.preferCrew) "staff" else "actor"
                                    }
                                ) else null
                                descriptionJob = scope.launch {
                                    // Translate the body and every hidden section at initial render.
                                    // Plain spoiler sections share one batch; styled sections use the
                                    // existing span-preserving translator. Revealing never calls this.
                                    val translated = coroutineScope {
                                        val body = async {
                                            translateProfileDescription(original.body, translator, target, reference)
                                                ?: original.body
                                        }
                                        val plain = original.spoilers.filterValues { part ->
                                            part !is Spanned || part.getSpans(0, part.length, Any::class.java).isEmpty()
                                        }
                                        val plainJob = async {
                                            try {
                                                translatePlainProfileDescriptions(plain, translator, target, reference)
                                            } catch (cancelled: CancellationException) { throw cancelled }
                                            catch (_: Exception) { plain }
                                        }
                                        val styled = original.spoilers.filterKeys { it !in plain }.map { (id, part) ->
                                            async { id to (translateProfileDescription(part, translator, target, reference) ?: part) }
                                        }
                                        BiographyParts(body.await(), plainJob.await() + styled.awaitAll().toMap())
                                    }
                                    if (isCurrent() && generation == ticket &&
                                        descriptionTranslator === translator && translator.targetLanguage() == target) {
                                        displayed = translated
                                        displayBiography()
                                        biography.doOnPreDraw {
                                            if (isCurrent() && generation == ticket) updateBiographyToggle()
                                        }
                                    }
                                }
                            }
                            if (translateAbout) {
                                refreshDescription = {
                                    renderBiography()
                                    updateBiographyToggle()
                                }
                                descriptionRefresh.add(checkNotNull(refreshDescription))
                            }
                            renderBiography()
                            biographyReady = true
                            updateBiographyToggle()
                            biography.doOnPreDraw {
                                if (isCurrent() && generation == ticket)
                                    updateBiographyToggle()
                            }
                        }.onFailure { error ->
                            if (anilist) android.util.Log.w("ElevateAniListLink",
                                "phase=PROFILE id=${actor.id} source=${actor.source}", error)
                            profileLoaded = true
                            biography.text = "Biography unavailable: " + (error.message ?: "Network error")
                            details.addView(label("Retry profile", 14f, true).apply {
                                isClickable = true
                                isFocusable = true
                                foreground = elevateActorOutlinedForeground(this)
                                setOnClickListener {
                                    if (!anilist) begin()
                                    else if (requestJob?.isActive != true) {
                                        isEnabled = false
                                        requestJob = scope.launch {
                                            val result = loadProfile()
                                            if (isCurrent() && generation == ticket)
                                                renderProfile(result)
                                        }
                                    }
                                }
                            })
                        }
                        summary?.let { details.addView(it, creditsInsertAt.coerceAtMost(details.childCount)) }
                    }
                    val personResult = profile.await()
                    if (!isCurrent() || generation != ticket) return@launch
                    MetaTrace.timed("ACTOR_PROFILE_RENDER", personTrace) { renderProfile(personResult) }
                    val workResult = MetaTrace.timed("ACTOR_WORK_WAIT", personTrace) { work.await() }
                    if (!isCurrent() || generation != ticket) return@launch
                    filmArea.removeAllViews()
                    val sectionUpdates = linkedMapOf<String, (List<Credit>) -> Unit>()
                    val retryPages = arrayOfNulls<TextView>(2)
                    val rowCounts = IntArray(2)
                    val fillTargets = IntArray(2)
                    var requestNextPage: (String) -> Unit = {}
                    var noCredits: TextView? = null
                    var currentWork: JSONObject? = null
                    lateinit var renderWork: (JSONObject, Int?) -> Unit
                    renderWork = { workData, changedOrder ->
                        currentWork = workData
                        val all = credits(workData, actor.preferCrew, anilist)
                        if (all.isNotEmpty()) {

                            val counted = all.distinctBy(Credit::id)
                            val firstYear = counted.mapNotNull { credit ->
                                credit.date?.take(4)?.toIntOrNull()
                            }.minOrNull()
                            val summary = "${counted.size}${if (anilist && workData.optBoolean("hasNextPage")) "+" else ""} ${if (counted.size == 1) "title" else "titles"}" +
                                (firstYear?.let { " · since $it" } ?: "")
                            val existing = summaryView
                            if (existing != null) existing.text = summary
                            else summaryView = fact(summary).also { details.addView(it, creditsInsertAt) }
                        }
                        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                        val popular = if (anilist) credits(workData, actor.preferCrew, true, 0)
                            else all.sortedByDescending(Credit::popularity)
                        val byDate = if (anilist) credits(workData, actor.preferCrew, true, 1) else all
                        val latest = byDate.filter { item ->
                            if (anilist) item.status == "RELEASING" || item.status == "FINISHED" ||
                                item.status == "HIATUS"
                            else item.date != null && item.date <= today
                        }.let { if (anilist) it else it.sortedByDescending(Credit::date) }
                        rowCounts[0] = popular.size
                        rowCounts[1] = latest.size
                        val upcoming = byDate.filter { item ->
                            if (anilist) item.status == "NOT_YET_RELEASED"
                            else item.date != null && item.date > today
                        }.sortedWith(if (anilist)
                            compareByDescending<Credit> { it.date == null }.thenByDescending { it.date }
                        else compareBy<Credit> { it.date == null }.thenBy { it.date })
                        if (all.isEmpty() && noCredits == null)
                            noCredits = label("No credits available.").also { filmArea.addView(it, 0) }
                        else if (all.isNotEmpty()) {
                            noCredits?.let { filmArea.removeView(it) }
                            noCredits = null
                        }
                        val preloadSections = mutableListOf<() -> Unit>()
                        fun preparePosters(entries: List<Credit>, shown: Int) {
                            val end = (shown + 32).coerceAtMost(entries.size)
                            prefetchNative(entries, end)
                            if (anilist || !ElevateFeaturePrefs.enabled(activity, ElevateFeature.LIBRARY_POSTERS))
                                return
                            val config = LibraryPosterPrefs.get(activity)
                            if (!config.ready) return
                            entries.take(end).forEach { credit ->
                                val identity = "${credit.media}:${credit.id}"
                                if (!customPrefetched.add(identity)) return@forEach
                                nativePosterScope.launch {
                                    val movie = credit.media == "movie"
                                    val ids = withContext(Dispatchers.IO) {
                                        PosterIds(tmdb = credit.id.toString()).preferImdb(movie, "ACTOR_CREDIT_POSTER")
                                    }
                                    val version = if (config.service == PosterService.XRDB)
                                        withContext(Dispatchers.IO) { ElevateXrdbVersion.resolve(config) }
                                    else null
                                    val poster = config.image(ids, movie, version) ?: return@launch
                                    if (isCurrent() &&
                                        ElevateFeaturePrefs.enabled(activity, ElevateFeature.LIBRARY_POSTERS) &&
                                        LibraryPosterPrefs.get(activity) == config)
                                        PosterWipe.prefetch(activity, poster, dp(114), dp(180))
                                }
                            }
                        }
                        val sections = listOf("Popular" to popular, "Latest" to latest, "Upcoming" to upcoming)
                        sections.forEachIndexed { index, (title, newEntries) ->
                            if (changedOrder != null && changedOrder != (if (index == 0) 0 else 1))
                                return@forEachIndexed
                            val update = sectionUpdates[title]
                            if (update != null) {
                                update(newEntries)
                            } else if (newEntries.isNotEmpty()) {
                                var entries = newEntries
                                val insertAt = sections.take(index).count { sectionUpdates.containsKey(it.first) } * 2
                                filmArea.addView(label(title, 19f, true), insertAt)
                                lateinit var requestMore: () -> Unit
                                val strip = HorizontalScrollView(activity)
                                val row = LinearLayout(activity).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    // HorizontalScrollView measures its child with UNSPECIFIED width:
                                    // LayoutParams.width is ignored, but minimumWidth is honored.
                                    minimumWidth = entries.size * dp(124)
                                }
                                var shown = 0
                                fun renderCards(targetCount: Int) {
                                    val target = targetCount.coerceAtMost(entries.size)
                                    shown = target
                                    for (position in 0 until target) {
                                        val credit = entries[position]
                                        if (row.getChildAt(position)?.tag == credit) continue
                                        val existing = (position until row.childCount).firstOrNull {
                                            row.getChildAt(it).tag == credit
                                        }
                                        if (existing != null) {
                                            val card = row.getChildAt(existing)
                                            val params = card.layoutParams
                                            row.removeViewAt(existing)
                                            row.addView(card, position, params)
                                            continue
                                        }
                                        val card = column().apply {
                                            tag = credit
                                            setPadding(dp(5), dp(3), dp(5), dp(8))
                                        }

                                        val focusKey = "${title}:${credit.media}:${credit.id}"
                                        val posterHolder = CardView(activity).apply {
                                            radius = activity.resources.getDimension(R.dimen.rounded_image_radius)
                                            cardElevation = 0f
                                            setCardBackgroundColor(activity.colorFromAttribute(R.attr.primaryGrayBackground))
                                            isFocusable = true
                                            if (isLayout(TV)) {
                                                foreground = elevateActorOutlinedForeground(this, null)
                                                if (focusedCreditKey == focusKey) focusedCreditView = this
                                            }
                                            setOnClickListener {
                                                if (isLayout(TV)) {
                                                    focusedCreditKey = focusKey
                                                    focusedCreditView = it
                                                }
                                                try {
                                                    openCredit(credit, it)
                                                } catch (error: Throwable) {
                                                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                                                }
                                            }
                                            if (isLayout(TV)) setOnFocusChangeListener { focusedView, focused ->
                                                val threshold = shown - if (shown < entries.size) 4 else 1
                                                if (focused && row.indexOfChild(card) >= threshold) focusedView.post {
                                                    if (isCurrent() && focusedView.isAttachedToWindow && focusedView.hasFocus())
                                                        requestMore()
                                                }
                                            }
                                            addView(ImageView(activity).apply {
                                                scaleType = ImageView.ScaleType.CENTER_CROP
                                                isDuplicateParentStateEnabled = true
                                                foreground = elevateActorPressedForeground(this)
                                                val url = nativePosterUrl(credit)
                                                // Standard TMDB artwork identity, independent of any plugin settings.
                                                loadSharedNativePoster(url, credit)
                                            }, ViewGroup.LayoutParams(-1, -1))
                                        }

                                        val posterWidth = dp(114)
                                        card.addView(posterHolder, LinearLayout.LayoutParams(posterWidth, dp(180)))
                                        card.addView(label(credit.title, 13f).apply {
                                            maxLines = 2
                                            ellipsize = android.text.TextUtils.TruncateAt.END
                                            setPadding(0, dp(6), 0, 0)
                                        }, LinearLayout.LayoutParams(posterWidth, -2))
                                        card.addView(label((credit.date?.take(4) ?: "") +
                                            (if (credit.media == "movie") " · Movie" else " · Series"), 11f).apply {
                                            setPadding(0, dp(6), 0, 0)
                                        }, LinearLayout.LayoutParams(posterWidth, -2))
                                        if (credit.role != null || credit.people.isNotEmpty()) {
                                            val role = if (actor.source == ElevateActorSource.ANILIST_CHARACTER)
                                                credit.role.orEmpty().split(", ").joinToString(", ") {
                                                    when (it) {
                                                        "MAIN" -> activity.getString(R.string.actor_main)
                                                        "SUPPORTING" -> activity.getString(R.string.actor_supporting)
                                                        "BACKGROUND" -> activity.getString(R.string.actor_background)
                                                        else -> it
                                                    }
                                                }
                                            else credit.role.orEmpty()
                                            card.addView(label(role, 11f,
                                                isolateTouch = credit.people.isNotEmpty()).apply {
                                                setPadding(0, dp(4), 0, 0)
                                                if (credit.people.isEmpty()) maxLines = 2
                                                else {
                                                    val kind = if (actor.source == ElevateActorSource.ANILIST_VOICE) "character" else "staff"
                                                    val linkColor = activity.colorFromAttribute(R.attr.colorPrimary)
                                                    val names = SpannableStringBuilder(role)
                                                    credit.people.forEach { (id, name) ->
                                                        if (names.isNotEmpty()) names.append(", ")
                                                        val start = names.length
                                                        names.append(name)
                                                        names.setSpan(object : ClickableSpan() {
                                                            override fun onClick(widget: View) {
                                                                if (!isCurrent()) return
                                                                focusedCreditKey = "${title}:${credit.media}:${credit.id}"
                                                                focusedCreditView = posterHolder
                                                                openAniListLink(Uri.parse("https://anilist.co/$kind/$id"), widget,
                                                                    voice = kind == "staff", knownName = name,
                                                                    workTitles = credit.workTitles)
                                                            }
                                                            override fun updateDrawState(ds: TextPaint) {
                                                                ds.color = linkColor
                                                                ds.isUnderlineText = false
                                                            }
                                                        }, start, names.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                                                    }
                                                    text = names
                                                    movementMethod = LinkMovementMethod.getInstance()
                                                }
                                            }, LinearLayout.LayoutParams(posterWidth, -2))
                                        }
                                        row.addView(card, position, LinearLayout.LayoutParams(dp(124), -2))
                                    }
                                    while (row.childCount > target) row.removeViewAt(row.childCount - 1)
                                }
                                val restoreX = creditScroll[title] ?: 0
                                renderCards((restoreX / dp(124) + 12).coerceAtLeast(12))
                                requestMore = {
                                    if (isCurrent()) {
                                        if (shown < entries.size) {
                                            renderCards(shown + 12)
                                            preparePosters(entries, shown)
                                        } else if (title != "Upcoming" && strip.scrollX > 0 &&
                                            strip.scrollX + strip.width >= entries.size * dp(124))
                                            requestNextPage(title)
                                    }
                                }
                                preloadSections.add { preparePosters(entries, shown) }
                                // Fixed row minimum width keeps fling bounds stable as cards append.
                                strip.addView(row)
                                var lastStripX = strip.scrollX
                                strip.post {
                                    if (isCurrent()) {
                                        val x = creditScroll[title] ?: 0
                                        strip.scrollTo(x, 0)
                                        lastStripX = strip.scrollX
                                    }
                                }
                                val stripListener = ViewTreeObserver.OnScrollChangedListener {
                                    if (isCurrent() && strip.scrollX != lastStripX) {
                                        val movedForward = strip.scrollX > lastStripX
                                        lastStripX = strip.scrollX
                                        creditScroll[title] = strip.scrollX
                                        save()
                                        // Only extend actual cards near their trailing edge;
                                        // the total scroll range is already fixed.
                                        if (strip.width > 0 && shown < entries.size &&
                                            strip.scrollX + strip.width >= (shown - 4) * dp(124)) {
                                            requestMore()
                                        }
                                        if (title != "Upcoming" && movedForward && shown == entries.size && strip.width > 0 &&
                                            strip.scrollX + strip.width >= entries.size * dp(124)) {
                                            requestNextPage(title)
                                        }
                                    }
                                }
                                strip.viewTreeObserver.addOnScrollChangedListener(stripListener)
                                scrollListeners.add(strip to stripListener)
                                filmArea.addView(strip, insertAt + 1)
                                sectionUpdates[title] = { updated ->
                                    if (updated != entries) {
                                        val wasFullyShown = shown == entries.size
                                        entries = updated
                                        row.minimumWidth = entries.size * dp(124)
                                        renderCards(if (wasFullyShown) shown + 12 else shown.coerceAtLeast(12))
                                        preparePosters(entries, shown)
                                    }
                                }
                            }
                        }
                        // Native poster requests for initial cards precede offscreen preloads.
                        preloadSections.forEach { it() }
                    }
                    requestNextPage = next@{ title ->
                        if (!anilist || !isCurrent() || generation != ticket ||
                            (title != "Popular" && title != "Latest")) return@next
                        val order = if (title == "Popular") 0 else 1
                        val initialWork = currentWork ?: return@next
                        if (pageJobs[order]?.isActive == true || retryPages[order] != null ||
                            !initialWork.optBoolean(creditMoreKey(order))) return@next
                        pageJobs[order] = scope.launch {
                            try {
                                while (isCurrent() && generation == ticket) {
                                    val before = currentWork ?: break
                                    if (!before.optBoolean(creditMoreKey(order))) break
                                    val page = aniCreditPages[order] + 1
                                    val chunk = cached(actor.id, creditEndpoint(order, page), "", "", actor.source)
                                    if (!isCurrent() || generation != ticket) break
                                    val previous = currentWork ?: break
                                    val requested = credits(previous, actor.preferCrew, true, order)
                                    val updated = credits(chunk, actor.preferCrew, true, order)
                                    val extendsRow = updated.any { item ->
                                        requested.none { it.id == item.id } && (order == 0 ||
                                            item.status == "RELEASING" || item.status == "FINISHED" || item.status == "HIATUS")
                                    }
                                    val merged = JSONArray()
                                    for (data in listOf(previous, chunk)) {
                                        val items = data.optJSONArray("cast") ?: continue
                                        for (n in 0 until items.length()) merged.put(items.get(n))
                                    }
                                    aniCreditPages[order] = page
                                    val more = BooleanArray(2) {
                                        (if (it == order) chunk else previous).optBoolean(creditMoreKey(it))
                                    }
                                    val result = creditPage(merged, more[0], more[1])
                                    save()
                                    MetaTrace.timed("ACTOR_PAGE_RENDER", "$personTrace:$order:$page") { renderWork(result, order) }
                                    val target = fillTargets[order]
                                    if (!more[order] || (if (target > 0) rowCounts[order] >= target else extendsRow)) {
                                        fillTargets[order] = 0
                                        break
                                    }
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) {
                                if (isCurrent() && generation == ticket) {
                                    fun retryLabel(seconds: Long) =
                                        if (seconds > 0) "Retry $title (after ${seconds}s)" else "Retry $title"
                                    retryPages[order] = label(retryLabel(ElevateAniListActors.remainingLimitSeconds()), 15f, true).apply {
                                        isFocusable = true
                                        foreground = elevateActorOutlinedForeground(this)
                                        setOnClickListener {
                                            val seconds = ElevateAniListActors.remainingLimitSeconds()
                                            if (seconds > 0) {
                                                text = retryLabel(seconds)
                                                return@setOnClickListener
                                            }
                                            filmArea.removeView(this)
                                            retryPages[order] = null
                                            requestNextPage(title)
                                        }
                                    }.also { filmArea.addView(it) }
                                }
                            }
                        }
                    }
                    fun renderCredits(result: Result<JSONObject>) {
                        result.onSuccess {
                            renderWork(it, null)
                            if (anilist) filmArea.doOnPreDraw {
                                if (isCurrent() && generation == ticket) {
                                    val width = filmArea.width - filmArea.paddingLeft - filmArea.paddingRight
                                    if (width > 0) {
                                        // Leave at least one scrollable card beyond the viewport.
                                        val target = width / dp(124) + 1
                                        listOf("Popular", "Latest").forEachIndexed { order, title ->
                                            if (rowCounts[order] < target &&
                                                currentWork?.optBoolean(creditMoreKey(order)) == true) {
                                                fillTargets[order] = target
                                                requestNextPage(title)
                                            }
                                        }
                                    }
                                }
                            }
                        }.onFailure { error ->
                            if (anilist) android.util.Log.w("ElevateAniListLink",
                                "phase=CREDITS id=${actor.id} source=${actor.source}", error)
                            showError(filmArea, "Credits unavailable: " +
                                (error.message ?: "Network error")) {
                                if (!anilist) begin()
                                else if (requestJob?.isActive != true) {
                                    filmArea.removeAllViews()
                                    filmArea.addView(label("Loading credits…"))
                                    requestJob = scope.launch {
                                        val retry = loadWork()
                                        if (isCurrent() && generation == ticket) {
                                            filmArea.removeAllViews()
                                            renderCredits(retry)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    MetaTrace.timed("ACTOR_CREDITS_RENDER", personTrace) { renderCredits(workResult) }
                    revealBody()
                    MetaTrace.log("ACTOR_DIALOG", "key=$personTrace event=REVEAL")
                }
            }
            begin()
        }

        private fun ageText(birth: String, death: String?): String {
            val pattern = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
            val start = runCatching { pattern.parse(birth) }.getOrNull() ?: return ""
            val end = if (death.isNullOrBlank()) Date() else
                runCatching { pattern.parse(death) }.getOrNull() ?: return ""
            val beginDate = java.util.Calendar.getInstance().apply { time = start }
            val endDate = java.util.Calendar.getInstance().apply { time = end }
            var years = endDate.get(java.util.Calendar.YEAR) - beginDate.get(java.util.Calendar.YEAR)
            if (endDate.get(java.util.Calendar.DAY_OF_YEAR) < beginDate.get(java.util.Calendar.DAY_OF_YEAR)) years--
            return if (years >= 0) " (" + years + ")" else ""
        }

        private fun openAniListLink(uri: Uri, view: View, voice: Boolean = false,
            knownName: String? = null, workTitles: List<String> = emptyList()): Boolean {
            if (uri.host?.lowercase(Locale.ROOT) !in setOf("anilist.co", "www.anilist.co")) return false
            val path = uri.pathSegments
            val kind = path.firstOrNull()?.lowercase(Locale.ROOT)
            if (kind !in setOf("character", "staff", "anime")) return false
            val id = path.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return true
            if (closed || creditClickInFlight || linkJob?.isActive == true ||
                detailHandoff?.isActive == true) return true
            val originDialog = dialog ?: return true
            val token = contentToken ?: return true
            val source = when (kind) {
                "character" -> ElevateActorSource.ANILIST_CHARACTER
                "staff" -> if (voice) ElevateActorSource.ANILIST_VOICE else ElevateActorSource.ANILIST_STAFF
                else -> null
            }
            if (source != null && currentPerson?.let { it.id == id && it.source == source } == true)
                return true
            if (source != null && !knownName.isNullOrBlank()) {
                val previous = snapshot() ?: return true
                actorHistory.add(previous)
                resetActorPosition()
                show(currentSource, ElevateActorPersonRef(id, knownName, null,
                    source == ElevateActorSource.ANILIST_STAFF, source), previous.getString("origin"),
                    workTitles = workTitles)
                return true
            }
            linkJob = scope.launch {
                try {
                    if (source != null) {
                        val (_, language) = configuration(fragment.requireContext())
                        val initial = initialAniList(id, language, source)
                        val info = if (initial != null)
                            initial.getOrThrow().optJSONObject("profile") ?: error("AniList profile unavailable")
                        else cached(id, "", language, "", source)
                        if (closed || dialog !== originDialog || !originDialog.isShowing ||
                            contentToken !== token) return@launch
                        val name = info.optString("name").takeIf { it.isNotBlank() && it != "null" }
                            ?: error("AniList name unavailable")
                        val photo = info.optString("photo").takeIf { it.isNotBlank() && it != "null" }
                        val previous = snapshot() ?: return@launch
                        actorHistory.add(previous)
                        resetActorPosition()
                        show(currentSource, ElevateActorPersonRef(id, name, photo,
                            source == ElevateActorSource.ANILIST_STAFF, source), previous.getString("origin"))
                    } else {
                        val item = withContext(Dispatchers.IO) { ElevateAniListActors.media(id) }
                        if (closed || dialog !== originDialog || !originDialog.isShowing ||
                            contentToken !== token) return@launch
                        openCredit(Credit(id,
                            if (item.optBoolean("movie")) "movie" else "tv",
                            item.getString("title"),
                            item.optString("poster").takeIf { it.isNotBlank() && it != "null" },
                            null, 0.0, anilist = true), view)
                    }
                } catch (e: CancellationException) { throw e }
                catch (error: Exception) {
                    android.util.Log.w("ElevateAniListLink", "phase=OPEN kind=$kind id=$id source=$source", error)
                    if (!closed && dialog === originDialog && contentToken === token)
                        com.lagradost.cloudstream3.CommonActivity.showToast("Unable to open AniList link",
                            android.widget.Toast.LENGTH_SHORT)
                }
            }
            return true
        }

        private fun openCredit(credit: Credit, view: View) {
            if (detailHandoff?.isActive == true || creditClickInFlight || closed) return
            val token = contentToken ?: return
            val provider = model.currentRepo?.api
            val movie = credit.media == "movie"
            creditClickInFlight = true
            scroll?.let { save() }
            scope.launch {
                try {
                    val page = (model.page.value as? Resource.Success<ResultData>)?.value
                    val response = runCatching { responseField?.get(model) as? LoadResponse }
                        .getOrNull()?.takeIf { it.url == currentOrigin }
                    val route = if (provider != null && page != null && page.url == currentOrigin)
                        withContext(Dispatchers.IO) {
                            creditRoute(provider, page.url, response, ElevateMetadataSwap.presentationSync(model, page), credit)
                        } else null
                    if (closed || !fragment.isAdded || dialog?.isShowing != true ||
                        contentToken !== token) return@launch
                    if (provider != null && route != null) {
                        val result = provider.newMovieSearchResponse(
                            credit.title, route,
                            if (credit.anilist) {
                                if (movie) TvType.AnimeMovie else TvType.Anime
                            } else if (movie) TvType.Movie else TvType.TvSeries, fix = false
                        ) {
                            posterUrl = if (credit.anilist) credit.poster else credit.poster?.takeIf { it.startsWith("/") }
                                ?.let { "https://image.tmdb.org/t/p/w600_and_h900_bestv2$it" }
                        }
                        val covered = detailHandoff?.begin() == true
                        if (!covered && credit.anilist) return@launch
                        SearchHelper.handleSearchClickCallback(
                            SearchClickCallback(SEARCH_ACTION_LOAD, view, -1, result))
                        if (!covered) {
                            preserve = true
                            dialog?.dismiss()
                        }
                        return@launch
                    }

                    // Site-URL and AniList-backed providers cannot safely load by TMDB ID.
                    // Use CloudStream's normal global search instead of MainAPI.search().
                    val activity = fragment.activity ?: return@launch
                    val searchId = activity.resources.getIdentifier(
                        "navigation_search", "id", activity.packageName)
                    if (searchId == 0) {
                        return@launch
                    }
                    val enter = activity.resources.getIdentifier("enter_anim", "anim", activity.packageName)
                    val exit = activity.resources.getIdentifier("exit_anim", "anim", activity.packageName)
                    val covered = detailHandoff?.begin() == true
                    if (!covered && credit.anilist) return@launch
                    activity.navigate(searchId, Bundle().apply {
                        putString("search_query", credit.title)
                        putBoolean("global_detail_search", true)
                    }, NavOptions.Builder().setEnterAnim(enter).setExitAnim(exit)
                        .setPopEnterAnim(enter).setPopExitAnim(exit).build())
                    if (!covered) {
                        preserve = true
                        dialog?.dismiss()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                    if (contentToken === token) detailHandoff?.close()
                } finally {
                    creditClickInFlight = false
                }
            }
        }

        fun stop(retainForNavigation: Boolean = false, clearSavedState: Boolean = false) {
            if (closed) return
            detachObservers()
            val activity = fragment.activity as? FragmentActivity
            val entry = originEntryId
            if (retainForNavigation && detailHandoff?.isActive == true &&
                dialog != null && activity != null && entry != null &&
                !activity.isFinishing && !activity.isDestroyed) {
                retainController(activity, entry, this)
                return
            }
            closed = true
            preserve = true
            actorHistory.clear()
            linkJob?.cancel()
            originActorFocus = null
            originActorPosition = null
            focusedCreditKey = null
            if (clearSavedState) clearState()
            requestJob?.cancel()
            // Preserve the old cover if the outgoing source cannot be retained.
            if (!retainForNavigation || detailHandoff?.isActive != true) {
                detailHandoff?.close()
                dialog?.dismiss()
            }
            scope.cancel()
        }
    }
}
