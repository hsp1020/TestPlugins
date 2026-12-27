package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.player.DownloadedPlayerActivity
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerView

/** Passive diagnostics, independent of player panels and upscaling. */
internal class ElevatePlaybackTimingHook(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var started = false
    private var nextId = 0L
    private val owners = LinkedHashSet<FragmentActivity>()
    private val sessions = LinkedHashMap<GeneratorPlayer, Session>()
    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: Bundle?) =
            guarded { bind(fragment) }
        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) = guarded { bind(fragment) }
        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let { sessions.remove(it)?.detach("view_destroyed") }
        }
    }

    fun start() {
        if (started) return
        started = true
        guarded { application.registerActivityLifecycleCallbacks(this) }
        guarded { (CommonActivity.activity as? FragmentActivity)?.let(::use) }
    }

    fun stop() {
        if (!started) return
        started = false
        guarded { application.unregisterActivityLifecycleCallbacks(this) }
        owners.forEach { owner -> guarded { owner.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments) } }
        owners.clear()
        sessions.values.toList().forEach { it.detach("plugin_unloaded") }
        sessions.clear()
    }

    private fun use(activity: FragmentActivity) {
        if (!started || (activity !is MainActivity && activity !is DownloadedPlayerActivity)) return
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
        if (!started || fragment !is GeneratorPlayer || !fragment.isAdded) return
        val owner = fragment.activity ?: return
        val host = ElevatePlayerCallbacks.hostOf(fragment) ?: return
        if (host.callbacks == null) return
        guarded { sessions.getOrPut(fragment) { Session(owner) }.bind(host) }
    }

    private inner class Session(val owner: FragmentActivity) {
        private val callbacks = ElevatePlayerCallbacks()
        private var sawPlayerUpdate = false
        private var current: ExoPlayer? = null
        private var listener: Player.Listener? = null
        private var timing: ElevatePlaybackTimingState? = null

        fun bind(host: PlayerView) {
            if (callbacks.host !== host) {
                detachPlayer("host_changed")
                sawPlayerUpdate = false
            }
            callbacks.bind(host) { delegate, method, args ->
                if (method.name == "playerUpdated") {
                    sawPlayerUpdate = true
                    guarded { attachPlayer(args?.getOrNull(0) as? ExoPlayer, true) }
                }
                // Always forward; diagnosis must never consume native callbacks.
                ElevatePlayerCallbacks.forward(delegate, method, args)
            }
            // When the plugin starts after player creation, report an observation, not startup time.
            if (!sawPlayerUpdate && current == null) {
                val existing = host.exoPlayerView?.player as? ExoPlayer
                if (existing != null) attachPlayer(existing, false)
            }
        }

        private fun attachPlayer(player: ExoPlayer?, fromUpdate: Boolean) {
            if (current === player) return
            detachPlayer("player_changed")
            if (player == null || player.applicationLooper !== Looper.getMainLooper()) return
            val now = SystemClock.elapsedRealtime()
            // Native playerUpdated is called immediately before prepare() when dispatched
            // synchronously. If it was posted or observed after prepare, mark a lower bound.
            val prePrepare = fromUpdate && player.playbackState == Player.STATE_IDLE
            val id = ++nextId
            val tracker = ElevatePlaybackTimingState(now, prePrepare, player.isPlaying) {
                Log.i(TAG, "id=$id $it")
            }
            val observer = object : Player.Listener {
                private var seekInBatch = false
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                        reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) seekInBatch = true
                }

                override fun onEvents(p: Player, events: Player.Events) {
                    if (current !== player) return
                    val seeking = seekInBatch
                    seekInBatch = false
                    if (seeking || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
                        events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) ||
                        events.contains(Player.EVENT_IS_PLAYING_CHANGED)) guarded {
                        updateTracking(tracker, p, seeking)
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (current === player) guarded {
                        tracker.firstFrame(SystemClock.elapsedRealtime(), player.playWhenReady)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (current === player) guarded {
                        tracker.error(SystemClock.elapsedRealtime(), error.errorCode)
                    }
                }
            }
            // Publish identity before adding the listener. No source or playback settings are touched.
            current = player
            listener = observer
            timing = tracker
            try {
                player.addListener(observer)
            } catch (failure: Exception) {
                detachPlayer("listener_failed")
                throw failure
            } catch (failure: LinkageError) {
                detachPlayer("listener_failed")
                throw failure
            }
            Log.i(TAG, "id=$id ATTACHED start=${if (prePrepare) "player_updated_pre_prepare" else "observer_attached"} media_items=${player.mediaItemCount}")
            updateTracking(tracker, player, false)
        }

        private fun updateTracking(tracker: ElevatePlaybackTimingState, player: Player, seeking: Boolean) {
            tracker.update(SystemClock.elapsedRealtime(), player.playbackState == Player.STATE_BUFFERING,
                player.playbackState == Player.STATE_READY, player.isPlaying, player.playWhenReady, seeking)
        }

        private fun detachPlayer(reason: String) {
            val old = current
            val observer = listener
            val tracker = timing
            current = null
            listener = null
            timing = null
            if (tracker != null) guarded { tracker.finish(SystemClock.elapsedRealtime(), reason) }
            if (old != null && observer != null) guarded { old.removeListener(observer) }
        }

        fun detach(reason: String) {
            detachPlayer(reason)
            guarded { callbacks.detach() }
        }
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        guarded { (activity as? FragmentActivity)?.let(::use) }
    }
    override fun onActivityResumed(activity: Activity) {
        guarded { (activity as? FragmentActivity)?.let(::use) }
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity && owners.remove(activity)) {
            guarded { activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments) }
            sessions.filterValues { it.owner === activity }.keys.toList().forEach {
                sessions.remove(it)?.detach("activity_destroyed")
            }
        }
    }
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            Log.w(TAG, "diagnostic callback unavailable")
        } catch (_: LinkageError) {
            Log.w(TAG, "diagnostic callback unavailable")
        }
    }

    companion object { private const val TAG = "ElevatePlaybackTiming" }
}
