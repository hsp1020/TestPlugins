package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.player.SKIP_OP_VIDEO_PERCENTAGE
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.isAnimeOp
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.PlayerView
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper

/** Reuses native position events; never adds timers, polling or Media3 listeners. */
internal class ElevatePlaybackPositionHook(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var started = false
    private var autoMarkEnabled = false
    private var progressSyncEnabled = false
    private var openingSkipEnabled = false
    private var rememberPlaybackEnabled = false
    private val owners = LinkedHashSet<FragmentActivity>()
    private val sessions = LinkedHashMap<GeneratorPlayer, Session>()
    private val preparedSources = LinkedHashMap<GeneratorPlayer, ElevateRememberPlayback>()

    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(fm: FragmentManager, fragment: Fragment, savedInstanceState: Bundle?) {
            prepareSource(fragment)
        }

        override fun onFragmentDestroyed(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let { preparedSources.remove(it)?.disable() }
        }

        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: android.view.View, savedInstanceState: Bundle?
        ) = bind(fragment)

        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) = bind(fragment)

        override fun onFragmentStopped(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let { sessions[it]?.finish() }
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let {
                sessions.remove(it)?.detach()
                preparedSources[it]?.viewDestroyed()
            }
        }
    }

    fun configure(autoMark: Boolean, openingSkip: Boolean, progressSync: Boolean, rememberPlayback: Boolean = false) {
        if (autoMarkEnabled && !autoMark) sessions.values.forEach { it.finish() }
        val resetWatch = autoMarkEnabled != autoMark
        autoMarkEnabled = autoMark
        openingSkipEnabled = openingSkip
        progressSyncEnabled = progressSync
        rememberPlaybackEnabled = rememberPlayback
        if (!rememberPlayback) {
            preparedSources.values.toList().forEach { it.disable() }
            preparedSources.clear()
        }
        sessions.values.forEach {
            it.configureSourceMemory()
            if (resetWatch) it.resetWatch()
            it.refreshOpeningSkip()
        }
    }

    fun start() {
        if (started) return
        started = true
        application.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let { use(it) }
    }

    private fun use(activity: FragmentActivity, scanExisting: Boolean = true, rescan: Boolean = false) {
        if (activity !is MainActivity &&
            activity !is com.lagradost.cloudstream3.ui.player.DownloadedPlayerActivity) return
        val added = owners.add(activity)
        if (added) {
            try { activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true) }
            catch (_: Exception) { owners.remove(activity); return }
        }
        if (!scanExisting || (!added && !rescan)) return
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { fragment ->
                if (fragment.view != null) bind(fragment)
                else if (fragment.isAdded) prepareSource(fragment)
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun prepareSource(fragment: Fragment) {
        if (!rememberPlaybackEnabled || fragment !is GeneratorPlayer || fragment.view != null ||
            preparedSources.containsKey(fragment)) return
        val model = runCatching { ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java] }
            .getOrNull() ?: return
        val memory = ElevateRememberPlayback(fragment, model)
        if (memory.installBeforeView()) preparedSources[fragment] = memory
        else memory.disable()
    }

    private fun bind(fragment: Fragment) {
        if (fragment !is GeneratorPlayer) return
        val host = ElevatePlayerCallbacks.hostOf(fragment) ?: return
        if (host.callbacks == null) return
        sessions.getOrPut(fragment) { Session(fragment) }.bind(host)
    }

    private inner class Session(
        private val fragment: GeneratorPlayer
    ) {
        private val callbackHook = ElevatePlayerCallbacks()
        private var sourceMemory: ElevateRememberPlayback? = null

        fun configureSourceMemory() {
            sourceMemory = if (rememberPlaybackEnabled) preparedSources[fragment] else null
        }

        fun bind(host: PlayerView) {
            configureSourceMemory()
            callbackHook.bind(host) { delegate, method, args ->
                when (method.name) {
                    "playerPositionChanged" -> {
                        sourceMemory?.rendered()
                        playerPositionChanged(delegate, args!![0] as Long, args[1] as Long)
                        null
                    }
                    "playerStatusChanged" -> {
                        playerStatusChanged(delegate)
                        null
                    }
                    "playerUpdated" -> {
                        val result = ElevatePlayerCallbacks.forward(delegate, method, args)
                        sourceMemory?.playerUpdated(args?.getOrNull(0))
                        result
                    }
                    "playerError" -> {
                        val memory = sourceMemory
                        val previous = if (memory != null) ElevateHostAccess.currentLink(fragment) else null
                        memory?.beforePlayerError()
                        try { ElevatePlayerCallbacks.forward(delegate, method, args) }
                        finally { memory?.afterPlayerError(previous) }
                    }
                    "hasNextMirror", "nextMirror" -> {
                        val memory = sourceMemory
                        if (memory != null) memory.withNativeMirrorOrder {
                            ElevatePlayerCallbacks.forward(delegate, method, args)
                        } else ElevatePlayerCallbacks.forward(delegate, method, args)
                    }
                    else -> ElevatePlayerCallbacks.forward(delegate, method, args)
                }
            }
        }

        private val model = ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]
        private var instance = -1
        private var id: Int? = null
        private var parentId: Int? = null
        private var next: Any? = null
        private var reached = false
        private var percentage = 0L
        private var replayReset = false
        private var detached = false
        private val openingButton = fragment.view?.findViewById<View>(R.id.player_skip_op)
        private val nextButton = fragment.view?.findViewById<View>(R.id.player_skip_episode)
        private var openingOverride = false
        private var openingEpisodeId: Int? = null
        private var openingInstance = -1
        private var openingPercentage = 100L

        fun resetWatch() {
            instance = -1
            reached = false
        }

        fun refreshOpeningSkip() {
            if (detached) return
            val state = model.state
            val meta = state.generatorState?.meta
            val episode = meta as? ResultEpisode
            val file = meta as? ExtractorUri
            val episodeId = episode?.id ?: file?.id
            val type = episode?.tvType ?: file?.tvType
            val sameEpisode = episodeId != null && episodeId == openingEpisodeId &&
                state.instance == openingInstance
            val extendedType = type == TvType.TvSeries || (file != null && type?.isAnimeOp() == true)
            val show = openingSkipEnabled && sameEpisode && extendedType &&
                openingPercentage < SKIP_OP_VIDEO_PERCENTAGE
            if (show) {
                val button = openingButton ?: return
                button.isVisible = true
                if (isLayout(PHONE)) nextButton?.isVisible = false
                openingOverride = true
            } else if (openingOverride) {
                // Never overwrite native Anime/OVA visibility on an episode change.
                if (extendedType && sameEpisode) {
                    openingButton?.isVisible = false
                    if (isLayout(PHONE)) nextButton?.isVisible = model.hasNextEpisode() == true
                }
                openingOverride = false
            }
        }

        private fun playerPositionChanged(delegate: PlayerView.Callbacks, position: Long, duration: Long) {
            val state = model.state
            val generator = state.generatorState
            val episode = generator?.meta as? ResultEpisode
            val file = generator?.meta as? ExtractorUri
            val type = episode?.tvType ?: file?.tvType
            val supported = type == TvType.Movie || type == TvType.AnimeMovie ||
                type?.isEpisodeBased() == true
            val expected = if (!detached && (progressSyncEnabled || autoMarkEnabled)) {
                ElevateWatchProgressRules.playbackDuration(application, file, generator?.response, episode)
            } else null
            val approved = ElevateWatchProgressRules.approvedLocalRuntime(duration, expected)
            // Only Progress Sync owns native progress protection. The native
            // callback writes position, watched state and resume data together.
            // Do not feed it a rejected stream, even temporarily.
            if (!detached && progressSyncEnabled && supported && !approved) {
                if (duration > 0L && position >= 0L) {
                    val isOpVisible = episode?.tvType?.isAnimeOp() == true &&
                        position * 100L / duration < SKIP_OP_VIDEO_PERCENTAGE
                    openingButton?.isVisible = isOpVisible
                    val hasNext = model.hasNextEpisode() == true
                    if (isLayout(PHONE)) nextButton?.isVisible = !isOpVisible && hasNext
                    else {
                        fragment.view?.findViewById<View>(R.id.player_go_forward)?.isVisible = hasNext
                        fragment.view?.findViewById<View>(R.id.player_go_forward_root)?.isVisible = hasNext
                    }
                }
            } else if (!detached && progressSyncEnabled && episode != null) {
                // Keep all native position/UI/preload behavior on valid streams,
                // except the separate native external Episode Sync.
                val previous = fragment.maxEpisodeSet
                fragment.maxEpisodeSet = Int.MAX_VALUE
                try {
                    delegate.playerPositionChanged(position, duration)
                } finally {
                    fragment.maxEpisodeSet = previous
                }
            } else {
                delegate.playerPositionChanged(position, duration)
            }
            if (!detached && autoMarkEnabled && !approved) resetWatch()
            if (detached || duration <= 0L || position < 0L || generator == null) return
            // Native has just set both buttons. Extend only its TvSeries visibility rule.
            if (openingSkipEnabled || openingOverride) {
                openingEpisodeId = episode?.id ?: file?.id
                openingInstance = state.instance
                openingPercentage = position * 100L / duration
                refreshOpeningSkip()
            }
            if (!autoMarkEnabled) return
            val currentId = episode?.id ?: file?.id ?: return
            val currentParent = episode?.parentId ?: file?.parentId ?: return
            if (episode?.tvType?.isEpisodeBased() != true &&
                file?.tvType?.isEpisodeBased() != true) return
            if (!approved) return
            if (instance != state.instance || id != currentId) {
                instance = state.instance
                id = currentId
                parentId = currentParent
                next = generator.nextMeta
                reached = false
                replayReset = false
                percentage = 0L
            }

            // Native clears a watched rewatch at its first position update.
            // Fix the immutable metadata snapshot once, preventing repeated clears.
            if (!replayReset && episode?.videoWatchState == VideoWatchState.Watched) {
                replayReset = true
                model.modifyState {
                    copy(generatorState = generatorState?.copy(
                        meta = episode.copy(videoWatchState = VideoWatchState.None)
                    ))
                }
            }

            percentage = position * 100L / duration
            if (!reached && ElevateWatchProgressRules.completed(position, duration)) {
                reached = true
                if (DataStoreHelper.getVideoWatchState(currentId) != VideoWatchState.Watched) {
                    DataStoreHelper.setVideoWatchState(currentId, VideoWatchState.Watched)
                }
                if (percentage < 90L) saveNext()
            }
        }

        private fun playerStatusChanged(delegate: PlayerView.Callbacks) {
            delegate.playerStatusChanged()
            if (!detached && autoMarkEnabled && !fragment.player.getIsPlaying()) finish()
        }

        private fun saveNext() {
            val parent = parentId ?: return
            when (val target = next) {
                is ResultEpisode -> DataStoreHelper.setLastWatched(
                    parent, target.id, target.episode, target.season
                )
                is ExtractorUri -> DataStoreHelper.setLastWatched(
                    parent, target.id, target.episode, target.season, isFromDownload = true
                )
                else -> DataStoreHelper.removeLastWatched(parent)
            }
        }

        // Native's 90% resume logic may overwrite the 80% switch while playing.
        // Restore the final resume target on pause/exit, not every position event.
        fun finish() {
            if (!detached && autoMarkEnabled && reached && percentage in ElevateWatchProgressRules.COMPLETION_PERCENT..89L &&
                model.state.instance == instance && model.state.generatorState?.id == id) {
                val generator = model.state.generatorState
                val episode = generator?.meta as? ResultEpisode
                val file = generator?.meta as? ExtractorUri
                val expected = ElevateWatchProgressRules.playbackDuration(application, file, generator?.response, episode)
                val duration = fragment.playerView?.player?.duration
                if (duration == null || ElevateWatchProgressRules.approvedLocalRuntime(duration, expected))
                    saveNext()
            }
        }

        fun detach() {
            finish()
            detached = true
            sourceMemory = null
            callbackHook.detach()
        }
    }

    fun stop() {
        if (!started) return
        configure(false, false, false)
        started = false
        owners.forEach { activity ->
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments)
        }
        owners.clear()
        sessions.values.toList().forEach { it.detach() }
        sessions.clear()
        application.unregisterActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        (activity as? FragmentActivity)?.let { use(it) }
    }

    override fun onActivityPaused(activity: Activity) {
        sessions.forEach { (fragment, session) ->
            if (fragment.activity === activity) session.finish()
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity && owners.remove(activity)) {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments)
            sessions.filterKeys { it.activity === activity }.keys.toList().forEach { fragment ->
                sessions.remove(fragment)?.detach()
            }
            preparedSources.filterKeys { it.activity === activity }.keys.toList().forEach {
                preparedSources.remove(it)?.disable()
            }
        }
    }

    // DownloadedPlayerActivity creates its GeneratorPlayer during onCreate.
    // Register before the fragment's view so native observer registration is
    // intercepted even when its window attaches after RESUMED.
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (rememberPlaybackEnabled && activity is FragmentActivity) use(activity, scanExisting = false)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (rememberPlaybackEnabled && activity is FragmentActivity) use(activity, rescan = true)
    }
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
