package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.OptIn
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.C
import androidx.media3.common.Player as Media3Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.ui.subtitles.SUBTITLE_AUTO_SELECT_KEY
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import java.lang.ref.WeakReference

@OptIn(UnstableApi::class)
internal class EmbeddedSubtitleController(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    companion object {
        private var activeController: WeakReference<EmbeddedSubtitleController>? = null

        fun beforeSourceChange(candidate: GeneratorPlayer, nextLink: VideoLink) {
            ElevateSubtitleHook.active()?.prepareMirrorChange(candidate)
            activeController?.get()?.prepareSourceChange(candidate, nextLink)
        }

        fun afterSourceChange(candidate: GeneratorPlayer) {
            activeController?.get()?.takeIf { it.fragment === candidate }?.synchronizeSource()
            ElevateSubtitleHook.active()?.finishMirrorChange(candidate)
        }
    }

    private var host: FragmentActivity? = null
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var focusTree: ViewTreeObserver? = null
    private var pendingPlayerAttachTree: ViewTreeObserver? = null
    private val pendingPlayerAttachListener = ViewTreeObserver.OnPreDrawListener {
        if (fragment?.playerView?.player != null) {
            clearPendingPlayerAttach()
            synchronizeSource()
        }
        true
    }
    private fun clearPendingPlayerAttach() {
        pendingPlayerAttachTree?.takeIf { it.isAlive }
            ?.removeOnPreDrawListener(pendingPlayerAttachListener)
        pendingPlayerAttachTree = null
    }
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
        fragment?.view?.post { inspectDialogs() }
    }
    private var removeObserver: (() -> Unit)? = null
    private var player: Media3Player? = null
    private var instance: Int? = null
    private var linkUrl: String? = null
    private var previousEmbedded = emptySet<SubtitleData>()
    private var lastHandledSubtitles: Set<SubtitleData>? = null
    private var lastHandledInstance: Int? = null
    private var selectionDialog: Dialog? = null
    private var selectionBeforeDialog: SubtitleData? = null
    private var settings: SharedPreferences? = null
    private var preferredLanguage: String? = null
    private val dialogField get() = ElevateHostAccess.sourceDialog
    private val selectedField get() = ElevateHostAccess.selected
    private val linkField = runCatching {
        CS3IPlayer::class.java.getDeclaredField("currentLink")
            .apply { isAccessible = true }
    }.getOrNull()

    private val listener = java.lang.reflect.Proxy.newProxyInstance(
        Media3Player.Listener::class.java.classLoader,
        arrayOf(Media3Player.Listener::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "onTracksChanged", "onRenderedFirstFrame" -> {
                synchronizeSource()
                // CloudStream also sets its remembered subtitle during first render.
                // Reconcile the latest selection after the host callback has finished.
                val active = player
                val episode = instance
                fragment?.view?.post {
                    if (active != null && active === player && episode == instance)
                        selectEmbedded(active.currentTracks)
                }
                null
            }
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevateEmbeddedSubtitleListener"
            else -> null
        }
    } as Media3Player.Listener

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SUBTITLE_AUTO_SELECT_KEY) {
            preferredLanguage = readPreferredLanguage()
            val f = fragment ?: return@OnSharedPreferenceChangeListener
            val dialog = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
            if (dialog?.isShowing != true) {
                player?.currentTracks?.let(::selectEmbedded)
            }
        }
    }

    private fun readPreferredLanguage(): String? =
        runCatching { settings?.getString(SUBTITLE_AUTO_SELECT_KEY, null) }
            .getOrNull()?.trim()?.removeSurrounding("\"")
            ?.takeIf { it.isEmpty() || it.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) }

    private fun currentLinkUrl(f: GeneratorPlayer): String? =
        runCatching { (linkField?.get(f.player) as? ExtractorLink)?.url }.getOrNull()

    private fun selectedByHost(f: GeneratorPlayer): SubtitleData? =
        runCatching { selectedField?.get(f) as? SubtitleData }.getOrNull()

    fun onPanelSubtitleSelected(candidate: GeneratorPlayer) {
        if (candidate !== fragment) return
        synchronizeSource()
        // Keep embedded tracks active for the native picker before it checks for reload.
        player?.currentTracks?.let { tracks ->
            val available = SubtitleLanguageNormalizer.textTracks(tracks)
            activeEmbedded(candidate, available)
        }
    }

    private fun rememberDialogSelection(f: GeneratorPlayer) {
        val selected = selectedByHost(f)
        if (selected == selectionBeforeDialog) return
        instance?.let { SubtitleLanguageNormalizer.markManualSubtitle(f, it, selected) }
    }

    private fun trackDialog(f: GeneratorPlayer) {
        val shown = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
            ?.takeIf { it.isShowing }
        if (shown != null) {
            if (shown !== selectionDialog) {
                selectionDialog = shown
                selectionBeforeDialog = selectedByHost(f)
                shown.window?.decorView?.addOnAttachStateChangeListener(
                    object : View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(view: View) = Unit
                        override fun onViewDetachedFromWindow(view: View) {
                            view.removeOnAttachStateChangeListener(this)
                            if (selectionDialog !== shown || fragment !== f) return
                            rememberDialogSelection(f)
                            selectionDialog = null
                            selectionBeforeDialog = null
                        }
                    }
                )
            } else if (selectedByHost(f) != selectionBeforeDialog) {
                rememberDialogSelection(f)
            }
        } else if (selectionDialog != null) {
            rememberDialogSelection(f)
            selectionDialog = null
            selectionBeforeDialog = null
        }
    }

    private fun prepareSourceChange(candidate: GeneratorPlayer, nextLink: VideoLink) {
        if (fragment !== candidate) return
        previousEmbedded = previousEmbedded + model?.state?.subtitles.orEmpty().filter {
            it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        }
        discardPreviousEmbedded()
        // The upcoming loadLink() is the source change; do not clean its new tracks again.
        linkUrl = nextLink.first?.url
    }

    private fun discardPreviousEmbedded() {
        val stale = previousEmbedded
        previousEmbedded = emptySet()
        if (stale.isEmpty()) return
        val f = fragment
        if (f != null) {
            val manual = SubtitleLanguageNormalizer.manualChoice(f, instance)?.subtitle
            if (manual?.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && stale.any { it.url == manual.url })
                SubtitleLanguageNormalizer.restoreAutomatic(f)
        }
        if (f != null) {
            if (selectedByHost(f)?.let {
                    it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale
                } == true) runCatching { selectedField?.set(f, null) }
            if (f.player.getCurrentPreferredSubtitle()?.let {
                    it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale
                } == true) f.player.setPreferredSubtitles(null)
        }
        model?.let { vm ->
            if (vm.state.subtitles.any { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale }) {
                vm.modifyState {
                    set(subtitles.filterNot {
                        it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale
                    })
                }
            }
        }
        runCatching {
            val helper = f?.let(ElevateHostAccess::subtitleHelper) ?: return@runCatching
            val active = ElevateHostAccess.activeSubtitles(helper)
            if (active?.any { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale } == true) {
                helper.setActiveSubtitles(active.filterNot {
                    it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale
                }.toSet())
            }
            val all = helper.getAllSubtitles()
            if (all.any { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale }) {
                helper.setAllSubtitles(all.filterNot {
                    it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it in stale
                }.toSet())
            }
        }
    }


    private fun synchronizeSource() {
        val f = fragment ?: return
        val nextInstance = model?.state?.instance ?: return
        val current = f.playerView?.player
        val nextUrl = currentLinkUrl(f)
        val changedInstance = instance != null && instance != nextInstance
        val changedUrl = linkUrl != null && nextUrl != null && linkUrl != nextUrl
        val changedPlayer = current != null && current !== player
        // ExoPlayer replacement on reload is not a change of video source.
        val changedSource = changedInstance || changedUrl

        instance = nextInstance
        if (nextUrl != null) linkUrl = nextUrl
        if (changedSource || changedPlayer) ElevateSubtitleHook.active()?.bindSource()
        if (changedSource) {
            // A new episode has its own selection state; a mirror change does not.
            if (changedInstance) SubtitleLanguageNormalizer.restoreAutomatic(f, nextInstance)
            selectionDialog = null
            selectionBeforeDialog = null
            discardPreviousEmbedded()
        }
        if (changedPlayer) {
            player?.removeListener(listener)
            player = current
            current?.addListener(listener)
        }
        if ((changedSource || changedPlayer) && current != null) selectEmbedded(current.currentTracks)
    }


    private fun inspectDialogs() {
        val f = fragment ?: return
        if (f.playerView?.player?.let { it !== player } == true) synchronizeSource()
        trackDialog(f)
    }

    private fun markActive(f: GeneratorPlayer, embedded: Set<SubtitleData>): Boolean =
        runCatching {
            val helper = ElevateHostAccess.subtitleHelper(f) ?: return@runCatching false
            val existing = ElevateHostAccess.activeSubtitles(helper) ?: return@runCatching false
            val trackIds = embedded.mapTo(mutableSetOf<String>()) { it.url }
            val updated = existing.filterNot {
                it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it.url in trackIds
            }.toSet() + embedded
            if (updated != existing) helper.setActiveSubtitles(updated)
            true
        }.getOrDefault(false)

    private fun activeEmbedded(f: GeneratorPlayer, available: Map<String, Pair<Tracks.Group, Int>>): Set<SubtitleData> {
        val embedded = model?.state?.subtitles.orEmpty().filter { sub ->
            sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO &&
                available[sub.url]?.let { (group, index) ->
                    SubtitleLanguageNormalizer.matchesEmbeddedFormat(sub, group.getTrackFormat(index))
                } == true
        }.distinctBy { it.url }.toSet()
        if (embedded.isNotEmpty()) markActive(f, embedded)
        return embedded
    }

    private fun selectEmbedded(tracks: Tracks) {
        val f = fragment ?: return
        val current = player ?: return
        if (current !== f.playerView?.player || instance != model?.state?.instance) return
        trackDialog(f)
        if (selectionDialog?.isShowing == true ||
            ElevateSubtitleHook.active()?.isOverlaySelection(f) == true) return
        val choice = SubtitleLanguageNormalizer.manualChoice(f, instance)
        val available = SubtitleLanguageNormalizer.textTracks(tracks)
        if (available.isEmpty()) return
        val embedded = activeEmbedded(f, available)
        val target = if (choice != null) {
            // Keep the exact ID used when the media source was built, even if
            // later localization or suffix numbering changed the display name.
            choice.subtitle?.let { original ->
                if (original.getId() in available) original else
                    model?.state?.subtitles?.firstOrNull {
                        it.origin == original.origin && it.url == original.url && it.getId() in available
                    }
            }?.takeIf {
                val (group, index) = available.getValue(it.getId())
                group.isTrackSupported(index)
            }
        } else {
            val language = preferredLanguage ?: return
            val candidates = embedded.asSequence().filter {
                SubtitleLanguageNormalizer.supportedEmbedded(it, available)
            }
            SubtitleLanguageNormalizer.automaticSubtitle(candidates, language, null, available)
                ?: run {
                    // Only reject a known, mismatched embedded default. Preserve
                    // a preferred external track when it is already available.
                    if (embedded.none { sub ->
                            val (group, index) = available.getValue(sub.url)
                            group.isTrackSelected(index) && !SubtitleLanguageNormalizer.matchesPreference(sub, language)
                        }) return
                    selectedByHost(f)?.takeIf {
                        it.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO && it.getId() in available &&
                            SubtitleLanguageNormalizer.matchesPreference(it, language)
                    }
                }
        }
        if (target == null) {
            val playing = available.values.any { (group, index) -> group.isTrackSelected(index) }
            runCatching {
                if (choice?.subtitle == null) {
                    if (playing || selectedByHost(f) != null) ElevateHostAccess.select(f, null)
                } else if (playing) {
                    // Keep the pending host selection until its track becomes available.
                    current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
            }
            return
        }
        val (group, index) = available[target.getId()] ?: return
        if (!group.isTrackSupported(index)) return
        if (target.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO &&
            !SubtitleLanguageNormalizer.matchesEmbeddedFormat(target, group.getTrackFormat(index))) return
        if (group.isTrackSelected(index) && selectedByHost(f) == target) return
        // Update both GeneratorPlayer and CS3IPlayer so onRenderFirst cannot
        // reapply a stale track. Never reload the video from a track callback.
        runCatching {
            if (ElevateHostAccess.select(f, target, "trackChange") != false) {
                current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                    .build()
            }
        }
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, f: Fragment, v: View, saved: Bundle?
        ) = watch(f)
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = watch(f)
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) = detach(f)
    }

    fun start() {
        activeController = WeakReference(this)
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }

    fun stop() {
        if (activeController?.get() === this) activeController = null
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
        if (candidate === fragment) {
            synchronizeSource()
            return
        }
        detach()
        fragment = candidate
        ElevateJavaAllocationProfile.traceHook("EmbeddedSubtitleController", "ATTACH", host, candidate)
        model = ViewModelProvider(candidate)[PlayerGeneratorViewModel::class.java]
        val subtitleObserver = Observer<VideoLive<Set<SubtitleData>>> { event ->
            if (event != null && event.instance == model?.state?.instance) {
                synchronizeSource()
                if (lastHandledInstance == event.instance &&
                    (lastHandledSubtitles === event.value ||
                        lastHandledSubtitles == event.value)) return@Observer
                lastHandledInstance = event.instance
                lastHandledSubtitles = event.value
                previousEmbedded = model?.state?.subtitles
                    ?.filterTo(mutableSetOf()) { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }
                    ?: emptySet()
                player?.currentTracks?.let(::selectEmbedded)
                inspectDialogs()
            }
        }
        settings = candidate.context?.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        preferredLanguage = readPreferredLanguage()
        settings?.registerOnSharedPreferenceChangeListener(settingsListener)
        val observerOwner = candidate.viewLifecycleOwner.isolatedElevateOwner()
        model?.currentSubtitles?.observe(observerOwner, subtitleObserver)
        val linksObserver = Observer<VideoLive<Set<com.lagradost.cloudstream3.ui.player.VideoLink>>> {
            synchronizeSource()
        }
        model?.currentLinks?.observe(observerOwner, linksObserver)
        val loadingObserver = Observer<VideoLive<com.lagradost.cloudstream3.mvvm.Resource<Unit>>> {
            synchronizeSource()
        }
        model?.loadingLinks?.observe(observerOwner, loadingObserver)
        removeObserver = {
            model?.currentSubtitles?.removeObserver(subtitleObserver)
            model?.currentLinks?.removeObserver(linksObserver)
            model?.loadingLinks?.removeObserver(loadingObserver)
        }
        candidate.activity?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.let {
            focusTree = it
            it.addOnWindowFocusChangeListener(focusListener)
            if (candidate.playerView?.player == null) {
                pendingPlayerAttachTree = it
                it.addOnPreDrawListener(pendingPlayerAttachListener)
            }
        }
        synchronizeSource()
        candidate.view?.post { inspectDialogs() }
    }

    private fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        ElevateJavaAllocationProfile.traceHook("EmbeddedSubtitleController", "DETACH", host, fragment)
        clearPendingPlayerAttach()
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        focusTree = null
        player?.removeListener(listener)
        player = null
        settings?.unregisterOnSharedPreferenceChangeListener(settingsListener)
        settings = null
        removeObserver?.invoke()
        removeObserver = null
        fragment?.let { SubtitleLanguageNormalizer.restoreAutomatic(it) }
        fragment = null
        model = null
        instance = null
        linkUrl = null
        previousEmbedded = emptySet()
        lastHandledSubtitles = null
        lastHandledInstance = null
        selectionDialog = null
        selectionBeforeDialog = null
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
