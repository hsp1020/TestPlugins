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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val responseField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("currentResponse")
            .apply { isAccessible = true }
    }.getOrNull()
    private data class CastResult(val actors: List<ActorData>,
        val people: List<ElevateActorPersonRef>?)
    private data class Cached(val at: Long, val result: CastResult)
    private val anilistCache = LinkedHashMap<String, Cached>()
    private val anilistFlights = mutableMapOf<String, Deferred<CastResult?>>()

    private data class Ids(
        val anilist: String? = null, val mal: String? = null, val kitsu: String? = null,
        val tmdb: String? = null, val imdb: String? = null, val simkl: String? = null
    ) {
        fun hasNonKitsu() = listOf(anilist, mal, tmdb, imdb, simkl).any { it != null }
    }

    private fun positive(raw: String?): String? =
        raw?.substringBefore(':')?.toLongOrNull()?.takeIf { it > 0 }?.toString()

    private fun ids(page: ResultData, response: LoadResponse?): Ids {
        val found = ElevateMediaIdentity.collect(
            response, extraSync = page.syncData, urls = listOf(page.url)
        )
        return Ids(found.anilist, found.mal, found.kitsu,
            found.tmdb, found.imdb, found.simkl)
    }

    private suspend fun anilist(id: String): CastResult? {
        val now = System.currentTimeMillis()
        val flight = synchronized(anilistCache) {
            anilistCache[id]?.takeIf { now - it.at in 0 until 43_200_000L }
                ?.let {
                    return it.result
                }
            anilistFlights[id] ?: io.async(start = CoroutineStart.LAZY) {
                val rows = try {
                    id.toIntOrNull()?.let { ElevateAniListActors.cast(it) }.orEmpty()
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
                    val cast = try { AccountManager.aniListApi.load(null, id)?.actors }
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
    private suspend fun animeMapped(source: String, id: String): CastResult? {
        val mapped = ElevateAnimeIdResolver.resolve(source, id)
        if (mapped == null) return null
        return mapped.anilist?.let { anilist(it) }
    }

    private suspend fun tmdb(raw: String, movie: Boolean, locale: String,
        season: Int?): CastResult? {
        val id = positive(raw)
        val apiKey = ElevateIdResolver.tmdbApiKey()
        if (id == null || apiKey == null) {
            return null
        }
        return try {
            // Credits live in a separate shared cache entry, not inside details().
            val json = (if (movie) ElevateTmdbMetadata.credits(id, true, locale)
                else season?.let { ElevateTmdbMetadata.aggregateCredits(id, it, locale) }
                    ?: ElevateTmdbMetadata.aggregateCredits(id, null, locale)) ?: return null
            withContext(Dispatchers.Default) {
                val pairs = ArrayList<Pair<ActorData, ElevateActorPersonRef>>()
                val crew = json.optJSONArray("crew")
                if (crew != null) for (i in 0 until crew.length()) {
                    val obj = crew.optJSONObject(i) ?: continue
                    val jobs = if (movie) listOf(obj.optString("job")) else
                        obj.optJSONArray("jobs")?.let { list ->
                            (0 until list.length()).mapNotNull { list.optJSONObject(it)?.optString("job") }
                        }.orEmpty()
                    val roles = jobs.mapNotNull { job ->
                        when {
                            job == "Director" -> "Director"
                            job == "Writer" || !movie && job in setOf("Screenplay", "Story", "Teleplay") -> "Writer"
                            else -> null
                        }
                    }.distinct()
                    if (roles.isEmpty()) continue
                    val job = roles.sortedBy { if (it == "Director") 0 else 1 }.joinToString(", ")
                    val name = obj.optString("name").takeIf(String::isNotBlank) ?: continue
                    val personId = obj.optInt("id").takeIf { it > 0 } ?: continue
                    val photo = obj.optString("profile_path")
                        .takeIf { it.startsWith("/") }
                        ?.let { "https://image.tmdb.org/t/p/w185$it" } ?: noActorImage
                    val existing = pairs.indexOfFirst { it.second.id == personId }
                    if (existing >= 0) {
                        val roles = listOfNotNull(pairs[existing].first.roleString, job)
                            .flatMap { it.split(", ") }.distinct()
                            .let { if (movie) it else it.sortedBy { role -> if (role == "Director") 0 else 1 } }
                            .joinToString(", ")
                        pairs[existing] = ActorData(Actor(name, photo), roleString = roles) to
                            ElevateActorPersonRef(personId, name, photo, true)
                    } else pairs += ActorData(Actor(name, photo), roleString = job) to
                        ElevateActorPersonRef(personId, name, photo, true)
                }
                if (!movie) pairs.sortBy { row ->
                    when (row.first.roleString) {
                        "Director, Writer" -> 0
                        "Director" -> 1
                        else -> 2
                    }
                }
                val cast = json.optJSONArray("cast")
                if (cast != null) for (i in 0 until cast.length()) {
                    val obj = cast.optJSONObject(i) ?: continue
                    val personId = obj.optInt("id").takeIf { it > 0 } ?: continue
                    val name = obj.optString("name").takeIf(String::isNotBlank) ?: continue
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
                    pairs += ActorData(Actor(name, photo), roleString = role) to
                        ElevateActorPersonRef(personId, name, photo, false)
                }
                pairs.takeIf { it.isNotEmpty() }?.let { rows ->
                    CastResult(rows.map { it.first }, rows.map { it.second })
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (e: Exception) {
            null
        }
    }

    /** Provider actors remain available only after Elevate API resolution has failed. */
    private suspend fun resolve(page: ResultData, response: LoadResponse?, ids: Ids,
        selectedSeason: Int?, multiSeason: Boolean, locale: String): CastResult? {
        val type = response?.type
        val kind = runCatching {
            JSONObject(response?.url ?: page.url).optString("type").lowercase()
        }.getOrNull()
        val movie = type in setOf(TvType.Movie, TvType.AnimeMovie) ||
            (type == null || type == TvType.Others) && kind == "movie"
        val nativeAnime = type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
            (type in setOf(TvType.Others, TvType.Cartoon) &&
                (ids.anilist != null || ids.mal != null))
        val simklMapping = if (!nativeAnime)
            ElevateMediaIdentity.simklMapping(
                ElevateMediaIdentity.Ids(imdb = ids.imdb, tmdb = ids.tmdb, simkl = ids.simkl), movie)
            else null
        val aioMapping = if (!nativeAnime && simklMapping == null && !movie &&
            selectedSeason != null && !ElevateMediaIdentity.confirmedNonAnimation(
                response, page.syncData, ids.tmdb, ids.imdb, movie, locale)) {
            val imdb = ids.imdb ?: ids.tmdb?.let {
                ElevateIdResolver.imdbForTmdb(it, false)
            }
            imdb?.let { ElevateAnimeIdResolver.resolveImdbSeason(it, selectedSeason) }
                ?.takeIf { mapped -> ElevateWatchHistoryRules.verifiedSeason(
                    selectedSeason, listOf(mapped.imdbSeason, mapped.tvdbSeason,
                        mapped.traktSeason, mapped.tmdbSeason), multiSeason) }
        } else null
        // Independent anime titles can have a different cast for each selected season.
        val selectedEpisodes = if (!movie && selectedSeason != null)
            (response as? TvSeriesLoadResponse)?.episodes?.filter {
                it.season == selectedSeason && (it.episode ?: 0) > 0
            }.orEmpty() else emptyList()
        val episodeIds = selectedEpisodes.map {
            ElevateMediaIdentity.collect(episodeData = it.data)
        }
        val seasonAnilist = episodeIds.mapNotNull { it.anilist }.distinct().singleOrNull()
        val seasonMal = episodeIds.mapNotNull { it.mal }.distinct().singleOrNull()
        val seasonKitsu = episodeIds.mapNotNull { it.kitsu }.distinct().singleOrNull()
        val seasonAnime = nativeAnime || simklMapping?.segment == "anime" ||
            aioMapping != null || ids.anilist != null || ids.mal != null || ids.kitsu != null
        android.util.Log.i("ElevateSeasonAudit", "feature=ACTOR phase=INPUT" +
            " season=$selectedSeason multi=$multiSeason anime=$seasonAnime" +
            " imdb=${ids.imdb} pageAl=${ids.anilist} episodeAl=$seasonAnilist" +
            " episodeMal=$seasonMal episodeKitsu=$seasonKitsu episodes=${selectedEpisodes.size}")
        if (seasonAnime && selectedSeason != null && selectedEpisodes.isNotEmpty()) {
            // These IDs were found in the chosen season's own episodes, never the page-wide metadata.
            seasonAnilist?.let { id -> anilist(id)?.let {
                android.util.Log.i("ElevateSeasonAudit",
                    "feature=ACTOR phase=RESULT status=MATCH via=SEASON_EPISODE" +
                    " season=$selectedSeason al=$id cast=${it.actors.size}")
                return it
            } }
            seasonMal?.let { id -> animeMapped("mal", id)?.let {
                android.util.Log.i("ElevateSeasonAudit",
                    "feature=ACTOR phase=RESULT status=MATCH via=SEASON_MAL" +
                    " season=$selectedSeason mal=$id cast=${it.actors.size}")
                return it
            } }
            seasonKitsu?.let { id -> animeMapped("kitsu", id)?.let {
                android.util.Log.i("ElevateSeasonAudit",
                    "feature=ACTOR phase=RESULT status=MATCH via=SEASON_KITSU" +
                    " season=$selectedSeason kitsu=$id cast=${it.actors.size}")
                return it
            } }
            val first = selectedEpisodes.first()
            val firstIds = ElevateMediaIdentity.collect(episodeData = first.data)
            val imdb = ids.imdb ?: ids.tmdb?.let {
                ElevateIdResolver.imdbForTmdb(it, false)
            }
            val verified = ElevateAnimeIdResolver.verifiedEpisode(imdb,
                firstIds.imdbSeason ?: selectedSeason,
                firstIds.imdbEpisode ?: first.episode ?: 0,
                firstIds.original?.takeIf {
                    it.matches(Regex("(?:kitsu|mal|anilist):[0-9]+"))
                }, "ACTOR")
            val resolvedCast = verified?.mapping?.anilist?.let { anilist(it) }
                ?: verified?.mapping?.mal?.let { animeMapped("mal", it) }
            android.util.Log.i("ElevateSeasonAudit", "feature=ACTOR phase=ROUTE" +
                " season=$selectedSeason lookup=S${firstIds.imdbSeason ?: selectedSeason}:" +
                "E${firstIds.imdbEpisode ?: first.episode} status=${if (resolvedCast != null) "MATCH" else "UNVERIFIED"}" +
                " via=${verified?.via} al=${verified?.mapping?.anilist}" +
                " cast=${resolvedCast?.actors?.size ?: 0}")
            if (resolvedCast != null) return resolvedCast
        }
        if (simklMapping?.segment == "anime" || aioMapping != null) {
            if (movie) return simklMapping?.anilist?.let { anilist(it) }
                ?: simklMapping?.mal?.let { animeMapped("mal", it) }
            val imdb = ids.imdb ?: simklMapping?.imdb
            val mapped = aioMapping ?: if (imdb != null && selectedSeason != null)
                ElevateAnimeIdResolver.resolveImdbSeason(imdb, selectedSeason)
                    ?.takeIf { candidate -> ElevateWatchHistoryRules.verifiedSeason(
                        selectedSeason, listOf(candidate.imdbSeason, candidate.tvdbSeason,
                            candidate.traktSeason, candidate.tmdbSeason), multiSeason) }
            else null
            mapped?.anilist?.let { anilist(it) }?.let { return it }
            mapped?.mal?.let { animeMapped("mal", it) }?.let { return it }
            // Never use a title-wide AniList ID as another season's cast.
            return if (simklMapping?.segment == "anime" && !multiSeason &&
                (selectedSeason == null || selectedSeason == 1))
                simklMapping.anilist?.let { anilist(it) }
                    ?: simklMapping.mal?.let { animeMapped("mal", it) }
                else null
        }
        val anime = nativeAnime
        val tmdbSeason = if (movie || anime) null else {
            val episodes = (response as? TvSeriesLoadResponse)?.episodes.orEmpty()
            val season = selectedSeason ?: episodes.mapNotNull { it.season }.distinct().singleOrNull()
            val originalSeasons = episodes.filter { it.season == season && (it.episode ?: 0) > 0 }
                .map { ElevateMediaIdentity.collect(episodeData = it.data).imdbSeason }
            // A provider can display specials after regular seasons. Keep TMDB season zero.
            if (originalSeasons.isNotEmpty() && originalSeasons.all { it == 0 }) 0
            else season?.takeIf { it >= 0 }
        }
        val options = if (anime) {
            if (multiSeason) emptyList() else listOf("anilist", "mal")
        } else listOf("tmdb", "imdb", "simkl")
        val attemptedTmdb = mutableSetOf<String>()
        suspend fun lookupTmdb(raw: String): CastResult? {
            val id = positive(raw) ?: return null
            return if (attemptedTmdb.add(id)) tmdb(id, movie, locale, tmdbSeason) else null
        }
        for (candidate in options) {
            val result = when (candidate) {
                "anilist" -> ids.anilist?.let { anilist(it) }
                "mal" -> ids.mal?.let { animeMapped("mal", it) }
                "tmdb" -> ids.tmdb?.let { lookupTmdb(it) }
                "imdb" -> ids.imdb?.let { imdb ->
                    ElevateIdResolver.tmdbForImdb(imdb, movie)?.let { lookupTmdb(it) }
                }
                "simkl" -> ids.simkl?.let { simkl ->
                    (simklMapping ?: ElevateIdResolver.simkl(simkl, movie))?.tmdb?.let { lookupTmdb(it) }
                }
                else -> null
            }
            if (result != null) return result
        }
        // A single-season anime page already carries its own title-specific IDs.
        // Consult the IMDb season mapping only for multi-season pages or as a fallback.
        if (anime && !movie && selectedSeason != null && ids.imdb != null) {
            val mapping = ElevateAnimeIdResolver.resolveImdbSeason(ids.imdb, selectedSeason)
                ?.takeIf { candidate -> ElevateWatchHistoryRules.verifiedSeason(
                    selectedSeason, listOf(candidate.imdbSeason, candidate.tvdbSeason,
                        candidate.traktSeason, candidate.tmdbSeason), multiSeason) }
            val seasonal = mapping?.anilist?.let { anilist(it) }
            if (seasonal != null) return seasonal
        }
        val fallback = if (anime && !multiSeason && !ids.hasNonKitsu() && ids.kitsu != null)
            animeMapped("kitsu", ids.kitsu) else null
        return fallback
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
            if (actor.voiceActor == null) {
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
            val season = model.selectedSeasonIndex.value?.takeIf { it >= 0 }
                ?.let { model.seasonSelections.value?.getOrNull(it)?.second }
            val multiSeason = (model.seasonSelections.value?.size ?: 0) > 1
            val ids = ids(page, response)
            val identity = page.url + "|" + ids + "|" + (response?.type ?: "unknown") +
                "|" + (season ?: "pending") + "|" + multiSeason
            if (identity == pageIdentity) {
                attachClicks()
                return
            }
            pageIdentity = identity
            pageUrl = page.url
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
            if (response is TvSeriesLoadResponse &&
                (response.type in setOf(TvType.Anime, TvType.OVA) ||
                    (response.type in setOf(TvType.Others, TvType.Cartoon) &&
                        (ids.anilist != null || ids.mal != null)) ||
                    ((ids.simkl != null || ids.imdb != null || ids.tmdb != null) &&
                        response.episodes.mapNotNull { it.season }.distinct().size > 1)) &&
                season == null) {
                return
            }
            loadJob = main.launch {
                val loaded = try {
                    MetaTrace.timed("CAST_RESOLVE", "${page.url.hashCode()}:$season") { resolve(page, response, ids, season, multiSeason,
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
                android.util.Log.i("ElevateSeasonAudit", "feature=ACTOR phase=APPLY" +
                    " season=$season multi=$multiSeason" +
                    " status=${if (loaded != null) "MAPPED" else if (fallback.isNotEmpty()) "PAGE_FALLBACK" else "EMPTY"}" +
                    " count=${resolved.actors.size}")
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
                list.post { attachClicks(); MetaTrace.log("CAST_UI_POST", "key=${page.url.hashCode()} count=${actors.size}") }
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
