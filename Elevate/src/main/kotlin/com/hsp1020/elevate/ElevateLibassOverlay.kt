package com.hsp1020.elevate

import android.graphics.Bitmap
import android.util.Log
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One display owner for the existing host libass instance. Never builds a second renderer/player. */
@OptIn(UnstableApi::class)
internal class ElevateLibassOverlay private constructor(
    private val support: Any, private val media: Player, private val abi: Abi
) {
    companion object {
        private val serial = AtomicLong()
        private val supportField by lazy {
            runCatching { CS3IPlayer::class.java.getDeclaredField("assSupport").accessible() }.getOrNull()
        }
        private fun Field.accessible() = apply { isAccessible = true }

        fun support(host: Any): Any? =
            runCatching { supportField?.get(host) }.getOrNull()

        // Missing class/field on older hosts is normal. Do not link against a new host ABI.
        private val binding by lazy {
            runCatching { Abi(Class.forName(
                "com.lagradost.cloudstream3.ui.player.LibassSubtitleSupport",
                false, CS3IPlayer::class.java.classLoader
            )) }.getOrNull()
        }

        fun available(): Boolean = binding != null

        /** A physically decoded ASS track can have no Media3 text cues at all. */
        fun physicalTrackReady(host: Any, player: Player): Boolean = runCatching {
            val abi = binding ?: return false
            val instance = support(host) ?: return false
            if (!abi.type.isInstance(instance) || abi.player.get(instance) !== player ||
                (abi.released.get(instance) as AtomicBoolean).get()) return false
            val selected = abi.selected.get(instance) as? String ?: return false
            (abi.tracks.get(instance) as? Map<*, *>)?.containsKey(selected) == true
        }.getOrDefault(false)

        fun open(support: Any, media: Player): ElevateLibassOverlay? = runCatching {
            val abi = binding ?: return null
            if (!abi.type.isInstance(support) || abi.player.get(support) !== media ||
                (abi.released.get(support) as AtomicBoolean).get()) return null
            ElevateLibassOverlay(support, media, abi)
        }.onFailure { Log.w("ElevateSubtitleOverlay", "Native ASS adapter unavailable", it) }.getOrNull()
    }

    private class Abi(val type: Class<*>) {
        private fun field(name: String): Field = type.getDeclaredField(name).apply { isAccessible = true }
        private fun method(name: String, vararg parameters: Class<*>) =
            type.getDeclaredMethod(name, *parameters).apply { isAccessible = true }

        val player = field("player")
        val released = field("isReleased")
        val selected = field("selectedTrackId")
        val clock = field("videoTimeMs")
        val view = field("overlayView")
        val tracks = field("tracks")
        val lock = field("nativeLock").get(null)
        val load = method("loadFullSubtitle", Format::class.java, ByteArray::class.java)
        val render = method("requestRender", Boolean::class.javaPrimitiveType!!)
        val clear = method("show", Bitmap::class.java)
        val retire = method("retireTrack", Long::class.javaPrimitiveType!!)
    }

    private class Request(val bytes: ByteArray, var current: () -> Boolean, var failure: () -> Unit)
    private data class Loaded(val id: String, val request: Request)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var desired: Request? = null
    private var loaded: Loaded? = null
    private var working = false
    private var closed = false
    private var hidden: View? = null
    private var oldVisibility = View.VISIBLE

    private fun alive() = !(abi.released.get(support) as AtomicBoolean).get() &&
        abi.player.get(support) === media

    @Suppress("UNCHECKED_CAST")
    // The host may desugar ConcurrentHashMap to j$.util.concurrent.ConcurrentHashMap.
    // Use the shared mutable Map ABI; removal still runs under the host's native lock.
    private fun tracks(): MutableMap<String, Long> = abi.tracks.get(support) as MutableMap<String, Long>

    private fun safe(action: () -> Unit) {
        runCatching(action).onFailure { Log.w("ElevateSubtitleOverlay", "Native ASS output failed", it) }
    }

    private fun restoreView() {
        hidden?.let { if (it.visibility == View.INVISIBLE) it.visibility = oldVisibility }
        hidden = null
    }

    private fun updateView(hide: Boolean) {
        val view = abi.view.get(support) as? View
        if (!hide || hidden !== view) restoreView()
        if (hide && view != null) {
            if (hidden == null) {
                hidden = view
                oldVisibility = view.visibility
            }
            view.visibility = View.INVISIBLE
        }
    }

    private fun select(id: String?, force: Boolean = false) {
        if (!alive()) return
        if (id == null) updateView(true)
        val changed = abi.selected.get(support) != id
        if (changed) {
            abi.selected.set(support, id)
            abi.clear.invoke(support, null)
        }
        if (id != null) updateView(false)
        if (changed || force) abi.render.invoke(support, true)
    }

    // Remove only our unique tracks, under the host's own native lock. If it is
    // already releasing, its normal release path owns all outstanding handles.
    private fun retire(id: String) = safe {
        synchronized(abi.lock) {
            if (alive()) tracks().remove(id)?.let { abi.retire.invoke(support, it) }
        }
    }

    private fun discardLoaded() {
        loaded?.id?.let(::retire)
        loaded = null
    }

    /** General subtitle overlay or pending native ASS: suppress the backing native layer. */
    fun suppress() {
        desired = null
        safe { select(null) }
        discardLoaded()
    }

    /** Called on the main thread; coalesce live preview updates and parse off the UI thread. */
    fun show(bytes: ByteArray, current: () -> Boolean, onFailure: () -> Unit) {
        if (closed) return
        desired?.takeIf { it.bytes === bytes }?.let {
            it.current = current
            it.failure = onFailure
            ensure()
            return
        }
        desired = Request(bytes, current, onFailure)
        safe { select(null) }
        discardLoaded()
        schedule()
    }

    private fun schedule() {
        if (working || closed || desired == null) return
        working = true
        scope.launch {
            try {
                while (!closed) {
                    val request = desired ?: break
                    val ready = loaded
                    if (ready?.request === request && runCatching { tracks().containsKey(ready.id) }.getOrDefault(false)) break
                    val id = "elevate-ass-${serial.incrementAndGet()}"
                    val ok = withContext(Dispatchers.Default) {
                        runCatching {
                            val format = Format.Builder().setId(id).setSampleMimeType(MimeTypes.TEXT_SSA).build()
                            abi.load.invoke(support, format, request.bytes) == true
                        }.onFailure { Log.w("ElevateSubtitleOverlay", "Native ASS load failed", it) }.getOrDefault(false)
                    }
                    if (closed || desired !== request || !runCatching { request.current() }.getOrDefault(false)) {
                        retire(id)
                        if (desired === request) desired = null
                        continue
                    }
                    if (!ok || !runCatching { alive() }.getOrDefault(false)) {
                        Log.i("ElevateSubtitleOverlay", "Native ASS load unavailable; using cue fallback")
                        retire(id)
                        desired = null
                        safe { select(null) }
                        safe(request.failure)
                        break
                    }
                    discardLoaded()
                    loaded = Loaded(id, request)
                    val applied = runCatching { select(id, true); alive() }.getOrDefault(false)
                    if (!applied) {
                        discardLoaded()
                        desired = null
                        safe { select(null) }
                        safe(request.failure)
                    } else {
                        Log.i("ElevateSubtitleOverlay", "Native ASS track attached without reload")
                    }
                    break
                }
            } finally {
                working = false
                // A newer request may have arrived while the old native parser ran.
                if (!closed && desired != null && loaded?.request !== desired) schedule()
            }
        }
    }

    /** Reassert after existing player events; the host tracks listener uses physical tracks. */
    fun ensure() = safe {
        if (closed || !alive()) return@safe
        val request = desired
        if (request != null && !runCatching { request.current() }.getOrDefault(false)) {
            suppress()
            return@safe
        }
        val current = loaded?.takeIf { it.request === request && tracks().containsKey(it.id) }
        select(current?.id)
        if (request != null && current == null) schedule()
    }

    fun renderAt(positionMs: Long) = safe {
        if (!closed && alive() && desired != null) {
            abi.clock.setLong(support, positionMs)
            abi.render.invoke(support, true)
        }
    }

    /** Restore the current physical native track, never a stale projected selection. */
    fun close() {
        if (closed) return
        closed = true
        desired = null
        safe {
            restoreView()
            if (alive()) {
                abi.clear.invoke(support, null)
                (support as Player.Listener).onTracksChanged(media.currentTracks)
                abi.render.invoke(support, true)
            }
        }
        discardLoaded()
        // In-flight parse is allowed to finish and retire its own unused track.
    }
}
