package com.hsp1020.elevate

import android.content.Context
import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.withTimeoutOrNull
import android.net.Uri
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.annotation.OptIn
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player as Media3Player
import androidx.media3.common.util.UnstableApi
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.UUID

@OptIn(UnstableApi::class)
internal class ElevateWatchProgressReporter(private val application: Application) : Application.ActivityLifecycleCallbacks {
    private val prefs = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private var host: FragmentActivity? = null
    private val registeredManagers = mutableSetOf<FragmentManager>()
    private val nativeScopes = mutableMapOf<Fragment, ElevateNativeSyncScope>()
    private var historyEnabled = false
    private var progressEnabled = false

    fun configure(history: Boolean, progress: Boolean) {
        val changed = history != historyEnabled || progress != progressEnabled
        val wasProgress = progressEnabled
        historyEnabled = history
        progressEnabled = progress
        nativeScopes.values.forEach { it.configurePlayer(history, progress) }
        if (progress) startSender() else if (wasProgress) detach()
        if (changed && progress) host?.let(::use)
    }

    private fun prepare(fragment: Fragment) {
        if (fragment is GeneratorPlayer && fragment !in nativeScopes &&
            (historyEnabled || progressEnabled))
            ElevateNativeSyncScope.install(fragment, player = true, history = historyEnabled,
                progress = progressEnabled, initial = fragment.view == null)
                ?.let { nativeScopes[fragment] = it }
    }
    private fun restoreNativeScopes() {
        nativeScopes.values.forEach { it.restore() }
        nativeScopes.clear()
    }
    private val downloadedMappings = LinkedHashMap<String, Pair<Long, Item>>()
    private val senderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Report>(64)
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var tree: ViewTreeObserver? = null
    private val main = Handler(Looper.getMainLooper())
    private var player: Media3Player? = null
    private var active: Item? = null
    private var lastEvent: String? = null
    private var lastPosition = 0L
    private var lastDuration = 0L

    private var approvedDurationMs = 0L
    private var pendingSeekReport: Runnable? = null
    private var lastSeekReportAtMs = 0L
    private var seekCompletionPending = false
    private var seekPlaybackStartedAtMs = 0L
    private data class Item(
        val id: Int, val url: String, val api: String,
        val movie: Boolean, val season: Int?, val episode: Int?,
        val anime: Boolean, val progressAllowed: Boolean?, val preferKitsu: Boolean,
        val originalAnimeId: String?,
        val ids: Map<String, String>, val imdbNumbers: Pair<Int?, Int?>?, val urlId: String?,
        val expectedDurationMs: Long?, val offline: ExtractorUri? = null,
        val providedMapping: ElevateAnimeIdResolver.Mapping? = null
    ) { val key: String get() = url + "#" + id }

    /** An explicit per-catalog policy is honored without inspecting the provider class. */
    private fun progressPolicy(syncData: Map<String, String>?, episodeJson: String?): Pair<Boolean?, Boolean> {
        val extra = episodeJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val allowed = ElevateWatchProgressRules.flag(syncData?.get("watch_progress_allowed"))
            ?: ElevateWatchProgressRules.flag(extra?.opt("watchProgressAllowed")?.toString())
        val prefer = ElevateWatchProgressRules.flag(syncData?.get("watch_progress_prefer_kitsu"))
            ?: ElevateWatchProgressRules.flag(extra?.opt("watchProgressPreferKitsu")?.toString())
        return allowed to (prefer == true)
    }

    private fun originalAnimeId(episodeJson: String?, ids: ElevateMediaIdentity.Ids): String? {
        val json = episodeJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val explicit = json?.optString("originalAnimeId")
            ?.takeIf { it.matches(Regex("(?:kitsu|mal|anilist):[0-9]+")) }
        return explicit ?: ids.original
    }

    private data class Report(
        val item: Item, val event: String, val position: Long,
        val duration: Long, val target: String, val played: Boolean? = null
    )

    private fun originalPlaybackId(url: String, ids: Map<String, String>): String? {
        val json = runCatching { JSONObject(url) }.getOrNull()
        val raw = json?.optString("id")?.takeIf { it.isNotBlank() }
            ?: Regex("/meta/(?:movie|series)/([^/?]+)[.]json").find(url)
                ?.groupValues?.getOrNull(1)?.let(Uri::decode)
            ?: return null
        return when {
            raw.matches(Regex("tt[0-9]+")) -> raw
            raw.matches(Regex("(?:tmdb|kitsu|mal):[0-9]+")) -> raw
            raw.toLongOrNull()?.let { it > 0L } == true &&
                json?.optString("type") in setOf("movie", "tv") &&
                raw == ids["tmdb"] -> "tmdb:$raw"
            else -> null
        }
    }

    private var senderStarted = false

    private fun startSender() {
        if (senderStarted) return
        senderStarted = true
        senderScope.launch {
            for (report in queue) try {
                send(report)
            } catch (e: Exception) {
                Log.e("ElevateWatchProgress", "stage=SEND_FAILED event=" +
                    report.event + " type=" + e.javaClass.simpleName)
            }
        }
    }

    private fun snapshot(): Item? {
        val state = model?.state?.generatorState ?: run { return null }
        val response = state.response ?: run {
            val file = state.meta as? ExtractorUri
                ?: run { return null }
            val id = file.id ?: run { return null }
            val parentId = file.parentId ?: run { return null }
            val movie = file.tvType in setOf(TvType.Movie, TvType.AnimeMovie)
            return Item(id, "download:$parentId", "Download", movie,
                if (movie) null else file.season, if (movie) null else file.episode,
                file.tvType in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA),
                null, false, null, emptyMap(), null, null,
                ElevateOfflineMedia.expectedDurationMs(application, id), file)
        }
        val episode = state.meta as? ResultEpisode ?: run { return null }
        val collected = ElevateMediaIdentity.collect(response, episode.data, episodeFirst = true)
        val ids = collected.asMap().toMutableMap()
        val policy = progressPolicy(response.syncData, episode.data)
        val movie = episode.tvType in setOf(TvType.Movie, TvType.AnimeMovie)
        val imdbNumbers = if (collected.imdbSeason != null || collected.imdbEpisode != null)
            collected.imdbSeason to collected.imdbEpisode else null
        val urlId = Regex("/meta/(?:movie|series)/([^/?]+)[.]json").find(response.url)
            ?.groupValues?.getOrNull(1)?.let(Uri::decode)
        return Item(episode.id, response.url, response.apiName, movie,
            if (movie) null else episode.season, if (movie) null else episode.episode,
            ElevateMediaIdentity.anime(response, episode, collected),
            policy.first, policy.second, originalAnimeId(episode.data, collected), ids, imdbNumbers, urlId,
            ElevateWatchProgressRules.expectedDurationMs(response, episode),
            providedMapping = ElevateMediaIdentity.seasonMapping(response.syncData, collected,
                collected.imdbSeason ?: episode.season))
    }

    private fun progressEndpointBase(): String? {
        if (!ElevateFeaturePrefs.enabled(application, ElevateFeature.WATCH_PROGRESS_SYNC)) return null
        val url = prefs.getString(ElevateFeaturePrefs.WATCH_PROGRESS_SYNC_URL, null)?.trim()
            ?.replace("stremio://", "https://") ?: return null
        return runCatching {
            val uri = URI(url)
            val parts = uri.path.split('/').filter { it.isNotEmpty() }
            val index = parts.indexOf("stremio")
            val user = parts.getOrNull(index + 1)
            if (uri.scheme !in listOf("https", "http") || uri.rawAuthority.isNullOrBlank() ||
                index < 0 || user.isNullOrBlank()) null
            else uri.scheme + "://" + uri.rawAuthority + "/stremio/" + user
        }.getOrNull()
    }

    private fun playbackPosition(current: Media3Player?): Pair<Long, Long> =
        if (current != null) current.currentPosition.coerceAtLeast(0L) to current.duration
        else lastPosition to lastDuration

    private fun approvedRuntime(item: Item, current: Media3Player?): Boolean {
        if (current == null) return active?.key == item.key &&
            approvedDurationMs > 0L && lastDuration == approvedDurationMs
        if (current !== player || active?.key != item.key || playbackKey() != item.key)
            return false
        val actual = current.duration
        val position = current.currentPosition
        val passed = position >= 0L &&
            ElevateWatchProgressRules.approvedRuntime(actual, item.expectedDurationMs)
        approvedDurationMs = if (passed) actual else 0L
        if (passed) {
            // Save a matched pair from this player, never mix with native storage.
            lastPosition = position
            lastDuration = actual
        }
        return passed
    }

    private fun emit(event: String, item: Item, current: Media3Player? = player, played: Boolean? = null, allowRepeat: Boolean = false) {
        if (lastEvent == "stop" ||
            (event == "start" && current?.isPlaying != true) ||
            (event != "start" && lastEvent == null) ||
            (!allowRepeat && lastEvent == event)) {
            return
        }

        if (!approvedRuntime(item, current)) {
            return
        }
        val target = progressEndpointBase() ?: run {
            return
        }
        val openingSession = event == "start" && lastEvent == null
        val (pos, duration) = playbackPosition(current)
        val report = Report(item, event, pos, duration, target, played)
        lastPosition = pos
        lastDuration = duration
        lastEvent = event
        if (openingSession && duration > 0L && pos.toDouble() / duration >= 0.80) {

            seekCompletionPending = true
            seekPlaybackStartedAtMs = SystemClock.elapsedRealtime()
        }
        if (queue.trySend(report).isFailure) {

            senderScope.launch { runCatching { queue.send(report) } }
        }
    }

    private fun playbackKey(): String? {
        val state = model?.state?.generatorState ?: return null
        return when (val meta = state.meta) {
            is ResultEpisode -> state.response?.let { it.url + "#" + meta.id }
            is ExtractorUri -> "download:" + meta.parentId + "#" + meta.id
            else -> null
        }
    }

    private fun refreshEpisode(): Boolean {
        val key = playbackKey() ?: return false
        if (active?.key == key) return false

        val next = snapshot()
        active?.let { old ->

            if (lastEvent != null && lastEvent != "stop") emit("stop", old, null)
        }
        approvedDurationMs = 0L
        cancelCompletion()
        cancelPendingSeek()
        lastSeekReportAtMs = 0L
        active = next
        lastEvent = null
        lastPosition = 0L
        lastDuration = 0L
        seekCompletionPending = false
        seekPlaybackStartedAtMs = 0L
        if (next != null && player?.isPlaying == true) {
            emit("start", next)
            scheduleCompletion()
        }
        return true
    }

    private fun attachPlayer() {
        val next = fragment?.playerView?.player
        if (next === player) return
        cancelPendingSeek()
        lastSeekReportAtMs = 0L
        cancelCompletion()
        // Capture only the old player's own approved position before replacement.
        active?.let { item -> player?.let { approvedRuntime(item, it) } }
        player?.removeListener(listener)
        player = next
        next?.addListener(listener)
        val changed = refreshEpisode()

        if (!changed) approvedDurationMs = 0L
        if (!changed && next?.isPlaying == true) {
            active?.let { emit("start", it) }
            scheduleCompletion()
        }
    }

    private fun scheduleCompletion() {
        main.removeCallbacks(completion)
        val current = player ?: return
        if (lastEvent == "stop" || !current.isPlaying) return
        val item = active ?: return
        if (!approvedRuntime(item, current)) return
        val (position, duration) = playbackPosition(current)
        if (duration <= 0L) return
        val threshold = (duration * 0.80).toLong()
        val remaining = (threshold - position).coerceAtLeast(0L)
        val speed = current.playbackParameters.speed.toDouble().coerceAtLeast(0.1)
        val timeToThreshold = (remaining / speed).toLong().coerceAtLeast(1000L)
        if (seekCompletionPending && seekPlaybackStartedAtMs == 0L)
            seekPlaybackStartedAtMs = SystemClock.elapsedRealtime()
        val seekWait = if (seekCompletionPending)
            (60_000L - (SystemClock.elapsedRealtime() - seekPlaybackStartedAtMs)).coerceAtLeast(0L)
            else 0L
        main.postDelayed(completion, maxOf(timeToThreshold, seekWait))
    }

    private val completion = Runnable {
        val item = active
        val current = player
        if (item != null && current?.isPlaying == true && lastEvent != "stop" &&
            approvedRuntime(item, current)) {
            val (position, duration) = playbackPosition(current)
            val seekWaitSatisfied = seekPlaybackStartedAtMs != 0L &&
                SystemClock.elapsedRealtime() - seekPlaybackStartedAtMs >= 60_000L
            if (duration > 0L && position.toDouble() / duration >= 0.80 &&
                (!seekCompletionPending || seekWaitSatisfied)) {
                emit("stop", item, current, played = true)
            } else scheduleCompletion()
        }
    }

    private fun cancelCompletion() {
        main.removeCallbacks(completion)
    }

    private fun reportSeek(item: Item) {
        if (lastEvent == null || lastEvent == "stop") return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastSeekReportAtMs
        if (lastSeekReportAtMs == 0L || elapsed >= 15_000L) {
            cancelPendingSeek()
            emit(if (player?.isPlaying == true) "start" else "pause", item, allowRepeat = true)
            lastSeekReportAtMs = now
            return
        }
        if (pendingSeekReport != null) return
        pendingSeekReport = Runnable {
            pendingSeekReport = null
            if (active?.key == item.key && lastEvent != null && lastEvent != "stop") {

                emit(if (player?.isPlaying == true) "start" else "pause", item, allowRepeat = true)
                lastSeekReportAtMs = SystemClock.elapsedRealtime()
            }
        }.also { main.postDelayed(it, 15_000L - elapsed) }
    }

    private fun cancelPendingSeek() {
        pendingSeekReport?.let(main::removeCallbacks)
        pendingSeekReport = null
    }

    private val layout = ViewTreeObserver.OnGlobalLayoutListener {
        attachPlayer()

        if (player?.isPlaying == true) refreshEpisode()
    }

    private val listener = java.lang.reflect.Proxy.newProxyInstance(
        Media3Player.Listener::class.java.classLoader,
        arrayOf(Media3Player.Listener::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "onIsPlayingChanged" -> {
                val changed = refreshEpisode()
                if (args?.getOrNull(0) == true) {

                    cancelPendingSeek()
                    lastSeekReportAtMs = 0L
                    if (!changed) active?.let { emit("start", it) }
                    scheduleCompletion()
                } else {
                    if (seekCompletionPending) seekPlaybackStartedAtMs = 0L
                    cancelCompletion()
                }
                null
            }
            "onPlayWhenReadyChanged" -> {
                if (args?.getOrNull(0) == false) {
                    cancelPendingSeek()
                    lastSeekReportAtMs = 0L
                    if (seekCompletionPending) seekPlaybackStartedAtMs = 0L
                    cancelCompletion()
                    refreshEpisode()
                    active?.let { emit("pause", it) }
                }
                null
            }
            "onPlaybackStateChanged" -> {
                when (args?.getOrNull(0)) {
                    Media3Player.STATE_READY -> {
                        refreshEpisode()

                        if (player?.isPlaying == true && lastEvent == null)
                            active?.let { emit("start", it) }
                        scheduleCompletion()
                    }
                    Media3Player.STATE_ENDED -> {
                        cancelPendingSeek()
                        lastSeekReportAtMs = 0L
                        cancelCompletion()
                        refreshEpisode()
                        active?.let { emit("stop", it, played = true) }
                    }
                }
                null
            }
            "onPlaybackParametersChanged" -> {
                scheduleCompletion()
                null
            }
            "onMediaItemTransition" -> {
                val changed = refreshEpisode()
                if (!changed) approvedDurationMs = 0L
                cancelPendingSeek()
                cancelCompletion()
                seekCompletionPending = false
                seekPlaybackStartedAtMs = 0L
                if (!changed && player?.isPlaying == true && lastEvent != "stop") {
                    active?.let { emit("start", it) }
                    scheduleCompletion()
                }
                null
            }
            "onTimelineChanged" -> {
                active?.let { item -> player?.let { approvedRuntime(item, it) } }
                if (player?.isPlaying == true && lastEvent == null)
                    active?.let { emit("start", it) }
                scheduleCompletion()
                null
            }
            "onPositionDiscontinuity" -> {
                refreshEpisode()
                val reason = args?.lastOrNull() as? Int
                if (reason == Media3Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Media3Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                    val current = player
                    val item = active
                    if (item != null && current != null && lastEvent != "stop" &&
                        approvedRuntime(item, current)) {
                        val (position, duration) = playbackPosition(current)
                        seekCompletionPending = duration > 0L &&
                            position.toDouble() / duration >= 0.80
                        seekPlaybackStartedAtMs = if (seekCompletionPending && current.isPlaying)
                            SystemClock.elapsedRealtime() else 0L
                        scheduleCompletion()
                        reportSeek(item)
                    }
                }
                null
            }
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevateWatchProgressReporterListener"
            else -> null
        }
    } as Media3Player.Listener

    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentPreCreated(fm: FragmentManager, f: Fragment, state: Bundle?) {
            if (f is GeneratorPlayer) ElevateAniListAudit.ensureInstalled()
            prepare(f)
        }
        override fun onFragmentCreated(fm: FragmentManager, f: Fragment, state: Bundle?) {
            prepare(f)
        }
        override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
            nativeScopes.remove(f)?.restore()
        }
        override fun onFragmentViewCreated(
            fm: FragmentManager, f: Fragment, v: android.view.View, savedInstanceState: Bundle?
        ) {
            if (f.activity === host) watch(f)
        }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (f.activity === host) watch(f)
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            detach(f)
            nativeScopes[f]?.resetPlayerView()
        }
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        (PipLibraryNavigation.currentPlayerHost()
            ?: CommonActivity.activity as? FragmentActivity)?.let(::use)
    }

    private fun containsPlayer(manager: FragmentManager): Boolean =
        manager.fragments.any { candidate ->
            (candidate is GeneratorPlayer && candidate.view != null) ||
                (candidate.isAdded && containsPlayer(candidate.childFragmentManager))
        }

    private fun register(activity: FragmentActivity) {
        val manager = activity.supportFragmentManager
        if (registeredManagers.add(manager))
            manager.registerFragmentLifecycleCallbacks(fragments, true)
    }

    private fun use(activity: FragmentActivity) {
        register(activity)
        // The visible online GeneratorPlayer may stay in MainActivity while an
        // auxiliary DownloadedPlayerActivity is resumed (e.g. PiP navigation).
        // Do not detach its observer for an Activity without that fragment.
        if (host !== activity &&
            host?.let { containsPlayer(it.supportFragmentManager) } == true &&
            !containsPlayer(activity.supportFragmentManager)) {
            return
        }
        if (host !== activity) {
            detach()
            host = activity
        }
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { child ->
                if (child.view != null) watch(child)
                if (child.isAdded) {
                    prepare(child)
                    scan(child.childFragmentManager)
                }
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun isPlayerHost(activity: Activity): Boolean =
        activity is com.lagradost.cloudstream3.MainActivity ||
            activity is com.lagradost.cloudstream3.ui.player.DownloadedPlayerActivity

    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        // Register the native guard before onCreate can create/bind GeneratorPlayer.
        // Do not switch the active reporter until Resume (including PiP transitions).
        if (activity is FragmentActivity && isPlayerHost(activity)) register(activity)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        // Also register on older Android versions without onActivityPreCreated.
        if (activity is FragmentActivity && isPlayerHost(activity)) register(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is FragmentActivity && isPlayerHost(activity)) use(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity) {
            val manager = activity.supportFragmentManager
            if (registeredManagers.remove(manager))
                manager.unregisterFragmentLifecycleCallbacks(fragments)
        }
        if (activity === host) {
            detach()
            host = null
        }
    }
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    fun watch(fragment: Fragment) {
        if (fragment !is GeneratorPlayer) return
        prepare(fragment)
        if (!progressEnabled) return
        if (fragment === this.fragment) {
            attachPlayer()
            refreshEpisode()
            return
        }
        detach()
        this.fragment = fragment
        ElevateJavaAllocationProfile.traceHook("WatchProgressReporter", "ATTACH", host, fragment)
        model = ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]
        fragment.view?.viewTreeObserver?.takeIf { it.isAlive }?.let {
            tree = it
            it.addOnGlobalLayoutListener(layout)
        }
        fragment.view?.post {
            if (this.fragment === fragment) {
                attachPlayer()
                refreshEpisode()
            }
        }
    }

    fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        ElevateJavaAllocationProfile.traceHook("WatchProgressReporter", "DETACH", host, fragment)
        cancelCompletion()
        cancelPendingSeek()
        lastSeekReportAtMs = 0L
        active?.let { if (lastEvent != null && lastEvent != "stop") emit("stop", it) }
        tree?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
        player?.removeListener(listener)
        tree = null
        player = null
        fragment = null
        model = null
        active = null
        lastEvent = null
        lastPosition = 0L
        lastDuration = 0L
        approvedDurationMs = 0L
        seekCompletionPending = false
        seekPlaybackStartedAtMs = 0L
    }

    fun stop() {
        registeredManagers.forEach { it.unregisterFragmentLifecycleCallbacks(fragments) }
        registeredManagers.clear()
        host = null
        application.unregisterActivityLifecycleCallbacks(this)
        detach()
        restoreNativeScopes()
        queue.close()
    }

    private suspend fun resolveSimkl(id: String, movie: Boolean): Map<String, String> =
        ElevateMediaIdentity.enrichSimkl(
            ElevateMediaIdentity.Ids(simkl = id), movie
        ).asMap()


    /** Resolve offline metadata on the sender thread; never block playback callbacks. */
    private suspend fun resolveDownloaded(item: Item): Item? {
        val file = item.offline ?: return item
        val header = application.getKey<DownloadObjects.DownloadHeaderCached>(
            DOWNLOAD_HEADER_CACHE, file.parentId.toString()
        ) ?: run { return null }
        val cacheKey = listOf(header.apiName, header.url, file.parentId, file.id,
            file.season, file.episode).joinToString("|")
        val now = System.currentTimeMillis()
        downloadedMappings[cacheKey]?.takeIf { now - it.first < 3_600_000L }
            ?.let { return it.second }

        val detail = try {
            withTimeoutOrNull(8_000L) {
                APIHolder.getApiFromNameNull(header.apiName)?.load(header.url)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val matchedEpisode = ElevateOfflineMedia.matchingEpisode(detail, file)
        val episodeData = if (detail is MovieLoadResponse) detail.dataUrl else matchedEpisode?.data
        // The source's current metadata carries its policy. When a Stremio
        // metadata endpoint cannot be reloaded, never assume permission.
        if (detail == null && Regex("/stremio/[^/]+/meta/").containsMatchIn(header.url)) return null
        val policy = progressPolicy(detail?.syncData, episodeData)
        val collected = ElevateMediaIdentity.collect(
            detail, episodeData, urls = listOf(header.url), episodeFirst = true
        )
        val ids = collected.asMap().toMutableMap()
        var imdbNumbers = if (collected.imdbSeason != null || collected.imdbEpisode != null)
            collected.imdbSeason to collected.imdbEpisode else null
        var recoveredOriginal: String? = null
        if (episodeData == null || ids.isEmpty()) {
            val mapped = ElevateSkipRepository.identityDownloaded(header, file, 0L,
                loadedResponse = detail)
            if (mapped == null && (ElevateOfflineMedia.episodes(detail).isNotEmpty() ||
                    ElevateOfflineMedia.needsLegacyEpisodeMapping(application, file))) return null
            mapped?.let {
                recoveredOriginal = mapped.original
                // When the provider lacks this episode, its title-wide tracker
                // IDs must not override the recovered episode-specific IDs.
                if (episodeData == null) {
                    mapped.kitsu?.let { ids["kitsu"] = it }
                    mapped.mal?.let { ids["mal"] = it }
                    mapped.anilist?.let { ids["anilist"] = it }
                }
                if (imdbNumbers == null && mapped.imdbSeason != null &&
                    mapped.imdbEpisode != null)
                    imdbNumbers = mapped.imdbSeason to mapped.imdbEpisode
                mapped.imdb?.let { ids.putIfAbsent("imdb", it) }
                mapped.tmdb?.let { ids.putIfAbsent("tmdb", it) }
                mapped.kitsu?.let { ids.putIfAbsent("kitsu", it) }
                mapped.mal?.let { ids.putIfAbsent("mal", it) }
                mapped.anilist?.let { ids.putIfAbsent("anilist", it) }
            }
        }
        val extra = runCatching { JSONObject(episodeData.orEmpty()) }.getOrNull()
        val movie = file.tvType in setOf(TvType.Movie, TvType.AnimeMovie) ||
            header.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
            detail?.type in setOf(TvType.Movie, TvType.AnimeMovie)
        val anime = file.tvType in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
            header.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
            detail?.type in setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA) ||
            ids.keys.any { it in ElevateWatchHistoryRules.animePrefixes } ||
            extra?.optBoolean("isAnime") == true
        val urlId = Regex("/meta/(?:movie|series)/([^/?]+)[.]json").find(header.url)
            ?.groupValues?.getOrNull(1)?.let(Uri::decode)
        val resolved = item.copy(
            url = header.url, api = header.apiName, movie = movie,
            season = if (movie) null else file.season,
            episode = if (movie) null else file.episode,
            anime = anime, progressAllowed = policy.first, preferKitsu = policy.second,
            originalAnimeId = recoveredOriginal.takeIf { episodeData == null }
                ?: originalAnimeId(episodeData, collected),
            ids = ids, imdbNumbers = imdbNumbers, urlId = urlId,
            providedMapping = ElevateMediaIdentity.seasonMapping(detail?.syncData, collected,
                imdbNumbers?.first ?: file.season),
            expectedDurationMs = ElevateWatchProgressRules.expectedDurationMs(
                if (movie) (detail as? MovieLoadResponse)?.duration
                else matchedEpisode?.runTime
            ) ?: item.expectedDurationMs
        )
        downloadedMappings[cacheKey] = now to resolved
        if (downloadedMappings.size > 20)
            downloadedMappings.remove(downloadedMappings.keys.first())
        return resolved
    }

    private suspend fun send(report: Report) {
        if (!ElevateFeaturePrefs.enabled(application, ElevateFeature.WATCH_PROGRESS_SYNC)) {
            return
        }
        val item = report.item.offline?.let { resolveDownloaded(report.item) ?: run {
            return
        } } ?: report.item
        if (!ElevateWatchProgressRules.approvedRuntime(report.duration, item.expectedDurationMs)) {
            return
        }
        if (item.progressAllowed == false) {
            return
        }
        val ids = item.ids.toMutableMap()
        val original = item.originalAnimeId?.takeIf {
            it.matches(Regex("(?:kitsu|mal|anilist):[0-9]+"))
        }
        val originalSeason = item.imdbNumbers?.first ?: item.season
        val originalEpisode = item.imdbNumbers?.second ?: item.episode
        val verified = if (item.anime && !item.movie && originalEpisode != null &&
            originalEpisode > 0)
            ElevateAnimeIdResolver.verifiedEpisode(ids["imdb"], originalSeason,
                if (original != null) item.episode ?: originalEpisode else originalEpisode,
                original, "PROGRESS", item.providedMapping,
                requiredIds = if (item.preferKitsu) setOf("kitsu") else if (original == null &&
                    ids["imdb"] == null && ids["tmdb"] == null) setOf("mal") else emptySet()) else null
        if (verified != null) {
            verified.mapping.kitsu?.let { ids["kitsu"] = it }
            verified.mapping.mal?.let { ids["mal"] = it }
            verified.mapping.anilist?.let { ids["anilist"] = it }
        } else if (item.anime && !item.movie && original == null &&
            originalSeason != null && (originalSeason > 1 || originalSeason == 0)) {
            // Unverified title-wide IDs must not preempt original IMDb S/E.
            ids.remove("kitsu"); ids.remove("mal"); ids.remove("anilist")
        }
        if (ids["imdb"]?.matches(Regex("tt[0-9]+")) != true &&
            ids["tmdb"]?.toLongOrNull()?.let { it > 0L } != true) {
            ids["simkl"]?.let { ids.putAll(resolveSimkl(it, item.movie)) }
        }
        val imdb = ids["imdb"]?.takeIf { it.matches(Regex("tt[0-9]+")) }
        val tmdb = ids["tmdb"]?.takeIf { it.toLongOrNull()?.let { n -> n > 0L } == true }
        val anilist = (ids["anilist"] ?: item.urlId?.takeIf { it.startsWith("anilist:") })
            ?.removePrefix("anilist:")?.substringBefore(':')
            ?.takeIf { it.toLongOrNull()?.let { n -> n > 0L } == true }
        if (imdb == null && tmdb == null &&
            ids["kitsu"]?.removePrefix("kitsu:")?.toLongOrNull()?.let { it > 0L } != true &&
            ids["mal"]?.removePrefix("mal:")?.toLongOrNull()?.let { it > 0L } != true) {
            anilist?.let { ElevateAnimeIdResolver.resolve("anilist", it) }?.let { mapped ->
                mapped.kitsu?.let { ids["kitsu"] = it }
                mapped.mal?.let { ids["mal"] = it }
            }
        }
        val kitsu = ids["kitsu"]?.removePrefix("kitsu:")
            ?.takeIf { it.toLongOrNull()?.let { n -> n > 0L } == true }
        val mal = ids["mal"]?.removePrefix("mal:")
            ?.takeIf { it.toLongOrNull()?.let { n -> n > 0L } == true }
        val anime = item.anime
        val originalId = originalPlaybackId(item.url, ids)
        val eligibleKitsu = kitsu?.takeIf { candidate ->
            verified?.mapping?.kitsu == candidate || original == "kitsu:$candidate" ||
                !anime || item.movie
        }
        val eligibleMal = mal?.takeIf { candidate ->
            verified?.mapping?.mal == candidate || original == "mal:$candidate" ||
                !anime || item.movie
        }
        val base = when {
            item.preferKitsu && anime && eligibleKitsu != null -> "kitsu:" + eligibleKitsu
            originalId != null -> originalId
            imdb != null -> imdb
            tmdb != null -> "tmdb:" + tmdb
            eligibleKitsu != null -> "kitsu:" + eligibleKitsu
            eligibleMal != null -> "mal:" + eligibleMal
            else -> item.urlId?.takeIf {
                it.matches(Regex("tt[0-9]+|(?:tmdb|kitsu|mal):[0-9]+"))
            } ?: run {
                return
            }
        }
        val season = if (base.startsWith("kitsu:") || base.startsWith("mal:")) 1
            else (if (base.startsWith("tt")) item.imdbNumbers?.first else null)
                ?: item.season
        val episode = if (base.startsWith("kitsu:") || base.startsWith("mal:"))
            verified?.localEpisode ?: item.episode
            else (if (base.startsWith("tt")) item.imdbNumbers?.second else null)
                ?: item.episode
        val videoId = if (item.movie) base else {
            if (episode == null || episode <= 0 || season == null || season < 0) {
                return
            }
            if (base.startsWith("kitsu:") || base.startsWith("mal:")) base + ":" + episode
            else base + ":" + season + ":" + episode
        }
        val body = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("event", report.event)
            .put("metaId", base)
            .put("videoId", videoId)
            .put("positionMs", report.position)
            .put("durationMs", report.duration)
            .put("ids", JSONObject(ids))
        if (!item.movie) {
            body.put("season", season)
            body.put("episode", episode)
        }
        if (report.event == "stop")
            body.put("played", report.played ?: (report.duration > 0L &&
                report.position.toDouble() / report.duration >= 0.80))
        val type = if (item.movie) "movie" else "series"
        ElevateAniListAudit.event("PROGRESS_SEND", "event=${report.event} video=$videoId season=$season episode=$episode")
        val response = app.post(
            report.target + "/playback/" + type + "/" + Uri.encode(videoId) + ".json",
            headers = mapOf("Content-Type" to "application/json"),
            requestBody = body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()),
            timeout = 15L
        )
        val status = response.code
        ElevateAniListAudit.event("PROGRESS_RESULT", "event=${report.event} video=$videoId code=$status")
        response.okhttpResponse.close()
        if (status !in 200..299) throw IllegalStateException("PROGRESS_HTTP_$status")
    }
}
