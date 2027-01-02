package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.text.Editable
import android.text.TextWatcher
import androidx.appcompat.widget.AppCompatSpinner
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.ui.SyncWatchType
import com.lagradost.cloudstream3.ui.library.LibraryViewModel
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

private const val historyLogTag = "ElevateHistorySync"

private val historySequence = java.util.concurrent.atomic.AtomicLong()
private val historyIdPattern = Regex("(?:tt)?[0-9]+")

private class HistoryReadTrace(imdb: String?, private val season: Int) {
    private val key = "${historyPublicId(imdb) ?: "unknown"}:$season:${historySequence.incrementAndGet()}"
    private val start = android.os.SystemClock.elapsedRealtime()
    fun log(stage: String, detail: String) {
        android.util.Log.i(historyLogTag,
            "$stage key=$key season=$season ms=${android.os.SystemClock.elapsedRealtime() - start} $detail")
    }
}

// Only public provider IDs, never raw sync data, URLs, tokens, or account IDs.
private fun historyPublicId(id: String?): String? =
    id?.takeIf { it.length <= 24 && it.matches(historyIdPattern) }

private fun ElevateAnimeIdResolver.Mapping?.historyCoordinates(): String = if (this == null) "none" else
    "imdb=${historyPublicId(episodeImdb ?: imdb)}:$imdbSeason:$imdbFromEpisode " +
        "tvdb=${historyPublicId(tvdb)}:$tvdbSeason:$tvdbFromEpisode " +
        "tmdb=${historyPublicId(tmdb)}:$tmdbSeason mal=${historyPublicId(mal)} " +
        "anilist=${historyPublicId(anilist)} kitsu=${historyPublicId(kitsu)} simkl=${historyPublicId(simkl)}"

/** Independently owns native detail-page watch history controls for every provider. */
internal class ElevateWatchHistoryHook(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var host: FragmentActivity? = null
    private val probes = mutableMapOf<Fragment, SeasonSyncProbe>()
    private val nativeScopes = mutableMapOf<Fragment, ElevateNativeSyncScope>()
    private fun prepare(fragment: Fragment) {
        if (fragment is com.lagradost.cloudstream3.ui.result.ResultFragmentPhone && fragment !in nativeScopes &&
            (fragment.view == null || hasPhonePanel(fragment.requireView())))
            ElevateNativeSyncScope.install(fragment, player = false)?.let { nativeScopes[fragment] = it }
    }
    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(fm: FragmentManager, fragment: Fragment, state: Bundle?) {
            prepare(fragment)
        }
        override fun onFragmentDestroyed(fm: FragmentManager, fragment: Fragment) {
            nativeScopes.remove(fragment)?.restore()
        }
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, state: Bundle?
        ) { attach(fragment, view) }

        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) {
            fragment.view?.let { attach(fragment, it) }
        }

        override fun onFragmentPaused(fm: FragmentManager, fragment: Fragment) {
            nativeScopes[fragment]?.invalidate()
            probes[fragment]?.clearScoreRead()
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            probes.remove(fragment)?.stop()
            nativeScopes[fragment]?.invalidate()
        }
    }

    private fun isDetail(fragment: Fragment): Boolean {
        var type: Class<*>? = fragment.javaClass
        while (type != null) {
            if (type.name in setOf(
                "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone",
                "com.lagradost.cloudstream3.ui.result.ResultFragmentTv"
            )) return true
            type = type.superclass
        }
        return false
    }

    private fun hasPhonePanel(root: View): Boolean =
        (root.findViewById<View>(R.id.result_sync_names) as? TextView)?.parent is LinearLayout

    private fun attach(fragment: Fragment, root: View) {
        if (!isDetail(fragment) || probes.containsKey(fragment)) return
        val tv = fragment.javaClass.name.endsWith("ResultFragmentTv")
        if (tv && root.findViewById<View>(R.id.result_play_parent) == null) {
            android.util.Log.i(historyLogTag, "HISTORY_HOOK event=SKIP reason=TV_PANEL_MISSING")
            return
        }
        if (!tv && !hasPhonePanel(root)) {
            android.util.Log.i(historyLogTag, "HISTORY_HOOK event=SKIP reason=PHONE_PANEL_MISSING")
            nativeScopes.remove(fragment)?.restore(refresh = true)
            return
        }
        prepare(fragment)
        // If the native guard could not be installed, leave the phone UI native.
        if (!tv && nativeScopes[fragment] == null) return
        android.util.Log.i(historyLogTag, "HISTORY_HOOK event=ATTACH tv=$tv")
        try {
            val probe = SeasonSyncProbe(fragment, root, nativeScopes[fragment])
            probes[fragment] = probe
            probe.start()
        } catch (e: Exception) {
            try {
                probes.remove(fragment)?.stop()
            } finally {
                nativeScopes.remove(fragment)?.restore(refresh = true)
            }
            android.util.Log.w(historyLogTag, "HISTORY_HOOK event=SKIP reason=ATTACH_FAILED", e)
        }
    }

    fun start() {
        android.util.Log.i(historyLogTag, "HISTORY_HOOK event=START")
        application.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? MainActivity)?.let(::use)
    }

    private fun use(activity: FragmentActivity) {
        if (host === activity) return
        detach()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { f ->
                if (f.isAdded) {
                    prepare(f)
                    f.view?.let { attach(f, it) }
                    scan(f.childFragmentManager)
                }
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun detach(restoreUi: Boolean = false) {
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragments)
        probes.values.toList().forEach { it.stop() }
        probes.clear()
        nativeScopes.forEach { (fragment, scope) ->
            scope.restore(refresh = restoreUi && fragment.isAdded && fragment.view != null)
        }
        nativeScopes.clear()
        host = null
    }

    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        detach(restoreUi = true)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) use(activity)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (activity === host) detach()
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    private data class SeasonTrackerIds(
        val mal: Int?, val aniList: Int?, val kitsu: Int?,
        val simkl: Int? = null, val tvdb: Int? = null,
        val tvdbSeason: Int? = null, val tmdbSeason: Int? = null,
        val localSimkl: Boolean = false,
        val expectedTvdbEpisodes: Set<Int>? = null
    )

    private class SeasonSyncProbe(
        private val fragment: Fragment, private val root: View,
        private val nativeScope: ElevateNativeSyncScope?
    ) {
        private companion object {
            val IMDb = Regex("tt\\d+")
            val allowed = ElevateWatchHistoryRules.animePrefixes + "simkl"
            val titles = mapOf("mal" to "MAL", "anilist" to "AniList",
                "kitsu" to "Kitsu", "simkl" to "Simkl")

            val pendingWrites = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            // Public identity/episode metadata only; share the existing bounded caches across detail screens.
            private val animeEpisodeCache = LinkedHashMap<Int, AnimeCatalog>(48, .75f, true)
            private val animeSearchCache = LinkedHashMap<Pair<String, Int>, Pair<Long, List<Int>>>(24, .75f, true)
            private val episodeCountCache = LinkedHashMap<Pair<String, String>, Pair<Long, Int>>(48, .75f, true)
            private val episodeCountFlights = mutableMapOf<Pair<String, String>, CompletableDeferred<Int?>>()
            private val historyPartGate = Semaphore(5)
        }

        private data class Draft(
            var status: SyncWatchType, var watched: Int, var score: Score?,
            var explicitNone: Boolean = false, var explicitStatus: Boolean = false
        ) {
            fun snapshot() = copy()
        }

        private data class Tracker(
            val prefix: String, val id: String, val repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            var baseline: Draft? = null, var draft: Draft? = null,
            var total: Int? = null, var totalSource: String = "unknown",
            var error: String? = null, var loading: Boolean = true, var saving: Boolean = false,
            var writeBlocked: String? = null, var simklSeason: SimklSeasonSnapshot? = null,
            var simklAnime: AnimeSnapshot? = null, var ratingLoaded: Boolean = true,
            var seasonMapping: SeasonTrackerIds? = null,
            var splitParts: List<SplitPart>? = null
        )

        private data class SplitPart(val id: String, val start: Int, val count: Int, val draft: Draft)

        private data class SimklSeasonSnapshot(
            val ids: JSONObject,
            val seasonNumber: Int,
            val available: List<Int>,
            val watched: Set<Int>,
            val otherSeasons: Map<Int, Set<Int>>,
            val listStatus: SyncWatchType?
        )

        private fun simklSeasonStatus(snap: SimklSeasonSnapshot): SyncWatchType {
            if (snap.watched.size == snap.available.size) return SyncWatchType.COMPLETED
            val global = snap.listStatus
            if (global == SyncWatchType.ONHOLD || global == SyncWatchType.DROPPED ||
                global == SyncWatchType.PLANTOWATCH || global == SyncWatchType.REWATCHING)
                return global
            return if (snap.watched.isEmpty()) SyncWatchType.NONE
                else SyncWatchType.WATCHING
        }

        private fun simklIds(id: String): JSONObject? {
            val obj = runCatching { JSONObject(id) }.getOrNull() ?: return null
            val ids = JSONObject()
            for ((key, out) in listOf("Imdb" to "imdb", "Simkl" to "simkl",
                "Mal" to "mal", "AniList" to "anilist", "Tvdb" to "tvdb")) {
                val value = obj.optString(key).takeIf { it.isNotBlank() }
                if (value != null) ids.put(out, value)
            }
            return ids.takeIf { it.length() > 0 }
        }

        private fun JSONObject.showIds() = optJSONObject("show")?.optJSONObject("ids") ?: optJSONObject("ids")

        private fun JSONObject.matchesAnyId(other: JSONObject) = keys().asSequence().any { key ->
            val value = optString(key)
            value.isNotBlank() && value == other.optString(key)
        }

        private suspend fun watchedRows(headers: Map<String, String>, payload: JSONArray, trace: HistoryReadTrace? = null): JSONArray? {
            return try {
                trace?.log("HISTORY_SIMKL_WATCHED", "event=REQUEST inputCount=${payload.length()}")
                val response = app.post("https://api.simkl.com/sync/watched?extended=episodes",
                    headers = headers, requestBody = payload.toString().toRequestBody())
                trace?.log("HISTORY_SIMKL_WATCHED", "event=HTTP http=${response.code}")
                if (response.code in 200..299) JSONArray(response.text).also {
                    trace?.log("HISTORY_SIMKL_WATCHED", "event=RESPONSE rows=${it.length()}")
                } else {
                    response.okhttpResponse.close()
                    null
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                trace?.log("HISTORY_SIMKL_WATCHED", "event=ERROR type=${e.javaClass.simpleName}")
                null
            }
        }

        private suspend fun simklSeasonRead(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            id: String, requested: Int, initialStatus: SimklApi.SimklSyncStatus? = null,
            trace: HistoryReadTrace? = null
        ): SimklSeasonSnapshot? {
            val token = repo.authToken() ?: run {
                trace?.log("HISTORY_SIMKL_SEASON", "event=SKIP reason=NO_AUTH_TOKEN")
                return null
            }
            val headers = SimklApi.getHeaders(token) +
                mapOf("content-type" to "application/json")
            val ids = simklIds(id)
            if (ids == null) {
                trace?.log("HISTORY_SIMKL_SEASON", "event=SKIP reason=INVALID_ID")
                return null
            }
            return try {
                val payload = JSONArray().put(ids)
                val records = watchedRows(headers, payload, trace) ?: return null
                val record = (0 until records.length()).mapNotNull { records.optJSONObject(it) }
                    .singleOrNull { row ->
                        ids.matchesAnyId(row)
                    }
                val rows = record?.optJSONArray("seasons")
                val seasons = (0 until (rows?.length() ?: 0)).mapNotNull { rows?.optJSONObject(it) }
                val parsed = linkedMapOf<Int, Pair<List<Int>,Set<Int>>>()
                var malformed = false
                for (part in seasons) {
                    val n = part.optInt("number")
                    val episodes = part.optJSONArray("episodes")
                    if (n <= 0 || episodes == null) { malformed = true; break }
                    val all = mutableListOf<Int>()
                    val viewed = mutableSetOf<Int>()
                    for (i in 0 until episodes.length()) {
                        val episode = episodes.optJSONObject(i)
                        val ep = episode?.optInt("number") ?: 0
                        val watchedFlag = episode?.opt("watched")
                        if (ep <= 0 || watchedFlag !is Boolean) {
                            malformed = true; break
                        }
                        all += ep
                        if (watchedFlag) viewed += ep
                    }
                    if (malformed || all.size != all.distinct().size || parsed.containsKey(n)) {
                        malformed = true; break
                    }
                    parsed[n] = all.sorted() to viewed
                }
                val chosen = parsed[requested]
                // A season without watched history may not appear in /sync/watched.
                // Ask Simkl's native episode constructor for the canonical
                // season catalog. Never synthesize episode numbers from a
                // different provider's displayed episode count.
                val fallback = if (!malformed && chosen == null) {
                    val state = initialStatus ?: run {
                        repo.status(id).getOrNull() as? SimklApi.SimklSyncStatus
                    }
                    val episodes = state?.episodeConstructor?.getEpisodes()
                        ?.filter { it.season == requested && it.episode > 0 }
                        ?.map { it.episode }
                        ?.sorted()
                    val actualStatus = record?.takeIf { it.has("list") }
                        ?.let { simklWatchlistStatus(it.opt("list")) }
                        ?: simklTvLibraryStatus(repo, ids)
                    val safe = state != null && actualStatus != null &&
                        !episodes.isNullOrEmpty() &&
                        episodes.distinct().size == episodes.size &&
                        (record != null || state.watchedEpisodes == 0)
                    if (safe) Pair(episodes!! to emptySet<Int>(), actualStatus!!) else null
                } else null
                trace?.log("HISTORY_SIMKL_SEASON", "event=PARSE matchedRecord=${record != null} " +
                    "returnedSeasons=${parsed.keys} malformed=$malformed direct=${chosen != null} fallback=${fallback != null}")
                val selected = chosen ?: fallback?.first
                val listStatus = record?.takeIf { it.has("list") }
                    ?.let { simklWatchlistStatus(it.opt("list")) } ?: fallback?.second
                val result = if (!malformed && selected != null && selected.first.isNotEmpty())
                    SimklSeasonSnapshot(ids, requested, selected.first, selected.second,
                        parsed.filterKeys { it != requested }.mapValues { it.value.second }, listStatus)
                else null
                trace?.log("HISTORY_SIMKL_SEASON", "event=END success=${result != null} count=${result?.available?.size}")
                result
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) {
                  trace?.log("HISTORY_SIMKL_SEASON", "event=ERROR type=${e.javaClass.simpleName}")
                  null
              }
        }

        private suspend fun simklLibraryObject(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            endpoint: String
        ): JSONObject? {
            val headers=SimklApi.getHeaders(repo.authToken() ?: return null)
            val response=try {
                app.get("https://api.simkl.com/sync/all-items/$endpoint",
                    headers=headers,cacheTime=0)
            } catch(e: CancellationException) { throw e }
              catch(e: Exception) { return null }
            if(response.code !in 200..299) { response.okhttpResponse.close(); return null }
            val body=response.text.trim()
            return if(body=="null") JSONObject()
                else runCatching { JSONObject(body) }.getOrNull()
        }

        private data class ScoreRead(val account: Int, val at: Long, val ratings: Map<Int, Int?>)
        @Volatile private var scoreRead: ScoreRead? = null
        private val scoreGate = kotlinx.coroutines.sync.Mutex()
        private val scoreEpoch = java.util.concurrent.atomic.AtomicLong()
        fun clearScoreRead() {
            scoreEpoch.incrementAndGet()
            scoreRead = null
        }

        private suspend fun animeScores(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo, targets: List<JSONObject>
        ): List<Score?>? {
            val account = repo.authUser()?.id ?: return null
            val ids = targets.map { jsonInt(it, "simkl") ?: return null }
            scoreGate.lock()
            try {
                var cached = scoreRead?.takeIf { it.account == account && recent(it.at, 15_000L) }
                if (cached == null) {
                    val epoch = scoreEpoch.get()
                    val root = simklLibraryObject(repo, "anime") ?: return null
                    val rows = root.optJSONArray("anime") ?: if (root.length() == 0) JSONArray() else return null
                    val values = HashMap<Int, Int?>()
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: return null
                        val keys = row.optJSONObject("show")?.optJSONObject("ids")
                            ?: row.optJSONObject("ids") ?: return null
                        val id = jsonInt(keys, "simkl") ?: continue
                        val raw = row.opt("user_rating")
                        val rating = when (raw) {
                            null, JSONObject.NULL -> null
                            is Number -> raw.toInt()
                            else -> raw.toString().toIntOrNull() ?: -1
                        }
                        values[id] = if (values.containsKey(id)) -1 else rating
                    }
                    cached = ScoreRead(account, android.os.SystemClock.elapsedRealtime(), values)
                    if (scoreEpoch.get() == epoch && repo.authUser()?.id == account) scoreRead = cached
                }
                val ratings = cached?.ratings ?: return null
                return ids.map { id ->
                    val rating = ratings[id]
                    if (rating != null && rating !in 1..10) return null
                    rating?.let { Score.from10(it) }
                }
            } finally { scoreGate.unlock() }
        }

        private suspend fun simklScores(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            targets: List<JSONObject>, anime: Boolean
        ): List<Score?>? {
            if(targets.isEmpty())return null
            val kind=if(anime)"anime" else "shows"
            val root=simklLibraryObject(repo,kind) ?: return null
            val rows=root.optJSONArray(kind) ?: if(root.length()==0) JSONArray() else return null
            val scores=mutableListOf<Score?>()
            for(ids in targets) {
                var found: JSONObject?=null
                for(i in 0 until rows.length()) {
                    val item=rows.optJSONObject(i) ?: return null
                    val rowIds = item.showIds() ?: return null
                    if (ids.matchesAnyId(rowIds)) {
                        if(found!=null)return null
                        found=item
                    }
                }
                val raw=found?.opt("user_rating")
                val rating=when(raw) {
                    null, JSONObject.NULL -> null
                    is Number -> raw.toInt()
                    else -> raw.toString().toIntOrNull() ?: return null
                }
                if(rating!=null && rating !in 1..10)return null
                scores+=rating?.let { Score.from10(it) }
            }
            return scores
        }

        private suspend fun simklSaveScores(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            targets: List<JSONObject>, score: Score?, anime: Boolean
        ): Boolean {
            if(targets.isEmpty())return false
            val value=score?.toInt(10) ?: 0
            if(value !in 0..10)return false
            val headers=SimklApi.getHeaders(repo.authToken() ?: return false)+
                mapOf("content-type" to "application/json")
            val items=JSONArray().also { array ->
                targets.forEach { ids ->
                    val entry=JSONObject().put("ids",ids)
                    if(value>0)entry.put("rating",value)
                    array.put(entry)
                }
            }
            val action=if(value>0)"ratings" else "ratings/remove"
            val response=try {
                app.post("https://api.simkl.com/sync/$action",headers=headers,
                    requestBody=JSONObject().put("shows",items).toString().toRequestBody())
            }catch(e:CancellationException){throw e}
             catch(e:Exception){return false}
            if(response.code !in 200..299) { response.okhttpResponse.close(); return false }
            val ack=runCatching { JSONObject(response.text) }.getOrNull() ?: return false
            val saved=ack.optJSONObject(if(value>0)"added" else "deleted")
                ?.optInt("shows",-1) ?: -1
            val missing=ack.optJSONObject("not_found")
            if(saved!=targets.size ||
                (missing?.optJSONArray("shows")?.length() ?: 0)>0 ||
                (missing?.optJSONArray("anime")?.length() ?: 0)>0)return false
            for(attempt in 1..3) {
                if(attempt>1)kotlinx.coroutines.delay(if(attempt==2)350L else 900L)
                val actual=simklScores(repo,targets,anime)
                if(actual!=null && actual.all { (it?.toInt(10) ?: 0)==value })
                    return true
            }
            return false
        }

        /** Read the authoritative uncached watchlist status, including
         * untracked shows and seasons with no watched episodes. */
        private suspend fun simklTvLibraryStatus(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            ids: JSONObject
        ): SyncWatchType? {
            val root = simklLibraryObject(repo, "shows?extended=ids_only") ?: return null
            val rows = root.optJSONArray("shows") ?: if (root.length() == 0)
                JSONArray() else return null
            var found: SyncWatchType? = null
            for (i in 0 until rows.length()) {
                val entry = rows.optJSONObject(i) ?: return null
                val keys = entry.showIds() ?: return null
                if (ids.matchesAnyId(keys)) {
                    if (found != null || !entry.has("status")) return null
                    found = simklWatchlistStatus(entry.opt("status")) ?: return null
                }
            }
            return found ?: SyncWatchType.NONE
        }

        private suspend fun simklTvLibraryMembership(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            ids: JSONObject
        ): Boolean? {
            val root=simklLibraryObject(repo,"shows?extended=ids_only") ?: return null
            val rows=root.optJSONArray("shows") ?: if(root.length()==0) {
                JSONArray()
            } else return null
            for(i in 0 until rows.length()) {
                val entry=rows.optJSONObject(i) ?: return null
                val rowIds = entry.showIds() ?: return null
                if (ids.matchesAnyId(rowIds)) return true
            }
            return false
        }

        private suspend fun simklSeasonSave(
            tracker: Tracker, draft: Draft, baseline: Draft, sn: Int
        ): Boolean {
            val initial = tracker.simklSeason ?: return false
            if (draft.score != baseline.score || draft.watched !in 0..initial.available.size)
                return false
            val headers = SimklApi.getHeaders(tracker.repo.authToken() ?: return false) +
                mapOf("content-type" to "application/json")
            val url = "https://api.simkl.com/sync/"

            val clearSelectedSeason = draft.status == SyncWatchType.NONE && draft.explicitNone

            val seasonCompleted = draft.status == SyncWatchType.COMPLETED
            val requestedCount = when {
                clearSelectedSeason -> 0
                seasonCompleted -> initial.available.size
                else -> draft.watched
            }
            val countDiff = requestedCount - initial.watched.size
            val autoWatching = baseline.status == SyncWatchType.NONE &&
                draft.status == SyncWatchType.WATCHING && countDiff > 0
            val progressDemotion = draft.status == SyncWatchType.WATCHING &&
                baseline.status == SyncWatchType.COMPLETED && countDiff < 0

            val statusChanged = !clearSelectedSeason && !seasonCompleted &&
                draft.status != baseline.status && !autoWatching &&
                !progressDemotion && initial.listStatus != draft.status
            val fullDelete = ElevateWatchHistoryRules.canRemoveWholeSeries(
                clearSelectedSeason, initial.otherSeasons
            )
            if (statusChanged && (initial.listStatus == null ||
                    simklWatchlistDestination(draft.status) == null)) return false

            if(fullDelete) {

                val fresh=simklSeasonRead(tracker.repo,tracker.id,sn)
                val safe=fresh!=null && fresh.available==initial.available &&
                    fresh.watched==initial.watched &&
                    fresh.otherSeasons==initial.otherSeasons &&
                    fresh.otherSeasons.values.all { it.isEmpty() }
                if(!safe)return false
                val presentBefore=simklTvLibraryMembership(tracker.repo,initial.ids)
                    ?: return false
                if(presentBefore) {
                    val payload=JSONObject().put("shows",JSONArray().put(
                        JSONObject().put("ids",initial.ids)))
                    val response=try {
                        app.post(url+"history/remove",headers=headers,
                            requestBody=payload.toString().toRequestBody())
                    }catch(e:CancellationException){throw e}
                     catch(e:Exception){
                        return false
                     }
                    val ack=runCatching { JSONObject(response.text) }.getOrNull()
                    val deleted=ack?.optJSONObject("deleted")?.optInt("shows",-1) ?: -1
                    val notFound=ack?.optJSONObject("not_found")?.optJSONArray("shows")?.length() ?: 0
                    if(response.code !in 200..299 || deleted<=0 || notFound!=0)return false
                }else if(initial.watched.isNotEmpty() || fresh?.listStatus!=SyncWatchType.NONE) {
                    return false
                }
                // A successful HTTP acknowledgement is not proof that the
                // selected show has actually left the server-side library.
                var removed = false
                for (attempt in 1..3) {
                    if (attempt > 1) kotlinx.coroutines.delay(if (attempt == 2) 350L else 900L)
                    if (simklTvLibraryMembership(tracker.repo, initial.ids) == false) {
                        removed = true
                        break
                    }
                }
                if (!removed) return false
                tracker.simklSeason=fresh!!.copy(watched=emptySet(),listStatus=SyncWatchType.NONE)
                tracker.repo.requireLibraryRefresh=true
                return true
            }

            if (countDiff == 0 && !statusChanged) {

                val current = simklSeasonRead(tracker.repo, tracker.id, sn)
                val unchanged = current != null &&
                    current.available == initial.available &&
                    current.watched == initial.watched &&
                    current.otherSeasons == initial.otherSeasons &&
                    (if (clearSelectedSeason) current.watched.isEmpty()
                     else if (seasonCompleted) current.watched.size == current.available.size
                     else true)
                if (unchanged) tracker.simklSeason = current
                return unchanged
            }

            val fresh = simklSeasonRead(tracker.repo, tracker.id, sn)
            if (fresh == null || fresh.available != initial.available ||
                fresh.watched != initial.watched ||
                fresh.otherSeasons != initial.otherSeasons) {
                return false
            }

            if (countDiff != 0) {
                val delta = ElevateWatchHistoryRules.episodeDelta(
                    initial.available, initial.watched, requestedCount
                ) ?: return false
                val expected = if (countDiff > 0) initial.watched + delta
                    else initial.watched - delta.toSet()
                val scope = JSONObject().put("ids", initial.ids)
                    .put("seasons", JSONArray().put(JSONObject()
                        .put("number", sn).put("episodes", JSONArray().also { arr ->
                            delta.forEach { arr.put(JSONObject().put("number", it)) }
                        })))
                val endpoint = if (countDiff > 0) "history" else "history/remove"
                val response = try {
                    app.post(url + endpoint, headers = headers,
                        requestBody = JSONObject().put("shows", JSONArray().put(scope))
                            .toString().toRequestBody())
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                  return false }
                val missing = runCatching {
                    JSONObject(response.text).optJSONObject("not_found")
                        ?.optJSONArray("shows")?.length() ?: 0
                }.getOrDefault(-1)
                if (response.code !in 200..299 || missing != 0) return false
                var confirmed = false
                for (attempt in 1..3) {
                    if (attempt > 1) kotlinx.coroutines.delay(if (attempt == 2) 350L else 900L)
                    val current = simklSeasonRead(tracker.repo, tracker.id, sn)
                    confirmed = current?.watched == expected &&
                        current.otherSeasons == initial.otherSeasons
                    if (confirmed) {
                        tracker.simklSeason = current
                        break
                    }
                }
                if (!confirmed) return false
            }

            if (statusChanged) {

                val destination = simklWatchlistDestination(draft.status) ?: return false
                val payload = JSONObject().put("shows", JSONArray().put(
                    JSONObject().put("ids", initial.ids).put("to", destination)))
                val response = try {
                    app.post(url + "add-to-list", headers = headers,
                        requestBody = payload.toString().toRequestBody())
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                  return false }
                if (response.code !in 200..299) { response.okhttpResponse.close(); return false }
                val result = runCatching { JSONObject(response.text) }.getOrNull()
                    ?: return false
                if ((result.optJSONObject("not_found")?.optJSONArray("shows")?.length() ?: 0) > 0)
                    return false
                val accepted = result.optJSONObject("added")?.optJSONArray("shows")
                    ?.optJSONObject(0)?.opt("to")?.let { simklWatchlistStatus(it) }
                    ?.takeIf { it != SyncWatchType.NONE } ?: draft.status
                for (attempt in 1..3) {
                    if (attempt > 1) kotlinx.coroutines.delay(if (attempt == 2) 350L else 900L)
                    val current = simklSeasonRead(tracker.repo, tracker.id, sn)
                    if (current?.listStatus == accepted &&
                        current.watched == (tracker.simklSeason ?: initial).watched &&
                        current.otherSeasons == (tracker.simklSeason ?: initial).otherSeasons) {
                        tracker.simklSeason = current
                        tracker.repo.requireLibraryRefresh = true
                        return true
                    }
                }
                return false
            }
            return true
        }

        private data class AnimeSlot(val simkl: Int, val native: Int, val tvdbSeason: Int, val tvdbEpisode: Int) {
            val key get() = "$simkl:$native"
        }
        private data class AnimeSnapshot(
            val tvdbId: Int?, val tvdbSeason: Int?, val mapped: List<AnimeSlot>,
            val watched: Set<String>, val outside: Set<String>,
            val mode: String, val sourceIds: Set<Int>,
            val status: SyncWatchType?, val statusEditable: Boolean,
            val mappingIncomplete: Boolean
        )

        private fun animeSeasonDisplayStatus(snap: AnimeSnapshot): SyncWatchType {
            val count=snap.watched.size
            if(snap.status==SyncWatchType.COMPLETED && (snap.mappingIncomplete ||
                (!snap.statusEditable && snap.mapped.isNotEmpty() && count<snap.mapped.size)))
                return if(count==0) SyncWatchType.NONE else SyncWatchType.WATCHING
            return snap.status ?: when {
                count==0 -> SyncWatchType.NONE
                !snap.mappingIncomplete && count==snap.mapped.size -> SyncWatchType.COMPLETED
                else -> SyncWatchType.WATCHING
            }
        }

        private data class AnimeWatchGrid(
            val watched: Set<String>, val statuses: Map<Int, SyncWatchType>
        )
        private data class AnimeCatalog(val mal: Int?, val tvdb: Int?, val episodes: List<AnimeSlot>,
            val relatedIds: List<Int>, val tvdbSeasons: Set<Int>,
            val at: Long = android.os.SystemClock.elapsedRealtime())
        private fun recent(at: Long, ttl: Long) =
            android.os.SystemClock.elapsedRealtime() - at in 0 until ttl

        private fun jsonInt(obj: JSONObject?, key: String): Int? =
            obj?.opt(key)?.toString()?.toIntOrNull()?.takeIf { it > 0 }

        private fun simklWatchlistStatus(value: Any?): SyncWatchType? = when (value) {
            null, JSONObject.NULL -> SyncWatchType.NONE
            "watching" -> SyncWatchType.WATCHING
            "plantowatch" -> SyncWatchType.PLANTOWATCH
            "completed" -> SyncWatchType.COMPLETED
            "hold" -> SyncWatchType.ONHOLD
            "dropped" -> SyncWatchType.DROPPED
            else -> null
        }

        private fun simklWatchlistDestination(status: SyncWatchType): String? = when (status) {
            SyncWatchType.WATCHING, SyncWatchType.REWATCHING -> "watching"
            SyncWatchType.PLANTOWATCH -> "plantowatch"
            SyncWatchType.COMPLETED -> "completed"
            SyncWatchType.ONHOLD -> "hold"
            SyncWatchType.DROPPED -> "dropped"
            else -> null
        }

        private suspend fun simklAnimeWatched(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            ids: Set<Int>, trace: HistoryReadTrace? = null
        ): AnimeWatchGrid? {
            fun reject(reason: String): AnimeWatchGrid? {
                trace?.log("HISTORY_SIMKL_WATCHED", "event=REJECT ids=$ids reason=$reason")
                return null
            }
            if(ids.isEmpty()) return reject("NO_VALIDATED_IDS")
            val headers=SimklApi.getHeaders(repo.authToken() ?: return reject("NO_AUTH_TOKEN"))+
                mapOf("content-type" to "application/json")
            val request=JSONArray().also { array ->
                ids.forEach { id ->
                    array.put(JSONObject().put("ids",JSONObject().put("simkl",id)))
                }
            }
            val rows = watchedRows(headers, request, trace) ?: return reject("REQUEST_FAILED")
            if(rows.length()!=ids.size) return reject("ROW_COUNT_MISMATCH_${rows.length()}")
            val watched=linkedSetOf<String>()
            val observed=linkedSetOf<String>()
            val returned=linkedSetOf<Int>()
            val statuses=linkedMapOf<Int, SyncWatchType>()
            for(i in 0 until rows.length()){
                val row=rows.optJSONObject(i) ?: return reject("INVALID_TITLE_ROW")
                val id=jsonInt(row.optJSONObject("ids"),"simkl") ?: return reject("SIMKL_ID_MISSING")
                val rootId=jsonInt(row,"simkl")
                if(id !in ids || (rootId!=null && rootId!=id) || !returned.add(id)) return reject("SIMKL_ID_MISMATCH_OR_DUPLICATE")
                if(!row.has("list")) return reject("LIST_STATUS_MISSING")
                statuses[id]=simklWatchlistStatus(row.opt("list")) ?: return reject("INVALID_LIST_STATUS")
                val seasons=row.optJSONArray("seasons") ?: return reject("SEASON_ROWS_MISSING")
                for(j in 0 until seasons.length()){
                    val part=seasons.optJSONObject(j) ?: return reject("INVALID_SEASON_ROW")
                    val episodes=part.optJSONArray("episodes") ?: return reject("EPISODE_ROWS_MISSING")
                    if(jsonInt(part,"number")==null) return reject("SEASON_NUMBER_MISSING")
                    for(k in 0 until episodes.length()){
                        val ep=episodes.optJSONObject(k) ?: return null
                        val number=jsonInt(ep,"number") ?: return reject("EPISODE_NUMBER_MISSING")
                        val flag=ep.opt("watched")
                        if(flag !is Boolean || !observed.add("$id:$number")) return reject("WATCH_FLAG_INVALID_OR_DUPLICATE_EPISODE")
                        if(flag)watched+="$id:$number"
                    }
                }
            }
            trace?.log("HISTORY_SIMKL_WATCHED", "event=PARSE expected=$ids returned=$returned episodeRows=${observed.size}")
            return AnimeWatchGrid(watched,statuses).takeIf { returned==ids }
        }

        private suspend fun simklAnimeSetStatus(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            ids: Set<Int>, requested: SyncWatchType
        ): SyncWatchType? {
            val destination=simklWatchlistDestination(requested) ?: return null
            if(ids.isEmpty())return null
            val headers=SimklApi.getHeaders(repo.authToken() ?: return null)+
                mapOf("content-type" to "application/json")

            val body=JSONObject().put("shows",JSONArray().also { items ->
                ids.forEach { id ->
                    items.put(JSONObject().put("to",destination)
                        .put("ids",JSONObject().put("simkl",id)))
                }
            })
            val response=try {
                app.post("https://api.simkl.com/sync/add-to-list",
                    headers=headers,requestBody=body.toString().toRequestBody())
            }catch(e: CancellationException){throw e}
             catch(e: Exception){
                  return null}
            if(response.code !in 200..299) { response.okhttpResponse.close(); return null }
            val result=runCatching { JSONObject(response.text) }.getOrNull() ?: return null
            val notFound=result.optJSONObject("not_found")
            if((notFound?.optJSONArray("anime")?.length() ?: 0)>0 ||
               (notFound?.optJSONArray("shows")?.length() ?: 0)>0 ||
               (notFound?.optJSONArray("movies")?.length() ?: 0)>0)return null
            val added=result.optJSONObject("added") ?: return null
            val echoed=linkedSetOf<Int>()
            val actual=linkedSetOf<SyncWatchType>()
            for(group in listOf("shows","anime")){
                val rows=added.optJSONArray(group) ?: continue
                for(i in 0 until rows.length()){
                    val item=rows.optJSONObject(i) ?: return null
                    val id=jsonInt(item.optJSONObject("ids"),"simkl") ?: return null
                    if(id !in ids || !echoed.add(id))return null
                    val state=simklWatchlistStatus(item.opt("to")) ?: return null
                    if(state==SyncWatchType.NONE)return null
                    actual+=state
                }
            }
            val stored=actual.singleOrNull()?.takeIf { echoed==ids }
            if(stored!=requested) {
                return null
            }
            return stored
        }

        private suspend fun simklAnimeLibraryStatus(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            ids: Set<Int>
        ): SyncWatchType? {
            if(ids.isEmpty())return null
            val body=simklLibraryObject(repo,"anime") ?: return null

            val anime=body.optJSONArray("anime") ?: if(!body.has("anime") &&
                body.keys().asSequence().all { it in setOf("shows","movies") })
                JSONArray() else return null
            val statuses=linkedMapOf<Int, SyncWatchType>()
            for(i in 0 until anime.length()) {
                val item=anime.optJSONObject(i) ?: continue
                val id=jsonInt(item.optJSONObject("show")?.optJSONObject("ids"),"simkl")
                    ?: continue
                if(id !in ids)continue
                val status=simklWatchlistStatus(item.opt("status")) ?: return null
                if(status==SyncWatchType.NONE || statuses.put(id,status)!=null)return null
            }
            if(statuses.isEmpty())return SyncWatchType.NONE
            return ids.map { statuses[it] ?: return null }.distinct().singleOrNull()
        }

        private suspend fun simklAnimeRemoveFromLibrary(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            ids: Set<Int>
        ): Boolean {
            if(ids.isEmpty())return false
            val headers=SimklApi.getHeaders(repo.authToken() ?: return false)+
                mapOf("content-type" to "application/json")
            val payload=JSONObject().put("shows",JSONArray().also { items ->
                ids.forEach { id ->
                    items.put(JSONObject().put("ids",JSONObject().put("simkl",id)))
                }
            })
            val response=try {
                app.post("https://api.simkl.com/sync/history/remove",
                    headers=headers,requestBody=payload.toString().toRequestBody())
            }catch(e:CancellationException){throw e}
             catch(e:Exception) {
                return false
             }
            if(response.code !in 200..299) { response.okhttpResponse.close(); return false }
            val ack=runCatching { JSONObject(response.text) }.getOrNull() ?: return false

            val deleted=ack.optJSONObject("deleted")?.optInt("shows",-1) ?: -1
            val notFound=ack.optJSONObject("not_found")
            val missing=(notFound?.optJSONArray("shows")?.length() ?: 0)+
                (notFound?.optJSONArray("anime")?.length() ?: 0)
            return deleted==ids.size && missing==0
        }

        private suspend fun simklAnimeRead(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            mapped: SeasonTrackerIds,
            trace: HistoryReadTrace? = null,
            onMapped: (List<AnimeSlot>?) -> Unit = {}
        ): AnimeSnapshot? {
            val auth = repo.authToken()
            if (auth == null) {
                trace?.log("HISTORY_SIMKL_ANIME", "event=SKIP reason=NO_AUTH_TOKEN")
                return null
            }
            val headers = SimklApi.getHeaders(auth)
            val candidates = linkedSetOf<Int>()
            val tvdbSearchMatches = linkedSetOf<Int>()
            val malSearchMatches = linkedSetOf<Int>()
            mapped.simkl?.let { candidates += it }
            suspend fun search(field: String, value: Int) {
                try {
                    val key = field to value
                    val found = synchronized(animeSearchCache) {
                        animeSearchCache[key]?.takeIf { recent(it.first, 600_000L) }?.second
                    } ?: run {
                        val resp = app.get("https://api.simkl.com/search/id",
                            params=mapOf(field to value.toString()),headers=headers,cacheTime=600)
                        trace?.log("HISTORY_SIMKL_CATALOG", "event=SEARCH_HTTP field=$field value=$value http=${resp.code}")
                        if (resp.code !in 200..299) { resp.okhttpResponse.close(); return }
                        val array = JSONArray(resp.text)
                        val result = (0 until array.length()).mapNotNull { i ->
                            val item = array.optJSONObject(i)
                            val ids = item?.optJSONObject("ids")
                                ?: item?.optJSONObject("anime")?.optJSONObject("ids")
                            jsonInt(ids,"simkl")
                        }.distinct().take(24)
                        if (result.isNotEmpty()) synchronized(animeSearchCache) {
                            animeSearchCache[key] = android.os.SystemClock.elapsedRealtime() to result
                            if (animeSearchCache.size > 24) animeSearchCache.remove(animeSearchCache.keys.first())
                        }
                        result
                    }
                    trace?.log("HISTORY_SIMKL_CATALOG", "event=SEARCH field=$field value=$value ids=$found")
                    candidates.addAll(found)
                    if (field=="tvdb")tvdbSearchMatches.addAll(found)
                    if (field=="mal")malSearchMatches.addAll(found)
                }catch(e: CancellationException){throw e}
                 catch(e: Exception){
                     trace?.log("HISTORY_SIMKL_CATALOG", "event=SEARCH_ERROR field=$field type=${e.javaClass.simpleName}")
                 }
            }

            val tvdbSeason=mapped.tvdbSeason
            val tvdbId=mapped.tvdb
            val directId=mapped.simkl
            val expected=mapped.expectedTvdbEpisodes
            fun matchesRelation(parent: Int?, seasons: Set<Int>) =
                tvdbId!=null && tvdbSeason!=null && parent==tvdbId &&
                    (seasons.isEmpty() || tvdbSeason in seasons)

            suspend fun readCatalog(id: Int, relationOnly: Boolean = false): AnimeCatalog? {
                try {
                    val authCached = synchronized(animeEpisodeCache) {
                        animeEpisodeCache[id]?.takeIf { recent(it.at, 600_000L) }
                    }
                    if (authCached != null)
                        return authCached.takeIf { !relationOnly || matchesRelation(it.tvdb, it.tvdbSeasons) }
                    // Prefer the shared public catalog; preserve the authenticated path on failure.
                    val publicDetail = SimklCatalog.detail(id.toString())
                    if (publicDetail != null) {
                        val parent = publicDetail.title.ids["tvdb"]?.toIntOrNull()
                        if (relationOnly && !matchesRelation(parent, publicDetail.tvdbSeasons)) return null
                        val publicRows = SimklCatalog.historyRows(id.toString())
                        if (!publicRows.isNullOrEmpty() && publicRows.map { it.local }.distinct().size == publicRows.size) {
                            return AnimeCatalog(publicDetail.title.ids["mal"]?.toIntOrNull(), parent,
                                publicRows.map { AnimeSlot(id, it.local, it.season ?: 0, it.episode ?: 0) },
                                publicDetail.relations.filter { parent != null && it.ids["tvdb"] == parent.toString() }
                                    .mapNotNull { it.id.toIntOrNull() }.distinct(), publicDetail.tvdbSeasons)
                        }
                    }
                    val cached = synchronized(animeEpisodeCache) {
                        animeEpisodeCache[id]?.takeIf { recent(it.at, 600_000L) }
                    }
                    return if (cached != null) {
                        cached.takeIf { !relationOnly || matchesRelation(it.tvdb, it.tvdbSeasons) }
                    } else {
                        val detail=app.get("https://api.simkl.com/anime/$id",
                            headers=headers,cacheTime=600)
                        trace?.log("HISTORY_SIMKL_CATALOG", "event=DETAIL_HTTP id=$id http=${detail.code}")
                        if(detail.code !in 200..299){
                            detail.okhttpResponse.close()
                            return null
                        }
                        val info=runCatching { JSONObject(detail.text) }.getOrNull() ?: return null
                        val ids=info.optJSONObject("ids") ?: return null
                        if(jsonInt(ids,"simkl") != id) return null
                        val parent=jsonInt(ids,"tvdb")
                        val seasonRows=info.optJSONArray("mapped_tvdb_seasons")
                        val tvdbSeasons=(0 until (seasonRows?.length() ?: 0)).mapNotNull { i ->
                            seasonRows?.opt(i)?.toString()?.toIntOrNull()?.takeIf { it >= 0 }
                        }.toSet()
                        if(relationOnly && !matchesRelation(parent, tvdbSeasons)) return null
                        val relations=info.optJSONArray("relations")
                        val relatedIds=if(parent==null) emptyList() else
                            (0 until (relations?.length() ?: 0)).mapNotNull { i ->
                                val relationIds=relations?.optJSONObject(i)?.optJSONObject("ids")
                                jsonInt(relationIds,"simkl")?.takeIf {
                                    it!=id && jsonInt(relationIds,"tvdb")==parent
                                }
                            }.distinct()
                        val list=app.get("https://api.simkl.com/anime/episodes/$id",
                            headers=headers,cacheTime=600)
                        trace?.log("HISTORY_SIMKL_CATALOG", "event=EPISODES_HTTP id=$id http=${list.code}")
                        if(list.code !in 200..299) {
                            list.okhttpResponse.close()
                            throw IllegalStateException("episodes-http-${list.code}")
                        }
                        val array=JSONArray(list.text)
                        val found=(0 until array.length()).mapNotNull { i ->
                            val ep=array.optJSONObject(i)
                            val native=jsonInt(ep,"episode") ?: return@mapNotNull null
                            if(ep?.optString("type")=="special")return@mapNotNull null
                            val tvdb=ep?.optJSONObject("tvdb")
                            val season=jsonInt(tvdb,"season") ?: 0
                            val episode=jsonInt(tvdb,"episode") ?: 0
                            AnimeSlot(id,native,season,episode)
                        }
                        if(found.map { it.native }.distinct().size != found.size)
                            throw IllegalStateException("duplicate-native-episodes")
                        AnimeCatalog(jsonInt(ids,"mal"), parent, found, relatedIds, tvdbSeasons)
                            .also {
                                if (it.episodes.isNotEmpty()) synchronized(animeEpisodeCache) {
                                    animeEpisodeCache[id] = it
                                    if (animeEpisodeCache.size > 48)
                                        animeEpisodeCache.remove(animeEpisodeCache.keys.first())
                                }
                            }
                    }
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) {
                      trace?.log("HISTORY_SIMKL_CATALOG", "event=CATALOG_ERROR id=$id type=${e.javaClass.simpleName}")
                      return null
                  }
            }
            val triedDirect=directId!=null && tvdbId!=null && tvdbSeason!=null && !expected.isNullOrEmpty()
            val directCatalog=if(triedDirect) readCatalog(directId!!) else null
            val directComplete=directCatalog!=null && directCatalog.tvdb==tvdbId &&
                (mapped.mal==null || directCatalog.mal==mapped.mal) &&
                directCatalog.episodes.all { it.tvdbSeason==tvdbSeason && it.tvdbEpisode>0 } &&
                directCatalog.episodes.size==expected?.size &&
                directCatalog.episodes.map { it.tvdbEpisode }.toSet()==expected
            // Relations first when the target set is known. Keep existing search fallbacks.
            val prefetched = mutableMapOf<Int, AnimeCatalog>()
            var relationComplete = false
            if (!directComplete && directCatalog != null && directCatalog.tvdb == tvdbId &&
                tvdbSeason != null && !expected.isNullOrEmpty() &&
                (mapped.mal == null || directCatalog.mal == mapped.mal)) {
                val initial = directCatalog.episodes.filter { it.tvdbSeason == tvdbSeason && it.tvdbEpisode > 0 }
                    .map { it.tvdbEpisode }
                val covered = initial.toMutableSet()
                var ambiguous = false
                if (initial.isNotEmpty() && initial.size == covered.size && covered.all { it in expected }) {
                    for (batch in directCatalog.relatedIds.take(24).chunked(3)) {
                        if (covered == expected) break
                        val loaded = coroutineScope {
                            batch.map { id -> async { id to readCatalog(id, relationOnly = true) } }.awaitAll()
                        }
                        for ((id, catalog) in loaded) {
                            if (catalog == null) continue
                            val numbers = catalog.episodes.filter { it.tvdbSeason == tvdbSeason && it.tvdbEpisode > 0 }
                                .map { it.tvdbEpisode }
                            if (numbers.isEmpty() || numbers.any { it !in expected }) continue
                            if (numbers.distinct().size != numbers.size || numbers.any { it in covered }) {
                                ambiguous = true
                                continue
                            }
                            prefetched[id] = catalog
                            covered.addAll(numbers)
                        }
                    }
                    relationComplete = !ambiguous && covered == expected
                    if (relationComplete) candidates.addAll(prefetched.keys)
                }
            }
            trace?.log("HISTORY_SIMKL_CATALOG", "event=DIRECT id=$directId tried=$triedDirect " +
                "catalogRows=${directCatalog?.episodes?.size} directComplete=$directComplete " +
                "relationComplete=$relationComplete expected=${expected?.size} tvdb=$tvdbId:$tvdbSeason")
            if(!directComplete && !relationComplete) {
                mapped.mal?.let { search("mal",it) }
                mapped.tvdb?.let { search("tvdb",it) }
            }
            if(candidates.isEmpty()) {
                trace?.log("HISTORY_SIMKL_CATALOG", "event=REJECT reason=NO_CANDIDATE")
                return null
            }
            val slots=mutableListOf<AnimeSlot>()
            val validated=linkedSetOf<Int>()
            val related=linkedSetOf<Int>()
            var seasonLocalTitles = true
            for(id in candidates.take(24)){
                try{
                    val catalog=if(triedDirect && id==directId) directCatalog else prefetched[id] ?: readCatalog(id)
                    if (catalog == null) {
                        trace?.log("HISTORY_SIMKL_CATALOG", "event=CANDIDATE_SKIP id=$id reason=CATALOG_UNAVAILABLE")
                        continue
                    }
                    trace?.log("HISTORY_SIMKL_CATALOG", "event=CANDIDATE id=$id mal=${catalog.mal} " +
                        "tvdb=${catalog.tvdb} rows=${catalog.episodes.size} mappedSeasons=${catalog.tvdbSeasons}")
                    val malMatched=mapped.mal != null && catalog.mal==mapped.mal
                    val direct=mapped.simkl==id
                    val row=catalog.episodes
                    if(tvdbId!=null && tvdbSeason!=null){
                        val correctParent=catalog.tvdb==tvdbId ||
                            id in tvdbSearchMatches || (direct && malMatched)
                        if(!correctParent) {
                            trace?.log("HISTORY_SIMKL_CATALOG", "event=CANDIDATE_SKIP id=$id reason=TVDB_PARENT_MISMATCH")
                            continue
                        }
                        if(!directComplete && expected!=null && catalog.tvdb==tvdbId)
                            related.addAll(catalog.relatedIds)
                        val subset=row.filter { it.tvdbSeason == tvdbSeason && it.tvdbEpisode > 0 }
                        if(subset.isNotEmpty()){
                            slots+=subset
                            validated+=id
                            seasonLocalTitles = seasonLocalTitles && row.all { it.tvdbSeason == tvdbSeason }
                        }
                    } else if (candidates.size == 1 &&
                        ((malMatched && (direct || id in malSearchMatches)) ||
                        (mapped.localSimkl && direct))) {
                        slots+=row.map { it.copy(tvdbEpisode=it.native) }
                        validated+=id
                        seasonLocalTitles = seasonLocalTitles && row.isNotEmpty()
                    }
                }catch(e: CancellationException){throw e}
                 catch(e: Exception){
                 }
            }
            // Keep the direct and search paths unchanged; discover missing split parts only.
            if(!directComplete && !relationComplete && tvdbId!=null && tvdbSeason!=null && !expected.isNullOrEmpty()) {
                val covered=slots.mapTo(linkedSetOf()) { it.tvdbEpisode }
                if(covered.size==slots.size && !covered.containsAll(expected)) {
                    val remaining=related.filterNot { it in candidates }.take(24)
                    for(batch in remaining.chunked(3)) {
                        if(covered.containsAll(expected)) break
                        val catalogs=coroutineScope {
                            batch.map { id -> async { id to (prefetched[id] ?: readCatalog(id, relationOnly=true)) } }.awaitAll()
                        }
                        for((id,catalog) in catalogs) {
                            if(covered.containsAll(expected)) break
                            val row=catalog?.episodes ?: continue
                            val subset=row.filter { it.tvdbSeason==tvdbSeason && it.tvdbEpisode>0 }
                            val numbers=subset.map { it.tvdbEpisode }
                            // Reject ambiguous/overlapping candidates rather than overwrite existing slots.
                            if(numbers.isEmpty() || numbers.distinct().size!=numbers.size ||
                                numbers.any { it in covered } ||
                                numbers.none { it in expected }) continue
                            slots+=subset
                            covered.addAll(numbers)
                            validated+=id
                            seasonLocalTitles=seasonLocalTitles && row.all { it.tvdbSeason==tvdbSeason }
                        }
                    }
                }
            }
            val sorted=slots.sortedWith(compareBy<AnimeSlot> { it.tvdbEpisode }.thenBy { it.simkl })
            val keys=sorted.map { it.tvdbEpisode }
            trace?.log("HISTORY_SIMKL_CATALOG", "event=COVERAGE candidates=$candidates accepted=$validated " +
                "count=${keys.size} distinct=${keys.distinct().size} missing=${expected?.minus(keys.toSet())?.size}")
            if(sorted.isEmpty() || keys.distinct().size != keys.size){
                trace?.log("HISTORY_SIMKL_CATALOG", "event=REJECT reason=${if (sorted.isEmpty()) "NO_MATCHING_EPISODES" else "DUPLICATE_EPISODE_KEYS"}")
                return null
            }
            // Complete the public-catalog handoff even for incomplete coverage,
            // before any authenticated watch-state or rating request.
            onMapped(sorted.takeIf { !expected.isNullOrEmpty() && keys.toSet() == expected })
            val grid=simklAnimeWatched(repo,validated,trace) ?: return null
            val targetKeys=sorted.mapTo(linkedSetOf()) { it.key }
            val unifiedStatus=grid.statuses.values.distinct().singleOrNull()

            val result=AnimeSnapshot(tvdbId,tvdbSeason,sorted,
                grid.watched.intersect(targetKeys),grid.watched-targetKeys,
                if(tvdbId!=null && tvdbSeason!=null)"tvdb" else "native",validated,
                unifiedStatus,unifiedStatus!=null && seasonLocalTitles,
                !expected.isNullOrEmpty() && !keys.toSet().containsAll(expected))
            trace?.log("HISTORY_SIMKL_ANIME", "event=END ids=$validated count=${sorted.size} incomplete=${result.mappingIncomplete}")
            return result
        }

        private suspend fun simklAnimeSave(tracker: Tracker, draft: Draft,
            initial: Draft): Boolean {
            val before=tracker.simklAnime ?: return false
            if(before.mappingIncomplete && draft.status==SyncWatchType.COMPLETED) return false
            if(draft.status==SyncWatchType.NONE && draft.explicitNone) {
                // Removing one anime entry can erase episodes beyond the
                // selected season when Simkl combines several season slots.
                if (!before.statusEditable || before.outside.isNotEmpty()) return false
                val current = simklAnimeLibraryStatus(tracker.repo, before.sourceIds)
                    ?: return false
                if (current == SyncWatchType.NONE && before.watched.isEmpty()) return true
                if (!simklAnimeRemoveFromLibrary(tracker.repo, before.sourceIds)) return false
                var confirmed = false
                for (attempt in 1..3) {
                    if (attempt > 1) kotlinx.coroutines.delay(if (attempt == 2) 350L else 900L)
                    if (simklAnimeLibraryStatus(tracker.repo, before.sourceIds) ==
                        SyncWatchType.NONE) {
                        confirmed = true
                        break
                    }
                }
                if (confirmed) tracker.simklAnime = before.copy(
                    watched=emptySet(), outside=emptySet(), status=SyncWatchType.NONE)
                return confirmed
            }
            if(draft.score!=initial.score)return false
            if(draft.watched !in 0..before.mapped.size)return false
            val diff=draft.watched-before.watched.size
            val autoWatching=initial.status==SyncWatchType.NONE &&
                draft.status==SyncWatchType.WATCHING && diff>0
            val progressDemotion=!before.statusEditable &&
                initial.status==SyncWatchType.COMPLETED &&
                draft.status==SyncWatchType.WATCHING && diff<0
            val statusChanged=draft.status!=initial.status && !autoWatching && !progressDemotion
            if(statusChanged && (!before.statusEditable ||
                simklWatchlistDestination(draft.status)==null))return false
            if(diff==0 && !statusChanged)return true

            val expected=if(diff>0) {
                val changes=before.mapped.filterNot { it.key in before.watched }.take(diff)
                if(changes.size!=diff)return false
                before.watched+changes.map { it.key }
            } else if(diff<0) {
                val changes=before.mapped.filter { it.key in before.watched }.takeLast(-diff)
                if(changes.size!=-diff)return false
                before.watched-changes.map { it.key }.toSet()
            } else before.watched

            if(diff!=0) {
                val changes=if(diff>0)
                    before.mapped.filterNot { it.key in before.watched }.take(diff)
                else before.mapped.filter { it.key in before.watched }.takeLast(-diff)
                val body=if(before.mode=="tvdb"){
                    val episodes=JSONArray().also { a ->
                        changes.forEach { a.put(JSONObject().put("number",it.tvdbEpisode)) }
                    }
                    JSONObject().put("shows",JSONArray().put(JSONObject()
                        .put("ids",JSONObject().put("tvdb",before.tvdbId))
                        .put("use_tvdb_anime_seasons",true)
                        .put("seasons",JSONArray().put(JSONObject()
                            .put("number",before.tvdbSeason)
                            .put("episodes",episodes)))))
                }else{
                    val id=before.sourceIds.singleOrNull() ?: return false
                    JSONObject().put("anime",JSONArray().put(JSONObject()
                        .put("ids",JSONObject().put("simkl",id))
                        .put("episodes",JSONArray().also { a ->
                            changes.forEach { a.put(JSONObject().put("number",it.native)) }
                        })))
                }
                val endpoint=if(diff>0)"history" else "history/remove"
                val headers=SimklApi.getHeaders(tracker.repo.authToken() ?: return false)+
                    mapOf("content-type" to "application/json")
                val response=try {
                    app.post("https://api.simkl.com/sync/$endpoint",
                        headers=headers,requestBody=body.toString().toRequestBody())
                }catch(e: CancellationException){throw e}
                 catch(e: Exception){
                  return false}
                val failures=runCatching {
                    val obj=JSONObject(response.text)
                    val notFound=obj.optJSONObject("not_found")
                    (notFound?.optJSONArray("shows")?.length() ?: 0)+
                        (notFound?.optJSONArray("anime")?.length() ?: 0)
                }.getOrNull()
                if(response.code !in 200..299 || failures==null || failures>0)return false
            }

            val acceptedStatus=if(statusChanged)
                simklAnimeSetStatus(tracker.repo,before.sourceIds,draft.status)
                    ?: return false
            else null

            if(statusChanged && diff==0) {
                for(attempt in 1..3) {
                    if(attempt>1)kotlinx.coroutines.delay(if(attempt==2)350L else 900L)
                    val stored=simklAnimeLibraryStatus(tracker.repo,before.sourceIds)
                    if(stored!=null && stored==acceptedStatus) {
                        tracker.simklAnime=before.copy(status=stored)
                        return true
                    }
                }
                return false
            }

            for(attempt in 1..3) {
                if(attempt>1)kotlinx.coroutines.delay(if(attempt==2)350L else 900L)
                val mapped=tracker.seasonMapping ?: return false
                val after=simklAnimeRead(tracker.repo,mapped)

                val watchedMatches=diff==0 && statusChanged ||
                    after?.watched==expected
                val outsidePreserved=after?.outside==before.outside
                val statusMatches=!statusChanged || after?.status==acceptedStatus
                if(after!=null && after.mapped==before.mapped && after.sourceIds==before.sourceIds &&
                    watchedMatches && outsidePreserved && statusMatches) {
                    tracker.simklAnime=after
                    return true
                }
            }
            return false
        }

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val writeJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()
        private val observers = mutableListOf<() -> Unit>()
        private var active = false
        private var generation = 0L
        private var pageUrl: String? = null
        private val resultModel by lazy { ViewModelProvider(fragment)[ResultViewModel2::class.java] }
        private val responseField get() = ElevateHostAccess.response
        private var mediaIds = ElevateMediaIdentity.Ids()
        private var animePage = false
        private var speculativeAnimeIds = false
        private var episodeBased = true
        private var rawSyncs: Map<String,String> = emptyMap()
        private var seasonEpisodeIds: Map<Int, Map<String, String>> = emptyMap()
        private var seasonEpisodeProof = emptyMap<Int, Set<String>>()
        private var seasonPartIds = emptyMap<Int, Map<String, Map<Int, String>>>()
        private var displayEpisodeKeys = emptyMap<Int, Set<Int>>()
        private var sourceEpisodeKeys = emptyMap<Int, Set<Int>>()
        private var sourceMappings = emptyMap<Int, ElevateAnimeIdResolver.Mapping>()
        private var responseSeasons: Set<Int> = emptySet()
        private var seasonNumbers: List<Int> = emptyList()
        private var selectionIndex: Int? = null
        private var season: Int? = null
        private data class SeasonInput(
            val season: Int, val multi: Boolean, val episodeBased: Boolean,
            val anime: Boolean, val speculative: Boolean, val special: Boolean,
            val sync: Map<String, String>, val identity: ElevateMediaIdentity.Ids,
            val episodeIds: Map<String, String>, val accounts: Map<String, String>,
            val sourceMapping: ElevateAnimeIdResolver.Mapping?,
            val partIds: Map<String, Map<Int, String>>, val displayKeys: Set<Int>,
            val sourceKeys: Set<Int>,
            val kitsuHint: ElevateWatchHistoryRules.SourceKitsuHint?
        )
        private var resolvedSeasonInputs: SeasonInput? = null
        private var startedFor: String? = null
        private var selected: String? = null
        private var preferred: String? = null
        private var statuses = linkedMapOf<String, Tracker>()
        private var fetchJob: Job? = null
        private var applying = false
        private var combo: AppCompatSpinner? = null
        private var comboContainer: View? = null
        private var oldNames: TextView? = null
        private var syncModel: SyncViewModel? = null
        private var panelOverride = false
        private val syncPanel by lazy { root.findViewById<View>(R.id.result_overlapping_panels) }

        // The native observer can lock the start panel when its own lookup fails.
        // Elevate has independent, verified season-local providers.
        private fun setSyncPanelLock(name: String): Boolean {
            val panel = syncPanel ?: return false
            return runCatching {
                val method = panel.javaClass.methods.firstOrNull {
                    it.name == "setStartPanelLockState" && it.parameterCount == 1 &&
                        it.parameterTypes[0].isEnum
                } ?: return false
                val state = method.parameterTypes[0].enumConstants
                    ?.firstOrNull { (it as? Enum<*>)?.name == name } ?: return false
                method.invoke(panel, state)
                true
            }.getOrDefault(false)
        }

        private fun restoreSyncPanel() {
            if (!panelOverride) return
            val failed = syncModel?.userData?.value is Resource.Failure
            if (setSyncPanelLock(if (failed) "CLOSE" else "UNLOCKED")) panelOverride = false
        }
        private val isTv = fragment.javaClass.name.endsWith("ResultFragmentTv")
        // Native userData writes a new Editable to the shared field. While Elevate
        // owns the panel, keep that display update from feeding back into SYNCVM.
        private val nativeProgressFilter = android.text.InputFilter { source, start, end, dest, dstart, dend ->
            val own = statuses[selected]?.draft?.watched?.toString()
            if (combo != null && !applying && current?.hasFocus() != true &&
                source is android.text.Editable && dest.isEmpty() &&
                dstart == 0 && dend == 0 && own != null &&
                source.subSequence(start, end).toString() != own) own
            else null
        }
        private val tvUi: ElevateWatchHistoryTvUi? by lazy {
            if (!isTv) null else ElevateWatchHistoryTvUi(
                fragment, root,
                onProvider = { key ->
                    if (key in statuses && selected != key) {
                        selected = key
                        preferred = key
                        render()
                    }
                },
                onStatus = { status -> changeStatus(status) },
                onEpisodes = { delta -> adjust(delta) },
                onScore = { delta -> adjustScore(delta) },
                onSave = { save() }
            )
        }
        private val saveButton by lazy { root.findViewById<View>(R.id.result_sync_set_score) }
        private val minus by lazy { root.findViewById<View>(R.id.result_sync_sub_episode) }
        private val plus by lazy { root.findViewById<View>(R.id.result_sync_add_episode) }
        private val current by lazy { root.findViewById<android.widget.EditText>(R.id.result_sync_current_episodes) }
        private val maximum by lazy { root.findViewById<TextView>(R.id.result_sync_max_episodes) }
        private val bar by lazy { root.findViewById<android.widget.ProgressBar>(R.id.result_sync_episodes) }
        private val slider by lazy { root.findViewById<com.google.android.material.slider.Slider>(R.id.result_sync_rating) }
        private val scoreLabel by lazy { root.findViewById<TextView>(R.id.result_sync_score_text) }
        private val checks by lazy { root.findViewById<ListView>(R.id.result_sync_check) }
        private val holder by lazy { root.findViewById<View>(R.id.result_sync_holder) }
        private val shimmer by lazy { root.findViewById<View>(R.id.result_sync_loading_shimmer) }
        private fun valid(g: Long, n: Int?): Boolean =
            active && generation == g && season == n

        private fun writeKeys(tracker: Tracker): Set<String> =
            (tracker.splitParts?.map { it.id } ?: listOf(tracker.id)).mapTo(linkedSetOf()) { "${tracker.prefix}:$it" }

        private fun isWriteInFlight(tracker: Tracker): Boolean =
            tracker.saving || writeKeys(tracker).any { it in pendingWrites }

        private suspend fun refreshAfterVerifiedWrite(tracker: Tracker, provider: String) {
            val repo = tracker.repo
            repo.requireLibraryRefresh = true
            if (provider == "simkl") {
                repo.authUser()?.let { account ->
                    val key = account.id.toString()
                    removeKey(SimklApi.SIMKL_CACHED_LIST_TIME, key)
                    removeKey(SimklApi.SIMKL_CACHED_LIST, key)
                }
            }
        }

        private fun <T> observe(
            data: androidx.lifecycle.LiveData<T>, owner: androidx.lifecycle.LifecycleOwner,
            handler: (T) -> Unit
        ) {
            val observer = Observer<T> { if (active) handler(it) }
            data.observe(owner, observer)
            observers += { data.removeObserver(observer) }
        }

        fun start() {
            if (active) return
            active = true
            val vm = ViewModelProvider(fragment)[ResultViewModel2::class.java]
            syncModel = if (fragment is com.lagradost.cloudstream3.ui.result.ResultFragmentPhone)
                ViewModelProvider(fragment)[SyncViewModel::class.java] else null
            val owner = fragment.viewLifecycleOwner.isolatedElevateOwner()
            observe(vm.page, owner) { value ->
                when(value) {
                    is Resource.Success -> {
                        val data = value.value
                        if (pageUrl != data.url) {
                            generation++
                            pageUrl = data.url
                            clearScoreRead()
                            updateMetadata(data)
                            seasonNumbers = vm.seasonSelections.value?.map { it.second }.orEmpty()
                            selectionIndex = vm.selectedSeasonIndex.value
                            season = null
                            resolvedSeasonInputs = null
                            reset()
                        } else {
                            updateMetadata(data)
                        }
                        resolve()
                    }
                    is Resource.Failure -> android.util.Log.i(historyLogTag, "HISTORY_LOAD event=SKIP reason=PAGE_LOAD_FAILED")
                    else -> {}
                }
            }
            observe(vm.seasonSelections, owner) { items ->
                seasonNumbers = items.map { it.second }
                resolve()
            }
            observe(vm.selectedSeasonIndex, owner) { index ->
                selectionIndex = index
                resolve()
            }
            syncModel?.let { model ->
                // The native fragment observes these values first and writes to the same
                // views. Restore the selected provider before the frame is drawn.
                observe(model.userData, owner) {
                    // The native observer has just applied its own lock state.
                    panelOverride = false
                    if (combo != null) render()
                }
                observe(model.metadata, owner) {
                    if (combo != null) render()
                }
                observe(model.synced, owner) {
                    resolve()
                    if (combo != null) render()
                }
            }
        }


        private fun updateMetadata(page: ResultData) {
            val response = runCatching { responseField?.get(resultModel) as? LoadResponse }
                .getOrNull()?.takeIf { it.url == page.url }
            speculativeAnimeIds = ElevateMediaIdentity.ignoreNativeAnimeIds(response)
            mediaIds = ElevateMediaIdentity.collect(response,
                extraSync = page.syncData, urls = listOf(page.url),
                preserveUnverifiedAnimeIds = speculativeAnimeIds)
            val wasEpisodeBased = episodeBased
            episodeBased = !ElevateMediaIdentity.actualMovie(
                response?.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
                    page.url.contains("/meta/movie/", ignoreCase = true), response, extraSync = page.syncData)
            sourceMappings = if (episodeBased) ElevateMediaIdentity.seasonMappings(page.syncData, mediaIds)
                else emptyMap()
            // Episode data is season-local. A page-level MAL/Kitsu ID is not
            // automatically valid for every season in a multi-season title.
            val found = linkedMapOf<Int, MutableMap<String, MutableSet<String>>>()
            val proof = linkedMapOf<Int, Set<String>>()
            val parts = linkedMapOf<Int, MutableMap<String, MutableMap<Int, MutableSet<String>>>>()
            val display = linkedMapOf<Int, MutableSet<Int>>()
            val episodes = if (episodeBased) ElevateMediaIdentity.episodes(response) else emptyList()
            responseSeasons = episodes.mapNotNull {
                it.season ?: if (response is AnimeLoadResponse) null else 1
            }
                .filter { it > 0 }.toSet()
            episodes.forEach { episode ->
                val seasonNumber = episode.season ?: if (response is AnimeLoadResponse) 0 else 1
                if (seasonNumber < 0 || (seasonNumber == 0 && response !is AnimeLoadResponse)) return@forEach
                val ids = ElevateMediaIdentity.collect(episodeData = episode.data,
                    urls = listOf(episode.data))
                val verified = if (mediaIds.imdb != null && ids.imdb == mediaIds.imdb &&
                    ids.imdbSeason == seasonNumber && ids.imdbEpisode != null &&
                    ids.imdbEpisode == episode.episode)
                    ids.asMap().keys.intersect(ElevateMediaIdentity.animePrefixes) else emptySet()
                proof[seasonNumber] = proof[seasonNumber]?.intersect(verified) ?: verified
                episode.episode?.takeIf { it > 0 }?.let { number ->
                    display.getOrPut(seasonNumber) { linkedSetOf() }.add(number)
                    for ((prefix, id) in ids.asMap()) if (prefix in verified) {
                        parts.getOrPut(seasonNumber) { linkedMapOf() }
                            .getOrPut(prefix) { linkedMapOf() }
                            .getOrPut(number) { linkedSetOf() }.add(id)
                    }
                }
                val matches = found.getOrPut(seasonNumber) { linkedMapOf() }
                ids.asMap().filterKeys { it in allowed }.forEach { (key, value) ->
                    matches.getOrPut(key) { linkedSetOf() }.add(value)
                }
            }
            seasonEpisodeProof = proof
            displayEpisodeKeys = display.mapValues { it.value.toSet() }
            // The source list is published before the swap finishes and is independent
            // of the reflection-derived LoadResponse episode list.
            val sourceStatus = page.syncData["metadata_episode_source_status"]
            if (!episodeBased) sourceEpisodeKeys = emptyMap()
            else if (!wasEpisodeBased || sourceStatus != rawSyncs["metadata_episode_source_status"]) {
                sourceEpisodeKeys = sourceStatus?.let { raw ->
                    runCatching {
                        val rows = JSONArray(raw)
                        (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                            .groupBy { it.optInt("s", -1) }
                            .mapNotNull { (season, entries) ->
                                val numbers = entries.map { it.optInt("e", -1) }
                                if (season > 0 && numbers.isNotEmpty() &&
                                    numbers.distinct().size == numbers.size &&
                                    numbers.sorted() == (1..numbers.size).toList())
                                    season to numbers.toSet()
                                else null
                            }.toMap()
                    }.getOrNull()
                }.orEmpty()
            }
            seasonPartIds = parts.mapValues { (_, providers) -> providers.mapValues { (_, episodes) ->
                episodes.mapNotNull { (episode, ids) -> ids.singleOrNull()?.let { episode to it } }.toMap()
            } }
            seasonEpisodeIds = found.mapValues { (_, values) ->
                values.mapNotNull { (key, ids) ->
                    ids.singleOrNull()?.let { key to it }
                }.toMap()
            }
            animePage = ElevateMediaIdentity.anime(response, null, mediaIds, traceFeature = "HISTORY") ||
                seasonEpisodeIds.values.any { ids ->
                    ids.keys.any { it in ElevateWatchHistoryRules.animePrefixes }
                }
            // Keep source IDs for verification; never publish unverified anime IDs.
            rawSyncs = LinkedHashMap(page.syncData).apply {
                mediaIds.asMap().forEach { (key, value) ->
                    if (!containsKey(key)) {
                        put(key, if (key == "simkl") JSONObject().put("Simkl", value).toString()
                            else value)
                    }
                }
            }
        }

        // Source episode keys use the display season; only use them when the
        // supplied mapping identifies that same TVDB season and no other source
        // mapping claims it. Missing/partial lists retain catalog discovery.
        private fun expectedTvdbEpisodes(sn: Int, mapping: ElevateAnimeIdResolver.Mapping?): Set<Int>? {
            val provided = sourceMappings[sn] ?: return null
            if (mapping?.simkl == null || mapping.simkl != provided.simkl ||
                mapping.tvdb == null || mapping.tvdb != provided.tvdb ||
                mapping.tvdbSeason != sn || provided.tvdbSeason != sn ||
                sourceMappings.any { (other, value) -> other != sn &&
                    value.tvdb == provided.tvdb && value.tvdbSeason == sn }) return null
            return sourceEpisodeKeys[sn]
        }

        // A verified episode can establish a TVDB axis even when the original
        // page IMDb and the nested IMDb title use different season numbering.
        private fun historyTvdbStart(m: ElevateAnimeIdResolver.Mapping?, imdb: String, sn: Int): Boolean =
            m != null && m.imdb == imdb && m.tvdb != null &&
                m.tvdbSeason == sn && m.tvdbAbsoluteOrder == false &&
                (m.tvdbFromEpisode ?: 1) == 1 && m.tvdbRanges.isEmpty()

        private fun historyBoundary(m: ElevateAnimeIdResolver.Mapping?, imdb: String, sn: Int,
            start: Int, tvdbSeed: ElevateAnimeIdResolver.Mapping?): Boolean {
            if (m == null) return false
            if (tvdbSeed != null) {
                if (m.tvdb == tvdbSeed.tvdb && m.tvdbSeason == sn &&
                    m.tvdbAbsoluteOrder == false && m.tvdbRanges.isEmpty() &&
                    (m.tvdbFromEpisode ?: 1) == start) return true
                // A genuine conflicting TVDB coordinate cannot be hidden by IMDb.
                if (m.tvdb != null && m.tvdb != tvdbSeed.tvdb ||
                    m.tvdbSeason != null && m.tvdbSeason != sn ||
                    m.tvdbAbsoluteOrder == true ||
                    m.tvdbRanges.isNotEmpty() ||
                    m.tvdbFromEpisode != null && m.tvdbFromEpisode != start) return false
            }
            // Preserve exact IMDb-only entries (e.g. separately mapped specials).
            return m.episodeImdb == imdb && m.imdbSeason == sn && m.imdbFromEpisode == start
        }

        private suspend fun historyBoundaryLookup(imdb: String, sn: Int, episode: Int,
            tvdbSeed: ElevateAnimeIdResolver.Mapping?, boundaryOnly: Boolean = true): ElevateAnimeIdResolver.Mapping? {
            val directImdb = tvdbSeed == null ||
                (tvdbSeed.episodeImdb == imdb && tvdbSeed.imdbSeason == sn &&
                    tvdbSeed.imdbFromEpisode == 1)
            if (directImdb) {
                ElevateAnimeIdResolver.resolveTrackingImdbEpisode(imdb, sn, episode)?.let { m ->
                    val start = m.imdbFromEpisode ?: 1
                    if ((!boundaryOnly || start == episode) &&
                        historyBoundary(m, imdb, sn, start, tvdbSeed)) return m
                }
            }
            val tmdb = tvdbSeed?.tmdb
            val tmdbSeason = tvdbSeed?.tmdbSeason
            // First-part alignment establishes the offset; validate the returned
            // TVDB parent/season too, not just HTTP 200 or the requested TMDB ID.
            if (tvdbSeed != null && tmdb != null && tmdbSeason != null && tvdbSeed.tmdbRanges.isEmpty() &&
                (tvdbSeed.tmdbFromEpisode ?: 1) == 1) {
                ElevateAnimeIdResolver.resolveTrackingTmdbEpisode(tmdb, tmdbSeason, episode)?.let { m ->
                    val start = m.tvdbFromEpisode ?: 1
                    if (m.tvdb == tvdbSeed.tvdb && m.tvdbSeason == sn &&
                        m.tvdbAbsoluteOrder == false && m.tvdbRanges.isEmpty() &&
                        (m.tmdbFromEpisode ?: 1) == start && start <= episode &&
                        (!boundaryOnly || start == episode)) return m
                }
            }
            val tvdb = tvdbSeed?.tvdb ?: return null
            return ElevateAnimeIdResolver.resolveTvdbEpisode(tvdb, sn, episode, "HISTORY_SPLIT")
                ?.takeIf {
                    val start = it.tvdbFromEpisode ?: 1
                    (!boundaryOnly || start == episode) && historyBoundary(it, imdb, sn, start, tvdbSeed)
                }
        }

        private fun isSpecialSeason(season: Int): Boolean =
            resultModel.seasonSelections.value?.any { choice ->
                choice.second == season &&
                    ElevateWatchHistoryRules.specialSeasonLabel(choice.first.toString())
            } == true

        private fun resolve() {
            val url = pageUrl ?: return
            // The core posts ResultData before seasonSelections and the selected
            // season index. Starting a provisional season 1 at that point treats
            // a multi-season anime as a single-season one. When the real season
            // list arrives, the old season-only guard prevents ID remapping and
            // MAL/AniList/Kitsu tracker setup until the user changes seasons.
            val chosen = if (!episodeBased) 1 else ElevateWatchHistoryRules.selectedSeason(
                seasonNumbers, selectionIndex, episodeBased,
                allowSingleZeroAnime = animePage && responseSeasons.isEmpty()
            ) ?: if (seasonNumbers.isEmpty() && episodeBased)
                responseSeasons.singleOrNull() else null
            if (chosen == null || chosen < 0) {
                android.util.Log.i(historyLogTag, "HISTORY_LOAD event=WAIT reason=SEASON_UNRESOLVED " +
                    "imdb=${historyPublicId(mediaIds.imdb)} selection=$selectionIndex menu=$seasonNumbers response=$responseSeasons")
                return
            }
            val accounts = AccountManager.syncApis.mapNotNull { repo ->
                repo.authUser()?.let { repo.idPrefix to it.id.toString() }
            }.toMap()
            val special = episodeBased && isSpecialSeason(chosen)
            val displayKeys = displayEpisodeKeys[chosen].orEmpty()
            // Read only the shipped snapshot, not the network or the resolver's API cache.
            // Track the selected-season hint so a late metadata update re-runs classification.
            val kitsuHint = if (accounts.isNotEmpty() && episodeBased && !special &&
                !animePage && sourceMappings[chosen] == null &&
                rawSyncs["tmdb_animation"]?.toBooleanStrictOrNull() != false) {
                ElevateWatchHistoryRules.sourceKitsuHint(mediaIds.imdb, chosen, displayKeys.minOrNull(),
                    ElevateAnimeIdResolver.sourceKitsuImdbIdentities(rawSyncs["metadata_kitsu_imdb_episodes"]))
            } else null
            val inputs = SeasonInput(chosen, episodeBased && maxOf(seasonNumbers.size, responseSeasons.size) > 1,
                episodeBased, animePage, speculativeAnimeIds, special,
                rawSyncs.filterKeys { it in allowed }, mediaIds,
                seasonEpisodeIds[chosen].orEmpty(), accounts, sourceMappings[chosen],
                seasonPartIds[chosen].orEmpty(), displayKeys,
                sourceEpisodeKeys[chosen].orEmpty(), kitsuHint)
            if (inputs == resolvedSeasonInputs) {
                return
            }
            resolvedSeasonInputs = inputs
            season = chosen
            generation++
            begin()
        }

        private fun reset() {
            fetchJob?.cancel()
            fetchJob = null
            statuses.clear()
            selected = null
            startedFor = null
            if (active) render()
        }

        private fun begin() {
            val url = pageUrl ?: return
            val sn = season ?: return
            val initialIds = mediaIds
            val initialSync = rawSyncs
            val kitsuHint = resolvedSeasonInputs?.kitsuHint
            val initialAnime = animePage
            val speculative = speculativeAnimeIds
            val nativeStandalone = ElevateWatchHistoryRules.originalSeasonId(initialIds.original, true).isNotEmpty() &&
                maxOf(seasonNumbers.size, responseSeasons.size) <= 1
            val rawPartHints = if (speculative) emptyMap() else seasonPartIds[sn].orEmpty()
            // A season representative tracker ID may be copied into every episode
            // payload (including later cours). A uniform ID is only a seed, not
            // episode-level evidence for the entire season.
            val partHints = rawPartHints.filterValues { it.values.distinct().size > 1 }
            // Other display seasons may contain copied representative IDs, not
            // independently verified provider coordinates. Keep these as hints.
            val foreignParts = buildMap<String, MutableSet<String>> {
                if (!speculative) for ((other, providers) in seasonPartIds) {
                    if (other == sn) continue
                    for ((prefix, ids) in providers)
                        getOrPut(prefix) { hashSetOf() }.addAll(ids.values)
                }
            }
            val displayKeys = displayEpisodeKeys[sn].orEmpty()
            val sourceKeys = sourceEpisodeKeys[sn].orEmpty()
            val splitHint = !nativeStandalone && partHints.values.any { it.values.distinct().size > 1 }
            val multi = episodeBased && (maxOf(seasonNumbers.size, responseSeasons.size) > 1 || splitHint)
            val probeResponse = runCatching { responseField?.get(resultModel) as? LoadResponse }.getOrNull()
            val probeEpisode = if (!episodeBased) null else ElevateMediaIdentity.episodes(probeResponse).firstOrNull {
                (it.season ?: if (probeResponse is AnimeLoadResponse) 0 else 1) == sn &&
                    (it.episode ?: 0) > 0
            }?.episode
            // Explicit episode IDs or an independent single-season URL can
            // identify Kitsu/MAL/AniList even when IMDb is entirely absent.
            val originalLocalIds = ElevateWatchHistoryRules.seasonIdsFor(
                sn, seasonEpisodeIds
            ).ifEmpty {
                if (initialAnime && !multi)
                    ElevateWatchHistoryRules.originalSeasonId(initialIds.original, true)
                else emptyMap()
            }
            val movie = !episodeBased
            val authenticated = AccountManager.syncApis.filter { it.authUser() != null }
            val requiredAnime = authenticated.map { it.idPrefix }
                .filter { it in ElevateWatchHistoryRules.animePrefixes }.toSet()
            val needsSimkl = authenticated.any { it.idPrefix == "simkl" }
            val provided = sourceMappings[sn]
            val verifiedLocal = if (speculative) emptyMap() else originalLocalIds.filter { (prefix, value) ->
                !multi || (prefix in seasonEpisodeProof[sn].orEmpty() &&
                    seasonEpisodeIds.none { (other, ids) -> other != sn && ids[prefix] == value })
            }
            fun needsMapping(mapping: ElevateAnimeIdResolver.Mapping?): Boolean {
                val known = mapOf("mal" to mapping?.mal, "anilist" to mapping?.anilist,
                    "kitsu" to mapping?.kitsu)
                return requiredAnime.any { known[it] == null && verifiedLocal[it] == null } ||
                    (needsSimkl && ((mapping?.simkl == null && mapping?.mal == null &&
                        verifiedLocal["simkl"] == null && verifiedLocal["mal"] == null) ||
                        (multi && (mapping?.tvdb == null || mapping.tvdbSeason == null))))
            }
            val reuseLocal = provided == null && verifiedLocal.isNotEmpty() && !needsMapping(null)
            suspend fun fillProvided(mapping: ElevateAnimeIdResolver.Mapping): ElevateAnimeIdResolver.Mapping {
                if (!needsMapping(mapping)) return mapping
                val identity = listOf("mal" to mapping.mal, "anilist" to mapping.anilist,
                    "kitsu" to mapping.kitsu).firstOrNull { it.second != null }
                return try {
                    val discovered = identity?.let { (prefix, id) ->
                        id?.let { ElevateAnimeIdResolver.resolveTrackingSource(prefix, it) }
                    }
                    val filled = ElevateAnimeIdResolver.supplementSeason(mapping, discovered)
                    if (!needsMapping(filled)) filled else {
                        val additional = filled.imdb?.let {
                            ElevateAnimeIdResolver.resolveTrackingImdbSeason(it, sn)
                        }
                        ElevateAnimeIdResolver.supplementSeason(filled, additional)
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { mapping }
            }
            reset()
            val gen = generation
            val trace = HistoryReadTrace(initialIds.imdb, sn)
            trace.log("HISTORY_LOAD", "event=START provided=${provided != null} reuseLocal=$reuseLocal " +
                "speculative=$speculative multi=$multi anime=$initialAnime movie=$movie " +
                "display=${displayKeys.size} source=${sourceKeys.size} mappedSeasons=${sourceMappings.keys} " +
                "providerAuth=${authenticated.map { it.idPrefix }} probeEpisode=$probeEpisode " +
                "pageTmdb=${historyPublicId(initialIds.tmdb)} pageSimkl=${historyPublicId(initialIds.simkl)} " +
                "local=${originalLocalIds.mapValues { historyPublicId(it.value) }} " +
                "verifiedLocal=${verifiedLocal.keys} providedCoords={${provided.historyCoordinates()}}")
            // Do not inflate the custom spinner during the result-page
            // transition. Create it only if a matched sync provider exists.
            fetchJob = scope.launch {
                try {
                // A speculative native anime ID must not preempt the shared Simkl
                // classification even when the native page also has an IMDb ID.
                val localOnly = initialAnime && !speculative && !needsSimkl &&
                    requiredAnime.isNotEmpty() && reuseLocal &&
                    (multi || sn <= 1 || ElevateWatchHistoryRules.originalSeasonId(initialIds.original, true).isNotEmpty())
                val checkSimkl = !localOnly && provided == null && (speculative || initialIds.simkl != null &&
                    (!initialAnime || initialIds.imdb == null) ||
                    !initialAnime && (initialIds.imdb != null || initialIds.tmdb != null))
                trace.log("HISTORY_SIMKL_ID", "event=START lookup=$checkSimkl localOnly=$localOnly")
                val simkl = if (checkSimkl) try { withContext(Dispatchers.IO) {
                    ElevateMediaIdentity.simklMapping(initialIds, movie)
                } } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { null } else null
                if (!valid(gen, sn)) return@launch
                trace.log("HISTORY_SIMKL_ID", "event=END segment=${simkl?.segment} imdb=${historyPublicId(simkl?.imdb)} tmdb=${historyPublicId(simkl?.tmdb)}")
                // Unknown Simkl: use the existing AIOStreams IMDb/season mapping or
                // require independent IMDb/TMDB agreement for source-anime-ID lookups.
                // TVDB/Simkl-only AIO mappings are not proof of anime.
                val seasonMapping = if (speculative && simkl?.segment !in setOf("tv", "movies"))
                    provided ?: try { withContext(Dispatchers.IO) {
                        val imdb = initialIds.imdb ?: simkl?.imdb ?:
                            initialIds.tmdb?.let { ElevateIdResolver.imdbForTmdb(it, movie, "HISTORY_SYNC") }
                        val tmdb = initialIds.tmdb ?: simkl?.tmdb
                        fun ElevateAnimeIdResolver.Mapping.hasAnime() =
                            mal != null || anilist != null || kitsu != null
                        val direct = imdb?.let {
                            ElevateAnimeIdResolver.resolveTrackingImdbSeason(it, sn)
                                ?.takeIf { mapped ->
                                    mapped.hasAnime() && ElevateWatchHistoryRules.verifiedSeason(
                                        sn, listOf(mapped.imdbSeason, mapped.tvdbSeason,
                                            mapped.traktSeason, mapped.tmdbSeason), multi)
                                }
                        }
                        if (direct != null) direct else if (imdb == null && tmdb == null) null else {
                            val candidates = ElevateWatchHistoryRules.animePrefixes
                            var verified: ElevateAnimeIdResolver.Mapping? = null
                            for (prefix in candidates) {
                                val id = originalLocalIds[prefix] ?:
                                    initialIds.asMap()[prefix] ?: continue
                                val mapped = ElevateAnimeIdResolver.resolveTrackingSource(prefix, id)
                                    ?: continue
                                if (mapped.hasAnime() && ElevateWatchHistoryRules.matchingAnimeIdentity(
                                    imdb, tmdb, mapped.imdb, mapped.tmdb, sn,
                                    listOf(mapped.imdbSeason, mapped.tvdbSeason,
                                        mapped.traktSeason, mapped.tmdbSeason)) &&
                                    ElevateWatchHistoryRules.verifiedSeason(sn, listOf(
                                        mapped.imdbSeason, mapped.tvdbSeason,
                                        mapped.traktSeason, mapped.tmdbSeason), multi)) {
                                    verified = mapped
                                    break
                                }
                            }
                            verified
                        }
                    } } catch (e: CancellationException) { throw e }
                      catch (_: Exception) { null } else null
                if (!valid(gen, sn)) return@launch
                val classifiedAnime = ElevateWatchHistoryRules.verifiedAnime(
                    initialAnime || provided != null, speculative, simkl?.segment, seasonMapping != null)
                // A failed SIMKL lookup is not evidence of live action. Use a known page
                // coordinate only as a gate, then require the existing exact IMDb season resolver.
                // Do not put the snapshot's Kitsu ID into syncs or let it override explicit SIMKL.
                val kitsuFallback = if (!classifiedAnime && simkl == null && kitsuHint != null) {
                    val candidate = try { withContext(Dispatchers.IO) {
                        ElevateAnimeIdResolver.resolveTrackingImdbSeason(kitsuHint.imdb, kitsuHint.season)
                    } } catch (e: CancellationException) { throw e }
                      catch (e: Exception) {
                          trace.log("HISTORY_IDS", "step=KITSU_SOURCE_FALLBACK exception=${e.javaClass.simpleName}")
                          null
                      }
                    if (!valid(gen, sn)) return@launch
                    val accepted = candidate?.takeIf {
                        kitsuHint.matches(it.episodeImdb, it.imdbSeason, it.imdbFromEpisode, it.kitsu)
                    }
                    trace.log("HISTORY_IDS", "step=KITSU_SOURCE_FALLBACK episode=${kitsuHint.episode} " +
                        "candidate=${candidate != null} accepted=${accepted != null} coords={${candidate.historyCoordinates()}}")
                    accepted
                } else null
                val isAnime = classifiedAnime || kitsuFallback != null
                trace.log("HISTORY_IDS", "step=CLASSIFICATION isAnime=$isAnime simkl=${simkl?.segment} " +
                    "coords={${(seasonMapping ?: kitsuFallback).historyCoordinates()}}")
                val aioIds = buildMap<String, String> {
                    seasonMapping?.mal?.let { put("mal", it) }
                    seasonMapping?.anilist?.let { put("anilist", it) }
                    seasonMapping?.kitsu?.let { put("kitsu", it) }
                }
                val simklIds = if (simkl?.segment == "anime") buildMap<String, String> {
                    simkl.mal?.let { put("mal", it) }
                    simkl.anilist?.let { put("anilist", it) }
                    simkl.kitsu?.let { put("kitsu", it) }
                } else emptyMap()
                val trustedIds = if (speculative && isAnime)
                    ElevateWatchHistoryRules.animeIdsForSeason(aioIds, simklIds, multi, sn)
                    else emptyMap()
                val effectiveIds = if (speculative) initialIds.copy(
                    imdb = initialIds.imdb ?: simkl?.imdb,
                    tmdb = initialIds.tmdb ?: simkl?.tmdb,
                    mal = trustedIds["mal"], anilist = trustedIds["anilist"],
                    kitsu = trustedIds["kitsu"], simklAnime = isAnime
                ) else if (simkl != null) initialIds.merge(ElevateMediaIdentity.Ids(
                    simkl.imdb, simkl.tmdb, simkl.mal, simkl.anilist, simkl.kitsu,
                    simklAnime = simkl.segment == "anime"
                )) else initialIds
                // Prevent episode-level IDs from re-entering the wrong title or season.
                val localIds = when {
                    kitsuFallback != null -> emptyMap()
                    speculative -> if (isAnime && seasonMapping != null) aioIds else emptyMap()
                    else -> originalLocalIds
                }
                val seasonAwareAnime = isAnime && multi
                val syncs = LinkedHashMap(ElevateWatchHistoryRules.verifiedSyncIds(
                    initialSync, trustedIds, speculative)).apply {
                    effectiveIds.asMap().forEach { (key, value) ->
                        if (!containsKey(key)) {
                            put(key, if (key == "simkl")
                                JSONObject().put("Simkl", value).toString() else value)
                        }
                    }
                }
                if (speculative) {
                    // A native Simkl sync may indirectly contain a stale {"Mal":"..."}.
                    // Rebind that value to verified MAL or drop it, never reuse the raw ID.
                    val simklSource = syncs["simkl"]
                        ?.let { runCatching { JSONObject(it) }.getOrNull() }
                    if (simklSource != null &&
                        listOf("Simkl", "Imdb", "Tmdb").none { simklSource.has(it) } &&
                        listOf("Mal", "AniList", "Kitsu").any { simklSource.has(it) }) {
                        val validatedMal = trustedIds["mal"]
                        if (validatedMal != null)
                            syncs["simkl"] = JSONObject().put("Mal", validatedMal).toString()
                        else syncs.remove("simkl")
                    }
                }
                if (!isAnime && !syncs.containsKey("simkl")) {
                    effectiveIds.imdb?.let { imdb ->
                        syncs["simkl"] = JSONObject().put("Imdb", imdb).toString()
                    }
                }
                val mode = ElevateWatchHistoryRules.mode(movie, isAnime,
                    if (multi) maxOf(2, seasonNumbers.size, responseSeasons.size) else maxOf(seasonNumbers.size, responseSeasons.size))
                val generalSimkl = mode ==
                    ElevateWatchHistoryRules.MediaMode.GENERAL_SERIES &&
                    syncs.containsKey("simkl")
                trace.log("HISTORY_IDS", "step=MODE mode=$mode generalSimkl=$generalSimkl seasonAwareAnime=$seasonAwareAnime")
                if (mode == ElevateWatchHistoryRules.MediaMode.GENERAL_SERIES &&
                    !generalSimkl) {
                    trace.log("HISTORY_LOAD", "event=SKIP reason=GENERAL_SIMKL_ID_MISSING")
                    teardownUi()
                    return@launch
                }
                var mappedSeason: SeasonTrackerIds? = null
                var selectedMapping = provided ?: seasonMapping ?: kitsuFallback
                val initialTrackerIds = if (mode == ElevateWatchHistoryRules.MediaMode.MOVIE ||
                    (mode == ElevateWatchHistoryRules.MediaMode.SINGLE_ANIME &&
                     localIds.isEmpty() && provided == null && kitsuFallback == null)) {
                    syncs.filterKeys { it in allowed }
                } else if (mode == ElevateWatchHistoryRules.MediaMode.SINGLE_ANIME) {
                    // A lone S02+ episode is not proof that page/episode tracker IDs
                    // belong to that season. Use the same verified route as Progress.
                    val verifySeason = sn > 1 &&
                        ElevateWatchHistoryRules.originalSeasonId(initialIds.original, true).isEmpty()
                    val mapped = try { withContext(Dispatchers.IO) {
                        if (provided != null) fillProvided(provided)
                        else if (kitsuFallback != null) kitsuFallback
                        else if (!verifySeason && seasonMapping != null && !needsMapping(seasonMapping)) seasonMapping
                        else if (reuseLocal && !verifySeason) null
                        else if (verifySeason) probeEpisode?.let { episode ->
                            ElevateAnimeIdResolver.verifiedEpisode(
                                effectiveIds.imdb, sn, episode, feature = "HISTORY",
                                provided = provided, requiredIds = requiredAnime
                            )?.mapping
                        } else {
                            val original = ElevateWatchHistoryRules.animePrefixes
                                .firstNotNullOfOrNull { prefix ->
                                    localIds[prefix]?.let { prefix to it }
                                }
                            original?.let { (prefix, value) ->
                                ElevateAnimeIdResolver.resolveTrackingSource(prefix, value)
                            }
                        }
                    } } catch (e: CancellationException) { throw e }
                      catch (_: Exception) { null }
                    trace.log("HISTORY_IDS", "step=SINGLE_ANIME verifySeason=$verifySeason coords={${mapped.historyCoordinates()}}")
                    if (verifySeason && mapped == null) {
                        trace.log("HISTORY_LOAD", "event=SKIP reason=SINGLE_ANIME_SEASON_UNVERIFIED")
                        teardownUi()
                        return@launch
                    }
                    if (mapped != null) selectedMapping = mapped
                    val candidates = linkedMapOf<String, String>().apply {
                        mapped?.mal?.let { put("mal", it) }
                        mapped?.anilist?.let { put("anilist", it) }
                        mapped?.kitsu?.let { put("kitsu", it) }
                        mapped?.simkl?.let { put("simkl", it) }
                    }
                    val accepted = candidates
                    linkedMapOf<String, String>().apply {
                        accepted.forEach { (key, value) ->
                            put(key, if (key == "simkl")
                                JSONObject().put("Simkl", value).toString() else value)
                        }
                        if (!verifySeason || provided != null) (if (verifySeason) verifiedLocal else localIds).forEach { (key, value) ->
                            putIfAbsent(key, if (key == "simkl")
                                JSONObject().put("Simkl", value).toString() else value)
                        }
                        if (!containsKey("simkl")) {
                            get("mal")?.let { mal ->
                                put("simkl", JSONObject().put("Mal", mal).toString())
                            }
                        }
                    }
                } else if (generalSimkl) syncs.filterKeys { it == "simkl" } else {
                    if (isSpecialSeason(sn)) emptyMap() else {
                        val imdb = effectiveIds.imdb ?: IMDb.find(url)?.value
                        val mapping = if (reuseLocal) null else try { withContext(Dispatchers.IO) {
                            if (provided != null) return@withContext fillProvided(provided)
                            val byImdb = seasonMapping ?: kitsuFallback ?: imdb?.let {
                                ElevateAnimeIdResolver.resolveTrackingImdbSeason(it, sn)
                                    ?.takeIf { item -> ElevateWatchHistoryRules.verifiedSeason(
                                        sn, listOf(item.imdbSeason, item.tvdbSeason,
                                            item.traktSeason, item.tmdbSeason), multi) }
                            }
                            val verifiedEpisode = if (byImdb == null && imdb != null && probeEpisode != null)
                                ElevateAnimeIdResolver.verifiedEpisode(imdb, sn, probeEpisode,
                                    feature = "HISTORY", provided = sourceMappings[sn], requiredIds = requiredAnime) else null
                            trace.log("HISTORY_IDS", "step=SEASON_LOOKUP imdb=${historyPublicId(imdb)} " +
                                "imdbCoords={${byImdb.historyCoordinates()}} verifiedVia=${verifiedEpisode?.via} " +
                                "episodeCoords={${verifiedEpisode?.mapping.historyCoordinates()}}")
                            if (byImdb != null) byImdb else if (verifiedEpisode != null) {
                                verifiedEpisode.mapping
                            } else {
                                // A single source ID can be mapped only when the AIO
                                // response explicitly identifies the selected season.
                                val candidates = ElevateWatchHistoryRules.animePrefixes
                                var verified: ElevateAnimeIdResolver.Mapping? = null
                                for (prefix in candidates) {
                                    val value = localIds[prefix]
                                        ?: effectiveIds.asMap()[prefix]
                                        ?: continue
                                    val mapped = ElevateAnimeIdResolver.resolveTrackingSource(prefix, value)
                                        ?: continue
                                    val localProof = localIds[prefix] == value
                                    val claims = listOf(mapped.imdbSeason, mapped.tvdbSeason,
                                        mapped.traktSeason, mapped.tmdbSeason)
                                    val anchored = (imdb != null && imdb == mapped.imdb) ||
                                        (effectiveIds.tmdb != null && effectiveIds.tmdb == mapped.tmdb)
                                    val accepted = localProof || (anchored &&
                                        ElevateWatchHistoryRules.verifiedSeason(sn, claims, multi))
                                    trace.log("HISTORY_IDS", "step=SOURCE_CANDIDATE provider=$prefix " +
                                        "id=${historyPublicId(value)} localProof=$localProof anchored=$anchored accepted=$accepted " +
                                        "coords={${mapped.historyCoordinates()}}")
                                    if (accepted) {
                                        verified = mapped
                                        break
                                    }
                                }
                                verified
                            }
                        } } catch (e: CancellationException) { throw e }
                          catch (_: Exception) { null }
                        trace.log("HISTORY_IDS", "step=MULTI_ANIME reuseLocal=$reuseLocal coords={${mapping.historyCoordinates()}}")
                        val verified = mapping
                        if (verified != null) selectedMapping = verified
                        mappedSeason = SeasonTrackerIds(
                            verified?.mal?.toIntOrNull() ?: localIds["mal"]?.toIntOrNull(),
                            verified?.anilist?.toIntOrNull() ?: localIds["anilist"]?.toIntOrNull(),
                            verified?.kitsu?.toIntOrNull() ?: localIds["kitsu"]?.toIntOrNull(),
                            verified?.simkl?.toIntOrNull() ?: localIds["simkl"]?.toIntOrNull(),
                            verified?.tvdb?.toIntOrNull(), verified?.tvdbSeason,
                            verified?.tmdbSeason,
                            localSimkl = localIds["simkl"] != null,
                            expectedTvdbEpisodes = expectedTvdbEpisodes(sn, verified))
                        linkedMapOf<String, String>().apply {
                            // Explicit episode IDs can identify independent seasons
                            // even if AIOStreams is temporarily unavailable.
                            verified?.mal?.let { put("mal", it) }
                            verified?.anilist?.let { put("anilist", it) }
                            verified?.kitsu?.let { put("kitsu", it) }
                            localIds.forEach { (prefix, value) ->
                                if (prefix == "simkl") {
                                    putIfAbsent("simkl", JSONObject().put("Simkl", value).toString())
                                } else if (prefix in allowed) putIfAbsent(prefix, value)
                            }
                            if (verified?.simkl != null) {
                                put("simkl", JSONObject().put("Simkl", verified.simkl).toString())
                            } else if (!containsKey("simkl")) {
                                mappedSeason?.mal?.let { mal ->
                                    put("simkl", JSONObject().put("Mal", mal.toString()).toString())
                                }
                            }
                        }
                    }
                }
                if (!valid(gen, sn)) return@launch
                val splitImdb = (effectiveIds.imdb ?: IMDb.find(url)?.value)?.takeIf {
                    isAnime && !movie && sn > 0 && !nativeStandalone && !isSpecialSeason(sn)
                }
                // A validated source season provides the same expected coverage that
                // SIMKL already uses; don't depend solely on transient display keys.
                val exactSource = splitImdb != null && provided != null &&
                    provided.episodeImdb == splitImdb && provided.imdbSeason == sn &&
                    provided.imdbFromEpisode == 1 &&
                    sourceMappings.none { (other, m) -> other != sn &&
                        m.episodeImdb == splitImdb && m.imdbSeason == sn }
                val firstVerified = splitImdb?.let {
                    ElevateAnimeIdResolver.cachedVerifiedEpisode(it, sn, 1)
                }
                // Reuse the already verified TVDB episode, not the untrusted
                // reverse lookup that may return a different title's season.
                val verifiedTvdbSeed = firstVerified?.takeIf {
                    it.localEpisode == 1 && it.via in setOf("SIMKL_TVDB", "AIO_TVDB") &&
                        splitImdb != null && historyTvdbStart(it.mapping, splitImdb, sn)
                }?.mapping
                val tvdbSeed = verifiedTvdbSeed ?: selectedMapping?.takeIf {
                    splitImdb != null && historyTvdbStart(it, splitImdb, sn) &&
                        expectedTvdbEpisodes(sn, it) == sourceKeys && sourceKeys.isNotEmpty()
                }
                val splitSeed = tvdbSeed ?: selectedMapping
                // When source-map keys were rejected due to a numbering mismatch,
                // independently verified E1 plus matching source/display coverage
                // establishes the selected full-season range.
                val tvdbTarget = tvdbSeed != null && sourceKeys.isNotEmpty() &&
                    (expectedTvdbEpisodes(sn, tvdbSeed) == sourceKeys ||
                        verifiedTvdbSeed != null && sourceKeys == displayKeys)
                val sourceTarget = sourceKeys.takeIf { (exactSource || tvdbTarget) && it.isNotEmpty() }.orEmpty()
                val splitTarget = if (sourceTarget.isNotEmpty()) sourceTarget else
                    displayKeys.takeIf { keys -> splitImdb != null && keys.isNotEmpty() &&
                        keys.size == keys.maxOrNull() && keys.minOrNull() == 1 }.orEmpty()
                trace.log("HISTORY_SPLIT", "event=TARGET eligible=${splitImdb != null} nativeStandalone=$nativeStandalone " +
                    "display=${displayKeys.size} source=${sourceKeys.size} target=${splitTarget.size} " +
                    "exactSource=$exactSource tvdbTarget=$tvdbTarget firstVerifiedVia=${firstVerified?.via} " +
                    "seed={${splitSeed.historyCoordinates()}}")
                val ids = initialTrackerIds.toMutableMap().apply {
                    if (verifiedTvdbSeed != null && tvdbTarget) {
                        mapOf("mal" to verifiedTvdbSeed.mal, "anilist" to verifiedTvdbSeed.anilist,
                            "kitsu" to verifiedTvdbSeed.kitsu).forEach { (prefix, id) ->
                            // This ID comes from a verified first episode, not a
                            // copied representative ID in another display season.
                            if (prefix in requiredAnime && id != null) put(prefix, id)
                        }
                        verifiedTvdbSeed.simkl?.let { put("simkl", JSONObject().put("Simkl", it).toString()) }
                    }
                    if (splitTarget.isNotEmpty()) for ((prefix, hints) in partHints) {
                        if (prefix in requiredAnime && hints[1] != null &&
                            hints.getValue(1) !in foreignParts[prefix].orEmpty())
                            putIfAbsent(prefix, hints.getValue(1))
                    }
                }
                // Fill a missing authenticated provider only when an exact first-part
                // mapping exists; never derive a tracker identity from a title name.
                val missingAnime = requiredAnime - ids.keys
                if (splitImdb != null && splitTarget.isNotEmpty() && missingAnime.isNotEmpty()) {
                    val recovered = try { withContext(Dispatchers.IO) {
                        fun anchored(m: ElevateAnimeIdResolver.Mapping?) =
                            historyBoundary(m, splitImdb, sn, 1, tvdbSeed)
                        val first = splitSeed?.takeIf { anchored(it) }
                            ?: historyBoundaryLookup(splitImdb, sn, 1, tvdbSeed)
                                ?.takeIf { anchored(it) }
                        if (first == null) emptyMap<String, String>() else {
                            val result = linkedMapOf<String, String>()
                            fun accept(prefix: String, id: String, mapping: ElevateAnimeIdResolver.Mapping) {
                                if (id !in foreignParts[prefix].orEmpty() ||
                                    (anchored(mapping) && mapping.tvdbRanges.isEmpty() && mapping.tmdbRanges.isEmpty()))
                                    result[prefix] = id
                            }
                            val crosswalk = if (first.kitsu != null && missingAnime.any {
                                    (it == "mal" && first.mal == null) || (it == "anilist" && first.anilist == null)
                                }) ElevateAnimeIdResolver.kitsuTrackingIds(first.kitsu) else emptyMap()
                            for (prefix in missingAnime) {
                                val direct = when (prefix) {
                                    "mal" -> first.mal
                                    "anilist" -> first.anilist
                                    "kitsu" -> first.kitsu
                                    else -> null
                                }
                                if (direct != null) { accept(prefix, direct, first); continue }
                                if (prefix == "kitsu") {
                                    val external = first.mal?.let { "mal" to it } ?: first.anilist?.let { "anilist" to it }
                                    if (external != null) {
                                        val candidates = ElevateAnimeIdResolver.kitsuTrackingCandidates(external.first, external.second)
                                        val confirmed = coroutineScope { candidates.take(24).map { candidate -> async {
                                            ElevateAnimeIdResolver.resolveTrackingSource("kitsu", candidate)
                                                ?.takeIf { anchored(it) && it.kitsu == candidate }
                                        } }.awaitAll().filterNotNull().distinctBy { it.kitsu } }
                                        confirmed.singleOrNull()?.let { mapping ->
                                            mapping.kitsu?.let { accept(prefix, it, mapping) }
                                        }
                                    }
                                } else {
                                    val candidate = crosswalk[prefix] ?: continue
                                    val own = ElevateAnimeIdResolver.resolveTrackingSource(prefix, candidate)
                                    if (own != null && anchored(own) &&
                                        (if (prefix == "mal") own.mal else own.anilist) == candidate)
                                        accept(prefix, candidate, own)
                                }
                            }
                            result
                        }
                    } } catch (e: CancellationException) { throw e }
                      catch (e: Exception) {
                          trace.log("HISTORY_IDS", "step=RECOVERY exception=${e.javaClass.simpleName}")
                          emptyMap()
                      }
                    if (!valid(gen, sn)) return@launch
                    trace.log("HISTORY_IDS", "step=RECOVERY missing=$missingAnime recovered=${recovered.keys}")
                    for ((prefix, id) in recovered) ids.putIfAbsent(prefix, id)
                }
                val sameTvdbCoordinates = tvdbTarget && splitTarget.isNotEmpty() &&
                    sourceTarget == splitTarget
                // Keep the existing SIMKL algorithm; supply the verified range
                // it previously lost when sourceMappings[displaySeason] was absent.
                if (sameTvdbCoordinates && tvdbSeed != null && seasonAwareAnime) {
                    mappedSeason = SeasonTrackerIds(
                        tvdbSeed.mal?.toIntOrNull(), tvdbSeed.anilist?.toIntOrNull(),
                        tvdbSeed.kitsu?.toIntOrNull(), tvdbSeed.simkl?.toIntOrNull(),
                        tvdbSeed.tvdb?.toIntOrNull(), tvdbSeed.tvdbSeason, tvdbSeed.tmdbSeason,
                        localSimkl = mappedSeason?.localSimkl == true,
                        expectedTvdbEpisodes = splitTarget)
                }
                val matched = AccountManager.syncApis.filter { ids.containsKey(it.idPrefix) }
                    .filter { it.authUser() != null }
                trace.log("HISTORY_IDS", "step=READY mode=$mode candidates=${ids.keys} " +
                    "unauthenticated=${ids.keys - matched.map { it.idPrefix }.toSet()} " +
                    "authenticatedWithoutId=${authenticated.map { it.idPrefix }.toSet() - ids.keys} " +
                    "matched=${matched.map { it.idPrefix }} tvdbSeason=${mappedSeason?.tvdbSeason} expected=${mappedSeason?.expectedTvdbEpisodes?.size}")
                if (episodeBased && seasonNumbers.isEmpty() &&
                    responseSeasons.singleOrNull() != sn) {
                    trace.log("HISTORY_LOAD", "event=SKIP reason=SEASON_SELECTION_NOT_AUTHORITATIVE response=$responseSeasons")
                    teardownUi()
                    return@launch
                }
                if (matched.isEmpty()) {
                    trace.log("HISTORY_LOAD", "event=SKIP reason=NO_AUTHENTICATED_PROVIDER_WITH_ID")
                    teardownUi()
                    return@launch
                }
                statuses = linkedMapOf<String,Tracker>().apply {
                    matched.forEach { repo ->
                        put(repo.idPrefix, Tracker(repo.idPrefix, ids.getValue(repo.idPrefix), repo))
                    }
                }
                selected = preferred?.takeIf { it in statuses } ?: statuses.keys.firstOrNull()
                updateOptions()
                render()
                val simklSeasonReplies =
                    java.util.concurrent.ConcurrentHashMap<String, SimklSeasonSnapshot>()
                val simklAnimeReplies =
                    java.util.concurrent.ConcurrentHashMap<String, AnimeSnapshot>()
                val ratingLoaded = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
                val splitReplies = java.util.concurrent.ConcurrentHashMap<String, List<SplitPart>>()
                val splitFailed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                // Signal the catalog stage independently of authenticated watched/score reads.
                // No SIMKL account or incompatible coordinate system means no dependency.
                val sharedSimklSlots = CompletableDeferred<List<AnimeSlot>?>()
                if (!sameTvdbCoordinates || matched.none { it.idPrefix == "simkl" })
                    sharedSimklSlots.complete(null)
                val simklMappingReplies = java.util.concurrent.ConcurrentHashMap<String, SeasonTrackerIds>()
                val replies = matched.map { repo ->
                    async(Dispatchers.IO) {
                        val id = ids.getValue(repo.idPrefix)
                        val displayId = if (repo.idPrefix == "simkl")
                            simklIds(id)?.let { obj -> obj.keys().asSequence().joinToString(",") { k ->
                                "$k:${historyPublicId(obj.optString(k))}"
                            } }
                            else historyPublicId(id)
                        trace.log("HISTORY_PROVIDER", "event=START provider=${repo.idPrefix} id=$displayId " +
                            "mode=$mode nativeScope=${nativeScope != null}")
                        // The season-local Simkl snapshot supplies all displayed fields.
                        // Other trackers already expose their status and episode count.
                        val remote = if (seasonAwareAnime && repo.idPrefix == "simkl") null else {
                            val result = nativeScope?.statusForElevate(repo, id) ?: repo.status(id)
                            trace.log("HISTORY_STATUS", "provider=${repo.idPrefix} id=$displayId " +
                                "success=${result.isSuccess} empty=${result.getOrNull() == null} " +
                                "exception=${result.exceptionOrNull()?.javaClass?.simpleName}")
                            result.getOrNull()
                        }
                        val simklExact = if (generalSimkl && repo.idPrefix == "simkl")
                            simklSeasonRead(repo, id, sn, remote as? SimklApi.SimklSyncStatus, trace) else null
                        if (generalSimkl && repo.idPrefix == "simkl" && simklExact != null)
                            simklSeasonReplies["simkl"] = simklExact
                        // Also handle a single displayed season when its verified
                        // catalog proves the remote first title is only one part.
                        val singleSimklMapping = if (!seasonAwareAnime && repo.idPrefix == "simkl" &&
                            sameTvdbCoordinates && splitSeed != null &&
                            remote?.maxEpisodes?.let { it > 0 && it < splitTarget.size } == true) {
                            SeasonTrackerIds(splitSeed.mal?.toIntOrNull(), splitSeed.anilist?.toIntOrNull(),
                                splitSeed.kitsu?.toIntOrNull(), splitSeed.simkl?.toIntOrNull(),
                                splitSeed.tvdb?.toIntOrNull(), splitSeed.tvdbSeason, splitSeed.tmdbSeason,
                                expectedTvdbEpisodes = splitTarget)
                        } else null
                        val animeMapping = if (seasonAwareAnime) mappedSeason else singleSimklMapping
                        if (repo.idPrefix == "simkl") trace.log("HISTORY_SIMKL_ANIME",
                            "event=ROUTE enabled=${animeMapping != null} seasonAware=$seasonAwareAnime " +
                                "simkl=${animeMapping?.simkl} mal=${animeMapping?.mal} " +
                                "tvdb=${animeMapping?.tvdb}:${animeMapping?.tvdbSeason} " +
                                "expected=${animeMapping?.expectedTvdbEpisodes?.size}")
                        val animeExact = if (repo.idPrefix == "simkl") {
                            try {
                                if (animeMapping != null) {
                                    run {
                                        simklAnimeRead(repo, animeMapping, trace) { slots ->
                                            trace.log("HISTORY_SPLIT", "event=SIMKL_READY count=${slots?.size ?: 0}")
                                            if (sameTvdbCoordinates) {
                                                sharedSimklSlots.complete(slots)
                                            }
                                        }
                                    }?.takeIf { seasonAwareAnime || (!it.mappingIncomplete && it.mapped.size == splitTarget.size) }
                                } else null
                            } finally {
                                sharedSimklSlots.complete(null)
                            }
                        } else null
                        if (repo.idPrefix == "simkl" && animeExact != null && animeMapping != null) {
                            simklAnimeReplies["simkl"] = animeExact
                            simklMappingReplies["simkl"] = animeMapping
                        }
                        var total = when {
                            generalSimkl && repo.idPrefix == "simkl" -> simklExact?.available?.size
                            repo.idPrefix == "simkl" && (seasonAwareAnime || animeExact != null) ->
                                animeExact?.mapped?.size
                            else -> remote?.maxEpisodes?.takeIf { it > 0 }
                        }
                        var origin = if (simklExact != null) "simkl-season-episode-keys"
                            else if (animeExact != null) "simkl-anime-tvdb-episode-map"
                            else if (repo.idPrefix == "simkl" && multi) "unverified"
                            else if (total != null) "provider-status" else "unknown"
                        if (repo.idPrefix == "kitsu" || (repo.idPrefix == "mal" && total == null)) {
                            historyEpisodeCount(repo, id)?.let { count ->
                                total = count
                                origin = if (repo.idPrefix == "kitsu") "kitsu-episodeCount" else "mal-lightweight"
                            }
                        }
                        val fields = if (repo.idPrefix == "simkl" &&
                            (seasonAwareAnime || animeExact != null)) animeExact?.let {
                            val watched=it.watched.size
                            val projected=animeSeasonDisplayStatus(it)
                            val targets=it.sourceIds.map { source ->
                                JSONObject().put("simkl",source)
                            }
                            val scores=animeScores(repo,targets)
                            trace.log("HISTORY_SIMKL_RATING", "event=END targets=${targets.size} loaded=${scores != null}")
                            ratingLoaded["simkl"]=scores!=null
                            val score=scores?.distinctBy { value -> value?.toInt(10) }
                                ?.singleOrNull()
                            Draft(projected,watched,score)
                        } else remote?.let {
                            Draft(if (generalSimkl && repo.idPrefix == "simkl" && simklExact != null)
                                simklSeasonStatus(simklExact) else it.status,
                                if (generalSimkl && repo.idPrefix == "simkl")
                                    simklExact?.watched?.size ?: 0
                                else it.watchedEpisodes ?: 0, it.score)
                        }
                        var resultFields = fields
                        if (repo.idPrefix in requiredAnime && splitImdb != null && splitTarget.isNotEmpty() &&
                            (partHints[repo.idPrefix]?.values?.distinct()?.size?.let { it > 1 } == true ||
                                total?.let { it < splitTarget.size } == true)) {
                            var confirmedSplit = partHints[repo.idPrefix]?.values?.distinct()?.size?.let { it > 1 } == true
                            // A verified source/count conflict requires coverage validation,
                            // but by itself does not prove that the provider splits a title.
                            val coverageRequired = sourceTarget.isNotEmpty() &&
                                total?.let { it < sourceTarget.size } == true
                            trace.log("HISTORY_SPLIT", "event=START provider=${repo.idPrefix} id=$displayId " +
                                "firstTotal=$total target=${splitTarget.size} confirmed=$confirmedSplit coverageRequired=$coverageRequired")
                            val split = try {
                                readSplitParts(repo, splitImdb, sn, splitTarget.size, id, fields, total, origin,
                                    splitSeed, tvdbSeed, partHints[repo.idPrefix].orEmpty(),
                                    foreignParts[repo.idPrefix].orEmpty(),
                                    { sharedSimklSlots.await() }, { confirmedSplit = true }, trace)
                            } catch (e: CancellationException) { throw e }
                              catch (e: Exception) {
                                  trace.log("HISTORY_SPLIT", "event=EXCEPTION provider=${repo.idPrefix} type=${e.javaClass.simpleName}")
                                  null
                              }
                            trace.log("HISTORY_SPLIT", "event=END provider=${repo.idPrefix} parts=${split?.size} " +
                                "confirmed=$confirmedSplit coverageRequired=$coverageRequired")
                            if (split != null) {
                                if (split.size > 1 || split.single().id != id) {
                                    splitReplies[repo.idPrefix] = split
                                    resultFields = splitDraft(split)
                                }
                                total = split.sumOf { it.count }
                                origin = when (repo.idPrefix) {
                                    "mal" -> "mal-lightweight"
                                    "kitsu" -> "kitsu-episodeCount"
                                    else -> "provider-status"
                                }
                            } else if (confirmedSplit || coverageRequired) {
                                splitFailed.add(repo.idPrefix)
                                resultFields = null
                                total = null
                                origin = "split-unverified"
                            }
                        } else if (repo.idPrefix in requiredAnime) {
                            trace.log("HISTORY_SPLIT", "event=SKIP provider=${repo.idPrefix} imdbEligible=${splitImdb != null} " +
                                "target=${splitTarget.size} providerTotal=$total hints=${partHints[repo.idPrefix]?.values?.distinct()?.size ?: 0}")
                        }
                        trace.log("HISTORY_PROVIDER", "event=END provider=${repo.idPrefix} id=$displayId " +
                            "success=${resultFields != null} count=$total totalSource=$origin")
                        Triple(repo.idPrefix, resultFields, Pair(total, origin))
                    }
                }.awaitAll()
                if (!valid(gen, sn)) { return@launch }
                statuses["simkl"]?.let { simkl ->
                    simkl.simklSeason = simklSeasonReplies["simkl"]
                    simkl.simklAnime = simklAnimeReplies["simkl"]
                    simkl.ratingLoaded = ratingLoaded["simkl"] ?: true
                    simkl.seasonMapping = simklMappingReplies["simkl"] ?: mappedSeason
                }
                val providerTotals = replies.mapNotNull { it.third.first }.filter { it > 0 }
                val commonTotal = if (!multi) providerTotals.maxOrNull()
                    else providerTotals.distinct().singleOrNull()
                replies.forEach { (prefix, draft, count) ->
                    val target = statuses[prefix] ?: return@forEach
                    target.loading = false
                    target.splitParts = splitReplies[prefix]
                    target.baseline = draft?.snapshot()
                    target.draft = draft?.snapshot()
                    val trackerTotal = count.first
                    target.total = trackerTotal ?: commonTotal
                    target.totalSource = if (trackerTotal != null) count.second
                        else if (commonTotal != null) {
                            if (multi) "season-mapped-peer" else "single-season-peer"
                        } else "unknown"
                    target.error = if (draft == null) "status-unavailable" else null

                    target.writeBlocked = when {
                        prefix in splitFailed -> "split-season-map-unverified"
                        generalSimkl && prefix == "simkl" && target.simklSeason == null ->
                            "simkl-season-episodes-unverified"
                        seasonAwareAnime && prefix == "simkl" &&
                            target.simklAnime == null -> "simkl-anime-episode-map-unverified"
                        else -> null
                    }
                }
                statuses.forEach { (prefix, target) ->
                    trace.log("HISTORY_UI", "event=PROVIDER_RESULT provider=$prefix error=${target.error} " +
                        "writeBlocked=${target.writeBlocked} count=${target.total} selected=${selected == prefix}")
                }
                run { updateOptions(); render() }
                trace.log("HISTORY_UI", "event=RENDER providers=${statuses.keys} selected=$selected combo=${combo != null}")
                } catch (e: CancellationException) {
                    trace.log("HISTORY_LOAD", "event=CANCELLED")
                    throw e
                } catch (e: Exception) {
                    trace.log("HISTORY_LOAD", "event=EXCEPTION type=${e.javaClass.simpleName}")
                    throw e
                } finally {
                    trace.log("HISTORY_LOAD", "event=END valid=${valid(gen, sn)}")
                }
            }
        }

        private fun ensureUi() {
            if (isTv) {
                tvUi?.available(statuses.isNotEmpty())
                return
            }
            if (combo != null) return
            val names = root.findViewById<TextView>(R.id.result_sync_names) ?: return
            val parent = names.parent as? android.widget.LinearLayout ?: return
            val index = parent.indexOfChild(names)
            oldNames = names
            val activity = fragment.requireActivity()
            val dp = root.resources.displayMetrics.density

            val spinner = AppCompatSpinner(activity)
            val width = (208 * dp).toInt()
            spinner.dropDownWidth = width
            spinner.contentDescription = "Sync provider"
            val container = FrameLayout(activity).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    width, (48 * dp).toInt()
                ).apply { bottomMargin = (10 * dp).toInt() }
                addView(spinner, FrameLayout.LayoutParams(-1, -1))
            }
            parent.addView(container, index)
            names.visibility = View.GONE
            combo = spinner
            comboContainer = container
            current?.let { input ->
                input.filters = input.filters + nativeProgressFilter
            }
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (applying) return
                    val key = statuses.keys.toList().getOrNull(position) ?: return
                    if (key == selected) return
                    selected = key
                    preferred = key
                    render()
                }
            }
            plus?.setOnClickListener { adjust(1) }
            minus?.setOnClickListener { adjust(-1) }
            saveButton?.setOnClickListener { save() }
            checks?.setOnItemClickListener { _, _, pos, _ ->
                changeStatus(SyncWatchType.fromInternalId(pos - 1))
            }
            slider?.clearOnChangeListeners()
            slider?.addOnChangeListener { _, value, fromUser ->
                if (!fromUser || applying) return@addOnChangeListener
                val tracker = statuses[selected] ?: return@addOnChangeListener
                if (isWriteInFlight(tracker) || tracker.writeBlocked != null) {
                    return@addOnChangeListener
                }
                val draft = tracker.draft ?: return@addOnChangeListener
                draft.score = Score.from(value, 10)
                render()
            }
            current?.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (applying || current?.hasFocus() != true) return
                    val tracker = statuses[selected] ?: return
                    if (isWriteInFlight(tracker) || tracker.writeBlocked != null) {
                        return
                    }
                    val draft = tracker.draft ?: return
                    val entered = s?.toString()?.toIntOrNull() ?: return
                    val clamped = entered.coerceIn(0, tracker.total?.takeIf { it > 0 } ?: Int.MAX_VALUE)
                    draft.watched = clamped
                    reconcileManualProgress(tracker,draft)
                    root.post { if (active && selected == tracker.prefix) render() }
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        private var lastProviderOptions: List<String> = emptyList()

        private fun updateOptions() {
            if (!active || !fragment.isAdded) return
            if (isTv) {
                ensureUi()
                render()
                return
            }
            if (combo == null) ensureUi()
            val spinner = combo ?: return
            applying = true
            try {
                val names = statuses.keys.map { titles[it] ?: it }
                if (spinner.adapter == null || names != lastProviderOptions) {
                    val activity = fragment.requireActivity()
                    spinner.useElevateSettingsDropdown(activity, names)
                    lastProviderOptions = names
                }
                // Keep the label and spacing, but hide the dropdown arrow for a single provider.
                spinner.background?.mutate()?.alpha = if (statuses.size > 1) 255 else 0
                spinner.isEnabled = statuses.size > 1
                spinner.isClickable = statuses.size > 1
                spinner.isFocusable = statuses.size > 1
                val position = statuses.keys.indexOf(selected).coerceAtLeast(0)
                if (names.isNotEmpty() && spinner.selectedItemPosition != position)
                    spinner.setSelection(position, false)
            } finally { applying = false }
        }

        private fun changeStatus(status: SyncWatchType) {
            val tracker = statuses[selected] ?: return
            if (isWriteInFlight(tracker) || tracker.writeBlocked != null) {
                render()
                return
            }
            val edit = tracker.draft ?: return
            val completedEpisodes = ElevateWatchHistoryRules.verifiedCompletionEpisodes(
                tracker.prefix, tracker.total, tracker.totalSource)
            if (status == SyncWatchType.COMPLETED && tracker.simklAnime?.mappingIncomplete == true) {
                render()
                return
            }
            if (status == SyncWatchType.COMPLETED &&
                (tracker.prefix == "kitsu" || tracker.prefix == "anilist") &&
                completedEpisodes == null) {
                render()
                return
            }
            edit.status = status
            if (tracker.splitParts != null) edit.explicitStatus = true
            if ((tracker.prefix == "kitsu" || tracker.prefix == "anilist") &&
                status == SyncWatchType.NONE) {
                edit.watched = 0
                edit.score = null
            }
            val tv = tracker.simklSeason
            val anime = tracker.simklAnime
            if (anime != null && edit.status == SyncWatchType.COMPLETED)
                edit.watched = anime.mapped.size
            if (tv != null) {
                if (edit.status == SyncWatchType.COMPLETED)
                    edit.watched = tv.available.size
                else if (edit.status == SyncWatchType.NONE) edit.watched = 0
            } else if (tracker.prefix == "mal" &&
                edit.status == SyncWatchType.COMPLETED &&
                tracker.totalSource == "mal-lightweight") {
                tracker.total?.takeIf { it > 0 }?.let { edit.watched = it }
            } else if (edit.status == SyncWatchType.COMPLETED && completedEpisodes != null) {
                edit.watched = completedEpisodes
            }
            edit.explicitNone = edit.status == SyncWatchType.NONE
            render()
        }

        private fun adjustScore(delta: Int) {
            val tracker = statuses[selected] ?: return
            if (isWriteInFlight(tracker) || tracker.writeBlocked != null ||
                (tracker.simklAnime != null && !tracker.ratingLoaded)) return
            val draft = tracker.draft ?: return
            val score = ((draft.score?.toInt(10) ?: 0) + delta).coerceIn(0, 10)
            draft.score = Score.from(score.toFloat(), 10)
            render()
        }

        private fun reconcileManualProgress(tracker: Tracker, edit: Draft) {
            val total=tracker.total?.takeIf { it>0 }
            if(edit.status==SyncWatchType.COMPLETED &&
                (tracker.simklAnime?.mappingIncomplete==true || (total!=null && edit.watched<total))) {
                edit.status=SyncWatchType.WATCHING
                edit.explicitNone=false
                edit.explicitStatus=false
            }
        }

        private fun adjust(delta: Int) {
            val tracker = statuses[selected] ?: return
            if (isWriteInFlight(tracker) || tracker.writeBlocked != null) {
                return
            }
            val draft = tracker.draft ?: return
            val upper = tracker.total?.takeIf { it > 0 } ?: Int.MAX_VALUE
            draft.watched = (draft.watched.toLong() + delta).coerceIn(0L, upper.toLong()).toInt()
            reconcileManualProgress(tracker,draft)
            render()
        }

        private fun render() {
            if (!active) return
            val target = statuses[selected]
            if (isTv) {
                val data = target?.draft
                tvUi?.render(ElevateWatchHistoryTvUi.State(
                    season = season,
                    providers = statuses.keys.map { key -> key to (titles[key] ?: key) },
                    selected = selected,
                    status = data?.status,
                    watched = data?.watched,
                    maximum = target?.total,
                    score = data?.score?.toInt(10),
                    enabled = target != null && !target.loading && data != null &&
                        target.writeBlocked == null && !isWriteInFlight(target),
                    statusEnabled = target?.simklAnime?.statusEditable != false &&
                        (target?.simklSeason?.listStatus != null || target?.simklSeason == null),
                    scoreEnabled = target?.simklAnime == null || target?.ratingLoaded == true,
                    error = target?.error ?: target?.writeBlocked
                ))
                return
            }
            if (combo == null) return
            if (statuses.isEmpty()) restoreSyncPanel()
            else if (!panelOverride && syncModel?.userData?.value is Resource.Failure) {
                panelOverride = setSyncPanelLock("UNLOCKED")
            }
            if (target == null || target.loading || target.draft == null) {

                applying = true
                try {
                    holder?.visibility = View.VISIBLE
                    shimmer?.visibility = View.GONE
                    saveButton?.isEnabled = false
                    plus?.isEnabled = false
                    minus?.isEnabled = false
                    if (maximum?.text?.toString() != "/ ?") maximum?.text = "/ ?"
                    if (bar?.progress != 0) bar?.progress = 0
                    // Keep native progress text: clearing it triggers the core TextWatcher
                    // to publish the same userData and re-enter this render indefinitely.
                    if (checks?.checkedItemCount != 0) checks?.clearChoices()
                    if (scoreLabel?.text?.toString() != "?") scoreLabel?.text = "?"
                } finally { applying = false }

                return
            }
            val data = target.draft!!
            applying = true
            try {
                holder?.visibility = View.VISIBLE
                shimmer?.visibility = View.GONE
                (shimmer as? com.facebook.shimmer.ShimmerFrameLayout)?.stopShimmer()
                val max = target.total?.takeIf { it > 0 }
                val maxLabel = if (max == null) "/ ?" else "/ $max"
                if (maximum?.text?.toString() != maxLabel) maximum?.text = maxLabel
                val barMax = (max ?: maxOf(1, data.watched)).coerceAtMost(1000000) * 1000
                val barProgress = data.watched.coerceAtMost(1000000) * 1000
                if (bar?.max != barMax) bar?.max = barMax
                if (bar?.progress != barProgress) bar?.progress = barProgress
                val newText = data.watched.toString()
                if (current?.text?.toString() != newText) {
                    current?.setText(newText)
                    current?.setSelection(newText.length)
                }
                val checked = data.status.internalId + 1
                if (checks?.checkedItemPosition != checked)
                    checks?.setItemChecked(checked, true)

                checks?.isEnabled = !isWriteInFlight(target) && target.writeBlocked == null &&
                    (target.simklSeason == null || target.simklSeason?.listStatus != null) &&
                    (target.simklAnime == null || target.simklAnime?.statusEditable == true)
                slider?.isEnabled = !isWriteInFlight(target) && target.writeBlocked == null &&
                    (target.simklAnime == null || target.ratingLoaded)
                val valScore = data.score?.toFloat(10) ?: 0f
                val value = valScore.coerceIn(0f,10f).toInt().toFloat()
                if (slider?.value != value) slider?.value = value
                val scoreText = data.score?.toInt(10)?.toString()?.plus("/10") ?: "?"
                if (scoreLabel?.text?.toString() != scoreText) scoreLabel?.text = scoreText
                saveButton?.isEnabled = !isWriteInFlight(target) && target.writeBlocked == null
                current?.isEnabled = !isWriteInFlight(target) && target.writeBlocked == null
                plus?.isEnabled = !isWriteInFlight(target) && target.writeBlocked == null
                minus?.isEnabled = !isWriteInFlight(target) && target.writeBlocked == null
            } catch (e: Exception) {
            } finally { applying = false }
        }


        /** Reuse the existing count cache and coalesce concurrent title reads. */
        private suspend fun historyEpisodeCount(repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            id: String): Int? {
            val key = repo.idPrefix to id
            val (flight, owner) = synchronized(episodeCountCache) {
                episodeCountCache[key]?.takeIf { recent(it.first, 600_000L) }?.second?.let { return it }
                episodeCountFlights[key]?.let { it to false } ?:
                    (CompletableDeferred<Int?>().also { episodeCountFlights[key] = it } to true)
            }
            if (!owner) return flight.await()
            var count: Int? = null
            try {
                count = historyPartGate.withPermit {
                    when (repo.idPrefix) {
                        "kitsu" -> {
                            var episodes: Int? = null
                            for (host in ElevateAnimeIdResolver.kitsuHosts) {
                                try {
                                    val response = app.get("$host/anime/$id?fields[anime]=episodeCount", cacheTime = 0)
                                    if (response.code !in 200..299) {
                                        response.okhttpResponse.close()
                                        continue
                                    }
                                    episodes = JSONObject(response.text).optJSONObject("data")
                                        ?.optJSONObject("attributes")?.optInt("episodeCount")?.takeIf { it > 0 }
                                    if (episodes != null) break
                                } catch (e: CancellationException) { throw e }
                                  catch (_: Exception) {}
                            }
                            episodes
                        }
                        "mal" -> repo.authToken()?.accessToken?.let { token ->
                            val response = app.get("https://api.myanimelist.net/v2/anime/$id?fields=num_episodes",
                                headers = mapOf("Authorization" to "Bearer $token"), cacheTime = 0)
                            if (response.code in 200..299)
                                JSONObject(response.text).optInt("num_episodes").takeIf { it > 0 }
                            else { response.okhttpResponse.close(); null }
                        }
                        else -> null
                    }
                }
                count?.let { value -> synchronized(episodeCountCache) {
                    episodeCountCache[key] = android.os.SystemClock.elapsedRealtime() to value
                    if (episodeCountCache.size > 48) episodeCountCache.remove(episodeCountCache.keys.first())
                } }
                return count
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { return null }
            finally {
                synchronized(episodeCountCache) {
                    if (episodeCountFlights[key] === flight) episodeCountFlights.remove(key)
                }
                flight.complete(count)
            }
        }

        private fun splitDraft(parts: List<SplitPart>): Draft {
            val watched = parts.sumOf { it.draft.watched }
            val total = parts.sumOf { it.count }
            val same = parts.map { it.draft.status }.distinct().singleOrNull()
            val status = if (same == SyncWatchType.COMPLETED && watched != total) SyncWatchType.WATCHING
                else same ?: if (watched == total) SyncWatchType.COMPLETED
                    else if (watched > 0 || parts.any { it.draft.status == SyncWatchType.WATCHING })
                        SyncWatchType.WATCHING else SyncWatchType.NONE
            val score = parts.map { it.draft.score }.distinctBy { it?.toInt(10) }.singleOrNull()
            return Draft(status, watched, score)
        }

        /** Resolve only an uncovered boundary; local counts belong to this provider, not Kitsu or Simkl. */
        private suspend fun readSplitParts(repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            imdb: String, sn: Int, expected: Int, firstId: String, firstDraft: Draft?,
            firstTotal: Int?, firstOrigin: String, seed: ElevateAnimeIdResolver.Mapping?,
            tvdbSeed: ElevateAnimeIdResolver.Mapping?, hints: Map<Int, String>, foreignIds: Set<String>,
            simklSlots: suspend () -> List<AnimeSlot>?, onSplitEvidence: () -> Unit,
            trace: HistoryReadTrace): List<SplitPart>? {
            val prefix = repo.idPrefix
            fun fail(reason: String, boundary: Int, id: String? = null): List<SplitPart>? {
                trace.log("HISTORY_SPLIT", "event=REJECT provider=$prefix boundary=$boundary id=${historyPublicId(id)} " +
                    "expected=$expected reason=$reason")
                return null
            }
            fun sourceId(mapping: ElevateAnimeIdResolver.Mapping?) = when (prefix) {
                "mal" -> mapping?.mal
                "anilist" -> mapping?.anilist
                "kitsu" -> mapping?.kitsu
                else -> null
            }
            fun anchored(m: ElevateAnimeIdResolver.Mapping?, start: Int): Boolean =
                historyBoundary(m, imdb, sn, start, tvdbSeed)
            val parts = mutableListOf<SplitPart>()
            val seen = mutableSetOf<String>()
            val loaded = mutableMapOf<String, SplitPart>()
            suspend fun load(id: String, start: Int): SplitPart? {
                loaded[id]?.let { return it.copy(start = start) }
                val reuse = id == firstId && firstDraft != null
                val remote = if (reuse) null else historyPartGate.withPermit {
                    val result = nativeScope?.statusForElevate(repo, id) ?: repo.status(id)
                    trace.log("HISTORY_STATUS", "phase=PART provider=$prefix id=${historyPublicId(id)} start=$start " +
                        "success=${result.isSuccess} empty=${result.getOrNull() == null} " +
                        "exception=${result.exceptionOrNull()?.javaClass?.simpleName}")
                    result.getOrNull()
                }
                val draft = if (reuse) firstDraft!!.snapshot() else remote?.let {
                    Draft(it.status, it.watchedEpisodes ?: 0, it.score)
                } ?: return null
                val count = when (prefix) {
                    "mal" -> if (reuse && firstOrigin == "mal-lightweight") firstTotal
                        else historyEpisodeCount(repo, id)
                    "kitsu" -> if (reuse && firstOrigin == "kitsu-episodeCount") firstTotal
                        else historyEpisodeCount(repo, id)
                    else -> if (reuse) firstTotal else remote?.maxEpisodes
                }?.takeIf { it > 0 } ?: run {
                    trace.log("HISTORY_SPLIT", "event=PART_READ_REJECT provider=$prefix start=$start reason=INVALID_COUNT")
                    return null
                }
                if (draft.watched !in 0..count) {
                    trace.log("HISTORY_SPLIT", "event=PART_READ_REJECT provider=$prefix start=$start reason=WATCHED_COUNT_OUT_OF_RANGE")
                    return null
                }
                return SplitPart(id, start, count, draft).also { loaded[id] = it }
            }
            fun partConflict(part: SplitPart, coordinateVerified: Boolean): String? {
                val end = part.start.toLong() + part.count - 1
                return when {
                    part.id in seen -> "DUPLICATE_PART_ID"
                    part.count <= 0 || part.start <= 0 || end > expected -> "RANGE_OUTSIDE_SEASON"
                    hints.any { (ep, id) -> ep in part.start..end.toInt() && id != part.id } ->
                        "EPISODE_HINT_CONFLICT"
                    hints.any { (ep, id) -> id == part.id && ep !in part.start..end.toInt() } ->
                        "ID_HINT_OUTSIDE_PART"
                    part.id in foreignIds && !coordinateVerified -> "FOREIGN_ID_UNVERIFIED"
                    else -> null
                }
            }
            var start = 1
            while (start <= expected && parts.size < 24) {
                val cached = ElevateAnimeIdResolver.cachedVerifiedEpisode(imdb, sn, start)?.mapping
                var mapping = listOfNotNull(seed, cached).firstOrNull {
                    anchored(it, start) && sourceId(it) != null &&
                        (hints[start] == null || sourceId(it) == hints[start])
                }
                var part: SplitPart? = null
                var coordinateVerified = false
                // Page episode IDs are hints; foreign IDs require independent proof.
                val hint = hints[start]
                trace.log("HISTORY_SPLIT", "event=BOUNDARY provider=$prefix start=$start " +
                    "seed=${historyPublicId(sourceId(mapping))} hint=${historyPublicId(hint)}")
                if (mapping == null && hint != null) {
                    if (start > 1 && hint !in seen) onSplitEvidence()
                    val candidate = load(hint, start)
                    if (candidate != null && partConflict(candidate, false) == null &&
                        (start until start + candidate.count).all { hints[it] == hint }) part = candidate
                    else mapping = ElevateAnimeIdResolver.resolveTrackingSource(prefix, hint)
                        ?.takeIf { anchored(it, start) && sourceId(it) == hint }
                }
                // Only an unresolved boundary may await the matching public SIMKL
                // catalog. The first title and provider status reads run in parallel.
                if (part == null && mapping == null) {
                    val slots = simklSlots()
                    val hit = slots?.singleOrNull { it.tvdbEpisode == start && it.native == 1 }
                    if (slots != null && hit != null) {
                        val group = slots.filter { it.simkl == hit.simkl }.sortedBy { it.native }
                        val title = SimklCatalog.cachedHistoryTitle(hit.simkl)
                        val id = title?.ids?.get(prefix)
                        if (id != null && title != null && title.ids["imdb"] == imdb && title.ids["tvdb"] == seed?.tvdb &&
                            group.map { it.native } == (1..group.size).toList() &&
                            group.map { it.tvdbEpisode } == (start until start + group.size).toList() &&
                            group.all { it.tvdbSeason == sn } && (hint == null || hint == id)) {
                            val candidate = load(id, start)
                            // SIMKL can combine titles split by Kitsu/AniList; counts must agree.
                            if (candidate != null && candidate.count == group.size &&
                                partConflict(candidate, true) == null) {
                                if (start > 1) onSplitEvidence()
                                coordinateVerified = true
                                part = candidate
                            }
                        }
                    }
                }
                if (part == null) {
                    if (mapping == null) mapping = historyBoundaryLookup(imdb, sn, start, tvdbSeed)
                        ?.takeIf { anchored(it, start) }
                    if (mapping == null) {
                        val verified = ElevateAnimeIdResolver.verifiedEpisode(imdb, sn, start,
                            feature = "HISTORY_SPLIT", provided = seed, requiredIds = setOf(prefix))
                        // The local episode in VerifiedEpisode is Kitsu/SIMKL based.
                        // Never use it as this provider's own episode number.
                        mapping = verified?.mapping?.takeIf { anchored(it, start) }
                    }
                    var id = sourceId(mapping)
                    val kitsu = mapping?.kitsu
                    if (id == null && kitsu != null && prefix != "kitsu") {
                        val external = ElevateAnimeIdResolver.kitsuTrackingIds(kitsu)[prefix]
                        if (external != null) {
                            val own = ElevateAnimeIdResolver.resolveTrackingSource(prefix, external)
                            if (anchored(own, start) && sourceId(own) == external) {
                                mapping = own
                                id = external
                            }
                        }
                    }
                    if (id == null && prefix == "kitsu") {
                        val external = mapping?.mal?.let { "mal" to it }
                            ?: mapping?.anilist?.let { "anilist" to it }
                        if (external != null) {
                            val candidates = ElevateAnimeIdResolver.kitsuTrackingCandidates(external.first, external.second)
                            val matches = coroutineScope { candidates.take(24).map { candidate -> async {
                                ElevateAnimeIdResolver.resolveTrackingSource(prefix, candidate)
                                    ?.takeIf { anchored(it, start) && sourceId(it) == candidate }
                            } }.awaitAll().filterNotNull() }
                            if (matches.size > 1) return fail("AMBIGUOUS_KITSU_CROSSWALK", start)
                            matches.singleOrNull()?.let { mapping = it; id = sourceId(it) }
                        }
                    }
                    // SIMKL relations are candidate IDs only unless an exact shared season exists.
                    if (!anchored(mapping, start) || id == null) {
                        val parent = seed?.tvdb
                        val simkl = seed?.simkl
                        val cachedTitles = SimklCatalog.cachedHistoryTitles(simkl, parent, imdb)
                        val titles = if (cachedTitles.isNotEmpty()) cachedTitles else
                            SimklCatalog.detail(simkl)?.let { detail ->
                                (listOf(detail.title) + detail.relations).filter {
                                    it.ids["imdb"] == imdb && (parent == null || it.ids["tvdb"] == parent) &&
                                        it.type != "movie"
                                }
                            }.orEmpty()
                        val candidates = titles.mapNotNull { it.ids[prefix] }.distinct().filterNot { it in seen }
                        for (batch in candidates.take(24).chunked(5)) {
                            val matches = coroutineScope { batch.map { candidate -> async {
                                ElevateAnimeIdResolver.resolveTrackingSource(prefix, candidate)
                                    ?.takeIf { anchored(it, start) && sourceId(it) == candidate }
                            } }.awaitAll().filterNotNull() }
                            if (matches.size > 1) return fail("AMBIGUOUS_SIMKL_RELATIONS", start)
                            if (matches.size == 1) {
                                mapping = matches.single()
                                id = sourceId(mapping)
                                break
                            }
                        }
                    }
                    val localId = id ?: return fail("ID_MISSING", start)
                    val own = mapping?.takeIf { anchored(it, start) }
                        ?: return fail("COORDINATE_MISMATCH", start, localId)
                    if (start > 1 && localId !in seen) onSplitEvidence()
                    val candidate = load(localId, start) ?: return fail("STATUS_OR_COUNT_UNAVAILABLE", start, localId)
                    // A standalone, independently anchored title can override
                    // another display season's copied ID. Multi-range titles
                    // retain the foreign-ID guard and endpoint verification.
                    coordinateVerified = own.tvdbRanges.isEmpty() && own.tmdbRanges.isEmpty()
                    partConflict(candidate, coordinateVerified)?.let { return fail(it, start, localId) }
                    // Complex range records require endpoint confirmation rather than a blind jump.
                    if (candidate.count > 1 && (own.tvdbRanges.isNotEmpty() || own.tmdbRanges.isNotEmpty())) {
                        val end = start + candidate.count - 1
                        val last = historyBoundaryLookup(imdb, sn, end, tvdbSeed, boundaryOnly = false)
                        val lastId = sourceId(last) ?: last?.kitsu?.let {
                            ElevateAnimeIdResolver.kitsuTrackingIds(it)[prefix]
                        }
                        if (lastId != localId) return fail("ENDPOINT_MISMATCH", start, localId)
                    }
                    part = candidate
                }
                val verifiedPart = part ?: return fail("PART_UNAVAILABLE", start)
                // Every assignment above has already passed the appropriate
                // range/ID check. Don't reapply a hint-only veto to proven parts.
                if (coordinateVerified && verifiedPart.id in foreignIds) {
                    trace.log("HISTORY_SPLIT", "event=FOREIGN_HINT_IGNORED provider=$prefix " +
                        "id=${historyPublicId(verifiedPart.id)} start=$start count=${verifiedPart.count}")
                    if (start > 1) onSplitEvidence()
                }
                trace.log("HISTORY_SPLIT", "event=PART provider=$prefix id=${historyPublicId(verifiedPart.id)} " +
                    "start=$start count=${verifiedPart.count}")
                seen.add(verifiedPart.id)
                parts += verifiedPart
                start += verifiedPart.count
            }
            return if (start == expected + 1 && parts.isNotEmpty()) parts
                else fail("INCOMPLETE_COVERAGE", start)
        }

        /** Reuse the single-title write/readback logic and preserve untouched per-title fields. */
        private suspend fun saveSplitParts(tracker: Tracker, draft: Draft, before: Draft): Pair<Boolean, Boolean> {
            val parts = tracker.splitParts ?: return false to false
            val progress = ElevateWatchHistoryRules.splitProgress(parts.map { it.count },
                parts.map { it.draft.watched }, if (draft.explicitNone) 0 else draft.watched)
                ?: return false to false
            val explicitWatching = draft.explicitStatus && draft.status == SyncWatchType.WATCHING
            // Starting a season at zero episodes needs at most one current entry.
            val zeroStartIndex = if (explicitWatching && draft.watched == 0)
                parts.indexOfFirst { it.draft.status == SyncWatchType.WATCHING }.takeIf { it >= 0 } ?: 0
                else -1
            val desired = parts.mapIndexed { index, part ->
                val old = part.draft
                val watched = progress[index]
                val status = when {
                    draft.explicitNone -> SyncWatchType.NONE
                    explicitWatching -> when {
                        watched == part.count -> SyncWatchType.COMPLETED
                        watched > 0 || watched != old.watched || index == zeroStartIndex -> SyncWatchType.WATCHING
                        // Preserve untouched zero-progress entries, including NONE.
                        else -> old.status
                    }
                    draft.explicitStatus -> draft.status
                    watched != old.watched && watched == part.count -> SyncWatchType.COMPLETED
                    watched != old.watched && (old.status == SyncWatchType.COMPLETED ||
                        old.status == SyncWatchType.NONE && watched > 0) -> SyncWatchType.WATCHING
                    else -> old.status
                }
                part.copy(draft = Draft(status, watched,
                    if (draft.explicitNone) null
                    else if (draft.score != before.score && status != SyncWatchType.NONE) draft.score
                    else old.score,
                    draft.explicitNone))
            }
            if (!draft.explicitNone && draft.score != before.score &&
                desired.none { it.draft.status != SyncWatchType.NONE }) return false to false
            val account = tracker.repo.authUser()?.id ?: return false to false
            var all = true
            var accepted = false
            val actual = parts.toMutableList()
            // Writes are ordered per provider to avoid concurrent account/library mutations.
            for (i in parts.indices) {
                if (tracker.repo.authUser()?.id != account) {
                    tracker.writeBlocked = "split-account-changed"
                    return false to accepted
                }
                val old = parts[i]
                val next = desired[i]
                if (old.draft.status == next.draft.status && old.draft.watched == next.draft.watched &&
                    old.draft.score == next.draft.score) continue
                val local = tracker.copy(id = old.id, total = old.count, splitParts = null)
                val result = try {
                    if (tracker.prefix == "mal" && next.draft.explicitNone) {
                        val removed = malRemoveFromLibrary(tracker.repo, old.id)
                        Triple(removed, false, if (removed) Draft(SyncWatchType.NONE, 0, null) else null)
                    } else saveOne(local, next.draft, old.draft,
                        old.count.takeIf { next.draft.status == SyncWatchType.COMPLETED &&
                            (old.draft.status != next.draft.status || old.draft.watched != next.draft.watched) },
                        splitWrite = true)
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { Triple(false, false, null) }
                accepted = accepted || result.first || result.second
                if (result.first && (result.third?.watched ?: next.draft.watched) in 0..old.count) {
                    actual[i] = next.copy(draft = result.third ?: next.draft.copy(explicitNone = false))
                } else {
                    all = false
                    val read = try { tracker.repo.status(old.id).getOrNull() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                    if (read != null && (read.watchedEpisodes ?: 0) in 0..old.count) {
                        val state = Draft(read.status, read.watchedEpisodes ?: 0, read.score)
                        accepted = accepted || state != old.draft
                        actual[i] = old.copy(draft = state)
                    } else tracker.writeBlocked = "split-write-readback-unavailable"
                }
                tracker.splitParts = actual.toList()
            }
            return all to (!all && accepted)
        }

        private suspend fun malDirectVerify(
            tracker: Tracker, expected: com.lagradost.cloudstream3.syncproviders.SyncAPI.AbstractSyncStatus,
            compareStatus: Boolean, compareProgress: Boolean, compareScore: Boolean
        ): Boolean {
            val token=tracker.repo.authToken()?.accessToken
            val id=tracker.id.toIntOrNull()
            if(token==null || id==null)return false
            val response=try {
                app.get("https://api.myanimelist.net/v2/anime/$id?fields=my_list_status",
                    headers=mapOf("Authorization" to "Bearer $token",
                        "Cache-Control" to "no-cache, no-store"),cacheTime=0)
            }catch(e:CancellationException){throw e}
             catch(e:Exception){
                return false
             }
            if(response.code !in 200..299) { response.okhttpResponse.close(); return false }
            val body=runCatching { JSONObject(response.text) }.getOrNull()
            val actual=body?.optJSONObject("my_list_status") ?: return false
            val wantedStatus=when(expected.status){
                SyncWatchType.WATCHING -> "watching"
                SyncWatchType.COMPLETED -> "completed"
                SyncWatchType.ONHOLD -> "on_hold"
                SyncWatchType.DROPPED -> "dropped"
                SyncWatchType.PLANTOWATCH -> "plan_to_watch"
                else -> null
            }
            val statusOk=!compareStatus || (wantedStatus!=null &&
                actual.optString("status")==wantedStatus)
            val progressOk=!compareProgress ||
                actual.optInt("num_episodes_watched",-1)==(expected.watchedEpisodes ?: 0)
            val scoreOk=!compareScore ||
                actual.optInt("score",-1)==(expected.score?.toInt(10) ?: 0)
            val valid=statusOk && progressOk && scoreOk
            return valid
        }

        private suspend fun saveOne(tracker: Tracker, draft: Draft, before: Draft,
            completedEpisodes: Int?, splitWrite: Boolean = false): Triple<Boolean, Boolean, Draft?> {
            val prefix = tracker.prefix
            val id = tracker.id
            var writeAcceptedButUnconfirmed = false
            var actual: Draft? = null
            val success = run {
                val fresh = tracker.repo.status(id)
                val remote = fresh.getOrNull()
                if (remote == null || (splitWrite && !draft.explicitNone &&
                    remote.status == SyncWatchType.NONE && draft.status == before.status &&
                    draft.watched == before.watched && draft.score != before.score)) {
                    false
                } else {
                    if (draft.status != before.status) remote.status = draft.status
                    if (draft.watched != before.watched) remote.watchedEpisodes = draft.watched
                    if (draft.score != before.score) remote.score = draft.score
                    if (remote.status == SyncWatchType.NONE && (remote.watchedEpisodes ?: 0) > 0
                        && !draft.explicitNone) remote.status = SyncWatchType.WATCHING
                    if (remote.status != SyncWatchType.NONE && remote.watchedEpisodes == null)
                        remote.watchedEpisodes = 0
                    val issued = tracker.repo.updateStatus(id, remote)
                    val verifyCompletion = completedEpisodes != null &&
                        draft.status == SyncWatchType.COMPLETED
                    val verifyRemoval = (prefix == "kitsu" || prefix == "anilist") &&
                        draft.status == SyncWatchType.NONE && draft.explicitNone
                    var verified = false
                    val maxAttempts=if(prefix=="mal")7 else 5
                    for (attempt in 1..maxAttempts) {
                        if (attempt > 1) kotlinx.coroutines.delay(
                            when(attempt) {
                                2->350L;3->900L;4->1800L;5->3000L
                                6->4000L;else->5000L
                            })
                        if (prefix == "mal") {
                            verified = malDirectVerify(tracker, remote,
                                    draft.status != before.status || verifyCompletion,
                                    draft.watched != before.watched || verifyCompletion,
                                    draft.score != before.score)
                            if (verified) break
                            continue
                        }
                        val read = tracker.repo.status(id)
                        val got = read.getOrNull()
                        verified = got != null && (if (verifyRemoval) {
                            ElevateWatchHistoryRules.removedLibraryEntryMatches(
                                got.status == SyncWatchType.NONE, got.watchedEpisodes)
                        } else {
                            (draft.status == before.status || got.status == remote.status) &&
                                (draft.watched == before.watched ||
                                    (got.watchedEpisodes ?: 0) == (remote.watchedEpisodes ?: 0)) &&
                                (draft.score == before.score || got.score == remote.score) &&
                                (!verifyCompletion || ElevateWatchHistoryRules.completedReadbackMatches(
                                    completedEpisodes, got.status == SyncWatchType.COMPLETED,
                                    got.watchedEpisodes))
                        })
                        if (verified) {
                            if (got != null) actual = Draft(got.status, got.watchedEpisodes ?: 0, got.score)
                            break
                        }
                    }
                    if(!verified && prefix=="mal" && issued.getOrNull()==true)
                        writeAcceptedButUnconfirmed=true
                    if (!verified && prefix == "kitsu" && remote.status != SyncWatchType.NONE) {
                        val fallback = kitsuApiFallback(id, remote, tracker.repo)
                        if (fallback) {
                            val after = tracker.repo.status(id).getOrNull()
                            verified = after != null &&
                                (draft.status == before.status || after.status == remote.status) &&
                                (draft.watched == before.watched ||
                                    (after.watchedEpisodes ?: 0) == (remote.watchedEpisodes ?: 0)) &&
                                (draft.score == before.score || after.score == remote.score) &&
                                (!verifyCompletion || ElevateWatchHistoryRules.completedReadbackMatches(
                                    completedEpisodes, after.status == SyncWatchType.COMPLETED,
                                    after.watchedEpisodes))
                            if (verified && after != null)
                                actual = Draft(after.status, after.watchedEpisodes ?: 0, after.score)
                        }
                    }
                    if (verified && verifyRemoval) actual = Draft(SyncWatchType.NONE, 0, null)
                    else if (verified && actual == null)
                        actual = Draft(remote.status, remote.watchedEpisodes ?: 0, remote.score)
                    verified
                }
            }
            return Triple(success, writeAcceptedButUnconfirmed, actual)
        }

        private fun save() {
            if (!active) return
            val tracker = statuses[selected] ?: return
            val draft = tracker.draft?.snapshot() ?: return
            val initial = tracker.baseline ?: return
            val gen = generation
            val sn = season ?: return
            val prefix = tracker.prefix
            val id = tracker.id
            val before = initial.snapshot()
            if (draft.status==SyncWatchType.COMPLETED && tracker.simklAnime?.mappingIncomplete==true) return
            if (tracker.writeBlocked != null || isWriteInFlight(tracker)) {
                return
            }
            val completedEpisodes = ElevateWatchHistoryRules.verifiedCompletionEpisodes(
                prefix, tracker.total, tracker.totalSource)
            if ((prefix == "kitsu" || prefix == "anilist") &&
                draft.status == SyncWatchType.NONE && draft.explicitNone) {
                draft.watched = 0
                draft.score = null
                tracker.draft?.let { it.watched = 0; it.score = null }
            }
            if ((prefix == "kitsu" || prefix == "anilist") &&
                draft.status == SyncWatchType.COMPLETED) {
                if (completedEpisodes == null) {
                    if (before.status != SyncWatchType.COMPLETED) return
                } else {
                    draft.watched = completedEpisodes
                    tracker.draft?.watched = completedEpisodes
                }
            }
            if (prefix == "mal" && draft.status == SyncWatchType.COMPLETED &&
                before.status != SyncWatchType.COMPLETED) {

                val total = tracker.total?.takeIf {
                    it > 0 && tracker.totalSource == "mal-lightweight"
                }
                if (total == null) {
                    return
                }
                draft.watched = total
                tracker.draft?.watched = total
            }
            if (draft.status == SyncWatchType.NONE && draft.watched > 0 && !draft.explicitNone) {
                draft.status = SyncWatchType.WATCHING
                tracker.draft?.status = SyncWatchType.WATCHING
            }
            val updated = draft != before
            if (!updated) { return }
            if (tracker.splitParts == null && draft.status == SyncWatchType.NONE && draft.explicitNone &&
                before.status == SyncWatchType.NONE && before.watched == 0 &&
                before.score == null) return
            if (tracker.splitParts == null && draft.status == SyncWatchType.NONE && !draft.explicitNone &&
                (draft.score != before.score || draft.watched != before.watched)) {
                return
            }
            if (draft.watched < 0 || tracker.total?.let { it > 0 && draft.watched > it } == true) {
                return
            }
            if (tracker.simklAnime != null && !tracker.ratingLoaded &&
                draft.score != before.score) return
            val animeProgressDemotion=tracker.simklAnime?.statusEditable==false &&
                before.status==SyncWatchType.COMPLETED &&
                draft.status==SyncWatchType.WATCHING && draft.watched<before.watched
            if (tracker.simklAnime != null && draft.status != before.status &&
                !animeProgressDemotion &&
                !(before.status == SyncWatchType.NONE &&
                  draft.status == SyncWatchType.WATCHING && draft.watched > 0) &&
                (tracker.simklAnime?.statusEditable != true ||
                 (draft.status != SyncWatchType.NONE &&
                  simklWatchlistDestination(draft.status)==null))) {
                return
            }
            val operationKeys = writeKeys(tracker)
            val locked = synchronized(pendingWrites) {
                if (operationKeys.any { it in pendingWrites }) false
                else { pendingWrites.addAll(operationKeys); true }
            }
            if (!locked) return
            val released = java.util.concurrent.atomic.AtomicBoolean(false)
            fun releaseWrites() {
                if (released.compareAndSet(false, true)) synchronized(pendingWrites) {
                    pendingWrites.removeAll(operationKeys)
                }
            }
            nativeScope?.invalidate(prefix)
            if (prefix == "simkl") clearScoreRead()
            var writeAcceptedButUnconfirmed=false
            tracker.saving = true
            render()

            val task = saveScope.launch(start = CoroutineStart.LAZY) {
                val result = try { withContext(Dispatchers.IO) {
                    if (tracker.splitParts != null) {
                        val saved = saveSplitParts(tracker, draft, before)
                        writeAcceptedButUnconfirmed = saved.second
                        saved.first
                    } else if(prefix=="mal" && draft.status==SyncWatchType.NONE &&
                        draft.explicitNone) {
                        malRemoveFromLibrary(tracker.repo,id)
                    } else if (tracker.simklSeason != null) {
                        val changed=draft.status!=before.status || draft.watched!=before.watched ||
                            (draft.status==SyncWatchType.NONE && draft.explicitNone)
                        val ratingChanged=draft.score!=before.score &&
                            !(draft.status==SyncWatchType.NONE && draft.explicitNone)
                        (!changed || simklSeasonSave(tracker,draft.copy(score=before.score),before,sn)) &&
                            (!ratingChanged || simklSaveScores(tracker.repo,
                                listOf(tracker.simklSeason!!.ids),draft.score,false))
                    } else if (tracker.simklAnime != null) {
                        val changed=draft.status!=before.status || draft.watched!=before.watched ||
                            (draft.status==SyncWatchType.NONE && draft.explicitNone)
                        val ratingChanged=draft.score!=before.score &&
                            !(draft.status==SyncWatchType.NONE && draft.explicitNone)
                        (!changed || simklAnimeSave(tracker,draft.copy(score=before.score),before)) &&
                            (!ratingChanged || simklSaveScores(tracker.repo,
                                tracker.simklAnime!!.sourceIds.map { source ->
                                    JSONObject().put("simkl",source)
                                },draft.score,true))
                    } else {
                        val saved = saveOne(tracker, draft, before, completedEpisodes)
                        writeAcceptedButUnconfirmed = saved.second
                        saved.first
                    }
                } } catch(e:CancellationException) {
                    false
                } catch(e:Exception) {
                    false
                }
                if(result || writeAcceptedButUnconfirmed) {
                    try {
                        withContext(Dispatchers.IO) { refreshAfterVerifiedWrite(tracker,prefix) }
                    } catch(e:CancellationException) {
                    } catch(e:Exception) {
                    }
                }
                releaseWrites()
                if (valid(gen, sn) && statuses[prefix] === tracker) {
                    tracker.saving = false
                    if (result) {
                        tracker.error = null
                        val anime = tracker.simklAnime
                        if (tracker.splitParts != null) {
                            tracker.baseline = splitDraft(tracker.splitParts!!)
                            tracker.draft = tracker.baseline?.snapshot()
                        } else if (anime != null) {
                            val count=anime.watched.size
                            val actual=animeSeasonDisplayStatus(anime)
                            val savedScore=if(draft.status==SyncWatchType.NONE && draft.explicitNone)
                                null else draft.score
                            tracker.baseline=Draft(actual,count,savedScore)
                            tracker.draft?.let { current ->
                                if(current == draft) {
                                    current.status=actual
                                    current.watched=count
                                    current.score=savedScore
                                    current.explicitNone=false
                                }
                            }
                        } else if (tracker.simklSeason != null) {
                            val actual = tracker.simklSeason!!
                            tracker.baseline = Draft(simklSeasonStatus(actual),
                                actual.watched.size,
                                if(draft.status==SyncWatchType.NONE && draft.explicitNone)
                                    null else draft.score)
                            tracker.draft = tracker.baseline?.snapshot()
                        } else if(prefix in ElevateWatchHistoryRules.animePrefixes &&
                            draft.status==SyncWatchType.NONE && draft.explicitNone) {
                            tracker.baseline=Draft(SyncWatchType.NONE,0,null)
                            tracker.draft=tracker.baseline?.snapshot()
                        } else {
                            tracker.baseline = draft.snapshot()
                            tracker.draft?.let { if (it == draft) it.explicitNone = false }
                        }
                    } else {
                        tracker.splitParts?.let { parts ->
                            tracker.baseline = splitDraft(parts)
                            tracker.draft = tracker.baseline?.snapshot()
                        }
                        tracker.error = if (tracker.splitParts != null) {
                            if (writeAcceptedButUnconfirmed) "split-save-partial" else "split-save-or-readback-failed"
                        } else if(writeAcceptedButUnconfirmed)
                            "server-write-readback-pending" else "save-or-readback-failed"
                    }
                    render()
                }
                nativeScope?.invalidate(prefix)
                if (prefix == "simkl") clearScoreRead()
                if(result || writeAcceptedButUnconfirmed) {
                    // Refresh only the changed provider. A retained library may
                    // be displaying another service; its data is unrelated to this write.
                    fragment.activity?.let { activity ->
                        val library = ViewModelProvider(activity)[LibraryViewModel::class.java]
                        if (library.currentSyncApi?.idPrefix == prefix && library.pages.value != null)
                            library.reloadPages(false)
                    }
                    val model=syncModel
                    if(active && model!=null) {
                        model.updateSynced()
                    }
                }
            }
            writeJobs.add(task)
            task.invokeOnCompletion {
                releaseWrites()
                writeJobs.remove(task)
            }
            task.start()
        }

        private suspend fun malRemoveFromLibrary(
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo,
            id: String
        ): Boolean {
            val animeId=id.toIntOrNull()?.takeIf { it>0 } ?: return false
            val token=repo.authToken()?.accessToken ?: return false
            val headers=mapOf("Authorization" to "Bearer $token")
            val url="https://api.myanimelist.net/v2/anime/$animeId/my_list_status"
            val deleted=try {
                app.delete(url,headers=headers)
            }catch(e: CancellationException){throw e}
             catch(e: Exception){
                  return false}
            val deleteStatus = deleted.code
            deleted.okhttpResponse.close()
            if(deleteStatus !in 200..299 && deleteStatus != 404)return false
            repeat(3){ attempt ->
                if(attempt>0)kotlinx.coroutines.delay(if(attempt==1)350L else 900L)
                val response=try {
                    app.get("https://api.myanimelist.net/v2/anime/$animeId",
                        headers=headers + ("Cache-Control" to "no-cache, no-store"),
                        params=mapOf("fields" to "my_list_status"),
                        cacheTime=0)
                }catch(e: CancellationException){throw e}
                 catch(e: Exception){
                  return@repeat}
                if(response.code in 200..299) {
                    val data=runCatching { JSONObject(response.text) }.getOrNull()
                    if(data!=null && (data.isNull("my_list_status") ||
                        !data.has("my_list_status")))return true
                } else response.okhttpResponse.close()
            }
            return false
        }

        private suspend fun kitsuApiFallback(
            id: String, expected: SyncAPI.AbstractSyncStatus,
            repo: com.lagradost.cloudstream3.syncproviders.SyncRepo
        ): Boolean {
            val status = when (expected.status) {
                SyncWatchType.WATCHING, SyncWatchType.REWATCHING -> "current"
                SyncWatchType.COMPLETED -> "completed"
                SyncWatchType.PLANTOWATCH -> "planned"
                SyncWatchType.ONHOLD -> "on_hold"
                SyncWatchType.DROPPED -> "dropped"
                else -> return false
            }
            val user = repo.authData() ?: return false
            val headers = mapOf("Authorization" to "Bearer ${user.token.accessToken}",
                "content-type" to "application/vnd.api+json")
            val payload = JSONObject().put("status", status)
                .put("progress", expected.watchedEpisodes ?: 0)
            expected.score?.let { payload.put("ratingTwenty", it.toInt(20)) }
            for (host in ElevateAnimeIdResolver.kitsuHosts) {
                try {
                    val find = app.get(
                        "$host/library-entries?filter[userId]=${user.user.id}&filter[animeId]=$id",
                        headers = headers, cacheTime = 0)
                    val entry = if (find.code in 200..299)
                        JSONObject(find.text).optJSONArray("data")?.optJSONObject(0)
                            ?.optString("id")?.takeIf { it.isNotBlank() } else null
                    if (find.code !in 200..299) {
                        find.okhttpResponse.close()
                        continue
                    }
                    val data = JSONObject().put("type","libraryEntries").put("attributes",payload)
                    if (entry != null) data.put("id",entry)
                    else data.put("relationships", JSONObject()
                        .put("anime", JSONObject().put("data",
                            JSONObject().put("type","anime").put("id",id)))
                        .put("user", JSONObject().put("data",
                            JSONObject().put("type","users").put("id",user.user.id.toString()))))
                    val body = JSONObject().put("data",data).toString().toRequestBody()
                    val response = if (entry == null)
                        app.post("$host/library-entries", headers=headers, requestBody=body)
                    else app.patch("$host/library-entries/$entry", headers=headers, requestBody=body)

                    val writeStatus = response.code
                    response.okhttpResponse.close()
                    if (writeStatus in 200..299) return true
                } catch(e: CancellationException) { throw e }
                catch(e: Exception) {
                }
            }
            return false
        }

        private fun teardownUi() {
            if (isTv) {
                tvUi?.available(false)
                return
            }
            restoreSyncPanel()
            val spinner = combo ?: return
            current?.let { input ->
                input.filters = input.filters.filterNot { it === nativeProgressFilter }.toTypedArray()
            }
            (comboContainer?.parent as? android.view.ViewGroup)?.removeView(comboContainer)
            comboContainer = null
            combo = null
            lastProviderOptions = emptyList()
            oldNames?.visibility = View.VISIBLE
            oldNames = null
            syncModel?.let { model ->
                saveButton?.setOnClickListener { model.publishUserData() }
                plus?.setOnClickListener { model.setEpisodesDelta(1) }
                minus?.setOnClickListener { model.setEpisodesDelta(-1) }
                checks?.setOnItemClickListener { _, _, index, _ ->
                    model.setStatus(index - 1)
                }
                slider?.clearOnChangeListeners()
                slider?.addOnChangeListener { view, value, fromUser ->
                    if (fromUser) model.setScore(Score.from(value, view.valueTo.toInt()))
                }
            }
        }

        fun stop() {
            if (!active) return
            active = false
            clearScoreRead()
            generation++
            fetchJob?.cancel()
            scope.cancel()
            observers.forEach { it() }
            observers.clear()
            teardownUi()
            tvUi?.release()
            syncModel = null
        }
    }

}
