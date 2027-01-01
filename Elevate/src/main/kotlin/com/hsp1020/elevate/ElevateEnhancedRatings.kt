package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.res.Resources
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.MetricAffectingSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Observer
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.player.DownloadedPlayerActivity
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.utils.AppContextUtils.html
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONObject
import java.util.Locale
import kotlin.math.round
import kotlin.math.roundToInt

/** Shared source colors for title and episode scores, preserving the host font family. */
internal object ElevateRatingStyle {
    fun sizeIcon(drawable: android.graphics.drawable.Drawable, height: Int) {
        val width = (height.toFloat() * drawable.intrinsicWidth.coerceAtLeast(1) /
            drawable.intrinsicHeight.coerceAtLeast(1)).roundToInt().coerceIn(height / 2, height * 3)
        drawable.setBounds(0, 0, width, height)
    }

    private fun color(asset: String?): Int? = when (asset) {
        "rating_imdb" -> 0xFFF5C518.toInt()
        "rating_tmdb" -> 0xFF01B4E4.toInt()
        "rating_trakt" -> 0xFFED1C24.toInt()
        "rating_letterboxd" -> 0xFF00E054.toInt()
        "rating_mal" -> 0xFF2E51A2.toInt()
        "rating_rotten_tomatoes", "rating_rotten_tomatoes_rotten",
        "rating_audience_score", "rating_audience_stale" -> 0xFFFA320A.toInt()
        "rating_metacritic" -> 0xFFFFCC33.toInt()
        "rating_roger_ebert" -> 0xFFC0A574.toInt()
        else -> null
    }

    private class SemiBoldSpan : MetricAffectingSpan() {
        private fun apply(paint: TextPaint) {
            val family = paint.typeface ?: Typeface.DEFAULT
            paint.typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                Typeface.create(family, 600, family.isItalic)
            else Typeface.create(family, family.style or Typeface.BOLD)
        }
        override fun updateDrawState(tp: TextPaint) = apply(tp)
        override fun updateMeasureState(textPaint: TextPaint) = apply(textPaint)
    }

    fun apply(text: SpannableStringBuilder, asset: String?, start: Int, end: Int,
        episode: Boolean = false) {
        val color = color(asset) ?: return
        text.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val weight = if (episode) SemiBoldSpan() else StyleSpan(Typeface.BOLD)
        text.setSpan(weight, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

/** Title and episode ratings on native screens, independent of any metadata provider plugin. */
internal class ElevateEnhancedRatings(
    private val application: Application,
    private val artwork: Resources?
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(5)
    private var host: FragmentActivity? = null
    private val playerHosts = mutableSetOf<DownloadedPlayerActivity>()
    private var previewModel: ResultViewModel2? = null
    private var previewObserver: Observer<Resource<ResultData>?>? = null
    private val bindings = mutableMapOf<Fragment, Binding>()
    private val episodeBindings = mutableMapOf<Fragment, EpisodeBinding>()
    private val prefs = application.getSharedPreferences(ElevateFeaturePrefs.FILE, android.content.Context.MODE_PRIVATE)

    // Only the paired, completed result is shared. Never start a second ratings
    // request from playback. The renderer matches each bound item by stream data.
    private data class PlayerScores(val url: String, val api: String,
        val imdb: Map<String, Double?>, val tmdb: Map<String, Double>, val aliases: Map<String, String>)
    private var lastScores: PlayerScores? = null
    private val players = mutableMapOf<GeneratorPlayer, PlayerBinding>()

    private inner class PlayerBinding(player: GeneratorPlayer) {
        private val model = ViewModelProvider(player)[PlayerGeneratorViewModel::class.java]
        private val owner = player.viewLifecycleOwner.isolatedElevateOwner()
        private val renderer = ElevateEpisodeRatings(player, artwork, com.lagradost.cloudstream3.R.id.player_episode_list)

        fun start() {
            model.loadingLinks.observe(owner) { update() }
            if (model.loadingLinks.value == null) update()
        }

        fun update() {
            val response = model.state.generatorState?.response
            val scores = lastScores?.takeIf { response != null && it.url == response.url && it.api == response.apiName }
            ElevateAnimeTrace.emit("EPISODE_RATINGS", "PLAYER_BIND") {
                "ctx=${response?.url?.hashCode()} response=${response != null} shared=${lastScores != null} matched=${scores != null}"
            }
            if (scores == null) renderer.clear() else renderer.show(scores.imdb, scores.tmdb, scores.aliases)
        }

        fun stop() {
            model.loadingLinks.removeObservers(owner)
            renderer.clear()
        }
    }

    private inner class EpisodeBinding(val fragment: Fragment, val root: View) {
        private val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        private val presentation = ElevateEpisodeRatings(fragment, artwork)
        private val owner = fragment.viewLifecycleOwner.isolatedElevateOwner()
        private var job: Job? = null
        private var currentResponse: LoadResponse? = null
        private var currentPublished: ElevateEpisodeMapping.Published? = null
        private var currentRefs = emptySet<Triple<String, Int?, Int>>()
        private var generation = 0
        private var lastGate: String? = null
        private fun traceGate(reason: String) {
            if (lastGate == reason) return
            lastGate = reason
            android.util.Log.i("ElevateAnimeTrace", "feature=EPISODE_RATINGS stage=WAIT reason=$reason")
        }
        private val refresh = Runnable { update() }
        private val pageObserver = Observer<Resource<ResultData>?> {
            schedule()
        }
        private val episodeObserver = Observer<Resource<List<ResultEpisode>>?> {
            schedule()
        }

        fun schedule() {
            main.removeCallbacks(refresh)
            main.post(refresh)
        }
        fun start() {
            model.page.observe(owner, pageObserver)
            model.episodes.observe(owner, episodeObserver)
            android.util.Log.i("ElevateAnimeTrace", "feature=EPISODE_RATINGS stage=OBSERVERS_ATTACHED fragment=${fragment.javaClass.simpleName} lifecycle=${owner.lifecycle.currentState}")
            schedule()
        }

        private fun reset() {
            generation++
            job?.cancel()
            job = null
            currentResponse = null
            currentPublished = null
            currentRefs = emptySet()
            presentation.clear()
        }

        private fun update() {
            if (fragment.view !== root || !fragment.isAdded ||
                !prefs.getBoolean(ElevateFeature.ENHANCED_RATINGS.name, false)) {
                traceGate(if (!prefs.getBoolean(ElevateFeature.ENHANCED_RATINGS.name, false)) "FEATURE_OFF" else "STALE_VIEW")
                reset(); return
            }
            val page = (model.page.value as? Resource.Success<ResultData>)?.value
            if (page == null) { traceGate("PAGE_NOT_READY"); reset(); return }
            val rawResponse = runCatching { responseField?.get(model) as? LoadResponse }
                .getOrNull()
            val response = rawResponse
                ?.takeIf { it.url == page.url && it.type !in setOf(TvType.Movie, TvType.AnimeMovie) }
            if (response == null) {
                traceGate("RESPONSE_UNAVAILABLE ctx=${page.url.hashCode()} present=${rawResponse != null} match=${rawResponse?.url == page.url} type=${rawResponse?.type}")
                reset(); return
            }
            val visible = (model.episodes.value as? Resource.Success<List<ResultEpisode>>)?.value
                ?: run { traceGate("EPISODES_NOT_READY ctx=${page.url.hashCode()}"); return }
            if (visible.isEmpty()) { traceGate("EPISODES_EMPTY ctx=${page.url.hashCode()}"); reset(); return }
            val all = ElevateEpisodeMapping.hostEpisodes(model, visible)
            val published = ElevateEpisodeMapping.published(model, response, all)
            val keys = all.mapTo(HashSet()) { Triple(it.data, it.seasonIndex, it.episode) }
            if (currentResponse === response && currentPublished === published && currentRefs == keys) {
                return
            }
            reset()
            currentResponse = response
            currentPublished = published
            currentRefs = keys
            val requested = generation
            val locale = tmdbAppLocale(root.context)
            val syncData = page.syncData.toMap()
            val trace = "feature=EPISODE_RATINGS ctx=${page.url.hashCode()} gen=$requested"
            lastGate = null
            android.util.Log.i("ElevateAnimeTrace", "stage=START $trace input=${if (published == null) "NATIVE" else "SWAP_PUBLISHED"} swapPolicy=${syncData["metadata_swap_allowed"]?.toBooleanStrictOrNull()} type=${response.type} all=${all.size}")
            job = io.launch {
                val resolved = try {
                    val input = published?.input ?: ElevateEpisodeMapping.nativeInput(
                        response, syncData, all, locale)
                    val previous = published?.resolution
                    val refs = published?.references
                    val missing = refs?.any { ref ->
                        ref.season >= 0 && ref.number > 0 &&
                            (ref.season to ref.number) !in previous?.matches.orEmpty()
                    } ?: true
                    val resolution = if (previous != null && !missing) previous else try {
                        ElevateEpisodeMapping.resolve(input, includeOmitted = true,
                            includeText = false, previous = previous)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        android.util.Log.i("ElevateAnimeTrace", "stage=MAPPING_FAILED $trace exception=${e.javaClass.simpleName} reusePrevious=${previous != null}")
                        previous ?: throw e
                    }
                    val references = refs ?: resolution.references(all)
                    resolution to references
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    android.util.Log.i("ElevateAnimeTrace", "stage=ABORT $trace reason=MAPPING_FAILED exception=${e.javaClass.simpleName}")
                    return@launch
                }
                val (resolution, references) = resolved
                val sourceStatuses = ElevateEpisodeMapping.sourceEpisodeStatuses(syncData)
                val nativeDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                val sourceDates = all.associate { ep ->
                    ep.data to ep.airDate?.let { nativeDate.format(java.util.Date(it)) }
                }
                val inputs = references.mapNotNull { ref ->
                    if (ref.season <= 0 || ref.number <= 0 || ref.season == resolution.specialSeason)
                        return@mapNotNull null
                    val match = resolution.matches[ref.season to ref.number]
                    ElevateEpisodeRatings.Input(ref.data, ref.season, ref.number, match?.target, match?.date,
                        sourceStatuses[ref.season to ref.number]?.date ?: sourceDates[ref.data],
                        exactEpisodeImdbId = match?.exactEpisodeImdbId)
                }
                val tmdbScores = references.mapNotNull { ref ->
                    val score = resolution.matches[ref.season to ref.number]?.score
                        ?.takeIf { it.isFinite() && it > 0 && it <= 10 }
                    score?.let { ref.data to it }
                }.toMap()
                fun stillCurrent() = requested == generation && episodeBindings[fragment] === this@EpisodeBinding &&
                    fragment.isAdded && fragment.view === root &&
                    (model.page.value as? Resource.Success<ResultData>)?.value?.url == response.url &&
                    runCatching { responseField?.get(model) === response }.getOrDefault(false) &&
                    prefs.getBoolean(ElevateFeature.ENHANCED_RATINGS.name, false)
                android.util.Log.i("ElevateAnimeTrace", "stage=INPUT $trace anime=${resolution.anime} imdb=${ElevateAnimeTrace.id(resolution.ids.imdb ?: resolution.resolvedImdb)} references=${references.size} inputs=${inputs.size} verifiedTargets=${inputs.count { it.target != null }} tmdbScores=${tmdbScores.size}")
                // Publish both completed provider results together, including empty/failed results.
                val scores = if (inputs.isEmpty()) emptyMap() else try {
                    val exactScope = resolution.sourceVerifiedAnimeSeasons
                    val groups = if (exactScope.isEmpty()) mapOf(resolution.anime to inputs)
                        else inputs.groupBy { it.season in exactScope }
                    buildMap<String, Double?> {
                        for ((anime, group) in groups) putAll(ElevateEpisodeRatings.fetch(group,
                            resolution.ids.copy(imdb = resolution.ids.imdb ?: resolution.resolvedImdb),
                            resolution.localTitle, resolution.mappings, anime, resolution.sourceExactSeasons,
                            syncData["metadata_kitsu_imdb_episodes"]))
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    android.util.Log.i("ElevateAnimeTrace", "stage=FETCH_FAILED $trace exception=${e.javaClass.simpleName}")
                    emptyMap()
                }
                withContext(Dispatchers.Main.immediate) {
                    val current = stillCurrent()
                    android.util.Log.i("ElevateAnimeTrace", "stage=PUBLISH $trace current=$current imdbScores=${scores.values.count { it != null }} tmdbScores=${tmdbScores.size}")
                    if (current) {
                        presentation.show(scores, tmdbScores)
                        lastScores = PlayerScores(response.url, response.apiName, scores, tmdbScores,
                            published?.originalToRebuilt.orEmpty())
                        players.values.forEach { it.update() }
                    }
                }
            }
        }

        fun stop() {
            main.removeCallbacks(refresh)
            model.page.removeObserver(pageObserver)
            model.episodes.removeObserver(episodeObserver)
            reset()
        }
    }

    private fun clearEpisodeRatings() {
        episodeBindings.values.toList().forEach { it.stop() }
        episodeBindings.clear()
    }

    private fun releasePlayers(activity: Activity) {
        players.keys.filter { it.activity === activity || it.activity == null }
            .forEach { players.remove(it)?.stop() }
    }
    private var homeBinding: HomeBinding? = null
    private data class Key(val provider: String, val id: String, val movie: Boolean,
        val exactWorkImdb: String? = null)
    private data class Cached(val until: Long, val values: List<String>)
    private val cache = object : LinkedHashMap<Key, Cached>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Cached>) = size > 300
    }
    private val inflight = mutableMapOf<Key, Deferred<List<String>>>()
    private val icons = linkedMapOf(
        "Ⓜ️" to "rating_mal", "⭐" to "rating_imdb",
        "🟢" to "rating_letterboxd", "Ⓣ" to "rating_trakt",
        "🎬" to "rating_tmdb", "🎯" to "rating_metacritic", "👍" to "rating_roger_ebert",
        "🍅\u2060" to "rating_rotten_tomatoes_rotten", "🍅" to "rating_rotten_tomatoes",
        "🍿\u2060" to "rating_audience_stale", "🍿" to "rating_audience_score"
    )
    private val drawableIds = mutableMapOf<String, Int>()
    private class RatingSpan(drawable: android.graphics.drawable.Drawable) :
        ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM)
    private val number = Regex("^\\s+(\\d+(?:\\.\\d+)?)(?:\\s|$)")
    private val imdbPattern = Regex("^tt[0-9]+$")
    private val responseField get() = ElevateHostAccess.response
    private fun sourceText(text: CharSequence): CharSequence =
        if (text.startsWith('\u2063')) {
            val end = text.indexOf('\n')
            if (end >= 0) text.subSequence(end + 1, text.length) else ""
        } else text

    private fun decorate(text: CharSequence, size: Float): CharSequence {
        val result = SpannableStringBuilder(text)
        val end = result.indexOf('\n').let { if (it < 0) result.length else it }
        val line = result.subSequence(0, end).toString()
        val height = (size * .92f).roundToInt().coerceAtLeast(12)
        for ((symbol, asset) in icons) {
            var start = 1
            while (true) {
                val at = line.indexOf(symbol, start)
                if (at < 0) break
                val offset = at + symbol.length
                val score = number.find(line.substring(offset))?.groups?.get(1)
                if (score != null) {
                    ElevateRatingStyle.apply(result, asset, offset + score.range.first,
                        offset + score.range.last + 1)
                    val id = drawableIds.getOrPut(asset) {
                        artwork?.getIdentifier(asset, "drawable", "com.example") ?: 0
                    }
                    if (id != 0) {
                        val drawable = runCatching { artwork?.getDrawable(id, null)?.mutate() }.getOrNull()
                        if (drawable != null) {
                            ElevateRatingStyle.sizeIcon(drawable, height)
                            result.setSpan(RatingSpan(drawable), at, at + symbol.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                }
                start = at + symbol.length
            }
        }
        return result
    }

    private data class RatingSource(val symbol: String, val rank: Int, val zeroAllowed: Boolean = false)
    private val sources = mapOf(
        "ML" to RatingSource("Ⓜ️", 1), "MAL" to RatingSource("Ⓜ️", 1),
        "IM" to RatingSource("⭐", 2), "LB" to RatingSource("🟢", 3),
        "PC" to RatingSource("🍿", 5, true), "TR" to RatingSource("Ⓣ", 6),
        "TM" to RatingSource("🎬", 7), "MC" to RatingSource("🎯", 8, true),
        "RT" to RatingSource("🍅", 9, true), "RE" to RatingSource("👍", 10, true)
    )
    private data class Vote(var count: Int = 0, var updated: String = "")
    @Volatile private var pausedUntil = 0L

    private suspend fun query(key: Key): List<String> {
        val kind = if (key.movie) "movie" else "tv"
        val id = key.id.toLongOrNull()?.takeIf { it > 0 } ?: return emptyList()
        val votes = mutableMapOf<RatingSource, MutableMap<Double, Vote>>()
        for (page in 1..20) {
            if (System.currentTimeMillis() < pausedUntil) { return emptyList() }
            // NiceHttp params concatenates raw query values: encode the complete filter first.
            val url = HttpUrl.Builder().scheme("https").host("api.publicmetadb.com")
                .addPathSegments("api/collections/ratings/records")
                .addQueryParameter("page", page.toString())
                .addQueryParameter("perPage", "500")
                .addQueryParameter("skipTotal", "1")
                .addQueryParameter("fields", "tmdb_id,media_type,label,score,updated")
                .addQueryParameter("filter", "tmdb_id=$id && media_type=\"$kind\" && label!~\"overall\"")
                .build()
            val response = app.get(url.toString(), timeout = 10L)
            android.util.Log.i("ElevateAnimeTrace", "feature=TITLE_RATINGS stage=PMDB_HTTP tmdb=$id media=$kind page=$page http=${response.code}")
            if (response.code == 429) {
                val retry = (response.headers["Retry-After"] ?: response.headers["retry-after"])
                    ?.toLongOrNull()?.takeIf { it > 0 } ?: 30L
                synchronized(cache) {
                    pausedUntil = maxOf(pausedUntil, System.currentTimeMillis() + retry.coerceAtMost(86400L) * 1000L)
                }
                return emptyList()
            }
            if (response.code !in 200..299) return emptyList()
            val rows = JSONObject(response.text).optJSONArray("items") ?: return emptyList()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val rowId = row.optLong("tmdb_id", -1L)
                val rowKind = row.optString("media_type")
                if (rowId != id || rowKind != kind) continue
                val source = sources[row.optString("label").trim().uppercase(Locale.ROOT)] ?: continue
                val raw = row.optDouble("score")
                if (!raw.isFinite() || raw !in 0.0..100.0 || raw == 0.0 && !source.zeroAllowed) continue
                val score = round(raw * 10.0) / 10.0
                val vote = votes.getOrPut(source) { mutableMapOf() }.getOrPut(score) { Vote() }
                vote.count++
                vote.updated = maxOf(vote.updated, row.optString("updated"))
            }
            if (rows.length() < 500) break
        }
        return votes.entries.sortedBy { it.key.rank }.mapNotNull { (source, tally) ->
            val score = tally.entries.maxWithOrNull(compareBy<Map.Entry<Double, Vote>> { it.value.count }
                .thenBy { it.value.updated })?.key?.div(10.0) ?: return@mapNotNull null
            val symbol = when (source.symbol) {
                "🍅", "🍿" -> if (score < 6.0) source.symbol + "\u2060" else source.symbol
                else -> source.symbol
            }
            symbol + " " + String.format(Locale.US, "%.1f", score)
        }
    }
    private suspend fun get(request: Key): List<String> {
        val key = if (request.provider == "tmdb") request.copy(exactWorkImdb = null) else {
            val tmdb = ElevateIdResolver.tmdbForImdb(request.id, request.movie) ?: run {
                android.util.Log.i("ElevateAnimeTrace", "feature=TITLE_RATINGS stage=SKIP reason=TMDB_ID_UNRESOLVED imdb=${ElevateAnimeTrace.id(request.id)} movie=${request.movie}")
                return emptyList()
            }
            Key("tmdb", tmdb, request.movie)
        }
        val safeId = ElevateAnimeTrace.id(key.id)
        val cachedWorkImdb = if (request.exactWorkImdb != null)
            ElevateIdResolver.cachedImdbForTmdb(key.id, request.movie) else null
        if (cachedWorkImdb != null && cachedWorkImdb != request.exactWorkImdb) {
            android.util.Log.i("ElevateAnimeTrace", "feature=TITLE_RATINGS stage=SKIP reason=WORK_ID_MISMATCH tmdb=$safeId")
            return emptyList()
        }
        val now = System.currentTimeMillis()
        synchronized(cache) { cache[key]?.takeIf { it.until > now }?.let {
            android.util.Log.i("ElevateAnimeTrace", "feature=TITLE_RATINGS stage=PMDB_CACHE tmdb=$safeId count=${it.values.size}")
            return it.values
        } }
        val flight = synchronized(inflight) {
            inflight[key] ?: io.async(start = CoroutineStart.LAZY) {
                val result = try {
                    run { withTimeoutOrNull(32_000L) { semaphore.withPermit { query(key) } } }
                        ?: emptyList()
                } catch (e: CancellationException) { throw e }
                  catch (e: Exception) { emptyList() }
                android.util.Log.i("ElevateAnimeTrace", "feature=TITLE_RATINGS stage=PMDB_RESULT tmdb=$safeId count=${result.size}")
                synchronized(cache) {
                    cache[key] = Cached(System.currentTimeMillis() +
                        if (result.isEmpty()) 120_000L else 12 * 60 * 60 * 1000L, result)
                }
                result
            }.also { started ->
                inflight[key] = started
                started.invokeOnCompletion {
                    synchronized(inflight) { if (inflight[key] === started) inflight.remove(key) }
                }
                started.start()
            }
        }
        return flight.await()
    }

    // Reuse one verified Simkl ID mapping across PMDB, history and poster features.
    private suspend fun resolveSimkl(id: String, movie: Boolean): Key? {
        val mapped = ElevateIdResolver.simkl(id, movie) ?: return null
        return when {
            mapped.tmdb != null -> Key("tmdb", mapped.tmdb, movie)
            mapped.imdb != null -> Key("imdb", mapped.imdb, movie)
            else -> null
        }
    }

    /** Map Kitsu/MAL/AniList through AIOStreams; preserve Simkl for Simkl-only IDs. */
    private suspend fun resolveAnimeId(source: String, id: String, movie: Boolean): Key? {
        val mapped = ElevateAnimeIdResolver.resolve(source, id) ?: return null
        val imdb = mapped.imdb?.takeIf(imdbPattern::matches)
        val tmdb = mapped.tmdb?.takeIf { it.toLongOrNull()?.let { n -> n > 0L } == true }
        return when {
            tmdb != null -> Key("tmdb", tmdb, movie)
            imdb != null -> Key("imdb", imdb, movie)
            else -> null
        }
    }

    /** Keep all native anime ID candidates; never guess by title. */
    private data class RatingIds(val key: Key?, val candidates: List<Pair<String, String>>,
        val movie: Boolean, val sourceImdbRating: Double?)

    private fun candidates(found: ElevateMediaIdentity.Ids) = listOfNotNull(
        found.mal?.let { "mal" to it }, found.kitsu?.let { "kitsu" to it },
        found.anilist?.let { "anilist" to it }, found.simkl?.let { "simkl" to it }
    )

    private suspend fun resolveOther(
        candidates: List<Pair<String, String>>, movie: Boolean
    ): Key? {
        for ((source, id) in candidates) {
            val found = if (source == "simkl") resolveSimkl(id, movie)
                else resolveAnimeId(source, id, movie)
            if (found != null) return found
        }
        return null
    }


    private fun ids(page: ResultData, model: ResultViewModel2): RatingIds {
        val response = runCatching { responseField?.get(model) as? LoadResponse }.getOrNull()
            ?.takeIf { it.url == page.url }
        val found = ElevateMediaIdentity.collect(
            response, extraSync = page.syncData, urls = listOf(page.url)
        )
        val movie = response?.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
            (response == null && page.url.contains("/meta/movie/"))
        val sourceImdbRating = found.imdb?.let { imdb ->
            page.syncData["metadata_imdb_title_rating"]?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()
            }?.takeIf { it.optString("imdb") == imdb }?.optDouble("rating", Double.NaN)
                ?.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }
        }
        // Season TMDB mappings may point to the parent franchise, not this IMDb title.
        val key = when {
            found.tmdb != null -> Key("tmdb", found.tmdb, movie,
                exactWorkImdb = found.imdb?.takeUnless { movie })
            found.imdb != null -> Key("imdb", found.imdb, movie,
                exactWorkImdb = found.imdb.takeUnless { movie })
            else -> null
        }
        return RatingIds(key, if (key == null) candidates(found) else emptyList(), movie, sourceImdbRating)
    }

    private fun showPlot(context: android.content.Context, data: ResultData,
        render: (CharSequence) -> CharSequence = { it }) {
        AlertDialog.Builder(context, com.lagradost.cloudstream3.R.style.AlertDialogCustom)
            .setTitle(data.plotHeaderText.asString(context))
            .setMessage(render(data.plotText.asString(context).html()))
            .show()
    }

    private inner class Binding(val fragment: Fragment, val root: View, val view: TextView) : TextWatcher {
        val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        var active = true
        var rendering = false
        var current: Key? = null
        var identity = ""
        var values: List<String>? = null
        var generation = 0
        private var popupBound = false
        private val nativeRating = root.findViewById<TextView>(com.lagradost.cloudstream3.R.id.result_meta_rating)
        private var ratingHidden = false
        private val ratingRefresh = Runnable { syncNativeRating() }
        private val ratingWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (active && !values.isNullOrEmpty()) {
                    nativeRating?.removeCallbacks(ratingRefresh)
                    nativeRating?.post(ratingRefresh)
                }
            }
        }
        private fun syncNativeRating() {
            val rating = nativeRating ?: return
            if (!values.isNullOrEmpty() && sourceText(view.text ?: "").isNotEmpty()) {
                ratingHidden = true
                if (rating.visibility != View.GONE) rating.visibility = View.GONE
            } else if (ratingHidden) {
                val native = (model.page.value as? Resource.Success<ResultData>)?.value?.ratingText
                rating.visibility = when {
                    native == null -> View.INVISIBLE
                    native.asString(rating.context).isBlank() -> View.GONE
                    else -> View.VISIBLE
                }
                ratingHidden = false
            }
        }
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) { if (!rendering) render() }
        private val pageObserver = Observer<Resource<ResultData>?> { state ->
            (state as? Resource.Success<ResultData>)?.value?.let(::update)
        }

        fun start() {
            view.addTextChangedListener(this)
            nativeRating?.addTextChangedListener(ratingWatcher)
            model.page.observe(fragment.viewLifecycleOwner, pageObserver)
            (model.page.value as? Resource.Success<ResultData>)?.value?.let(::update)
        }
        fun update(data: ResultData) {
            if (!active || fragment.view !== root) return
            val (key, candidates, movie, sourceImdbRating) = ids(data, model)
            val selected = (key?.toString() ?: if (candidates.isNotEmpty())
                listOf(candidates.joinToString("|"), movie).joinToString(":") else "") + ":${sourceImdbRating ?: ""}"
            val sourceImdb = sourceImdbRating?.let { "⭐ " + String.format(Locale.US, "%.1f", it) }
            if (selected == identity) { render(); return }
            identity = selected
            generation++
            current = key
            values = sourceImdb?.let { listOf(it) }
            render()
            val trace = "feature=TITLE_RATINGS ctx=${data.url.hashCode()}"
            android.util.Log.i("ElevateAnimeTrace", "stage=IDENTITY $trace provider=${key?.provider} id=${ElevateAnimeTrace.id(key?.id)} candidateTypes=${candidates.map { it.first }} movie=$movie")
            if (key == null && candidates.isEmpty()) { return }
            val requested = generation
            io.launch {
                val target = key ?: resolveOther(candidates, movie)
                    ?: run {
                        android.util.Log.i("ElevateAnimeTrace", "stage=SKIP $trace reason=NO_TRACKER_MAPPING")
                        return@launch
                    }
                val found = try { get(target) }
                    catch (e: CancellationException) { return@launch }
                main.post {
                    if (!active || fragment.view !== root || bindings[fragment] !== this@Binding ||
                        identity != selected || generation != requested) {
                        return@post
                    }
                    current = target
                    values = if (sourceImdb != null && found.none { it.startsWith("⭐ ") })
                        listOf(sourceImdb) + found else found
                    android.util.Log.i("ElevateAnimeTrace", "stage=PUBLISH $trace count=${values.orEmpty().size}")
                    render()
                }
            }
        }
        // CloudStream can reassign the TV plot click handler while binding its text.
        // Rebind once after layout, not on every draw frame.
        private val tvPopup = Runnable {
            if (active && fragment.view === root && !values.isNullOrEmpty()) {
                view.setOnClickListener {
                    val data = (model.page.value as? Resource.Success<ResultData>)?.value
                        ?: return@setOnClickListener
                    showPlot(view.context, data) { plot ->
                        decorate(SpannableStringBuilder("\u2063" + values!!.joinToString("  ") + "\n").append(plot),
                            view.textSize)
                    }
                }
                popupBound = true
            }
        }
        private fun bindTvPopup() {
            if (fragment.javaClass.name !=
                "com.lagradost.cloudstream3.ui.result.ResultFragmentTv") return
            view.removeCallbacks(tvPopup)
            view.post(tvPopup)
        }
        fun render() {
            if (!active || fragment.view !== root || rendering) return
            val old = view.text ?: return
            val plain = sourceText(old)
            val next = if (values.isNullOrEmpty() || plain.isEmpty()) plain else decorate(
                SpannableStringBuilder("\u2063" + values!!.joinToString("  ") + "\n").append(plain),
                view.textSize)
            if (old.toString() != next.toString() || old.startsWith('\u2063') &&
                (old as? Spanned)?.getSpans(0, old.length, RatingSpan::class.java)
                    .isNullOrEmpty() && !values.isNullOrEmpty()) {
                rendering = true
                try {
                    view.setText(next, TextView.BufferType.SPANNABLE)
                }
                finally { rendering = false }
            }
            if (!values.isNullOrEmpty()) bindTvPopup()
            syncNativeRating()
            if (!values.isNullOrEmpty()) {
                nativeRating?.removeCallbacks(ratingRefresh)
                nativeRating?.post(ratingRefresh)
            }
        }
        fun stop() {
            active = false
            generation++
            model.page.removeObserver(pageObserver)
            view.removeCallbacks(tvPopup)
            nativeRating?.removeCallbacks(ratingRefresh)
            nativeRating?.removeTextChangedListener(ratingWatcher)
            values = null
            syncNativeRating()
            view.removeTextChangedListener(this)
            val old = view.text
            if (old?.startsWith('\u2063') == true) view.setText(sourceText(old), TextView.BufferType.SPANNABLE)
            if (popupBound && fragment.view === root) {
                view.setOnClickListener {
                    val data = (model.page.value as? Resource.Success<ResultData>)?.value ?: return@setOnClickListener
                    showPlot(view.context, data)
                }
            }
        }
    }

    private fun heroMovie(item: LoadResponse): Boolean =
        item.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
            item.url.contains("/meta/movie/") ||
            runCatching { JSONObject(item.url).optString("type").equals("movie", true) }
                .getOrDefault(false)

    /** Resolve the selected home hero using the same PMDB key and anime/Simkl mapping. */
    private fun heroIds(item: LoadResponse): Pair<Key?, List<Pair<String, String>>> {
        val found = ElevateMediaIdentity.collect(item)
        val movie = heroMovie(item)
        val direct = when {
            found.tmdb != null -> Key("tmdb", found.tmdb, movie)
            found.imdb != null -> Key("imdb", found.imdb, movie)
            else -> null
        }
        if (direct != null) return direct to emptyList()
        return null to candidates(found)
    }

    /** Compose uses the immutable native hero, without recreating a provider response
     * or making a second metadata request. PMDB cache and in-flight requests are shared. */
    suspend fun fetchComposeHero(item: com.lagradost.cloudstream4.compose.ImmutableSearchResponse): List<String> {
        val movie = item.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
            item.url.contains("/meta/movie/") ||
            runCatching { JSONObject(item.url).optString("type").equals("movie", true) }.getOrDefault(false)
        val found = ElevateMediaIdentity.collect(extraSync = item.syncData, urls = listOf(item.url),
            mediaTypeHint = item.type)
        val direct = when {
            found.tmdb != null -> Key("tmdb", found.tmdb, movie)
            found.imdb != null -> Key("imdb", found.imdb, movie)
            else -> null
        }
        // An immutable TvSeries cannot tell us if its anime IDs originated from
        // an AnimeLoadResponse wrapper. Do not authorize speculative anime IDs.
        val verified = if (item.type == TvType.TvSeries)
            found.copy(mal = null, anilist = null, kitsu = null) else found
        return try {
            val target = direct ?: resolveOther(candidates(verified), movie) ?: return emptyList()
            get(target)
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { emptyList() }
    }

    fun decorateComposeHero(values: List<String>, size: Float): CharSequence =
        decorate("\u2063" + values.joinToString("  "), size)

    /** UI-only home binding: no changes to native LoadResponses or StremioC. */
    private inner class HomeBinding(val fragment: Fragment, val root: View) {
        private val model = ViewModelProvider(fragment.requireActivity())[HomeViewModel::class.java]
        private val master = root.findViewById<RecyclerView>(
            com.lagradost.cloudstream3.R.id.home_master_recycler)
        private var header: View? = null
        private var pager: ViewPager2? = null
        private var description: TextView? = null
        private var nativeScore: TextView? = null
        private var scoreHidden = false
        private var decoratedTv: String? = null
        private var selected: LoadResponse? = null
        private var identity = ""
        private var ratings: List<String>? = null
        private var batch = 0
        private var homeSource = model.apiName.value
        private val prefetchSlots = Semaphore(2)
        private val requests = mutableMapOf<String, Pair<Job, Boolean>>()
        private val results = mutableMapOf<String, List<String>>()
        private var queued = false
        private var shown = false
        private var editing = false
        private var phonePage: View? = null
        private var phoneLabel: TextView? = null
        private var phoneDefault: TextView? = null
        private var phoneDefaultVisibility = View.VISIBLE

        private val refresh = Runnable { queued = false; if (homeBinding === this) update() }
        fun schedule() {
            if (!queued) {
                queued = true
                main.post(refresh)
            }
        }
        private val previewObserver =
            Observer<Resource<Pair<Boolean, List<LoadResponse>>>> { state ->
                when (state) {
                    is Resource.Success -> {
                        bindHeader()
                        preload(state.value.second)
                    }
                    else -> clearRequests()
                }
                schedule()
            }
        private val sourceObserver = Observer<String> { source ->
            if (homeSource != source) {
                homeSource = source
                clearRequests()
            }
            schedule()
        }
        private val selectedPage = object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) = schedule()
        }
        private val children = object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) = schedule()
            override fun onChildViewDetachedFromWindow(view: View) {
                if (header === view) {
                    releaseHeader()
                    schedule()
                }
            }
        }
        private val layout = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            if (header == null) schedule()
            else {
                val visible = pager?.isShown == true
                if (shown != visible) {
                    shown = visible
                    schedule()
                } else if (visible && description == null && !ratings.isNullOrEmpty()) {
                    // A phone hero's native score row can be rebound after PMDB arrives.
                    renderPhone()
                }
            }
        }
        private val textWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { if (!editing) schedule() }
        }
        fun start() {
            master?.addOnChildAttachStateChangeListener(children)
            master?.viewTreeObserver?.takeIf { it.isAlive }?.addOnGlobalLayoutListener(layout)
            model.apiName.observe(fragment.viewLifecycleOwner, sourceObserver)
            model.preview.observe(fragment.viewLifecycleOwner, previewObserver)
            schedule()
        }

        private fun ratingId(item: LoadResponse): String =
            listOf(item.apiName, item.url, item.type).joinToString("|")

        private fun clearRequests() {
            batch++
            requests.values.forEach { it.first.cancel() }
            requests.clear()
            results.clear()
            restoreTv()
            clearPhone()
            selected = null
            identity = ""
            ratings = null
        }

        private suspend fun fetchHero(item: LoadResponse): List<String> {
            val (direct, other) = heroIds(item)
            val target = direct ?: resolveOther(other, heroMovie(item))
                ?: return emptyList()
            return get(target)
        }

        private fun requestHero(item: LoadResponse, foreground: Boolean) {
            val key = ratingId(item)
            if (results.containsKey(key)) return
            requests[key]?.let { (job, background) ->
                if (!foreground || !background) return
                // Promote a queued prefetch without starting a second PMDB network request.
                job.cancel()
                requests.remove(key)
            }
            val ticket = batch
            val job = io.launch {
                val values = try {
                    if (foreground) fetchHero(item)
                    else prefetchSlots.withPermit { fetchHero(item) }
                } catch (e: CancellationException) { return@launch }
                  catch (_: Exception) { emptyList() }
                val runningJob = coroutineContext[Job]
                main.post {
                    if (homeBinding === this@HomeBinding && batch == ticket &&
                        requests[key]?.first === runningJob) {
                        requests.remove(key)
                        results[key] = values
                        if (identity == key) {
                            ratings = values
                            schedule()
                        }
                    }
                }
            }
            requests[key] = job to !foreground
        }

        private fun preload(items: List<LoadResponse>) {
            if (items.isEmpty()) return
            val current = pager?.currentItem?.takeIf { it in items.indices } ?: 0
            requestHero(items[current], foreground = true)
            items.forEachIndexed { index, item ->
                if (index != current) requestHero(item, foreground = false)
            }
        }
        private fun bindHeader() {
            val list = master ?: return
            val next = (0 until list.childCount).asSequence().map(list::getChildAt)
                .firstOrNull {
                    it.findViewById<View>(com.lagradost.cloudstream3.R.id.home_header) != null
                }
            val nextPager = next?.findViewById<ViewPager2>(
                com.lagradost.cloudstream3.R.id.home_preview_viewpager)
            if (next === header && nextPager === pager) return
            releaseHeader()
            header = next
            pager = nextPager
            description = next?.findViewById(com.lagradost.cloudstream3.R.id.home_preview_description)
            nativeScore = next?.findViewById(com.lagradost.cloudstream3.R.id.home_preview_score)
            description?.addTextChangedListener(textWatcher)
            pager?.registerOnPageChangeCallback(selectedPage)
            shown = pager?.isShown == true
        }
        private fun restoreTv() {
            description?.let { view ->
                val text = view.text ?: ""
                if (decoratedTv != null && text.toString() == decoratedTv) {
                    editing = true
                    try { view.setText(sourceText(text), TextView.BufferType.SPANNABLE) }
                    finally { editing = false }
                }
                decoratedTv = null
                if (view.text.isNullOrBlank()) view.visibility = View.GONE
            }
            if (scoreHidden) {
                nativeScore?.visibility = if (selected?.score == null) View.GONE else View.VISIBLE
                scoreHidden = false
            }
        }
        private fun clearPhone() {
            (phoneLabel?.parent as? ViewGroup)?.removeView(phoneLabel)
            phoneLabel = null
            phonePage = null
            phoneDefault?.visibility = if (phoneDefault?.text.isNullOrBlank())
                View.GONE else phoneDefaultVisibility
            phoneDefault = null
        }
        private fun releaseHeader() {
            pager?.unregisterOnPageChangeCallback(selectedPage)
            description?.removeTextChangedListener(textWatcher)
            restoreTv()
            clearPhone()
            header = null
            pager = null
            description = null
            nativeScore = null
            shown = false
        }
        private fun renderTv() {
            val view = description ?: return
            val original = view.text ?: ""
            val plain = if (decoratedTv != null && original.toString() == decoratedTv)
                sourceText(original) else original
            val values = ratings
            val next = if (values.isNullOrEmpty()) plain else decorate(
                SpannableStringBuilder("\u2063" + values.joinToString("  ") + "\n").append(plain),
                view.textSize)
            val hasImages = (original as? Spanned)
                ?.getSpans(0, original.length, RatingSpan::class.java)?.isNotEmpty() == true
            if (original.toString() != next.toString() ||
                !values.isNullOrEmpty() && !hasImages) {
                editing = true
                try { view.setText(next, TextView.BufferType.SPANNABLE) }
                finally { editing = false }
            }
            decoratedTv = if (values.isNullOrEmpty()) null else next.toString()
            view.visibility = if (!values.isNullOrEmpty() || plain.isNotEmpty())
                View.VISIBLE else View.GONE
            if (!values.isNullOrEmpty()) {
                nativeScore?.visibility = View.GONE
                scoreHidden = true
            } else if (scoreHidden) {
                nativeScore?.visibility = if (selected?.score == null) View.GONE else View.VISIBLE
                scoreHidden = false
            }
        }
        private fun renderPhone() {
            val viewPager = pager ?: return
            val list = viewPager.getChildAt(0) as? RecyclerView ?: return
            val index = viewPager.currentItem
            val page = (0 until list.childCount).asSequence().map(list::getChildAt)
                .firstOrNull {
                    runCatching { list.getChildViewHolder(it).bindingAdapterPosition }
                        .getOrDefault(RecyclerView.NO_POSITION) == index
                }
            val values = ratings
            if (page == null || values.isNullOrEmpty()) {
                clearPhone()
                return
            }
            val tags = page.findViewById<TextView>(
                com.lagradost.cloudstream3.R.id.home_scroll_preview_tags) ?: return
            val holder = tags.parent as? LinearLayout ?: return
            // Prefer the existing fallback-score position when a provider supplies one.
            val fallback = (0 until holder.childCount).asSequence()
                .map(holder::getChildAt).filterIsInstance<TextView>()
                .firstOrNull { it !== tags && it !== phoneLabel &&
                    it.text?.toString()?.trimStart()?.startsWith("★ ") == true }
            if (phonePage !== page || phoneLabel?.parent !== holder) {
                clearPhone()
                phonePage = page
                phoneLabel = TextView(holder.context).apply {
                    textSize = 14f
                    setTextColor(android.graphics.Color.WHITE)
                    setShadowLayer(4f, 0f, 2f, 0xB0000000.toInt())
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }.also { label ->
                    val anchor = fallback ?: tags
                    holder.addView(label, holder.indexOfChild(anchor).coerceAtLeast(0),
                        LinearLayout.LayoutParams(-1, -2).apply {
                            topMargin = (4 * holder.resources.displayMetrics.density).roundToInt()
                        })
                }
            }
            val label = phoneLabel ?: return
            label.gravity = if (tags.alpha == 0f) Gravity.START else Gravity.CENTER
            val text = decorate("\u2063" + values.joinToString("  "), label.textSize)
            if (label.text.toString() != text.toString() ||
                (label.text as? Spanned)?.getSpans(0, label.text.length, RatingSpan::class.java)
                    .isNullOrEmpty()) label.setText(text, TextView.BufferType.SPANNABLE)

            // A phone hero may already show a fallback star rating in its own row.
            if (fallback !== phoneDefault) {
                phoneDefault?.visibility = if (phoneDefault?.text.isNullOrBlank())
                    View.GONE else phoneDefaultVisibility
                phoneDefault = fallback
                phoneDefaultVisibility = fallback?.visibility ?: View.VISIBLE
            }
            fallback?.visibility = View.GONE
        }
        private fun update() {
            if (fragment.view !== root) return
            bindHeader()
            val viewPager = pager ?: return
            if (!viewPager.isShown) {
                restoreTv()
                clearPhone()
                return
            }
            val current = (model.preview.value as?
                Resource.Success<Pair<Boolean, List<LoadResponse>>>)?.value?.second
                ?.getOrNull(viewPager.currentItem)
            val next = current?.let(::ratingId).orEmpty()
            if (next != identity) {
                selected = current
                restoreTv()
                clearPhone()
                identity = next
                ratings = results[next]
            }
            if (next.isNotEmpty() && current != null)
                requestHero(current, foreground = true)
            if (description != null) renderTv() else renderPhone()
        }
        fun stop() {
            clearRequests()
            main.removeCallbacks(refresh)
            model.apiName.removeObserver(sourceObserver)
            model.preview.removeObserver(previewObserver)
            master?.removeOnChildAttachStateChangeListener(children)
            master?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
            releaseHeader()
            selected = null
            ratings = null
            identity = ""
        }
    }

    private fun attachHome(fragment: Fragment, root: View) {
        if (root.findViewById<RecyclerView>(com.lagradost.cloudstream3.R.id.home_master_recycler) == null) return
        if (homeBinding?.fragment === fragment && homeBinding?.root === root) {
            homeBinding?.schedule()
        } else {
            homeBinding?.stop()
            homeBinding = HomeBinding(fragment, root).also { it.start() }
        }
    }

    private fun attach(fragment: Fragment, root: View) {
        val fragmentClass = fragment.javaClass
        if (fragment is GeneratorPlayer) {
            if (fragment !in players) players[fragment] = PlayerBinding(fragment).also { it.start() }
            return
        }
        if ((fragment is ResultFragmentPhone || fragment is ResultFragmentTv) &&
            !episodeBindings.containsKey(fragment)) {
            runCatching { EpisodeBinding(fragment, root).also { episodeBindings[fragment] = it; it.start() } }
                .onFailure {
                    android.util.Log.i("ElevateAnimeTrace", "feature=EPISODE_RATINGS stage=ATTACH_FAILED fragment=${fragmentClass.simpleName} exception=${it.javaClass.simpleName}")
                }
        }
        if (bindings.containsKey(fragment) || fragmentClass.name !in setOf(
            "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone",
            "com.lagradost.cloudstream3.ui.result.ResultFragmentTv",
            "com.lagradost.cloudstream3.ui.result.ResultTrailerPlayer"
        )) return
        val view = root.findViewById<TextView>(com.lagradost.cloudstream3.R.id.result_description) ?: run {
            android.util.Log.i("ElevateAnimeTrace", "feature=TITLE_RATINGS stage=SKIP reason=DESCRIPTION_VIEW_MISSING fragment=${fragment.javaClass.simpleName}")
            return
        }
        runCatching { Binding(fragment, root, view).also { bindings[fragment] = it; it.start() } }
    }
    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, saved: Bundle?) {
            if (f.javaClass.name == "com.lagradost.cloudstream3.ui.home.HomeFragment")
                attachHome(f, v)
            attach(f, v)
        }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (f.javaClass.name == "com.lagradost.cloudstream3.ui.home.HomeFragment")
                f.view?.let { attachHome(f, it) }
            episodeBindings[f]?.schedule()
            bindings[f]?.let { it.render() } ?: f.view?.let { attach(f, it) }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (f is GeneratorPlayer) players.remove(f)?.stop()
            episodeBindings.remove(f)?.stop()
            bindings.remove(f)?.stop()
            if (homeBinding?.fragment === f) {
                homeBinding?.stop()
                homeBinding = null
            }
        }
    }
    private fun renderPreview(activity: FragmentActivity, data: ResultData) {
        val dialog = runCatching {
            activity.javaClass.getDeclaredField("bottomPreviewPopup").apply {
                isAccessible = true
            }.get(activity) as? Dialog
        }.getOrNull()?.takeIf { it.isShowing } ?: return
        val id = activity.resources.getIdentifier(
            "resultview_preview_description", "id", activity.packageName)
        if (id == 0) return
        val description = dialog.findViewById<TextView>(id) ?: return
        val model = previewModel ?: return
        val (key, candidates, movie) = ids(data, model)
        if (key == null && candidates.isEmpty()) return
        io.launch {
            val target = key ?: resolveOther(candidates, movie)
                ?: return@launch
            val values = try { get(target) }
                catch (e: CancellationException) { return@launch }
            if (values.isEmpty()) return@launch
            main.post {
                if (host !== activity || !dialog.isShowing || previewModel !== model ||
                    (model.page.value as? Resource.Success<ResultData>)?.value?.url != data.url) return@post
                val raw = sourceText(description.text ?: return@post)
                description.setText(decorate(
                    SpannableStringBuilder("\u2063" + values.joinToString("  ") + "\n").append(raw),
                    description.textSize), TextView.BufferType.SPANNABLE)
                description.setOnClickListener {
                    showPlot(activity, data) { plot ->
                        decorate(SpannableStringBuilder("\u2063" + values.joinToString("  ") + "\n").append(plot),
                                    description.textSize)
                    }
                }
            }
        }
    }
    private fun detachPreview() {
        previewObserver?.let { observer -> previewModel?.page?.removeObserver(observer) }
        previewObserver = null
        previewModel = null
    }
    private fun observePreview(activity: FragmentActivity) {
        val model = ViewModelProvider(activity)[ResultViewModel2::class.java]
        val observer = Observer<Resource<ResultData>?> { state ->
            (state as? Resource.Success<ResultData>)?.value?.let { data ->
                main.post { if (host === activity) renderPreview(activity, data) }
            }
        }
        model.page.observe(activity, observer)
        previewModel = model
        previewObserver = observer
    }

    private fun releaseMain() {
        val activity = host ?: return
        activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments)
        detachPreview()
        releasePlayers(activity)
        clearEpisodeRatings()
        bindings.values.toList().forEach { it.stop() }
        bindings.clear()
        homeBinding?.stop()
        homeBinding = null
        host = null
    }

    private fun use(activity: Activity) {
        // Playback can open before the detail screen finishes publishing ratings.
        // Keep its observers alive while the separate player activity is visible.
        when (activity) {
            is DownloadedPlayerActivity -> {
                if (!playerHosts.add(activity)) return
                activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
                activity.supportFragmentManager.visitElevatePlayers { player, view -> attach(player, view) }
            }
            is MainActivity -> attachMain(activity)
        }
    }

    private fun attachMain(activity: FragmentActivity) {
        if (host === activity) return
        releaseMain()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
        observePreview(activity)
        activity.supportFragmentManager.visitElevateViews { manager, fragment, view ->
            fragments.onFragmentViewCreated(manager, fragment, view, null)
        }
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        CommonActivity.activity?.let(::use)
    }

    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        releaseMain()
        playerHosts.forEach { it.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments) }
        playerHosts.clear()
        players.values.forEach { it.stop() }
        players.clear()
        lastScores = null
        io.cancel()
        synchronized(cache) { cache.clear() }
    }

    override fun onActivityResumed(activity: Activity) = use(activity)

    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) releaseMain()
        if (activity is DownloadedPlayerActivity && playerHosts.remove(activity)) {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments)
            releasePlayers(activity)
        }
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
