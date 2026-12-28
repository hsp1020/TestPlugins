package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.annotation.OptIn
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.CommonActivity
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Only adjust the existing primary video factory's response-open timeout, before
 * native prepare. No replacement source, prepare, seek, retry, or reload.
 */
@OptIn(UnstableApi::class)
internal class ElevatePlaybackConnectionTimeout(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private companion object {
        const val TAG = "ElevatePlaybackTimeout"
        const val OPEN_TIMEOUT_MS = 310_000
        const val CRONET_FACTORY = "androidx.media3.datasource.cronet.CronetDataSource\$Factory"

        fun read(target: Any, name: String): Any? {
            var owner: Class<*>? = target.javaClass
            while (owner != null) {
                val current = owner
                val field = try { current.getDeclaredField(name) }
                    catch (_: NoSuchFieldException) { null }
                if (field != null) return field.apply { isAccessible = true }.get(target)
                owner = current.superclass
            }
            return null
        }

        /** Known Media3 factory wrappers in the host path; never walk arbitrary object fields. */
        fun setOpenTimeout(player: ExoPlayer) {
            // Host emits PlayerAttachedEvent after setMediaSource and before prepare.
            // Do not alter a factory after preparation if a newer host changes this order.
            if (player.playbackState != Player.STATE_IDLE) return

            val visitedSources = Collections.newSetFromMap(IdentityHashMap<MediaSource, Boolean>())
            val visitedFactories = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            var changed = 0
            var okHttp = 0

            fun visitFactory(factory: Any?) {
                if (factory == null || !visitedFactories.add(factory)) return
                when (factory.javaClass.name) {
                    CRONET_FACTORY -> {
                        // Confirm the runtime exposes the known split timeout API, and leave
                        // the existing body-read timeout strictly untouched.
                        val before = read(factory, "connectTimeoutMs") as? Int ?: return
                        val readBefore = read(factory, "readTimeoutMs") as? Int ?: return
                        if (before != OPEN_TIMEOUT_MS) {
                            factory.javaClass.getMethod("setConnectionTimeoutMs", Int::class.javaPrimitiveType!!)
                                .invoke(factory, OPEN_TIMEOUT_MS)
                        }
                        val after = read(factory, "connectTimeoutMs") as? Int
                        val readAfter = read(factory, "readTimeoutMs") as? Int
                        Log.i(TAG, "CRONET_OPEN player=${System.identityHashCode(player)} " +
                            "before_ms=$before open_ms=$after read_ms=$readAfter " +
                            "read_unchanged=${readBefore == readAfter}")
                        if (after == OPEN_TIMEOUT_MS && readBefore == readAfter) changed++
                    }
                    "androidx.media3.datasource.cache.CacheDataSource\$Factory" ->
                        visitFactory(read(factory, "upstreamDataSourceFactory"))
                    "androidx.media3.datasource.DefaultDataSource\$Factory" ->
                        visitFactory(read(factory, "baseDataSourceFactory"))
                    "androidx.media3.exoplayer.hls.DefaultHlsDataSourceFactory",
                    "androidx.media3.exoplayer.dash.DefaultDashChunkSource\$Factory",
                    "androidx.media3.exoplayer.smoothstreaming.DefaultSsChunkSource\$Factory" ->
                        visitFactory(read(factory, "dataSourceFactory"))
                    "androidx.media3.datasource.okhttp.OkHttpDataSource\$Factory" ->
                        // OkHttp's read timeout governs both response headers and body reads.
                        // Do not relax the shared/read timeout to imitate Cronet's split limit.
                        okHttp++
                }
            }

            fun visitSource(source: MediaSource?) {
                if (source == null || !visitedSources.add(source)) return
                when (source) {
                    is ProgressiveMediaSource -> visitFactory(read(source, "dataSourceFactory"))
                    // CloudStream's first merged child is the video; separately attached
                    // subtitle/audio sources must not acquire the extended response timeout.
                    is MergingMediaSource -> visitSource(
                        (read(source, "mediaSources") as? Array<*>)?.firstOrNull() as? MediaSource)
                    is ConcatenatingMediaSource2 ->
                        (read(source, "mediaSourceHolders") as? Iterable<*>)?.forEach { holder ->
                            visitSource(holder?.let { read(it, "mediaSource") } as? MediaSource)
                        }
                    is ConcatenatingMediaSource -> {
                        for (i in 0 until source.size) visitSource(source.getMediaSource(i))
                    }
                    is WrappingMediaSource -> visitSource(read(source, "mediaSource") as? MediaSource)
                    else -> when (source.javaClass.name) {
                        "androidx.media3.exoplayer.hls.HlsMediaSource" ->
                            visitFactory(read(source, "dataSourceFactory"))
                        "androidx.media3.exoplayer.dash.DashMediaSource",
                        "androidx.media3.exoplayer.smoothstreaming.SsMediaSource" -> {
                            visitFactory(read(source, "manifestDataSourceFactory"))
                            visitFactory(read(source, "chunkSourceFactory"))
                        }
                    }
                }
            }

            val snapshots = read(player, "mediaSourceHolderSnapshots") as? Iterable<*> ?: return
            snapshots.forEach { holder ->
                visitSource(holder?.let { read(it, "mediaSource") } as? MediaSource)
            }
            if (okHttp > 0) Log.i(TAG, "OKHTTP_UNCHANGED factories=$okHttp")
            if (changed == 0 && okHttp == 0) Log.d(TAG, "NO_SUPPORTED_HTTP_FACTORY")
        }
    }

    private class Session(val owner: FragmentActivity) {
        val callbacks = ElevatePlayerCallbacks()
        private var lastPlayer: WeakReference<ExoPlayer>? = null

        fun playerUpdated(value: Any?) {
            val player = value as? ExoPlayer
            if (player == null || lastPlayer?.get() === player) return
            lastPlayer = WeakReference(player)
            try { setOpenTimeout(player) }
            catch (e: Exception) { Log.w(TAG, "UNAVAILABLE type=${e.javaClass.simpleName}") }
            catch (e: LinkageError) { Log.w(TAG, "UNAVAILABLE type=${e.javaClass.simpleName}") }
        }
    }

    private inline fun safe(action: () -> Unit) {
        try { action() }
        catch (e: Exception) { Log.w(TAG, "HOOK_UNAVAILABLE type=${e.javaClass.simpleName}") }
        catch (e: LinkageError) { Log.w(TAG, "HOOK_UNAVAILABLE type=${e.javaClass.simpleName}") }
    }

    private val owners = LinkedHashSet<FragmentActivity>()
    private val sessions = LinkedHashMap<AbstractPlayerFragment<*>, Session>()
    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) = safe { bind(f) }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = safe { bind(f) }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            safe { sessions.remove(f)?.callbacks?.detach() }
        }
    }

    private fun bind(fragment: Fragment) {
        if (fragment !is AbstractPlayerFragment<*>) return
        val owner = fragment.activity ?: return
        val host = ElevatePlayerCallbacks.hostOf(fragment) ?: return
        if (host.callbacks == null) return
        val session = sessions.getOrPut(fragment) { Session(owner) }
        // One baseline binding independent of subtitle/upscaling/history features.
        // Reuse the shared callback stack and forward every host call exactly once.
        session.callbacks.bind(host) { delegate, method, args ->
            if (method.name == "playerUpdated") session.playerUpdated(args?.getOrNull(0))
            ElevatePlayerCallbacks.forward(delegate, method, args)
        }
    }

    private fun use(activity: FragmentActivity) {
        if (activity in owners) return
        safe {
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
            owners.add(activity)
            activity.supportFragmentManager.visitElevateViews { _, f, _ -> safe { bind(f) } }
        }
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let(::use)
    }

    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        owners.forEach { owner -> safe { owner.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments) } }
        owners.clear()
        sessions.values.forEach { session -> safe { session.callbacks.detach() } }
        sessions.clear()
        // Do not mutate factories belonging to a currently prepared player on unload.
        // Every subsequent native player receives a fresh factory.
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) {
        (activity as? FragmentActivity)?.let(::use)
    }
    override fun onActivityStarted(activity: Activity) {
        (activity as? FragmentActivity)?.let(::use)
    }
    override fun onActivityResumed(activity: Activity) {
        (activity as? FragmentActivity)?.let(::use)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (activity is FragmentActivity && owners.remove(activity)) {
            safe { activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments) }
            sessions.keys.filter { sessions[it]?.owner === activity }.forEach {
                safe { sessions.remove(it)?.callbacks?.detach() }
            }
        }
    }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
