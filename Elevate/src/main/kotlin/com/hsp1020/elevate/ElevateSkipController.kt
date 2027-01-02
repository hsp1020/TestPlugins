package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player as Media3Player
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.animeSkipApi
import com.lagradost.cloudstream3.syncproviders.PlainAuthRepo
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.videoskip.SkipStamp
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private fun skipPlaybackId(meta: Any?): Int? = when (meta) {
    is ResultEpisode -> meta.id
    is ExtractorUri -> meta.id
    else -> null
}

/** Keep native skip timestamps and controls; only improve the selected source metadata. */
internal class ElevateSkipController(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val settings = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
    private var activity: FragmentActivity? = null
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var skipButtonTimer: ElevateSkipButtonTimer? = null
    private val skipCallbacks = ElevatePlayerCallbacks()
    private var mediaPlayer: Media3Player? = null
    private var observedRoot: View? = null
    // Mirror the audio selector's cheap late-player attachment fallback.
    private val rootLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        suppressCoreSkip()
        if (fragment?.playerView?.player !== mediaPlayer) refresh()
    }
    // Only check after playback transitions; no permanent 150ms polling.
    private var guardChecksRemaining = 0
    private val skipGuardTick = object : Runnable {
        override fun run() {
            if (fragment == null || model == null) return
            suppressCoreSkip()
            reconcileSelected()
            if (guardChecksRemaining > 0) {
                val delay = when (guardChecksRemaining--) {
                    3 -> 200L
                    2 -> 800L
                    else -> 3_000L
                }
                main.postDelayed(this, delay)
            }
        }
    }
    private fun armSkipGuard() {
        if (fragment == null || model == null) return
        guardChecksRemaining = 3
        main.removeCallbacks(skipGuardTick)
        main.post(skipGuardTick)
    }

    // CloudStream loadLink() can clear the engine's stamps while VM stamps remain
    // unchanged. Restore them once after the new media item is ready.
    private var restorePlayerOnReady = false
    private val restorePlayerStamps = Runnable { reapplyPlayerStamps() }
    private fun requestPlayerStampRestore() {
        restorePlayerOnReady = true
        main.removeCallbacks(restorePlayerStamps)
        main.post(restorePlayerStamps)
    }
    private fun reapplyPlayerStamps() {
        if (!restorePlayerOnReady || !publishedReady || activeKey == null) return
        val host = fragment ?: return
        val vm = model ?: return
        if (vm.state.instance != activeInstance ||
            skipPlaybackId(vm.state.generatorState?.meta) != activeEpisode ||
            mediaPlayer?.playbackState != Media3Player.STATE_READY) return
        reconcileSelected()
        restorePlayerOnReady = false
        host.player.addTimeStamps(published)
    }
    // Nuvio Mobile-style: hide before the first READY, not during rebuffering.
    private var initialLoadCompleted = false
    private var initialLoadInstance = -1
    private var initialLoadEpisode = -1
    private var unobserve: (() -> Unit)? = null
    private var job: Job? = null
    private var generation = 0
    private var activeKey: String? = null
    private var activeDuration = 0L
    private var activeExpectedDuration: Long? = null
    private var activeInstance = -1
    private var activeEpisode = -1
    private var custom = emptyList<VideoSkipStamp>()
    private var published = emptyList<VideoSkipStamp>()
    private var publishedReady = false
    private val coreStampJobField by lazy {
        runCatching {
            PlayerGeneratorViewModel::class.java.getDeclaredField("currentStampJob").apply {
                isAccessible = true
            }
        }.getOrNull()
    }
    private var suppressedCoreJob: Job? = null
    private val autoSkipped = hashSetOf<String>()
    // Preserve explicit Media3 seek origins/destinations, as Nuvio Mobile does.
    // No sampled position-difference heuristic, including for small seeks.
    private var lastManualSeek: Pair<Long, Long>? = null
    private val manualSeekProtected = hashSetOf<String>()
    private var ownSeek: Pair<Long, Long>? = null
    private var polling = false
    // Keep the native MaterialButton and its click/focus/animation handlers intact.
    // Move the touch-layout skip button only; leave the native TV constraints untouched.
    private data class SkipButtonPosition(
        val button: View,
        val topToTop: Int,
        val topToBottom: Int,
        val bottomToTop: Int,
        val bottomToBottom: Int,
        val topMargin: Int,
        val bottomMargin: Int,
        val marginEnd: Int
    )
    private var savedButtonPosition: SkipButtonPosition? = null

    private fun placeNativeSkipButton() {
        // Match GeneratorPlayer.pickLayout(): TV/emulator already uses the native
        // bottom-right layout. Never touch its margins or layout constraints.
        if (isLayout(TV or EMULATOR)) return
        val host = fragment?.playerView ?: return
        val button = host.findViewById<View>(R.id.skip_chapter_button) ?: return
        val bottomBar = host.findViewById<View>(R.id.bottom_player_bar) ?: return
        val params = button.layoutParams as? ConstraintLayout.LayoutParams ?: return
        if (button.parent !== bottomBar.parent) return
        if (savedButtonPosition?.button === button) return
        restoreNativeSkipButton()
        // TV already places the skip button at the lower right with native D-pad
        // navigation. Never override that layout or its original margins.
        if (params.bottomToTop == bottomBar.id) return
        // On touch layouts, bottom_player_bar can change size/translation when
        // controls appear. Anchor to the fixed player surface, never to the bar.
        savedButtonPosition = SkipButtonPosition(
            button, params.topToTop, params.topToBottom, params.bottomToTop,
            params.bottomToBottom, params.topMargin, params.bottomMargin, params.marginEnd
        )
        params.topToTop = ConstraintLayout.LayoutParams.UNSET
        params.topToBottom = ConstraintLayout.LayoutParams.UNSET
        params.bottomToTop = ConstraintLayout.LayoutParams.UNSET
        params.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
        params.topMargin = 0
        // Native touch layout: 30dp seek row + 60dp control row + 10dp
        // bottom margin. Reserve another 24dp above all controls and the
        // progress scrubber, whether they are currently shown or hidden.
        // This is a fixed constraint, not a measured or animated position.
        params.bottomMargin = (124 * button.resources.displayMetrics.density + 0.5f).toInt()
        params.marginEnd = (24 * button.resources.displayMetrics.density + 0.5f).toInt()
        button.layoutParams = params
    }

    private fun restoreNativeSkipButton() {
        val prior = savedButtonPosition ?: return
        savedButtonPosition = null
        val params = prior.button.layoutParams as? ConstraintLayout.LayoutParams ?: return
        params.topToTop = prior.topToTop
        params.topToBottom = prior.topToBottom
        params.bottomToTop = prior.bottomToTop
        params.bottomToBottom = prior.bottomToBottom
        params.topMargin = prior.topMargin
        params.bottomMargin = prior.bottomMargin
        params.marginEnd = prior.marginEnd
        prior.button.layoutParams = params
    }

    private var attachAttempts = 0
    private val attachRetry = object : Runnable {
        override fun run() {
            if (fragment == null || mediaPlayer != null || attachAttempts >= 12) return
            attachAttempts++
            refresh()
            if (mediaPlayer == null) main.postDelayed(this, 300L)
        }
    }

    private fun retryPlayerAttach() {
        if (mediaPlayer != null || fragment == null) return
        attachAttempts = 0
        main.removeCallbacks(attachRetry)
        main.postDelayed(attachRetry, 300L)
    }

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith("AUTO_SKIP_") == true) main.post {

            scheduleAutoSkip()
            skipButtonTimer?.refreshVisibility()
        }
    }
    // CloudStream may bundle a newer Media3 Player.Listener than our compileOnly API.
    // Implementing the interface directly can trigger AbstractMethodError when ExoPlayer
    // invokes a method that does not exist in the compile-time interface version.
    // A proxy handles every runtime callback safely without invoking interface defaults.
    private val playerListener = java.lang.reflect.Proxy.newProxyInstance(
        Media3Player.Listener::class.java.classLoader,
        arrayOf(Media3Player.Listener::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "onPlaybackStateChanged", "onIsPlayingChanged" -> {
                suppressCoreSkip()
                refresh()
                if (method.name == "onPlaybackStateChanged" &&
                    mediaPlayer?.playbackState == Media3Player.STATE_READY) {
                    armSkipGuard()
                    if (restorePlayerOnReady) main.post(restorePlayerStamps)
                }
                skipButtonTimer?.refreshVisibility()
                null
            }
            "onPositionDiscontinuity" -> {
                if (args?.size == 3 &&
                    args[2] == Media3Player.DISCONTINUITY_REASON_SEEK) {
                    val from = (args[0] as? Media3Player.PositionInfo)?.positionMs
                    val to = (args[1] as? Media3Player.PositionInfo)?.positionMs
                    if (from != null && to != null) {

                        suppressCoreSkip()
                        skipButtonTimer?.onPlaybackSeek(from, to)
                        recordSeek(from, to)
                        scheduleAutoSkip()
                    }
                }
                null
            }
            "onMediaItemTransition", "onTimelineChanged", "onPlaybackParametersChanged" -> {
                suppressCoreSkip()
                if (method.name != "onPlaybackParametersChanged") {
                    armSkipGuard()
                    requestPlayerStampRestore()
                }
                refresh()
                skipButtonTimer?.refreshVisibility()
                null
            }
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevateSkipPlayerListener"
            else -> null
        }
    } as Media3Player.Listener
    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: android.view.View,
                                           state: Bundle?) = watch(f)
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = watch(f)
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (f === fragment) detach()
        }
    }

    fun start() {
        settings.registerOnSharedPreferenceChangeListener(preferenceListener)
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }

    fun stop() {
        settings.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        application.unregisterActivityLifecycleCallbacks(this)
        activity?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallbacks)
        detach(restoreTimers = true)
        activity = null
        scope.cancel()
    }

    private fun use(next: FragmentActivity) {
        if (activity === next) return
        activity?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallbacks)
        detach()
        activity = next
        next.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallbacks, true)
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { item ->
                if (item.view != null) watch(item)
                if (item.isAdded) scan(item.childFragmentManager)
            }
        }
        scan(next.supportFragmentManager)
    }

    private fun guardNativeTimers(host: GeneratorPlayer) {
        if (!NativeSkipTimers.available) return
        val target = ElevatePlayerCallbacks.hostOf(host) ?: return
        val installed = skipCallbacks.bind(target) { delegate, method, args ->
            val result = ElevatePlayerCallbacks.forward(delegate, method, args)
            if (method.name == "onTimestamp") NativeSkipTimers.cancel(host)
            result
        }
        if (installed) NativeSkipTimers.cancel(host, restoreLabel = true)
    }

    /**
     * CloudStream loadLink() resets hasRequestedStamps for each new episode.
     * Keep the core lookup suppressed while Unified Skip owns the intervals.
     */
    private fun suppressCoreSkip() {
        val host = fragment ?: return
        val vm = model ?: return
        if (!host.hasRequestedStamps) {
            host.hasRequestedStamps = true

        }
        val coreJob = runCatching { coreStampJobField?.get(vm) as? Job }.getOrNull()
        if (coreJob != null && coreJob !== suppressedCoreJob) {
            suppressedCoreJob = coreJob
            if (coreJob.isActive) {
                coreJob.cancel()

            }
        }
    }

    /** An already in-flight native result may arrive after cancellation. */
    private fun reconcileSelected() {
        val vm = model ?: return
        if (!publishedReady || activeKey == null) return
        val instance = activeInstance
        val episode = activeEpisode
        if (vm.state.instance != instance ||
            skipPlaybackId(vm.state.generatorState?.meta) != episode ||
            vm.state.stamps == published) return

        vm.modifyState {
            if (this.instance != instance ||
                skipPlaybackId(generatorState?.meta) != episode) this else set(published)
        }
    }

    private fun watch(candidate: Fragment) {
        if (candidate !is GeneratorPlayer || !candidate.isAdded || candidate.view == null) return
        if (candidate === fragment) {
            refresh()
            return
        }
        detach()
        fragment = candidate
        observedRoot = candidate.view?.also { it.addOnLayoutChangeListener(rootLayout) }
        placeNativeSkipButton()
        val vm = ViewModelProvider(candidate)[PlayerGeneratorViewModel::class.java]
        model = vm
        guardNativeTimers(candidate)
        suppressCoreSkip()
        armSkipGuard()
        skipButtonTimer = ElevateSkipButtonTimer(candidate, vm,
            { stamp -> suppressNativeSkipButton(stamp) }
        ).also { it.attach() }
        val stampsObserver = Observer<VideoLive<List<VideoSkipStamp>>> { event ->
                if (event != null && event.instance == vm.state.instance) {
                suppressCoreSkip()
                val incoming = event.value

                // Our own LiveData notification is not a native result.
                if (incoming != published) reconcileSelected()
            }
        }
        val linksObserver = Observer<VideoLive<Set<VideoLink>>> {

            armSkipGuard()
            refresh()
            retryPlayerAttach()
        }
        val observerOwner = candidate.viewLifecycleOwner.isolatedElevateOwner()
        vm.currentStamps.observe(observerOwner, stampsObserver)
        vm.currentLinks.observe(observerOwner, linksObserver)
        unobserve = {
            vm.currentStamps.removeObserver(stampsObserver)
            vm.currentLinks.removeObserver(linksObserver)
        }
        refresh()
        retryPlayerAttach()
    }

    private fun detach(restoreTimers: Boolean = false) {
        skipCallbacks.detach()
        main.removeCallbacks(skipGuardTick)
        main.removeCallbacks(restorePlayerStamps)
        guardChecksRemaining = 0
        restorePlayerOnReady = false
        // First unsubscribe: restoring native stamps must not trigger our own observer.
        unobserve?.invoke()
        unobserve = null
        observedRoot?.removeOnLayoutChangeListener(rootLayout)
        observedRoot = null
        generation++
        job?.cancel()
        job = null
        mediaPlayer?.removeListener(playerListener)
        mediaPlayer = null
        initialLoadCompleted = false
        initialLoadInstance = -1
        initialLoadEpisode = -1
        polling = false
        main.removeCallbacks(autoTick)
        main.removeCallbacks(attachRetry)
        attachAttempts = 0
        skipButtonTimer?.dispose()
        skipButtonTimer = null
        restoreNativeSkipButton()
        restoreNative()
        fragment?.hasRequestedStamps = false
        if (restoreTimers) {
            val host = fragment
            val vm = model
            if (host != null && vm != null && host.isAdded && host.view != null) {
                NativeSkipTimers.restore(host, vm.state.stamps)
            }
        }
        model = null
        fragment = null
        activeKey = null
        activeDuration = 0L
        activeExpectedDuration = null
        activeEpisode = -1
        activeInstance = -1
        custom = emptyList()
        published = emptyList()
        publishedReady = false
        autoSkipped.clear()
        manualSeekProtected.clear()
        lastManualSeek = null
        ownSeek = null
        suppressedCoreJob = null
    }

    private fun restoreNative() {
        val vm = model ?: return
        val instance = activeInstance
        val episode = activeEpisode
        if (instance < 0 || activeKey == null) return

        vm.modifyState {
            if (this.instance != instance ||
                skipPlaybackId(generatorState?.meta) != episode ||
                stamps.none { it.source.startsWith("Elevate/") }) this
            else set(emptyList<VideoSkipStamp>())
        }

    }

    private fun refresh() {
        val vm = model ?: return
        val f = fragment ?: return
        guardNativeTimers(f)
        suppressCoreSkip()
        placeNativeSkipButton()
        val nextPlayer = f.playerView?.player
        val state = vm.state
        val nextEpisode = skipPlaybackId(state.generatorState?.meta) ?: -1
        if (nextPlayer !== mediaPlayer || state.instance != initialLoadInstance ||
            nextEpisode != initialLoadEpisode) {
            initialLoadCompleted = false
            initialLoadInstance = state.instance
            initialLoadEpisode = nextEpisode
        }
        val playerChanged = nextPlayer !== mediaPlayer
        if (playerChanged) {
            mediaPlayer?.removeListener(playerListener)
            mediaPlayer = nextPlayer
            nextPlayer?.addListener(playerListener)
            if (nextPlayer != null) {
                armSkipGuard()
                requestPlayerStampRestore()
            }
        }
        if (nextPlayer?.playbackState == Media3Player.STATE_READY) initialLoadCompleted = true
        skipButtonTimer?.attach()
        val gen = state.generatorState ?: return
        val episode = gen.meta as? ResultEpisode
        val offline = gen.meta as? ExtractorUri
        val response = gen.response
        if ((episode == null || response == null) && offline?.parentId == null) return
        val episodeId = skipPlaybackId(gen.meta) ?: return
        // A previously watched duration or metadata is not proof that the
        // current mirror contains the full episode. Wait for actual Media3 duration.
        val duration = nextPlayer?.duration?.takeIf { it > 0L } ?: 0L
        val expected = ElevateWatchProgressRules.playbackDuration(application, offline, response, episode)
        val trace = "${state.instance}:$nextEpisode"
        val identity = if (episode != null && response != null)
            ElevateSkipRepository.identity(response, episode, duration,
                if (state.instance != activeInstance || episodeId != activeEpisode)
                    trace else null) else null
        val key = state.instance.toString() + ":" + episodeId + ":" +
            (identity?.key ?: "download:${offline?.parentId}:${offline?.season}:${offline?.episode}")
        val changed = activeKey != key
        if (changed) {
            generation++
            job?.cancel()
            job = null
            activeInstance = state.instance
            activeEpisode = episodeId
            activeKey = key
            activeDuration = 0L
            custom = emptyList()
            publishedReady = false
            autoSkipped.clear()
            manualSeekProtected.clear()
            lastManualSeek = null
            ownSeek = null
        }
        activeExpectedDuration = expected
        if (!runtimeApproved()) {
            if (changed || activeDuration != 0L || !publishedReady || published.isNotEmpty()) {
                generation++
                job?.cancel()
                job = null
                activeDuration = 0L
                custom = emptyList()
                publish()
            }
            reconcileSelected()
            skipButtonTimer?.refreshVisibility()
            scheduleAutoSkip()
            return
        }
        if (!changed && activeDuration == duration) {
            reconcileSelected()
            if (nextPlayer?.isPlaying == true) tryAutoSkip()
            scheduleAutoSkip()
            skipButtonTimer?.refreshVisibility()
            return
        }

        // Re-select every provider against the actual runtime. The repository
        // keeps raw intervals in memory, so this does not refetch common providers.
        generation++
        job?.cancel()
        val serial = generation
        activeDuration = duration
        custom = emptyList()
        publish()
        job = scope.launch {
            val target = identity ?: offline?.let { file ->
                val header = withContext(Dispatchers.IO) {
                    application.getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE, file.parentId.toString()
                    )
                } ?: return@launch
                ElevateSkipRepository.identityDownloaded(header, file, duration, trace)
            } ?: return@launch
            if (serial != generation || activeKey != key || !runtimeApproved()) return@launch
            val result = ElevateSkipRepository.fetch(target,
                preferLocal = offline != null, trace = trace, expectedDurationMs = expected)
            if (serial != generation || activeKey != key || !runtimeApproved()) return@launch
            custom = result
            publish()
            main.post { refresh() }
        }
    }

    private fun runtimeApproved(): Boolean {
        val player = mediaPlayer ?: return false
        val state = model?.state ?: return false
        return initialLoadCompleted && activeKey != null &&
            state.instance == activeInstance &&
            skipPlaybackId(state.generatorState?.meta) == activeEpisode &&
            ElevateWatchProgressRules.approvedRuntime(player.duration, activeExpectedDuration)
    }

    private fun validForPlayer(stamp: VideoSkipStamp): Boolean {
        val duration = mediaPlayer?.duration ?: return false
        val data = stamp.timestamp
        return data.startMs >= 0L && data.endMs > data.startMs && data.endMs <= duration
    }

    private fun publish() {
        val vm = model ?: return
        val instance = activeInstance
        val episode = activeEpisode
        if (instance < 0 || activeKey == null || vm.state.instance != instance ||
            skipPlaybackId(vm.state.generatorState?.meta) != episode) return
        val combined = if (runtimeApproved())
            ElevateSkipRepository.merge(custom).filter(::validForPlayer)
        else emptyList()

        // Publish ownership before the synchronous VM observer can reconcile.
        published = combined
        publishedReady = true
        if (combined != vm.state.stamps) {
            vm.modifyState {
                if (this.instance != instance || skipPlaybackId(generatorState?.meta) != episode)
                    this else set(combined)
            }
        }
        if (restorePlayerOnReady) main.post(restorePlayerStamps)
        lastManualSeek?.let { protectManualSeek(it.first, it.second) }
        skipButtonTimer?.refreshVisibility()
        if (autoEnabled()) {
            tryAutoSkip()
            scheduleAutoSkip()
        }
    }

    private fun protectManualSeek(from: Long, to: Long) {
        for (stamp in published) {
            val data = stamp.timestamp
            if (from in data.startMs until data.endMs ||
                to in data.startMs until data.endMs) {
                manualSeekProtected.add(stampKey(stamp))
            }
        }
    }

    private fun recordSeek(from: Long, to: Long) {
        val internal = ownSeek?.let { (target, time) ->
            android.os.SystemClock.uptimeMillis() - time < 1500L &&
                kotlin.math.abs(to - target) <= 1200L
        } == true
        ownSeek = null
        if (internal) {
            return
        }
        // Restore/no-op seeks during player setup are not intentional user skips.
        if (!initialLoadCompleted || from == to) {
            return
        }
        lastManualSeek = from to to
        protectManualSeek(from, to)
        skipButtonTimer?.refreshVisibility()
    }

    private fun autoPreference(stamp: VideoSkipStamp): String =
        when (stamp.timestamp.type) {
            com.lagradost.cloudstream3.utils.videoskip.SkipType.Opening,
            com.lagradost.cloudstream3.utils.videoskip.SkipType.Intro,
            com.lagradost.cloudstream3.utils.videoskip.SkipType.MixedOpening -> "AUTO_SKIP_OPENING"
            com.lagradost.cloudstream3.utils.videoskip.SkipType.Recap -> "AUTO_SKIP_RECAP"
            com.lagradost.cloudstream3.utils.videoskip.SkipType.Credits ->
                if (ElevateMediaIdentity.actualMovie(
                        (model?.state?.generatorState?.response?.type
                            ?: (model?.state?.generatorState?.meta as? ExtractorUri)?.tvType) in setOf(
                            TvType.Movie, TvType.AnimeMovie),
                        model?.state?.generatorState?.response,
                        (model?.state?.generatorState?.meta as? ResultEpisode)?.data) ||
                    (model?.state?.generatorState?.meta as? ExtractorUri)?.let {
                        ElevateOfflineMedia.identity(application, it)?.movie
                    } == true) {
                    "AUTO_SKIP_MOVIE_CREDITS"
                } else "AUTO_SKIP_ENDING"
            com.lagradost.cloudstream3.utils.videoskip.SkipType.Preview -> ""
            else -> "AUTO_SKIP_ENDING"
        }

    // Preserve the native manual button even with auto-skip enabled: auto-skip can
    // be ineligible (not playing, unknown duration, late timestamps or failed seek).
    // Hide only before the first READY, never for ordinary rebuffering.
    private fun suppressNativeSkipButton(stamp: VideoSkipStamp?): Boolean =
        !runtimeApproved() || (stamp != null && (stamp !in published || !validForPlayer(stamp)))

    private fun autoEnabled(): Boolean = ElevateSkipPreferences.autoTypes.any { name ->
        settings.getBoolean(name, false)
    }

    private fun scheduleAutoSkip() {
        val enabled = autoEnabled()
        val next = enabled && fragment?.view != null
        polling = next
        main.removeCallbacks(autoTick)
        if (!next) {
            return
        }
        val delay = nextAutoDelay()
        if (delay != null) main.postDelayed(autoTick, delay)
    }

    private fun nextAutoDelay(): Long? {
        val player = mediaPlayer ?: run {
            return null
        }
        if (!player.isPlaying || !runtimeApproved()) {
            return null
        }
        if (published.isEmpty()) {
            return null
        }
        val now = player.currentPosition
        val upcoming = published.asSequence()
            .filter { settings.getBoolean(autoPreference(it), false) }
            .filter { stampKey(it) !in autoSkipped && stampKey(it) !in manualSeekProtected }
            .filter { validForPlayer(it) && it.timestamp.endMs > now }
            .map { it.timestamp.startMs }
            .minOrNull() ?: run {
                return null
            }
        if (upcoming <= now) {
            return 650L
        }
        val speed = player.playbackParameters.speed.coerceAtLeast(0.1f)
        val delta = ((upcoming - now) / speed).toLong()
        return (delta - 100L).coerceIn(150L, 60_000L)
    }

    private val autoTick = object : Runnable {
        override fun run() {
            if (!polling) return
            tryAutoSkip()
            main.removeCallbacks(this)
            if (polling) nextAutoDelay()?.let { main.postDelayed(this, it) }
        }
    }

    private fun tryAutoSkip() {
        val player = mediaPlayer ?: run {
            return
        }
        val vm = model ?: run {
            return
        }
        if (vm.state.instance != activeInstance ||
            skipPlaybackId(vm.state.generatorState?.meta) != activeEpisode) {
            return
        }
        if (published.isEmpty()) {
            return
        }
        if (!runtimeApproved()) {
            return
        }
        val current = player.currentPosition
        val active = published.firstOrNull {
            validForPlayer(it) && current >= it.timestamp.startMs && current < it.timestamp.endMs
        } ?: run {
            return
        }
        if (!settings.getBoolean(autoPreference(active), false)) {
            return
        }
        val key = stampKey(active)
        if (key in manualSeekProtected) {
            return
        }
        if (key in autoSkipped) {
            return
        }
        if (!player.isPlaying) {
            return
        }
        val stamp = active.timestamp
        if (player.duration <= stamp.endMs) {
            return
        }
        val target = stamp.endMs.coerceAtMost(player.duration - 1L)
        if (target > current && target > 0L && autoSkipped.add(key)) {

            ownSeek = target to android.os.SystemClock.uptimeMillis()
            player.seekTo(target)
            fragment?.context?.let { ctx ->
                val totalSeconds = target / 1000L
                val clock = if (totalSeconds >= 3600L) {
                    java.lang.String.format(java.util.Locale.ROOT, "%d:%02d:%02d",
                        totalSeconds / 3600L, (totalSeconds / 60L) % 60L, totalSeconds % 60L)
                } else {
                    java.lang.String.format(java.util.Locale.ROOT, "%02d:%02d",
                        totalSeconds / 60L, totalSeconds % 60L)
                }
                val localizedLabel = active.uiText.asString(ctx)
                val toastMessage: String = "${localizedLabel} → ${clock}"
                CommonActivity.showToast(fragment?.activity, toastMessage, android.widget.Toast.LENGTH_SHORT)
            }
        }
    }

    override fun onActivityResumed(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::use)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (this.activity === activity) {
            this.activity?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallbacks)
            detach()
            this.activity = null
        }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}

internal object ElevateSkipPreferences {
    val autoTypes = listOf("AUTO_SKIP_OPENING", "AUTO_SKIP_ENDING", "AUTO_SKIP_RECAP",
        "AUTO_SKIP_MOVIE_CREDITS")
}

/** Cancel the new core timers without touching the native button or preferences. */
private object NativeSkipTimers {
    private fun method(name: String) = runCatching {
        GeneratorPlayer::class.java.getDeclaredMethod(name).apply { isAccessible = true }
    }.getOrNull()

    private val cancelAuto by lazy { method("cancelAutoSkipCountdown") }
    private val cancelHide by lazy { method("cancelHideSkipButton") }
    private val shownField by lazy {
        runCatching {
            GeneratorPlayer::class.java.getDeclaredField("shownTimestamp").apply { isAccessible = true }
        }.getOrNull()
    }
    val available: Boolean get() = cancelAuto != null || cancelHide != null

    private fun shown(host: GeneratorPlayer): VideoSkipStamp? =
        runCatching { shownField?.get(host) as? VideoSkipStamp }.getOrNull()

    fun cancel(host: GeneratorPlayer, restoreLabel: Boolean = false) {
        if (!available) return
        runCatching { cancelAuto?.invoke(host) }
        runCatching { cancelHide?.invoke(host) }
        if (restoreLabel) {
            // Taking ownership mid-countdown must not leave a countdown label.
            val stamp = shown(host) ?: return
            val button = host.playerView?.findViewById<TextView>(R.id.skip_chapter_button) ?: return
            button.text = stamp.uiText.asString(button.context)
        }
    }

    fun restore(host: GeneratorPlayer, stamps: List<VideoSkipStamp>) {
        if (!available) return
        val stamp = shown(host) ?: return
        val position = host.playerView?.player?.currentPosition
        host.onTimestamp(null)
        if (position != null && stamp in stamps &&
            position >= stamp.timestamp.startMs && position < stamp.timestamp.endMs &&
            !stamp.source.startsWith("Elevate/")) host.onTimestamp(stamp)
    }
}

/**
 * Nuvio-style timeout indicator on the existing CloudStream skip button.
 *
 * The core calls onTimestamp(...) to show this button, then schedules a 6-second hide.
 * The first native width expansion is an event we can observe without polling frames.
 * Invalidating its public skipIndex cancels only the pending native hide; a 10-second
 * countdown takes over, without replacing the button, click handling or D-pad focus.
 */
internal class ElevateSkipButtonTimer(
    private val fragment: GeneratorPlayer,
    private val model: PlayerGeneratorViewModel,
    private val shouldHide: (com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp?) -> Boolean
) {
    private val main = Handler(Looper.getMainLooper())
    private var button: View? = null
    private var originalAlpha = 1f
    private var originalEnabled = true
    private var originalFocusable = true
    private var originalAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var indicator: FrameLayout? = null
    private var fill: View? = null
    private var active = false
    private var elapsedMs = 0L
    private var lastTickMs = 0L
    private var intervalKey: String? = null
    private var autoHidden = false
    private var hiddenByTimer = false
    private var lastRestoreAtMs = 0L
    private var lastNativeHideAtMs = 0L
    private var tickQueued = false
    private var completedManualKey: String? = null
    private var manualPendingKey: String? = null
    private var manualPendingAtMs = 0L

    // Preserve CloudStream's existing click handler; this runs immediately
    // before the native SkipCurrentChapter seek starts.
    private fun markManualSkip() {
        val stamp = currentInterval() ?: return
        if (shouldHide(stamp)) return


        completedManualKey = stampKey(stamp)
        manualPendingKey = completedManualKey
        manualPendingAtMs = SystemClock.uptimeMillis()
        // Do NOT disable the view or start a close animation inside ACTION_UP.
        // CloudStream's native performClick must still execute SkipCurrentChapter.
        fragment.skipIndex++
    }

    fun onPlaybackSeek(from: Long, to: Long) {

        val stamps = model.state.stamps
        val returned = stamps.firstOrNull {
            to >= it.timestamp.startMs && to < it.timestamp.endMs
        }
        if (to < from && returned != null) {
            completedManualKey = null
            manualPendingKey = null
            manualPendingAtMs = 0L
            // Preserve the countdown when seeking backward within the same interval.
            val previous = stamps.firstOrNull {
                from >= it.timestamp.startMs && from < it.timestamp.endMs
            }
            if (previous != returned) {
                active = false
                intervalKey = null
            }
        } else if (manualPendingKey != null) {
            val started = model.state.stamps.firstOrNull { stampKey(it) == manualPendingKey }
            if (started == null || to < started.timestamp.endMs - 1000L) {
                completedManualKey = null
            }
            manualPendingKey = null
            manualPendingAtMs = 0L
        }
        refreshVisibility()
    }

    private fun queueTick(delayMs: Long = 0L) {
        if (tickQueued || button == null) return
        tickQueued = true
        main.postDelayed(tick, delayMs)
    }

    private fun dp(value: Float): Int =
        (value * (button?.resources?.displayMetrics?.density ?: 1f) + 0.5f).toInt()

    private fun isSuppressed(): Boolean = shouldHide(currentInterval())

    /** Suppression affects interaction, not the native six-second display timer. */
    fun refreshVisibility() {
        val b = button ?: return
        val stamp = currentInterval()
        val suppressed = isSuppressed() || (stamp != null && stampKey(stamp) == completedManualKey)
        val alpha = if (suppressed) 0f else originalAlpha
        if (b.alpha != alpha) b.alpha = alpha
        val enabled = !suppressed && originalEnabled
        if (b.isEnabled != enabled) b.isEnabled = enabled
        val focusable = !suppressed && originalFocusable
        if (b.isFocusable != focusable) b.isFocusable = focusable
        val accessibility = if (suppressed) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else originalAccessibility
        if (b.importantForAccessibility != accessibility) b.importantForAccessibility = accessibility
        if (suppressed && b.hasFocus()) b.clearFocus()
        if (suppressed) indicator?.visibility = View.GONE
        // Do not restart or cancel the countdown on the native button's layout
        // transitions: CloudStream animates its width for 500ms.
        queueTick()
    }

    private fun showNative(stamp: com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp,
                           now: Long): Boolean {
        val b = button ?: return false
        // The native hide animator's onEnd sets GONE even when cancelled.
        // Never reopen during that animation; wait for its callback to finish.
        if (now - lastNativeHideAtMs < NATIVE_ANIMATION_MS + 100L ||
            now - lastRestoreAtMs < NATIVE_ANIMATION_MS + 100L) return false
        lastRestoreAtMs = now
        // CloudStream's timestampShowState can remain true even after a stale
        // hide-animation onEnd makes the view GONE. Normalize that state first.
        fragment.onTimestamp(stamp)
        NativeSkipTimers.cancel(fragment)
        // Cancel the core's independent 6-second delayed hide; Elevate's
        // countdown is authoritative for this active interval.
        fragment.skipIndex++
        if (b.alpha != originalAlpha) b.alpha = originalAlpha
        return b.visibility == View.VISIBLE
    }

    private val tick = object : Runnable {
        override fun run() {
            tickQueued = false
            val b = button ?: return
            if (fragment.view == null) return
            val now = SystemClock.uptimeMillis()
            if (manualPendingKey != null &&
                now - manualPendingAtMs >= 1500L) {
                manualPendingKey = null
                completedManualKey = null
                manualPendingAtMs = 0L
            }
            val stamp = currentInterval()
            if (stamp == null || isSuppressed() || stampKey(stamp) == completedManualKey) {
                if (active) {
                    reset()
                    // Only clear when this interval was actually ours.
                    fragment.onTimestamp(null)
                }
                queueTick(IDLE_UPDATE_MS)
                return
            }

            val data = stamp.timestamp
            val key = "${data.type}:${data.startMs}:${data.endMs}"
            if (!active || intervalKey != key) {
                active = true
                intervalKey = key
                elapsedMs = 0L
                autoHidden = false
                hiddenByTimer = false
                lastRestoreAtMs = 0L
                lastTickMs = now
                fill?.scaleX = 0f
                // Invalidate any native six-second runnable already posted.
                fragment.skipIndex++
            }

            // GeneratorPlayer.onTimestamp() posts a six-second runnable which
            // captures skipIndex. Core can post another runnable at ANY point
            // while the chapter is active. Keep its snapshot stale before it
            // executes, instead of trying to restore the button afterwards.
            // This mutates only an Int: no layout, player or coroutine work.
            fragment.skipIndex++

            val controlsVisible = fragment.isUIShowing()
            if (!controlsVisible && !autoHidden) {
                elapsedMs += (now - lastTickMs).coerceAtLeast(0L)
                if (elapsedMs >= HIDE_TIMEOUT_MS) autoHidden = true
            }
            lastTickMs = now
            val shouldShow = !autoHidden || controlsVisible
            if (shouldShow) {
                // This also restores the button when controls open after the
                // 10-second timeout, matching Nuvio's (!autoHidden || controls).
                val wasHiddenByUs = hiddenByTimer
                hiddenByTimer = false
                if (wasHiddenByUs && controlsVisible && !showNative(stamp, now)) {
                    // Keep retry eligibility while the 500ms hide animation
                    // is finishing; a single premature attempt is not enough.
                    hiddenByTimer = true
                }
                if (b.alpha != originalAlpha) b.alpha = originalAlpha
                indicator?.visibility =
                    if (controlsVisible || autoHidden) View.GONE else View.VISIBLE
                indicator?.alpha = if (controlsVisible) 0f else 1f
                fill?.scaleX =
                    (elapsedMs / HIDE_TIMEOUT_MS.toFloat()).coerceIn(0f, 1f)
            } else {
                indicator?.visibility = View.GONE
                if (!hiddenByTimer ||
                    (b.visibility == View.VISIBLE && b.width > dp(25f) &&
                        now - lastNativeHideAtMs >= NATIVE_ANIMATION_MS + 100L)) {
                    hiddenByTimer = true
                    lastNativeHideAtMs = now
                    fragment.onTimestamp(null)
                }
            }
            queueTick(UPDATE_MS)
        }
    }

    private fun currentInterval(): com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp? {
        val position = fragment.playerView?.player?.currentPosition ?: return null
        if (position < 0L) return null
        return model.state.stamps.firstOrNull {
            val stamp = it.timestamp
            position >= stamp.startMs && position < stamp.endMs
        }
    }

    fun attach() {
        val host = fragment.playerView ?: return
        val next = host.findViewById<View>(R.id.skip_chapter_button) ?: return
        if (next === button) return
        dispose()
        val parent = next.parent as? ConstraintLayout ?: return
        button = next
        originalAlpha = next.alpha
        originalEnabled = next.isEnabled
        originalFocusable = next.isFocusable
        originalAccessibility = next.importantForAccessibility

        val strip = FrameLayout(next.context).apply {
            id = View.generateViewId()
            isClickable = false
            isFocusable = false
            visibility = View.GONE
            elevation = next.elevation + dp(2f)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(2f).toFloat()
            }
            clipToOutline = true
        }
        strip.addView(View(next.context).apply {
            setBackgroundColor(Color.argb(38, 255, 255, 255))
        }, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val progress = View(next.context).apply {
            pivotX = 0f
            scaleX = 0f
            setBackgroundColor(Color.argb(217, 30, 30, 30))
        }
        strip.addView(progress, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val params = ConstraintLayout.LayoutParams(0, dp(3f)).apply {
            startToStart = next.id
            endToEnd = next.id
            bottomToBottom = next.id
        }
        parent.addView(strip, params)
        indicator = strip
        fill = progress
        next.setOnTouchListener { v, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP && v.isPressed) markManualSkip()
            false
        }
        next.setOnKeyListener { _, code, event ->
            if (event.action == KeyEvent.ACTION_UP && (code == KeyEvent.KEYCODE_DPAD_CENTER ||
                code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                markManualSkip()
            }
            false
        }
        refreshVisibility()
    }

    private fun reset() {
        active = false
        autoHidden = false
        hiddenByTimer = false
        elapsedMs = 0L
        lastTickMs = 0L
        lastRestoreAtMs = 0L
        lastNativeHideAtMs = 0L
        intervalKey = null
        indicator?.visibility = View.GONE
    }

    fun dispose() {
        reset()
        val previous = button
        main.removeCallbacks(tick)
        completedManualKey = null
        manualPendingKey = null
        manualPendingAtMs = 0L
        tickQueued = false
        previous?.setOnTouchListener(null)
        previous?.setOnKeyListener(null)
        previous?.alpha = originalAlpha
        previous?.isEnabled = originalEnabled
        previous?.isFocusable = originalFocusable
        previous?.importantForAccessibility = originalAccessibility
        (indicator?.parent as? ViewGroup)?.removeView(indicator)
        button = null
        indicator = null
        fill = null
    }

    companion object {
        private const val HIDE_TIMEOUT_MS = 10_000L
        private const val UPDATE_MS = 125L
        private const val IDLE_UPDATE_MS = 300L
        private const val NATIVE_ANIMATION_MS = 550L
    }
}

private fun stampKey(stamp: VideoSkipStamp): String =
    "${stamp.source}:${stamp.timestamp.type}:${stamp.timestamp.startMs}:${stamp.timestamp.endMs}"

/** Independent from StremioC; all identifiers originate in CloudStream response metadata. */
internal object ElevateSkipRepository {
    private const val DAY = 86_400_000L
    private const val MISS = 900_000L
    private val imdbPattern = Regex("^tt[0-9]+$")
    internal data class Identity(
        val imdb: String?, val tmdb: String?, val mal: String?, val anilist: String?,
        val kitsu: String?, val season: Int?, val episode: Int, val anime: Boolean,
        val movie: Boolean, val duration: Long, val absoluteEpisode: Int?,
        val simkl: String? = null, val original: String? = null,
        val imdbSeason: Int? = null, val imdbEpisode: Int? = null,
        val episodeMal: String? = null, val episodeAniList: String? = null,
        val singleSeason: Boolean = false,
        val providedMapping: ElevateAnimeIdResolver.Mapping? = null,
        // Only the remote lookup changes; local per-file cache coordinates remain.
        val fileListMovie: Boolean = false
    ) {
        val key: String
            get() = listOf(imdb, tmdb, mal, anilist, kitsu, simkl, original,
                season, episode, anime, movie, imdbSeason, imdbEpisode,
                episodeMal, episodeAniList, singleSeason).joinToString("|")
    }
    // Bounded cache stores identifiers only, never full provider responses.
    private val offlineIds = LinkedHashMap<String, Timed<Identity?>>(24)
    private data class Timed<T>(val data: T, val until: Long)
    private data class ReleaseStamps(val duration: Long, val data: List<VideoSkipStamp>)
    private data class CachedStamps(
        val intro: List<VideoSkipStamp>, val ani: List<VideoSkipStamp>,
        val anime: List<VideoSkipStamp>, val theIntroIdentity: Identity?,
        val releases: List<ReleaseStamps>, val until: Long,
        val releaseRefetched: Boolean = false
    )
    private val resultCache = ConcurrentHashMap<String, CachedStamps>()
    private const val RELEASE_DIFFERENCE_MS = 60_000L
    private fun sameRelease(a: Long, b: Long): Boolean =
        a == b || (a > 0L && b > 0L && kotlin.math.abs(a - b) < RELEASE_DIFFERENCE_MS)

    private fun JSONObject.nonEmpty(key: String): String? =
        optString(key).trim().takeUnless { it.isEmpty() || it == "null" }
    private fun JSONObject.node(key: String): JSONObject? = optJSONObject(key)

    fun identity(response: LoadResponse, episode: ResultEpisode, duration: Long,
        trace: String? = null): Identity {
        val ids = ElevateMediaIdentity.collect(response, episode.data, episodeFirst = true)
        val episodeIds = ElevateMediaIdentity.collect(episodeData = episode.data)
        val singleSeason = (response as? com.lagradost.cloudstream3.TvSeriesLoadResponse)
            ?.episodes?.mapNotNull { it.season }?.distinct()?.size == 1
        val nativeMovie = response.type in setOf(TvType.Movie, TvType.AnimeMovie) ||
            episode.tvType in setOf(TvType.Movie, TvType.AnimeMovie)
        val movie = ElevateMediaIdentity.actualMovie(nativeMovie, response, episode.data)
        val fileListMovie = movie && !nativeMovie
        return Identity(ids.imdb, ids.tmdb, ids.mal, ids.anilist, ids.kitsu,
            episode.season ?: ids.imdbSeason, episode.episode,
            ElevateMediaIdentity.anime(response, episode, ids, traceFeature = "SKIP_ONLINE",
                cachedSourceAnime = {
                    !movie && ElevateAnimeIdResolver.cachedSourceKitsuEpisode(
                        ids.imdb, ids.imdbSeason ?: episode.season, ids.imdbEpisode ?: episode.episode,
                        response.syncData["metadata_kitsu_imdb_episodes"])
                }),
            movie, duration, episode.totalEpisodeIndex, ids.simkl, ids.original,
            ids.imdbSeason, ids.imdbEpisode, episodeIds.mal, episodeIds.anilist,
            singleSeason, if (fileListMovie) null else
                ElevateMediaIdentity.seasonMapping(response.syncData, ids, ids.imdbSeason ?: episode.season),
            fileListMovie = fileListMovie)
    }

    fun titleIdentity(response: LoadResponse, movie: Boolean, anime: Boolean): Identity? {
        val ids = ElevateMediaIdentity.collect(response)
        if (ids.asMap().isEmpty()) return null
        return Identity(ids.imdb, ids.tmdb, ids.mal, ids.anilist, ids.kitsu,
            null, 0, anime, movie, 0L, null, ids.simkl, ids.original)
    }

    suspend fun identityDownloaded(
        header: DownloadObjects.DownloadHeaderCached, file: ExtractorUri, duration: Long,
        trace: String? = null, loadedResponse: LoadResponse? = null,
        detailAttempted: Boolean = false
    ): Identity? {
        val type = file.tvType ?: header.type
        val ctx = CloudStreamApp.context
        ctx?.let {
            ElevateOfflineMedia.identity(it, file)?.let { saved ->
                if (saved.movie || loadedResponse == null ||
                    !ElevateMediaIdentity.actualMovie(false, loadedResponse,
                        ElevateOfflineMedia.matchingEpisode(loadedResponse, file)?.data)) {
                    return saved.copy(season = file.season ?: saved.season,
                        episode = file.episode ?: saved.episode, duration = duration,
                        fileListMovie = saved.movie && type !in setOf(TvType.Movie, TvType.AnimeMovie))
                }
            }
        }
        val key = listOf(header.apiName, header.url, file.parentId, file.id,
            file.season, file.episode).joinToString("|")
        val now = System.currentTimeMillis()
        if (loadedResponse == null) {
            val cached = synchronized(offlineIds) { offlineIds[key]?.takeIf { it.until > now } }
            if (cached != null) return cached.data?.copy(duration = duration)
        }
        val directImdb = header.url.substringBefore(':').takeIf { imdbPattern.matches(it) }
        val response = loadedResponse ?: if (detailAttempted || directImdb != null || header.url.isBlank()) null else {
            val provider = APIHolder.getApiFromNameNull(header.apiName)
            try {
                if (provider == null) null else withContext(Dispatchers.IO) {
                    withTimeoutOrNull(8_000L) { provider.load(header.url) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val episodes = ElevateOfflineMedia.episodes(response)
        val matched = ElevateOfflineMedia.matchingEpisode(response, file)
        val nativeMovie = type in setOf(TvType.Movie, TvType.AnimeMovie)
        val movie = ElevateMediaIdentity.actualMovie(nativeMovie, response, matched?.data)
        if (!nativeMovie && matched == null && (episodes.isNotEmpty() ||
                (ctx != null && ElevateOfflineMedia.needsLegacyEpisodeMapping(ctx, file)))) return null
        val data = (response as? com.lagradost.cloudstream3.MovieLoadResponse)?.dataUrl
            ?.takeIf { movie } ?: matched?.data
        val collected = ElevateMediaIdentity.collect(response, data,
            urls = listOf(header.url), episodeFirst = true)
            .merge(ElevateMediaIdentity.Ids(imdb = directImdb))
        val title = ctx?.let { ElevateOfflineMedia.titleIdentity(it, header.id) }
        val common = if (response == null && title != null) collected.merge(
            ElevateMediaIdentity.Ids(title.imdb, title.tmdb, title.mal, title.anilist,
                title.kitsu, title.simkl, title.original)) else collected
        val ids = if (common.simkl != null &&
            (!common.animeIds || common.imdb == null && common.tmdb == null))
            ElevateMediaIdentity.enrichSimkl(common, movie) else common
        val episodeIds = ElevateMediaIdentity.collect(episodeData = data)
        val anime = ElevateMediaIdentity.anime(response, null, ids, extraType = type,
            cachedAnime = ctx?.let { ElevateOfflineMedia.anime(it, header.id) }, extraEpisodeData = data,
            traceFeature = "SKIP_OFFLINE")
        val fileListMovie = movie && !nativeMovie
        val found = if (ids.asMap().isEmpty()) null else Identity(
            ids.imdb, ids.tmdb, ids.mal, ids.anilist, ids.kitsu,
            file.season ?: matched?.season ?: ids.imdbSeason, file.episode ?: 0,
            anime, movie, 0L, null, ids.simkl, ids.original, ids.imdbSeason,
            ids.imdbEpisode, episodeIds.mal, episodeIds.anilist,
            episodes.mapNotNull { it.season }.distinct().size == 1,
            if (fileListMovie) null else ElevateMediaIdentity.seasonMapping(response?.syncData, ids, ids.imdbSeason ?: file.season),
            fileListMovie = fileListMovie
        )
        synchronized(offlineIds) {
            offlineIds[key] = Timed(found, now + if (found != null) DAY else MISS)
            if (offlineIds.size > 24) offlineIds.remove(offlineIds.keys.first())
        }
        if (ctx != null && found != null) {
            if (movie || matched != null) file.id?.let {
                ElevateOfflineMedia.putIdentity(ctx, header.id, it, found)
            }
            if (response != null) titleIdentity(response, movie, anime)?.let {
                ElevateOfflineMedia.putTitleIdentity(ctx, header.id, it)
            }
            if (found.anime) ElevateOfflineMedia.putAnime(ctx, header.id, true)
        }
        return found?.copy(duration = duration)
    }

    /** Resolve ambiguous offline TvSeries using existing cached IDs and AIOStreams mapping. */
    suspend fun isDownloadedAnime(
        header: DownloadObjects.DownloadHeaderCached, file: ExtractorUri
    ): Boolean? {
        val animeTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
        if (file.tvType in animeTypes || header.type in animeTypes) return true
        CloudStreamApp.context?.let { ctx ->
            ElevateOfflineMedia.anime(ctx, header.id)?.let { return it }
        }
        val identity = identityDownloaded(header, file, 0L) ?: return null
        if (identity.anime) return true
        // AIOStreams maps anime identities; it is not a generic title classifier.
        if (identity.imdb == null && identity.mal == null &&
            identity.anilist == null && identity.kitsu == null) return false
        val match = withTimeoutOrNull(8_000L) {
            mapped(identity.copy(anime = true), "")
        }
        return match?.let { it.mal != null || it.anilist != null } == true
    }

    private suspend fun request(url: String, trace: String? = null, source: String? = null): JSONObject? =
        try {
            val response = app.get(url, timeout = 7L)
            val status = response.code
            val raw = response.text
            if (status in 200..299) JSONObject(raw) else null
        } catch (ex: CancellationException) { throw ex }
          catch (ex: Exception) {
              null
          }

    private suspend fun mapped(
        i: Identity, trace: String
    ): ElevateAnimeIdResolver.EpisodeMapping? {
        if (!i.anime || i.fileListMovie) {
            return null
        }

        val original = i.original?.takeIf {
            it.matches(Regex("(?:${ElevateMediaIdentity.animePrefixPattern}):[0-9]+"))
        }
        val result = if (i.imdb != null) {
            ElevateAnimeIdResolver.verifiedEpisode(i.imdb,
                i.imdbSeason ?: i.season, i.imdbEpisode ?: i.episode,
                original, "SKIP", i.providedMapping, requiredIds = setOf("mal", "anilist"))?.let { verified ->
                val m = verified.mapping
                ElevateAnimeIdResolver.EpisodeMapping(m.mal, m.anilist,
                    verified.localEpisode, m.kitsu,
                    m.imdbSeason ?: m.tvdbSeason ?: m.tmdbSeason,
                    m.episodeImdb, m.tmdb, m.imdbSeason, m.tmdbSeason, m.tmdbFromEpisode)
            }
        } else when (i.original?.substringBefore(':')) {
            "kitsu" -> ElevateAnimeIdResolver.resolveEpisode(
                null, null, null, i.kitsu, i.season, i.episode, trace)
            "mal" -> ElevateAnimeIdResolver.resolveEpisode(
                null, i.mal, null, null, i.season, i.episode, trace)
            "anilist" -> ElevateAnimeIdResolver.resolveEpisode(
                null, null, i.anilist, null, i.season, i.episode, trace)
            else -> ElevateAnimeIdResolver.resolveEpisode(
                null, i.mal, i.anilist, i.kitsu, i.season, i.episode, trace)
        }
        return result
    }

    // Provider season numbering is independent of the original Stremio episode numbering.
    private fun introDbIdentity(i: Identity, mapping: ElevateAnimeIdResolver.EpisodeMapping?): Identity {
        if (!i.anime || i.movie) return i
        if (i.imdbSeason != null && i.imdbEpisode != null)
            return i.copy(season = i.imdbSeason, episode = i.imdbEpisode)
        // An independent anime ID is not evidence of the corresponding IMDb S/E.
        if (i.original?.substringBefore(':') in ElevateMediaIdentity.animePrefixes)
            return i.copy(imdb = null)
        if (mapping == null || mapping.imdb == null ||
            mapping.imdb != i.imdb || mapping.imdbSeason == null) return i
        // Local AniList/Kitsu E is never an IMDb episode number.
        return i.copy(season = mapping.imdbSeason)
    }

    private fun theIntroDbIdentity(i: Identity, mapping: ElevateAnimeIdResolver.EpisodeMapping?): Identity {
        if (i.tmdb == null) return introDbIdentity(i, mapping)
        if (!i.anime || i.movie) return i
        if (mapping == null || mapping.tmdb != i.tmdb ||
            mapping.tmdbSeason == null || mapping.tmdbFromEpisode == null) {
            // Never query a displayed anime season against an unrelated TMDB work.
            return introDbIdentity(i, mapping).copy(tmdb = null)
        }
        val mappedEpisode = mapping.tmdbFromEpisode.toLong() + mapping.episode - 1L
        if (mappedEpisode !in 1L..Int.MAX_VALUE.toLong()) return i
        return i.copy(season = mapping.tmdbSeason, episode = mappedEpisode.toInt())
    }

    private fun category(type: SkipType): String = when (type) {
        SkipType.Opening, SkipType.Intro, SkipType.MixedOpening -> "opening"
        SkipType.Ending, SkipType.Credits, SkipType.MixedEnding -> "ending"
        SkipType.Recap -> "recap"
        SkipType.Preview -> "preview"
    }
    private fun valid(stamp: SkipStamp, duration: Long): Boolean =
        stamp.startMs >= 0 && stamp.endMs > stamp.startMs &&
            (duration <= 0L || stamp.startMs < duration && stamp.endMs <= duration)

    /** Nuvio: first segment per category, in provider priority order. */
    private fun choose(vararg groups: List<VideoSkipStamp>): List<VideoSkipStamp> {
        val result = LinkedHashMap<String, VideoSkipStamp>()
        for (group in groups) for (stamp in group) {
            result.putIfAbsent(category(stamp.timestamp.type), stamp)
        }
        return result.values.sortedBy { it.timestamp.startMs }
    }

    fun merge(elevate: List<VideoSkipStamp>): List<VideoSkipStamp> = choose(elevate)

    // Store raw provider endpoints separately from the current player's duration.
    // Long.MAX_VALUE is a private open-ended marker and never reaches the player.
    private fun stamps(source: String, intervals: List<SkipStamp>): List<VideoSkipStamp> =
        intervals.filter { valid(it, 0L) }.map {
            VideoSkipStamp(it, false, "Elevate/" + source)
        }

    private fun project(source: List<VideoSkipStamp>, i: Identity): List<VideoSkipStamp> =
        source.mapNotNull { raw ->
            val stamp = raw.timestamp
            val end = if (stamp.endMs == Long.MAX_VALUE) i.duration else stamp.endMs
            val adjusted = SkipStamp(stamp.type, stamp.startMs, end)
            if (!valid(adjusted, i.duration)) null else {
                // Do not allow next-episode skipping over a possible post-credit scene.
                val trailing = i.duration - end
                VideoSkipStamp(adjusted, !i.movie && i.duration > 0L &&
                    trailing in 0L..5_000L, raw.source)
            }
        }

    private fun selected(cached: CachedStamps, i: Identity): List<VideoSkipStamp> {
        val release = cached.releases.firstOrNull { sameRelease(it.duration, i.duration) }
        return choose(project(cached.intro, i), project(cached.ani, i),
            project(cached.anime, i), project(release?.data.orEmpty(), i))
    }

    private fun JSONObject.segment(name: String, type: SkipType): SkipStamp? {
        val obj = node(name) ?: return null
        val start = if (obj.has("start_ms") && !obj.isNull("start_ms")) obj.optLong("start_ms")
            else (obj.optDouble("start_sec", Double.NaN) * 1000).toLong()
        val end = if (obj.has("end_ms") && !obj.isNull("end_ms")) obj.optLong("end_ms")
            else (obj.optDouble("end_sec", Double.NaN) * 1000).toLong()
        return SkipStamp(type, start, end).takeIf { start >= 0 && end > start }
    }

    private suspend fun introDb(i: Identity, trace: String): List<VideoSkipStamp> {
        val imdb = i.imdb ?: run {

            return emptyList()
        }
        if (!i.movie && i.season == null) {

            return emptyList()
        }
        val args = if (i.movie) "&is_movie=true"
            else "&season=" + i.season + "&episode=" + i.episode

        val root = request("https://api.introdb.app/segments?imdb_id=" + imdb + args,
            trace, "IntroDb")
            ?: run {

                return emptyList()
            }
        val postCredits = if (i.movie) root.segment("post_credits", SkipType.Credits) else null
        val credits = root.segment("outro", if (i.movie) SkipType.Credits else SkipType.Ending)
            ?.let { seg ->
                if (postCredits != null && postCredits.startMs > seg.startMs) {
                    seg.copy(endMs = postCredits.startMs)
                } else seg
            }
        val result = stamps("IntroDb", listOfNotNull(
            if (i.movie) null else root.segment("intro", SkipType.Opening),
            if (i.movie) null else root.segment("recap", SkipType.Recap),
            credits
        ))

        return result
    }

    private suspend fun theIntroDB(i: Identity, trace: String): List<VideoSkipStamp> {
        val idParam = i.tmdb?.let { "tmdb_id=" + it } ?: i.imdb?.let { "imdb_id=" + it }
            ?: run {

                return emptyList()
            }
        if (!i.movie && i.season == null) {

            return emptyList()
        }
        val suffix = if (i.movie) "" else "&season=" + i.season +
            "&episode=" + i.episode
        val durationParam = if (i.duration > 0L) "&duration_ms=" + i.duration else ""

        val root = request("https://api.theintrodb.org/v4/media?" + idParam + suffix +
            durationParam, trace, "TheIntroDB")
            ?: run {

                return emptyList()
            }
        // A successful v4 media response has type=tv/movie. Error payloads may
        // be JSON objects without type; never treat them as timestamp arrays.
        val mediaType = root.optString("type")
        if (mediaType != "tv" && mediaType != "movie") {

            return emptyList()
        }
        val intervals = ArrayList<SkipStamp>()
        for ((key, type) in listOf("intro" to SkipType.Intro, "recap" to SkipType.Recap,
            "credits" to SkipType.Credits, "preview" to SkipType.Preview)) {
            val items = root.optJSONArray(key) ?: continue
            for (n in 0 until items.length()) {
                val stamp = items.optJSONObject(n) ?: continue
                // v4: null start means start of media; null end means end of media.
                val start = if (stamp.isNull("start_ms")) 0L else stamp.optLong("start_ms", -1L)
                val missingEnd = stamp.isNull("end_ms")
                // Only credits/preview may extend to the end of the media.
                if (missingEnd && key != "credits" && key != "preview") continue
                val end = if (missingEnd) Long.MAX_VALUE else stamp.optLong("end_ms", -1L)
                if (start >= 0L && end > start) intervals.add(SkipStamp(type, start, end))
            }
        }
        val result = stamps("TheIntroDB", intervals)

        return result
    }

    private suspend fun aniSkip(
        i: Identity, mapped: ElevateAnimeIdResolver.EpisodeMapping?, trace: String
    ): List<VideoSkipStamp> {
        if (!i.anime || i.fileListMovie) {

            return emptyList()
        }
        val trustedMal = i.mal?.takeIf {
            i.episodeMal == it || i.original == "mal:$it" || i.singleSeason
        }
        val mal = mapped?.mal ?: trustedMal ?: run {

            return emptyList()
        }
        val episode = mapped?.episode ?: i.episode

        if (episode <= 0) {

            return emptyList()
        }
        val url = "https://api.aniskip.com/v2/skip-times/" + mal + "/" + episode +
            "?types[]=op&types[]=ed&types[]=recap&types[]=mixed-op&types[]=mixed-ed&episodeLength=0"
        val root = request(url, trace, "AniSkip") ?: run {

            return emptyList()
        }
        if (!root.optBoolean("found")) {

            return emptyList()
        }
        val items = root.optJSONArray("results") ?: run {

            return emptyList()
        }
        val intervals = ArrayList<SkipStamp>()
        for (n in 0 until items.length()) {
            val obj = items.optJSONObject(n) ?: continue
            val type = when (obj.optString("skipType")) {
                "op" -> SkipType.Opening
                "ed" -> SkipType.Ending
                "recap" -> SkipType.Recap
                "mixed-op" -> SkipType.MixedOpening
                "mixed-ed" -> SkipType.MixedEnding
                else -> continue
            }
            val part = obj.node("interval") ?: continue
            val start = (part.optDouble("startTime") * 1000.0).toLong()
            val end = (part.optDouble("endTime") * 1000.0).toLong()
            intervals.add(SkipStamp(type, start, end))
        }
        val result = stamps("AniSkip", intervals)

        return result
    }

    private suspend fun animeSkip(
        i: Identity, mapped: ElevateAnimeIdResolver.EpisodeMapping?, trace: String
    ): List<VideoSkipStamp> {
        if (!i.anime || i.fileListMovie) {

            return emptyList()
        }
        val trustedAniList = i.anilist?.takeIf {
            i.episodeAniList == it || i.original == "anilist:$it" || i.singleSeason
        }
        val anilist = mapped?.anilist ?: trustedAniList ?: run {

            return emptyList()
        }
        val payload = try { PlainAuthRepo(animeSkipApi).authData()?.token?.payload }
            catch (ex: CancellationException) { throw ex }
            catch (_: Exception) { null }
        val clientId = payload?.let {
            runCatching { JSONObject(it).nonEmpty("clientId") }.getOrNull()
        } ?: run {

            return emptyList()
        }
        val episode = mapped?.episode ?: i.episode
        val season = mapped?.season ?: i.season

        suspend fun query(stage: String, graphql: String): JSONObject? =
            try {
                val response = app.post("https://api.anime-skip.com/graphql",
                    json = mapOf("query" to graphql),
                    headers = mapOf("X-Client-ID" to clientId, "Content-Type" to "application/json"),
                    timeout = 7L)
                val body = JSONObject(response.text)
                val errors = body.optJSONArray("errors")
                if (response.code in 200..299 && (errors?.length() ?: 0) == 0)
                    body.node("data") else null
            } catch (ex: CancellationException) { throw ex }
              catch (ex: Exception) {

                  null
              }
        val shows = query("showLookup", "{ findShowsByExternalId(service: ANILIST, serviceId: \"" +
            anilist + "\") { id } }")?.optJSONArray("findShowsByExternalId") ?: run {

                return emptyList()
            }

        var best = emptyList<VideoSkipStamp>()
        var bestRank = -1
        var bestKinds = -1
        var bestCount = -1
        var absolute: Int? = null
        var absoluteFetched = false
        for (s in 0 until shows.length()) {
            val showId = shows.optJSONObject(s)?.nonEmpty("id") ?: continue
            val episodes = query("episodes", "{ findEpisodesByShowId(showId: \"" + showId +
                "\") { season number absoluteNumber baseDuration timestamps { at type { name } } } }")
                ?.optJSONArray("findEpisodesByShowId")
            if (episodes == null) {

                continue
            }

            val availableSeasons = (0 until episodes.length()).mapNotNull { index ->
                episodes.optJSONObject(index)?.optString("season")?.toIntOrNull()
            }.distinct()
            for (n in 0 until episodes.length()) {
                val ep = episodes.optJSONObject(n) ?: continue
                val epSeason = ep.optString("season").toIntOrNull()
                val number = ep.optString("number").toIntOrNull()
                val absoluteNumber = ep.optString("absoluteNumber").toIntOrNull()
                val seasonLocalShow = availableSeasons.size == 1 &&
                    epSeason == availableSeasons[0] && mapped?.anilist == anilist
                val matchingSeason = if (season != null) epSeason == season ||
                    seasonLocalShow else availableSeasons.size == 1 &&
                    epSeason == availableSeasons[0]
                if (!matchingSeason) {

                    continue
                }
                var rank = if (number == episode) 2 else -1
                if (rank < 0 && (number != null || absoluteNumber != null)) {
                    if (!absoluteFetched) {
                        absoluteFetched = true
                        absolute = ElevateAnimeIdResolver.kitsuApiAbsoluteEpisodes(
                            mapped?.kitsu ?: i.kitsu, trace)[episode]

                    }
                    if (absolute != null && (number == absolute || absoluteNumber == absolute))
                        rank = if (matchingSeason) 1 else 0
                }

                if (rank < 0) continue
                val marks = ep.optJSONArray("timestamps")
                if (marks == null) {

                    continue
                }
                val sorted = (0 until marks.length()).mapNotNull { marks.optJSONObject(it) }
                    .sortedBy { it.optDouble("at", Double.MAX_VALUE) }
                val segments = ArrayList<SkipStamp>()
                for (m in sorted.indices) {
                    val mark = sorted[m]
                    val type = when (mark.node("type")?.optString("name")?.lowercase()) {
                        "intro", "new intro" -> SkipType.Opening
                        "credits", "new credits" -> SkipType.Ending
                        "mixed credits" -> SkipType.MixedEnding
                        "mixed intro" -> SkipType.MixedOpening
                        "recap" -> SkipType.Recap
                        "preview" -> SkipType.Preview
                        else -> continue
                    }
                    val start = (mark.optDouble("at") * 1000.0).toLong()
                    val end = if (m + 1 < sorted.size) {
                        (sorted[m + 1].optDouble("at") * 1000.0).toLong()
                    } else {
                        val baseDuration = ep.optDouble("baseDuration", Double.NaN)
                        val ending = type == SkipType.Ending || type == SkipType.MixedEnding
                        if (!ending || baseDuration.isFinite() &&
                            mark.optDouble("at") < baseDuration / 2) continue
                        Long.MAX_VALUE
                    }
                    segments.add(SkipStamp(type, start, end))
                }
                val result = stamps("AnimeSkip", segments)
                val kinds = result.map { category(it.timestamp.type) }.distinct().size

                if (result.isNotEmpty() && (rank > bestRank ||
                    rank == bestRank && (kinds > bestKinds ||
                        kinds == bestKinds && result.size > bestCount))) {
                    best = result
                    bestRank = rank
                    bestKinds = kinds
                    bestCount = result.size

                }
            }
        }

        return best
    }

    private suspend fun provider(
        trace: String, name: String, block: suspend () -> List<VideoSkipStamp>
    ): List<VideoSkipStamp> =
        try {
            val result = withTimeoutOrNull(8_000L) { block() }

            result.orEmpty()
        } catch (ex: CancellationException) { throw ex }
          catch (ex: Exception) {
              emptyList()
          }

    suspend fun fetch(
        i: Identity, preferLocal: Boolean = false,
        trace: String = "", expectedDurationMs: Long? = null
    ): List<VideoSkipStamp> = withContext(Dispatchers.IO) {
        if (i.duration > 24L * 60L * 60L * 1000L ||
            !ElevateWatchProgressRules.approvedRuntime(i.duration, expectedDurationMs))
            return@withContext emptyList()
        val now = System.currentTimeMillis()
        if (preferLocal) {
            CloudStreamApp.context?.let { ElevateOfflineMedia.stamps(it, i) }
                ?.let {
                    return@withContext it
                }
        }
        resultCache[i.key]?.takeIf { it.until > now }?.let { cached ->
            val release = cached.releases.firstOrNull { sameRelease(it.duration, i.duration) }
            val current = if (cached.theIntroIdentity != null && release == null &&
                !cached.releaseRefetched) {
                // A different runtime invalidates TheIntroDB only, not the other providers.
                val stamps = provider(trace, "TheIntroDB") {
                    theIntroDB(cached.theIntroIdentity.copy(duration = i.duration), trace)
                }
                cached.copy(releases = (cached.releases +
                    ReleaseStamps(i.duration, stamps)).takeLast(4),
                    releaseRefetched = true)
                    .also { resultCache[i.key] = it }
            } else cached
            val result = selected(current, i)
            if (preferLocal && result.isNotEmpty() && i.duration > 0L)
                CloudStreamApp.context?.let { ElevateOfflineMedia.putStamps(it, i, result) }
            return@withContext result
        }

        val needsSimkl = i.simkl != null && (!i.anime || i.imdb == null && i.tmdb == null)
        val fetched = withTimeoutOrNull(if (needsSimkl) 25_000L else 19_000L) {
            val target = if (needsSimkl) {
                val ids = ElevateMediaIdentity.enrichSimkl(
                    ElevateMediaIdentity.Ids(i.imdb, i.tmdb, i.mal, i.anilist, i.kitsu, i.simkl),
                    i.movie
                )
                i.copy(
                    imdb = ids.imdb, tmdb = ids.tmdb, mal = ids.mal,
                    anilist = ids.anilist, kitsu = ids.kitsu,
                    anime = i.anime || ids.animeIds || ids.simklAnime
                )
            } else i
            coroutineScope {
                val mapping = async {
                    try {
                        withTimeoutOrNull(8_000L) { mapped(target, trace) }
                    } catch (ex: CancellationException) { throw ex }
                      catch (_: Exception) { null }
                }
                val intro = async {
                    provider(trace, "IntroDb") {
                        introDb(introDbIdentity(target, mapping.await()), trace)
                    }
                }
                val ani = async {
                    provider(trace, "AniSkip") { aniSkip(target, mapping.await(), trace) }
                }
                val anime = async {
                    provider(trace, "AnimeSkip") { animeSkip(target, mapping.await(), trace) }
                }
                val releaseIdentity = theIntroDbIdentity(target, mapping.await())
                    .takeIf { it.tmdb != null || it.imdb != null }
                val theIntro = async {
                    if (releaseIdentity == null) emptyList() else
                        provider(trace, "TheIntroDB") { theIntroDB(releaseIdentity, trace) }
                }
                CachedStamps(intro.await(), ani.await(), anime.await(), releaseIdentity,
                    if (releaseIdentity == null) emptyList()
                    else listOf(ReleaseStamps(i.duration, theIntro.await())), 0L)
            }
        } ?: CachedStamps(emptyList(), emptyList(), emptyList(), null, emptyList(), 0L)
        val result = selected(fetched, i)
        if (resultCache.size >= 400) resultCache.clear()
        resultCache[i.key] = fetched.copy(until = now + if (result.isEmpty()) MISS else DAY)
        if (result.isNotEmpty() && i.duration > 0L)
            CloudStreamApp.context?.let { ElevateOfflineMedia.putStamps(it, i, result) }
        result
    }
}
