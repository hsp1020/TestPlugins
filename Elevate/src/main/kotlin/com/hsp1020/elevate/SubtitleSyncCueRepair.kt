package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.OptIn
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.text.TextRenderer
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.CustomSubtitleDecoderFactory
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleCue
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOffsetItemAdapter

/** Recover the native sync list from the active renderer if CloudStream loses its shared decoder reference. */
@OptIn(UnstableApi::class)
internal class SubtitleSyncCueRepair(private val application: Application) : Application.ActivityLifecycleCallbacks {
    private var host: FragmentActivity? = null
    private var fragment: GeneratorPlayer? = null
    private var player: Player? = null
    private var focusTree: ViewTreeObserver? = null
    private var offsetDialog: Dialog? = null
    private var repairedDialog: Dialog? = null

    private val dialogField get() = ElevateHostAccess.subtitleDialog


    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
        fragment?.view?.post { inspectDialog() }
    }
    private val cueListener = java.lang.reflect.Proxy.newProxyInstance(
        Player.Listener::class.java.classLoader,
        arrayOf(Player.Listener::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "onCues" -> {
                if (offsetDialog?.isShowing == true && repairedDialog !== offsetDialog) inspectDialog()
                null
            }
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevateSubtitleSyncCueRepairListener"
            else -> null
        }
    } as Player.Listener
    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?
        ) = watch(f)
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = watch(f)
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) = detach(f)
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }

    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        detach()
        host = null
    }

    private fun use(activity: FragmentActivity) {
        if (host === activity) return
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        detach()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
        activity.supportFragmentManager.visitElevatePlayers { player, _ -> watch(player) }
    }

    private fun watch(candidate: Fragment) {
        if (candidate !is GeneratorPlayer || !candidate.isAdded || candidate.view == null) return
        if (fragment !== candidate) {
            detach()
            fragment = candidate
            candidate.activity?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.let {
                focusTree = it
                it.addOnWindowFocusChangeListener(focusListener)
            }
        }
        bindPlayer()
        candidate.view?.post { inspectDialog() }
    }

    private fun bindPlayer() {
        val next = fragment?.playerView?.player
        if (next === player) return
        player?.removeListener(cueListener)
        player = next
        repairedDialog = null
        next?.addListener(cueListener)
    }

    companion object {
        private val decoderField = runCatching {
            TextRenderer::class.java.getDeclaredField("subtitleDecoderFactory")
                .apply { isAccessible = true }
        }.getOrNull()
        private val formatField = runCatching {
            TextRenderer::class.java.getDeclaredField("streamFormat")
                .apply { isAccessible = true }
        }.getOrNull()
        private val latestDecoderField = runCatching {
            CustomSubtitleDecoderFactory::class.java.getDeclaredField("latestDecoder").apply { isAccessible = true }
        }.getOrNull()
        private val decoderFormatField = runCatching {
            com.lagradost.cloudstream3.ui.player.CustomDecoder::class.java
                .getDeclaredField("fallbackFormat").apply { isAccessible = true }
        }.getOrNull()

        private fun invalidCue(cue: SubtitleCue) =
            cue.durationMs <= 0L && cue.text.all { it.isBlank() }

        private fun validCues(cues: List<SubtitleCue>): List<SubtitleCue> =
            if (cues.any(::invalidCue)) cues.filterNot(::invalidCue) else cues

        /** The sync list is a text navigation view, not the rendering timeline.
         * Coalesce equal ASS text across overlapping/abutting intervals; keep the
         * original styled cues, auto-sync fit and subtitle payload untouched. */
        internal fun displayCues(cues: List<SubtitleCue>, mimeType: String?): List<SubtitleCue> {
            if (mimeType != MimeTypes.TEXT_SSA && mimeType != "application/x-ssa") return cues
            if (cues.isEmpty() || cues.any { it.durationMs <= 0L || it.endTimeMs < it.startTimeMs }) return cues
            data class Line(val text: String, val start: Long, var end: Long)
            val lines = ArrayList<Line>()
            val lastByText = HashMap<String, Line>()
            for (cue in cues.sortedBy { it.startTimeMs }) {
                for (text in cue.text) {
                    if (text.isBlank()) continue
                    val last = lastByText[text]
                    if (last != null && last.end >= cue.startTimeMs) {
                        last.end = maxOf(last.end, cue.endTimeMs)
                    } else {
                        val line = Line(text, cue.startTimeMs, cue.endTimeMs)
                        lines.add(line)
                        lastByText[text] = line
                    }
                }
            }
            // Keep simultaneous lines grouped only if their whole interval matches.
            // Otherwise a shorter line would gain a false tail on a second pass.
            val result = lines.groupBy { it.start to it.end }.map { (time, group) ->
                SubtitleCue(time.first, time.second - time.first, group.map { it.text })
            }
            return if (result == cues) cues else result
        }

        /** Same active-renderer fallback for the native and integrated sync lists. */
        internal fun cuesForPlayer(f: GeneratorPlayer): List<SubtitleCue> {
            val selected = f.player.getCurrentPreferredSubtitle() ?: return emptyList()
            val active = f.playerView?.player as? ExoPlayer ?: return emptyList()
            // Media3 CUES bypass the legacy decoder factory. Its last decoder may
            // still contain an entirely different subtitle (including another language).
            if (selected.mimeType == MimeTypes.APPLICATION_MEDIA3_CUES) return emptyList()
            return validCues(rendererCues(active, selected))
        }

        private fun rendererCues(exo: ExoPlayer, selected: SubtitleData): List<SubtitleCue> {
            val selectedId = selected.getId()
            val field = decoderField ?: return emptyList()
            return runCatching {
                val syntheticFormat = if (
                    selectedId.startsWith(SubtitleLanguageNormalizer.SYNTHETIC_TEXT_TRACK_PREFIX)
                ) {
                    val tracks = exo.currentTracks
                    val (group, index) = SubtitleLanguageNormalizer.textTracks(tracks)[selectedId]
                        ?: return@runCatching emptyList()
                    val candidate = group.getTrackFormat(index)
                    if (SubtitleLanguageNormalizer.realTextTrackId(candidate.id) != null) null
                    else {
                        if (!group.isTrackSupported(index) || !group.isTrackSelected(index) ||
                            !SubtitleLanguageNormalizer.matchesEmbeddedFormat(selected, candidate))
                            return@runCatching emptyList()
                        // A synthetic ID exists only in the host picker. Media3 passes the
                        // selected TrackGroup's Format instance to its renderer and decoder.
                        // Refuse ambiguous or stale matches rather than equating null IDs.
                        val matches = tracks.groups.sumOf { other ->
                            if (other.type != C.TRACK_TYPE_TEXT) 0
                            else (0 until other.length).count { other.getTrackFormat(it) === candidate }
                        }
                        if (matches != 1) return@runCatching emptyList()
                        candidate
                    }
                } else null
                fun matches(format: Format): Boolean =
                    if (syntheticFormat != null) format === syntheticFormat
                    else SubtitleLanguageNormalizer.realTextTrackId(format.id) == selectedId

                for (index in 0 until exo.rendererCount) {
                    val renderer = exo.getRenderer(index) as? TextRenderer ?: continue
                    val format = formatField?.get(renderer) as? Format ?: continue
                    if (format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES || !matches(format)) continue
                    val factory = AssDrawingFix.nativeDecoderFactory(field.get(renderer)) ?: continue
                    // The renderer can have switched streams before its legacy decoder is replaced.
                    val decoder = latestDecoderField?.get(factory) as? java.lang.ref.WeakReference<*>
                    val parser = decoder?.get() ?: continue
                    val decoderFormat = decoderFormatField?.get(parser) as? Format ?: continue
                    if (!matches(decoderFormat)) continue
                    val cues = factory.getSubtitleCues()?.toList().orEmpty()
                    if (syntheticFormat != null && (formatField.get(renderer) !== format ||
                            latestDecoderField.get(factory) !== decoder)) continue
                    if (cues.isNotEmpty()) return@runCatching cues
                }
                emptyList()
            }.getOrDefault(emptyList())
        }
    }

    private fun inspectDialog() {
        val f = fragment ?: return
        bindPlayer()
        val dialog = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
            ?.takeIf { it.isShowing }
        if (dialog == null) {
            offsetDialog = null
            repairedDialog = null
            return
        }
        offsetDialog = dialog
        if (repairedDialog === dialog) return
        val list = dialog.findViewById<RecyclerView>(R.id.subtitle_offset_recyclerview) ?: return
        val adapter = list.adapter as? SubtitleOffsetItemAdapter ?: return
        val notice = dialog.findViewById<View>(R.id.no_subtitles_loaded_notice) ?: return
        // The native dialog initially reads the same legacy decoder, even for a
        // Media3 CUES track. Replace that list only with the current track's extraction.
        val selectedTrack = f.player.getCurrentPreferredSubtitle()
        if (selectedTrack?.mimeType == MimeTypes.APPLICATION_MEDIA3_CUES) {
            val refresh = ElevateSubtitleHook.active()
            val cues = refresh?.refreshedCues(f).orEmpty()
            repairedDialog = dialog
            adapter.submitList(cues)
            list.visibility = if (cues.isEmpty()) View.GONE else View.VISIBLE
            notice.visibility = if (cues.isEmpty()) View.VISIBLE else View.GONE
            if (cues.isNotEmpty()) {
                val time = (f.player.getPosition() ?: 0L) + f.player.getSubtitleOffset()
                val index = cues.indexOfLast { it.startTimeMs <= time }.coerceAtLeast(0)
                list.post {
                    if (dialog.isShowing && fragment === f && list.adapter === adapter)
                        list.scrollToPosition(index)
                }
            } else refresh?.prepareSync()
            return
        }
        // Remove invalid empty entries and coalesce ASS animation text for display only.
        val existing = adapter.immutableCurrentList
        if (existing.isNotEmpty()) {
            repairedDialog = dialog
            val cleaned = displayCues(validCues(existing), selectedTrack?.mimeType)
            if (cleaned !== existing) {
                adapter.submitList(cleaned) {
                    list.post {
                        if (dialog.isShowing && fragment === f && list.adapter === adapter) {
                            val time = (f.player.getPosition() ?: 0L) + f.player.getSubtitleOffset()
                            list.scrollToPosition(adapter.getLatestActiveItem(time))
                        }
                    }
                }
            }
            return
        }
        if (notice.visibility != View.VISIBLE) {
            repairedDialog = dialog
            return
        }
        val selected = f.player.getCurrentPreferredSubtitle() ?: return
        val active = f.playerView?.player as? ExoPlayer ?: return
        val cues = displayCues(cuesForPlayer(f), selected.mimeType)
        if (cues.isEmpty() || fragment !== f || f.playerView?.player !== active ||
            f.player.getCurrentPreferredSubtitle()?.url != selected.url) return

        repairedDialog = dialog
        adapter.submitList(cues)
        list.visibility = View.VISIBLE
        notice.visibility = View.GONE
        val position = (f.player.getPosition() ?: 0L) + f.player.getSubtitleOffset()
        val index = cues.indexOfLast { it.startTimeMs <= position }.coerceAtLeast(0)
        list.post {
            if (dialog.isShowing && fragment === f && list.adapter === adapter) {
                list.scrollToPosition(index)
            }
        }
    }

    private fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        player?.removeListener(cueListener)
        player = null
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        focusTree = null
        fragment = null
        offsetDialog = null
        repairedDialog = null
    }

    override fun onActivityResumed(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::use)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) {
            host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
            detach()
            host = null
        }
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
