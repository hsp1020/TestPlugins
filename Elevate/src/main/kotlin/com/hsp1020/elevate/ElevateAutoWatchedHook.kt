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
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.PlayerView
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper

/** Reuses native position events; never adds timers, polling or Media3 listeners. */
internal class ElevateAutoWatchedHook(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var started = false
    private var autoMarkEnabled = false
    private var progressSyncEnabled = false
    private var openingSkipEnabled = false
    private val owners = LinkedHashSet<FragmentActivity>()
    private val sessions = LinkedHashMap<GeneratorPlayer, Session>()
    private val hostField = runCatching {
        AbstractPlayerFragment::class.java.getDeclaredField("playerHostView").apply {
            isAccessible = true
        }
    }.getOrNull()

    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: android.view.View, savedInstanceState: Bundle?
        ) = bind(fragment)

        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) = bind(fragment)

        override fun onFragmentStopped(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let { sessions[it]?.finish() }
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let { sessions.remove(it)?.detach() }
        }
    }

    fun configure(autoMark: Boolean, openingSkip: Boolean, progressSync: Boolean) {
        if (autoMarkEnabled && !autoMark) sessions.values.forEach { it.finish() }
        val resetWatch = autoMarkEnabled != autoMark
        autoMarkEnabled = autoMark
        openingSkipEnabled = openingSkip
        progressSyncEnabled = progressSync
        sessions.values.forEach {
            if (resetWatch) it.resetWatch()
            it.refreshOpeningSkip()
        }
    }

    fun start() {
        if (started) return
        started = true
        application.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let(::use)
    }

    private fun use(activity: FragmentActivity) {
        if (activity !is MainActivity &&
            activity !is com.lagradost.cloudstream3.ui.player.DownloadedPlayerActivity) return
        if (!owners.add(activity)) return
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { fragment ->
                if (fragment.view != null) bind(fragment)
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun bind(fragment: Fragment) {
        if (fragment !is GeneratorPlayer || sessions.containsKey(fragment)) return
        val host = runCatching { hostField?.get(fragment) as? PlayerView }.getOrNull() ?: return
        val delegate = host.callbacks ?: return
        sessions[fragment] = Session(fragment, host, delegate).also { host.callbacks = it }
    }

    private inner class Session(
        private val fragment: GeneratorPlayer,
        private val host: PlayerView,
        private val delegate: PlayerView.Callbacks
    ) : PlayerView.Callbacks by delegate {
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
        private var auditInstance = -1
        private var auditProgress = false
        private var auditReached = false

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

        override fun playerPositionChanged(position: Long, duration: Long) {
            val state = model.state
            val generator = state.generatorState
            val episode = generator?.meta as? ResultEpisode
            val file = generator?.meta as? ExtractorUri
            val type = episode?.tvType ?: file?.tvType
            val supported = type == TvType.Movie || type == TvType.AnimeMovie ||
                type?.isEpisodeBased() == true
            val expected = if (!detached && (progressSyncEnabled || autoMarkEnabled)) {
                if (file != null) ElevateOfflineMedia.expectedDurationMs(application, file.id)
                else ElevateWatchProgressRules.expectedDurationMs(generator?.response, episode)
            } else null
            val approved = ElevateWatchProgressRules.approvedRuntime(duration, expected)
            if (!detached && supported && duration > 0L && position >= 0L &&
                (auditInstance != state.instance || auditProgress != progressSyncEnabled)) {
                auditInstance = state.instance
                auditProgress = progressSyncEnabled
                auditReached = false
                ElevateAniListAudit.event("PLAYER_GUARD", "instance=${state.instance} season=${episode?.season ?: file?.season} episode=${episode?.episode ?: file?.episode} progress=$progressSyncEnabled approved=$approved")
            }
            if (!detached && supported && duration > 0L && position >= 0L && !auditReached &&
                position.toDouble() / duration >= 0.80) {
                auditReached = true
                ElevateAniListAudit.event("PLAYER_80", "instance=${state.instance} season=${episode?.season ?: file?.season} episode=${episode?.episode ?: file?.episode} progress=$progressSyncEnabled approved=$approved nativeEpisodeWriteBlocked=${progressSyncEnabled && (!approved || episode != null)}")
            }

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
            if (!reached && percentage >= 80L) {
                reached = true
                if (DataStoreHelper.getVideoWatchState(currentId) != VideoWatchState.Watched) {
                    DataStoreHelper.setVideoWatchState(currentId, VideoWatchState.Watched)
                }
                if (percentage < 90L) saveNext()
            }
        }

        override fun playerStatusChanged() {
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
            if (!detached && autoMarkEnabled && reached && percentage in 80L..89L &&
                model.state.instance == instance && model.state.generatorState?.id == id) {
                val generator = model.state.generatorState
                val episode = generator?.meta as? ResultEpisode
                val file = generator?.meta as? ExtractorUri
                val expected = if (file != null)
                    ElevateOfflineMedia.expectedDurationMs(application, file.id)
                else ElevateWatchProgressRules.expectedDurationMs(generator?.response, episode)
                val duration = fragment.playerView?.player?.duration
                if (duration == null || ElevateWatchProgressRules.approvedRuntime(duration, expected))
                    saveNext()
            }
        }

        fun detach() {
            finish()
            detached = true
            if (host.callbacks === this) host.callbacks = delegate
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
        (activity as? FragmentActivity)?.let(::use)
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
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
