package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import androidx.navigation.NavOptions
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import androidx.preference.PreferenceManager
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.result.ActorAdaptor
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap

/** Universal cast binding based on sync IDs, never on provider names or URL schemas. */
internal class ElevateActorHook(
    private val appContext: Application,
    pluginResources: android.content.res.Resources?
) :
    Application.ActivityLifecycleCallbacks {
    private val noActorImage = runCatching {
        val res = pluginResources ?: return@runCatching null
        val id = res.getIdentifier("no_image", "drawable", "com.example")
        if (id == 0) return@runCatching null
        val file = java.io.File(appContext.cacheDir, "elevate_no_image.jpg")
        res.openRawResource(id).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        android.net.Uri.fromFile(file).toString()
    }.getOrNull()
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindings = mutableMapOf<Fragment, Binding>()
    private var host: FragmentActivity? = null
    private val responseField get() = ElevateHostAccess.response
    private data class CastResult(val actors: List<ActorData>,
        val people: List<ElevateActorPersonRef>?)
    private data class Cached(val at: Long, val result: CastResult)
    private val anilistCache = LinkedHashMap<String, Cached>()
    private val anilistFlights = mutableMapOf<String, Deferred<CastResult?>>()
    // Only the current work's already resolved display cast, indexed by host season.
    // No extra lookups or retained fragment/actor/photo objects.
    private var characterWork: Triple<String, String, String>? = null
    private val seasonCharacters = LinkedHashMap<Int?, List<String>>()

    fun playerCharacters(response: LoadResponse, season: Int?): List<String>? {
        val work = Triple(response.url, response.apiName, tmdbAppLocale(appContext))
        return seasonCharacters[season]?.takeIf { characterWork == work && it.isNotEmpty() }
    }


    private fun positive(raw: String?): String? =
        raw?.substringBefore(':')?.toLongOrNull()?.takeIf { it > 0 }?.toString()

    private fun ids(page: ResultData, response: LoadResponse?): ElevateMediaIdentity.Ids =
        ElevateMediaIdentity.collect(
            response, extraSync = page.syncData, urls = listOf(page.url)
        )

    private suspend fun anilist(id: String): CastResult? {
        val now = System.currentTimeMillis()
        val flight = synchronized(anilistCache) {
            anilistCache[id]?.takeIf { now - it.at in 0 until 43_200_000L }
                ?.let {
                    return it.result
                }
            anilistFlights[id] ?: io.async(start = CoroutineStart.LAZY) {
                val rows = try {
                    run { id.toIntOrNull()?.let { ElevateAniListActors.cast(it) }.orEmpty() }
                } catch (cancelled: CancellationException) { throw cancelled }
                  catch (_: ElevateAniListActors.RateLimited) {
                    return@async synchronized(anilistCache) { anilistCache[id]?.result }
                  }
                  catch (_: Exception) { emptyList() }
                val found = if (rows.isNotEmpty() && rows.any { it.second.source == ElevateActorSource.ANILIST_CHARACTER }) {
                    CastResult(rows.map { it.first }, rows.map { it.second })
                } else if (ElevateAniListActors.isLimited()) {
                    rows.takeIf { it.isNotEmpty() }?.let {
                        CastResult(it.map { row -> row.first }, it.map { row -> row.second })
                    }
                } else {
                    val cast = try {
                        AccountManager.aniListApi.load(null, id)?.actors
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                    if (cast.isNullOrEmpty()) rows.takeIf { it.isNotEmpty() }?.let {
                        CastResult(it.map { row -> row.first }, it.map { row -> row.second })
                    } else CastResult(rows.map { it.first } + cast, null)
                }
                if (found != null) synchronized(anilistCache) {
                    anilistCache[id] = Cached(System.currentTimeMillis(), found)
                    if (anilistCache.size > 64) anilistCache.remove(anilistCache.keys.first())
                }
                found
            }.also { task ->
                anilistFlights[id] = task
                task.invokeOnCompletion {
                    synchronized(anilistCache) {
                        if (anilistFlights[id] === task) anilistFlights.remove(id)
                    }
                }
            }
        }
        flight.start()
        return flight.await()
    }
    private suspend fun tmdb(raw: String, movie: Boolean, locale: String,
        season: Int?, knownCreators: JSONArray?): CastResult? {
        val id = positive(raw)
        val apiKey = ElevateIdResolver.tmdbApiKey()
        if (id == null || apiKey == null) {
            return null
        }
        return try {
            val (json, creators) = coroutineScope {
                val creatorTask = if (!movie && knownCreators == null) async {
                    ElevateTmdbMetadata.details(id, false, locale, requireCreators = true)
                        ?.optJSONArray("created_by")
                } else null
                val credits = run {
                    if (movie) ElevateTmdbMetadata.credits(id, true, locale)
                    else season?.let { ElevateTmdbMetadata.aggregateCredits(id, it, locale) }
                        ?: ElevateTmdbMetadata.aggregateCredits(id, null, locale)
                }
                credits to (knownCreators ?: creatorTask?.await())
            }
            if (json == null) return null
            run { withContext(Dispatchers.Default) {
                val pairs = ArrayList<Pair<ActorData, ElevateActorPersonRef>>()
                for ((obj, job) in ElevateTmdbMetadata.representativeCrew(json, creators, movie, !movie)) {
                    val name = creditPersonName(obj) ?: continue
                    val personId = obj.optInt("id")
                    val photo = obj.optString("profile_path").takeIf { it.startsWith("/") }
                        ?.let { "https://image.tmdb.org/t/p/w185$it" } ?: noActorImage
                    pairs += ActorData(Actor(name, photo), roleString = job) to
                        ElevateActorPersonRef(personId, name, photo, true)
                }
                val cast = json.optJSONArray("cast")
                val seenCast = HashSet<Pair<Int, String>>()
                if (cast != null) for (i in 0 until cast.length()) {
                    val obj = cast.optJSONObject(i) ?: continue
                    val personId = obj.optInt("id").takeIf { it > 0 } ?: continue
                    val name = creditPersonName(obj) ?: continue
                    val photo = obj.optString("profile_path")
                        .takeIf { it.startsWith("/") }
                        ?.let { "https://image.tmdb.org/t/p/w185$it" } ?: noActorImage
                    val role = if (movie) obj.optString("character").takeIf(String::isNotBlank)
                    else obj.optJSONArray("roles")?.let { list ->
                        (0 until list.length()).mapNotNull { index ->
                            list.optJSONObject(index)?.let { item ->
                                item.optString("character").takeIf { it.isNotBlank() && !item.isNull("character") }
                            }
                        }.distinct().joinToString(", ").takeIf(String::isNotBlank)
                    }
                    if (!seenCast.add(personId to creditRoleKey(role))) continue
                    pairs += ActorData(Actor(name, photo), roleString = role) to
                        ElevateActorPersonRef(personId, name, photo, false)
                }
                pairs.takeIf { it.isNotEmpty() }?.let { rows ->
                    CastResult(rows.map { it.first }, rows.map { it.second })
                }
            } }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (e: Exception) {
            null
        }
    }

    /** Provider actors remain available only after Elevate API resolution has failed. */
    private suspend fun resolve(page: ResultData, response: LoadResponse?, ids: ElevateMediaIdentity.Ids,
        selectedSeason: Int?, multiSeason: Boolean, locale: String): CastResult? {
        val attemptedAniList = mutableSetOf<String>()
        val attemptedAnimeIds = mutableSetOf<Pair<String, String>>()
        suspend fun lookupAniList(raw: String): CastResult? {
            val id = positive(raw) ?: return null
            if (!attemptedAniList.add(id)) return null
            return anilist(id)
        }
        suspend fun lookupAnimeMapped(source: String, id: String): CastResult? {
            if (!attemptedAnimeIds.add(source to id)) return null
            val mapped = run {
                ElevateAnimeIdResolver.resolve(source, id, "CAST")
            }
            return mapped?.anilist?.let { lookupAniList(it) }
        }
        var attemptedImdb = ids.imdb != null
        var resolvedImdb = ids.imdb
        suspend fun lookupImdb(): String? {
            if (!attemptedImdb) {
                attemptedImdb = true
                resolvedImdb = ids.tmdb?.let { ElevateIdResolver.imdbForTmdb(it, false, "CAST") }
            }
            return resolvedImdb
        }
        val type = response?.type
        val kind = runCatching {
            JSONObject(response?.url ?: page.url).optString("type").lowercase()
        }.getOrNull()
        val movie = ElevateMediaIdentity.actualMovie(
            type in setOf(TvType.Movie, TvType.AnimeMovie) ||
                (type == null || type == TvType.Others) && kind == "movie",
            response, extraSync = page.syncData)
        val nativeAnime = type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
            (type in setOf(TvType.Others, TvType.Cartoon) &&
                ids.animeIds)
        // Independent anime titles can have a different cast for each selected season.
        val selectedEpisodes = if (!movie && selectedSeason != null &&
            !ElevateMediaIdentity.ignoreNativeAnimeIds(response))
            ElevateMediaIdentity.episodes(response).filter {
                (it.season ?: if (response is AnimeLoadResponse) 0 else 1) == selectedSeason &&
                    (it.episode ?: 0) > 0
            } else emptyList()
        val episodeIds = selectedEpisodes.map {
            ElevateMediaIdentity.collect(episodeData = it.data)
        }
        val seasonAnilist = episodeIds.mapNotNull { it.anilist }.distinct().singleOrNull()
        val seasonMal = episodeIds.mapNotNull { it.mal }.distinct().singleOrNull()
        val seasonKitsu = episodeIds.mapNotNull { it.kitsu }.distinct().singleOrNull()
        // The same direct season-local ID was already preferred below. Avoid
        // discovering the same mapping again before using that ID.
        if (nativeAnime || ids.animeIds) {
            seasonAnilist?.let { lookupAniList(it) }?.let { return it }
        }
        val supplied = ElevateMediaIdentity.seasonMapping(page.syncData,
            ElevateMediaIdentity.Ids(imdb = ids.imdb, tmdb = ids.tmdb), selectedSeason)
            ?.takeIf { it.anilist != null || it.mal != null }
        if (!movie && supplied?.anilist != null)
            lookupAniList(supplied.anilist)?.let { return it }
        val simklMapping = if (!nativeAnime && supplied == null)
            ElevateMediaIdentity.simklMapping(
                ElevateMediaIdentity.Ids(imdb = ids.imdb, tmdb = ids.tmdb, simkl = ids.simkl), movie)
            else null
        val aioMapping = if (!nativeAnime && simklMapping == null && !movie &&
            selectedSeason != null && !ElevateMediaIdentity.confirmedNonAnimation(
                response, page.syncData, ids.tmdb, ids.imdb, movie, locale)) {
            val imdb = lookupImdb()
            supplied ?: imdb?.let { ElevateAnimeIdResolver.resolveImdbSeason(it, selectedSeason) }
                ?.takeIf { mapped -> ElevateWatchHistoryRules.verifiedSeason(
                    selectedSeason, listOf(mapped.imdbSeason, mapped.tvdbSeason,
                        mapped.traktSeason, mapped.tmdbSeason), multiSeason) }
        } else null
        val seasonAnime = nativeAnime || supplied != null || simklMapping?.segment == "anime" ||
            aioMapping != null || ids.animeIds
        if (seasonAnime && selectedSeason != null && selectedEpisodes.isNotEmpty()) {
            // These IDs were found in the chosen season's own episodes, never the page-wide metadata.
            if (!(nativeAnime || ids.animeIds))
                seasonAnilist?.let { id -> lookupAniList(id)?.let { return it } }
            seasonMal?.let { id -> lookupAnimeMapped("mal", id)?.let {
                return it
            } }
            seasonKitsu?.let { id -> lookupAnimeMapped("kitsu", id)?.let {
                return it
            } }
            val first = selectedEpisodes.first()
            val firstIds = ElevateMediaIdentity.collect(episodeData = first.data)
            val imdb = lookupImdb()
            val verified = ElevateAnimeIdResolver.verifiedEpisode(imdb,
                firstIds.imdbSeason ?: selectedSeason,
                firstIds.imdbEpisode ?: first.episode ?: 0,
                firstIds.original?.takeIf {
                    it.matches(Regex("(?:${ElevateMediaIdentity.animePrefixPattern}):[0-9]+"))
                }, "ACTOR", supplied, requiredIds = setOf("anilist"))
            val resolvedCast = verified?.mapping?.anilist?.let { lookupAniList(it) }
                ?: verified?.mapping?.mal?.let { lookupAnimeMapped("mal", it) }
            if (resolvedCast != null) return resolvedCast
        }
        if (simklMapping?.segment == "anime" || aioMapping != null || supplied != null) {
            if (movie) return simklMapping?.anilist?.let { lookupAniList(it) }
                ?: simklMapping?.mal?.let { lookupAnimeMapped("mal", it) }
            val imdb = ids.imdb ?: simklMapping?.imdb
            val mapped = aioMapping ?: supplied ?: if (imdb != null && selectedSeason != null)
                ElevateAnimeIdResolver.resolveImdbSeason(imdb, selectedSeason, "CAST")
                    ?.takeIf { candidate -> ElevateWatchHistoryRules.verifiedSeason(
                        selectedSeason, listOf(candidate.imdbSeason, candidate.tvdbSeason,
                            candidate.traktSeason, candidate.tmdbSeason), multiSeason) }
            else null
            mapped?.anilist?.let { lookupAniList(it) }?.let { return it }
            mapped?.mal?.let { lookupAnimeMapped("mal", it) }?.let { return it }
            // Never use a title-wide AniList ID as another season's cast.
            return if (simklMapping?.segment == "anime" && !multiSeason &&
                (selectedSeason == null || selectedSeason == 1))
                simklMapping.anilist?.let { lookupAniList(it) }
                    ?: simklMapping.mal?.let { lookupAnimeMapped("mal", it) }
                else null
        }
        val anime = nativeAnime
        val tmdbSeason = if (movie || anime) null else {
            val episodes = ElevateMediaIdentity.episodes(response)
            val season = selectedSeason ?: episodes.mapNotNull { it.season }.distinct().singleOrNull()
            val originalSeasons = episodes.filter { it.season == season && (it.episode ?: 0) > 0 }
                .map { ElevateMediaIdentity.collect(episodeData = it.data).imdbSeason }
            // A provider can display specials after regular seasons. Keep TMDB season zero.
            if (originalSeasons.isNotEmpty() && originalSeasons.all { it == 0 }) 0
            else season?.takeIf { it >= 0 }
        }
        val options = if (anime) {
            if (multiSeason) listOf("imdbSeason")
            else listOf("anilist", "mal", "imdbSeason", "kitsu")
        } else listOf("tmdb", "imdb", "simkl")
        val sourceIds = ids.asMap()
        val attemptedTmdb = mutableSetOf<String>()
        suspend fun lookupTmdb(raw: String): CastResult? {
            val id = positive(raw) ?: return null
            if (!attemptedTmdb.add(id)) return null
            val creators = if (movie) null else page.syncData["tmdb_creators"]?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()?.takeIf {
                    it.optString("id") == id && it.optString("locale").equals(locale, true)
                }?.optJSONArray("people")
            }
            return tmdb(id, movie, locale, tmdbSeason, creators)
        }
        for (candidate in options) {
            val result = when (candidate) {
                "anilist" -> ids.anilist?.let { lookupAniList(it) }
                "imdbSeason" -> if (!movie && selectedSeason != null && ids.imdb != null) {
                    ElevateAnimeIdResolver.resolveImdbSeason(ids.imdb, selectedSeason, "CAST")
                        ?.takeIf { candidate -> ElevateWatchHistoryRules.verifiedSeason(
                            selectedSeason, listOf(candidate.imdbSeason, candidate.tvdbSeason,
                                candidate.traktSeason, candidate.tmdbSeason), multiSeason) }
                        ?.anilist?.let { lookupAniList(it) }
                } else null
                "tmdb" -> ids.tmdb?.let { lookupTmdb(it) }
                "imdb" -> ids.imdb?.let { imdb ->
                    ElevateIdResolver.tmdbForImdb(imdb, movie)?.let { lookupTmdb(it) }
                }
                "simkl" -> ids.simkl?.let { simkl ->
                    (simklMapping ?: ElevateIdResolver.simkl(simkl, movie))?.tmdb?.let { lookupTmdb(it) }
                }
                else -> if (candidate in ElevateMediaIdentity.animePrefixes)
                    sourceIds[candidate]?.let { lookupAnimeMapped(candidate, it) } else null
            }
            if (result != null) return result
        }
        return null
    }
    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: Bundle?
        ) {
            attach(fragment, view)
            view.post { if (fragment.view === view) attach(fragment, view) }
        }
        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) {
            fragment.view?.let { attach(fragment, it) }
            bindings[fragment]?.render()
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            bindings.remove(fragment)?.stop(retainForNavigation = true)
        }
    }

    private fun isResultFragment(fragment: Fragment): Boolean {
        var type: Class<*>? = fragment.javaClass
        while (type != null) {
            if (type.name == "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone" ||
                type.name == "com.lagradost.cloudstream3.ui.result.ResultFragmentTv") return true
            type = type.superclass
        }
        return false
    }

    private fun attach(fragment: Fragment, root: View) {
        // ResultTrailerPlayer inherits ResultFragmentPhone.
        if (bindings.containsKey(fragment) || !isResultFragment(fragment)) return
        val list = root.findViewById<RecyclerView>(R.id.result_cast_items)
        if (list == null) return
        list.visibility = View.GONE
        bindings[fragment] = Binding(fragment, list).also { it.start() }
    }

    private inner class Binding(val fragment: Fragment, val list: RecyclerView) {
        private val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        private val castText: TextView? =
            fragment.view?.findViewById(R.id.result_cast_text)
        private val controller = ElevateActorInformation.controllerFor(fragment)
        private val cards = WeakHashMap<View, Pair<ActorData, ElevateActorPersonRef>>()
        private val animeNames = WeakHashMap<View, Boolean>()

        private fun resetAnimeNames(card: View) {
            if (animeNames.remove(card) == null) return
            card.isFocusable = true
            card.findViewById<View>(R.id.voice_actor_image_holder2)?.apply {
                setOnClickListener(null)
                setOnLongClickListener(null)
                setOnTouchListener(null)
                isClickable = false
                isLongClickable = false
                isFocusable = false
                nextFocusUpId = View.NO_ID
                nextFocusLeftId = View.NO_ID
                nextFocusRightId = View.NO_ID
            }
            for (id in listOf(R.id.actor_name, R.id.voice_actor_name, R.id.actor_extra)) {
                card.findViewById<View>(id)?.apply {
                    setOnClickListener(null)
                    isClickable = false
                    isFocusable = false
                }
            }
        }

        private fun bindAnimeNames(card: View, actor: ActorData, adapter: ActorAdaptor) {
            animeNames[card] = true
            // Native recycled cards do not restore the voice name visibility.
            val voice = actor.voiceActor
            card.findViewById<View>(R.id.voice_actor_name)?.visibility =
                if (voice != null) View.VISIBLE else View.GONE
            val secondaryImage = if (voice != null && adapter.inverted[actor] == true &&
                !voice.image.isNullOrBlank()) actor.actor.image else voice?.image
            card.findViewById<View>(R.id.voice_actor_image_holder)?.visibility =
                if (!secondaryImage.isNullOrEmpty()) View.VISIBLE else View.GONE
            if (voice == null) {
                for (id in listOf(R.id.actor_name, R.id.voice_actor_name, R.id.actor_extra)) {
                    card.findViewById<View>(id)?.apply {
                        setOnClickListener(null)
                        isClickable = false
                        isFocusable = false
                    }
                }
                return
            }
            for (id in listOf(R.id.actor_name, R.id.voice_actor_name, R.id.actor_extra)) {
                card.findViewById<View>(id)?.apply {
                    isFocusable = true
                    setOnClickListener {
                        if (!active || !ElevateFeaturePrefs.enabled(appContext, ElevateFeature.ACTOR_INFORMATION)) return@setOnClickListener
                        val pos = list.getChildAdapterPosition(card)
                        if (pos == RecyclerView.NO_POSITION || adapter.getItemOrNull(pos) !== actor) return@setOnClickListener
                        val holder = list.findViewHolderForAdapterPosition(pos) as? ViewHolderState<*> ?: return@setOnClickListener
                        adapter.inverted[actor] = adapter.inverted[actor] != true
                        @Suppress("UNCHECKED_CAST")
                        adapter.onUpdateContent(holder as ViewHolderState<Any>, actor, pos)
                        attachClicks()
                    }
                }
            }
        }
        private val press = DecelerateInterpolator()
        private var longPressed = false
        private val touch = View.OnTouchListener { card, event ->
            if (pendingAnimation != null) return@OnTouchListener false
            val portrait = if (card.id == R.id.voice_actor_image_holder2) card
                else card.findViewById<View>(R.id.voice_actor_image_holder2)
                    ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    longPressed = false
                    portrait.animate().cancel()
                    portrait.clearAnimation()
                    portrait.scaleX = 1f
                    portrait.scaleY = 1f
                    portrait.animate().scaleX(0.8f).scaleY(0.8f)
                        .setDuration(200L).setInterpolator(press).start()
                }
                MotionEvent.ACTION_UP -> if (!longPressed) portrait.animate().cancel()
                MotionEvent.ACTION_CANCEL -> if (!longPressed) {
                    portrait.animate().cancel()
                    portrait.scaleX = 1f
                    portrait.scaleY = 1f
                }
            }
            false
        }
        private val searchLongPress = View.OnLongClickListener { card ->
            val adapter = list.adapter as? ActorAdaptor
            val pos = list.getChildAdapterPosition(card)
            val actor = if (pos != RecyclerView.NO_POSITION)
                adapter?.getItemOrNull(pos) else null
            val voiceShown = actor != null && adapter?.inverted?.get(actor) == true &&
                !actor.voiceActor?.image.isNullOrBlank()
            val query = if (voiceShown) actor?.voiceActor?.name else actor?.actor?.name
            val activity = fragment.activity
            val nav = activity?.let {
                it.resources.getIdentifier("navigation_search", "id", it.packageName)
            } ?: 0
            if (query.isNullOrBlank() || activity == null || nav == 0)
                false else {
                longPressed = true
                card.findViewById<View>(R.id.voice_actor_image_holder2)?.let {
                    it.animate().cancel()
                    it.scaleX = 1f
                    it.scaleY = 1f
                }
                val enter = activity.resources.getIdentifier("enter_anim", "anim",
                    activity.packageName)
                val exit = activity.resources.getIdentifier("exit_anim", "anim",
                    activity.packageName)
                activity.navigate(nav, Bundle().apply {
                    putString("search_query", query)
                    putBoolean("global_detail_search", true)
                }, NavOptions.Builder().setEnterAnim(enter).setExitAnim(exit)
                    .setPopEnterAnim(enter).setPopExitAnim(exit).build())
                true
            }
        }
        private var active = false
        private var restoringCast = false
        private var pageUrl: String? = null
        private var pageIdentity: String? = null
        private fun seasonChanged() {
            val index = model.selectedSeasonIndex.value ?: return
            if (model.seasonSelections.value?.getOrNull(index) == null) return
            // Identity dedup prevents a request when the same season is selected again.
            (model.page.value as? Resource.Success<ResultData>)?.value?.let(::update)
        }
        private val seasonIndexObserver = Observer<Int> { seasonChanged() }
        private val seasonChoicesObserver = Observer<List<*>> { seasonChanged() }
        private var people: List<ElevateActorPersonRef>? = null
        private var lastActors: List<ActorData>? = null
        private var loadJob: Job? = null
        private var pendingAnimation: android.view.animation.Animation? = null
        private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            if (active && lastActors == null) {
                if (list.visibility != View.GONE) list.visibility = View.GONE
                if (castText?.visibility != View.GONE) castText?.visibility = View.GONE
            }
            attachClicks()
        }
        private var tree: ViewTreeObserver? = null
        private var observedAdapter: RecyclerView.Adapter<*>? = null
        private val dataObserver = object : RecyclerView.AdapterDataObserver() {
            private fun rebound() {
                list.post {
                    if (active && fragment.isAdded) {
                        attachClicks()
                    }
                }
            }
            override fun onChanged() = rebound()
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = rebound()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = rebound()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) = rebound()
            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = rebound()
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = rebound()
        }
        private val observer = Observer<Resource<ResultData>?> { state ->
            when (state) {
                is Resource.Loading -> {
                    loadJob?.cancel()
                    pageIdentity = null
                    lastActors = null
                    people = null
                    list.visibility = View.GONE
                    castText?.visibility = View.GONE
                }
                is Resource.Success -> update(state.value)
                else -> Unit
            }
        }
        private fun castEnabled(): Boolean =
            PreferenceManager.getDefaultSharedPreferences(appContext).getBoolean(
                appContext.getString(R.string.show_cast_in_details_key), true)

        fun start() {
            active = true
            list.visibility = View.GONE
            castText?.visibility = View.GONE
            controller.start()
            model.page.observe(fragment.viewLifecycleOwner, observer)
            model.selectedSeasonIndex.observe(fragment.viewLifecycleOwner, seasonIndexObserver)
            model.seasonSelections.observe(fragment.viewLifecycleOwner, seasonChoicesObserver)
            tree = list.viewTreeObserver.also { it.addOnGlobalLayoutListener(layoutListener) }
        }
        private fun update(page: ResultData) {
            val response = runCatching { responseField?.get(model) as? LoadResponse }
                .getOrNull()?.takeIf { it.url == page.url }
            val movie = ElevateMediaIdentity.actualMovie(
                response?.type in setOf(TvType.Movie, TvType.AnimeMovie), response, extraSync = page.syncData)
            val season = if (movie) null else model.selectedSeasonIndex.value?.takeIf { it >= 0 }
                ?.let { model.seasonSelections.value?.getOrNull(it)?.second }
            val multiSeason = !movie && (model.seasonSelections.value?.size ?: 0) > 1
            val ids = ids(page, response)
            val identity = page.url + "|" + ids + "|" + (response?.type ?: "unknown") +
                "|" + (season ?: "pending") + "|" + multiSeason + "|" + movie
            if (identity == pageIdentity) {
                attachClicks()
                return
            }
            pageIdentity = identity
            pageUrl = page.url
            val characterKey = response?.let { Triple(it.url, it.apiName, tmdbAppLocale(appContext)) }
            if (characterWork != characterKey) {
                characterWork = characterKey
                seasonCharacters.clear()
            }
            seasonCharacters.remove(season)
            loadJob?.cancel()
            restoringCast = false
            people = null
            lastActors = null
            cards.clear()
            val adapter = list.adapter as? ActorAdaptor
            adapter?.submitList(emptyList())
            list.visibility = View.GONE
            castText?.visibility = View.GONE
            if (!castEnabled()) {
                return
            }
            // Episode-based anime need the native season selection before lookup.
            // Waiting prevents an initial season-1 cast from flashing on season 2.
            if (!movie && (response is TvSeriesLoadResponse || response is AnimeLoadResponse) &&
                (response.type in setOf(TvType.Anime, TvType.OVA) ||
                    (response.type in setOf(TvType.Others, TvType.Cartoon) &&
                        ids.animeIds) ||
                    ((ids.simkl != null || ids.imdb != null || ids.tmdb != null) &&
                        ElevateMediaIdentity.episodes(response).mapNotNull { it.season }.distinct().size > 1)) &&
                season == null) {
                return
            }
            loadJob = main.launch {
                val loaded = try {
                    run { resolve(page, response, ids, season, multiSeason,
                        tmdbAppLocale(fragment.requireContext())) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    null
                }
                // API failure is terminal: restore provider actors as the fallback.
                val fallback = page.actors?.takeIf { it.isNotEmpty() }
                    ?: response?.actors.orEmpty()
                val resolved = loaded ?: CastResult(fallback, null)
                val actors = resolved.actors.map { row ->
                    val actor = row.actor.takeIf { !it.image.isNullOrBlank() }
                        ?: row.actor.copy(image = noActorImage)
                    val voice = row.voiceActor?.let { person ->
                        person.takeIf { !it.image.isNullOrBlank() }
                            ?: person.copy(image = noActorImage)
                    }
                    if (actor === row.actor && voice === row.voiceActor) row
                    else row.copy(actor = actor, voiceActor = voice)
                }
                if (!fragment.isAdded || pageIdentity != identity ||
                    (model.page.value as? Resource.Success<ResultData>)?.value?.url != page.url ||
                    !ElevateFeaturePrefs.enabled(appContext, ElevateFeature.ACTOR_INFORMATION)) {
                    return@launch
                }
                people = resolved.people
                lastActors = actors
                if (characterKey != null && characterWork == characterKey) {
                    seasonCharacters[season] = SubtitleTranslationContext.characters(actors, resolved.people,
                        if (loaded == null) page.syncData["tmdb_people"] ?: response?.syncData?.get("tmdb_people") else null)
                    if (seasonCharacters.size > 32) seasonCharacters.remove(seasonCharacters.keys.first())
                }
                (list.adapter as? ActorAdaptor)?.let { adapter ->
                    adapter.submitList(actors)
                    list.post {
                        if (list.adapter === adapter && pageIdentity == identity) {
                            adapter.notifyDataSetChanged()
                            attachClicks()
                        }
                    }
                }
                list.visibility = if (castEnabled() && actors.isNotEmpty())
                    View.VISIBLE else View.GONE
                castText?.visibility = if (castEnabled() && loaded == null &&
                    actors.isEmpty() && page.actorsText != null)
                    View.VISIBLE else View.GONE
                list.post { attachClicks() }
            }
        }
        fun render() = attachClicks()

        private fun attachClicks() {
            if (!active || !ElevateFeaturePrefs.enabled(appContext, ElevateFeature.ACTOR_INFORMATION)) return
            val refs = people
            val actors = lastActors
            if (actors == null) {
                if (list.visibility != View.GONE) list.visibility = View.GONE
                if (castText?.visibility != View.GONE) castText?.visibility = View.GONE
            }
            if (!actors.isNullOrEmpty() && castEnabled()) {
                list.visibility = View.VISIBLE
                castText?.visibility = View.GONE
            }
            val adapter = list.adapter as? ActorAdaptor ?: return
            if (observedAdapter !== adapter) {
                observedAdapter?.unregisterAdapterDataObserver(dataObserver)
                adapter.registerAdapterDataObserver(dataObserver)
                observedAdapter = adapter
            }
            // Native back navigation can resubmit the original actors without changing the page ID.
            if (!actors.isNullOrEmpty() && castEnabled() &&
                (adapter.itemCount != actors.size || actors.indices.any {
                    adapter.getItemOrNull(it) !== actors[it]
                })) {
                if (!restoringCast) {
                    restoringCast = true
                    adapter.submitList(actors, Runnable {
                        restoringCast = false
                        if (active && list.adapter === adapter) {
                            adapter.notifyDataSetChanged()
                            list.post { attachClicks() }
                        }
                    })
                }
                return
            }
            for (index in 0 until list.childCount) {
                val card = list.getChildAt(index)
                val pos = list.getChildAdapterPosition(card)
                if (pos == RecyclerView.NO_POSITION) continue
                card.setOnLongClickListener(searchLongPress)
                val person = refs?.getOrNull(pos)
                if (person == null || person.source == ElevateActorSource.TMDB) resetAnimeNames(card)
                if (person == null) continue
                val actor = actors?.getOrNull(pos) ?: continue
                if (person.id == null || adapter.getItemOrNull(pos) !== actor) {
                    continue
                }
                cards[card] = actor to person
                if (person.source != ElevateActorSource.TMDB) {
                    val portrait = card.findViewById<View>(R.id.voice_actor_image_holder2) ?: continue
                    bindAnimeNames(card, actor, adapter)
                    card.setOnClickListener(null)
                    card.setOnTouchListener(null)
                    card.isClickable = false
                    card.isFocusable = false
                    portrait.isFocusable = true
                    portrait.nextFocusUpId = card.nextFocusUpId
                    portrait.nextFocusLeftId = card.nextFocusLeftId
                    portrait.nextFocusRightId = card.nextFocusRightId
                    portrait.setOnLongClickListener { searchLongPress.onLongClick(card) }
                    portrait.setOnTouchListener(touch)
                    portrait.setOnClickListener {
                        if (!active || pendingAnimation != null ||
                            !ElevateFeaturePrefs.enabled(appContext, ElevateFeature.ACTOR_INFORMATION) ||
                            list.getChildAdapterPosition(card) != pos || adapter.getItemOrNull(pos) !== actor ||
                            pageUrl != (model.page.value as? Resource.Success<ResultData>)?.value?.url)
                            return@setOnClickListener
                        val voice = actor.voiceActor
                        val selected = if (person.source == ElevateActorSource.ANILIST_CHARACTER &&
                            adapter.inverted[actor] == true && voice != null && person.voiceId != null &&
                            !voice.image.isNullOrBlank()) {
                            ElevateActorPersonRef(person.voiceId, voice.name, voice.image, false,
                                ElevateActorSource.ANILIST_VOICE)
                        } else person
                        portrait.animate().cancel()
                        portrait.scaleX = 1f
                        portrait.scaleY = 1f
                        val holder = list.findViewHolderForAdapterPosition(pos)
                        if (holder is ViewHolderState<*>) {
                            @Suppress("UNCHECKED_CAST")
                            adapter.onUpdateContent(holder as ViewHolderState<Any>, actor, pos)
                            // Core rebinds the card; restore picture-only click routing.
                            attachClicks()
                        }
                        openAfterAnimation(card, portrait, pos, actor, adapter, selected)
                    }
                    continue
                }
                card.setOnTouchListener(touch)
                val click = object : View.OnClickListener {
                    override fun onClick(view: View) {
                        if (!active || !ElevateFeaturePrefs.enabled(appContext, ElevateFeature.ACTOR_INFORMATION)) return
                        if (pendingAnimation != null || pageUrl !=
                            (model.page.value as? Resource.Success<ResultData>)?.value?.url)
                            return
                        val current = list.getChildAdapterPosition(view)
                        if (current != pos || adapter.getItemOrNull(current) !== actor) {
                            return
                        }
                        card.findViewById<View>(R.id.voice_actor_image_holder2)?.let {
                            it.animate().cancel()
                            it.scaleX = 1f
                            it.scaleY = 1f
                        }
                        val holder = list.findViewHolderForAdapterPosition(pos)
                        if (holder is ViewHolderState<*>) {
                            @Suppress("UNCHECKED_CAST")
                            adapter.onUpdateContent(holder as ViewHolderState<Any>, actor, pos)
                            // Core's rebind installs its old click listener.
                            view.setOnClickListener(this)
                            view.setOnLongClickListener(searchLongPress)
                            view.setOnTouchListener(touch)
                        }
                        openAfterAnimation(card, view, pos, actor, adapter, person)
                    }
                }
                card.setOnClickListener(click)
                // Long-press always opens the existing in-app CloudStream search.
            }
        }

        private fun openAfterAnimation(card: View, focus: View, pos: Int, actor: ActorData,
            adapter: ActorAdaptor, person: ElevateActorPersonRef) {
            val running = card.findViewById<View>(R.id.voice_actor_image_holder2)?.animation
            if (running == null || running.hasEnded()) {
                controller.click(person, focus)
                return
            }
            pendingAnimation = running
            running.setAnimationListener(object : android.view.animation.Animation.AnimationListener {
                override fun onAnimationStart(a: android.view.animation.Animation?) = Unit
                override fun onAnimationRepeat(a: android.view.animation.Animation?) = Unit
                override fun onAnimationEnd(a: android.view.animation.Animation?) {
                    if (pendingAnimation !== running) return
                    pendingAnimation = null
                    running.setAnimationListener(null)
                    if (fragment.isAdded && focus.isAttachedToWindow &&
                        list.getChildAdapterPosition(card) == pos &&
                        adapter.getItemOrNull(pos) === actor)
                        controller.click(person, focus)
                }
            })
        }

        private fun RecyclerView.childrenToReset() {
            for (index in 0 until childCount) {
                getChildAt(index).findViewById<View>(
                    R.id.voice_actor_image_holder2)?.let { portrait ->
                    portrait.animate().cancel()
                    portrait.scaleX = 1f
                    portrait.scaleY = 1f
                }
            }
        }
        fun stop(retainForNavigation: Boolean = false, clearSavedState: Boolean = false) {
            active = false
            restoringCast = false
            pendingAnimation?.setAnimationListener(null)
            pendingAnimation = null
            list.childrenToReset()
            animeNames.keys.toList().forEach(::resetAnimeNames)
            loadJob?.cancel()
            model.page.removeObserver(observer)
            model.selectedSeasonIndex.removeObserver(seasonIndexObserver)
            model.seasonSelections.removeObserver(seasonChoicesObserver)
            tree?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
            tree = null
            observedAdapter?.unregisterAdapterDataObserver(dataObserver)
            observedAdapter = null
            cards.clear()
            controller.stop(retainForNavigation, clearSavedState)
            (list.adapter as? ActorAdaptor)?.let { adapter ->
                val page = (model.page.value as? Resource.Success<ResultData>)?.value
                adapter.submitList(page?.actors.orEmpty())
                list.post {
                    if (list.adapter === adapter) adapter.notifyDataSetChanged()
                }
                list.visibility = if (castEnabled() && !page?.actors.isNullOrEmpty())
                    View.VISIBLE else View.GONE
                castText?.visibility = if (page?.actorsText == null) View.GONE else View.VISIBLE
            }
        }
    }

    fun start() {
        appContext.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? MainActivity)?.let(::use)
    }

    private fun use(activity: FragmentActivity) {
        if (host === activity) return
        detach()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { f ->
                f.view?.let { attach(f, it) }
                if (f.isAdded) scan(f.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun detach() {
        val previousHost = host
        val clearState = !ElevateFeaturePrefs.enabled(appContext, ElevateFeature.ACTOR_INFORMATION)
        previousHost?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragments)
        bindings.values.toList().forEach { it.stop(clearSavedState = clearState) }
        bindings.clear()
        previousHost?.let { ElevateActorInformation.releaseRetained(it, clearState) }
        host = null
    }

    fun stop() {
        appContext.unregisterActivityLifecycleCallbacks(this)
        detach()
        main.cancel()
        io.cancel()
        synchronized(anilistCache) { anilistCache.clear() }
        seasonCharacters.clear()
        characterWork = null
    }
    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) use(activity)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) detach()
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
