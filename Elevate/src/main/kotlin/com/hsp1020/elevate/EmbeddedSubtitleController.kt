package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.view.View
import android.view.ViewGroup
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
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.ui.subtitles.SUBTITLE_AUTO_SELECT_KEY
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy

@OptIn(UnstableApi::class)
internal class EmbeddedSubtitleController(private val application: Application, val manageEmbedded: Boolean) :
    Application.ActivityLifecycleCallbacks {
    companion object {
        private var activeController: WeakReference<EmbeddedSubtitleController>? = null

        fun beforeSourceChange(candidate: GeneratorPlayer, nextLink: VideoLink) {
            activeController?.get()?.prepareSourceChange(candidate, nextLink)
        }

        fun afterSourceChange(candidate: GeneratorPlayer) {
            activeController?.get()?.takeIf { it.fragment === candidate }?.synchronizeSource()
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
    private val extraCaptionRegex = Regex(
        """（[^（）]*）[ \t]*|^[ \t]*[♬♪♫~～]+[ \t]*(?:\r?\n|$)|[⸨⸩≪≫⚟《》＜＞｟｠📱🔊\u2190-\u21FF\u2794\u2798-\u27AF\u27B1-\u27BE\u27F0-\u27FF\u2900-\u297F\u2B00-\u2B11\u2B30-\u2B4C\u2B60-\u2B73\u2B76-\u2B95\u2B98-\u2BB9]""",
        RegexOption.MULTILINE
    )
    private val captionOutputField = runCatching {
        SubtitleView::class.java.getDeclaredField("output").apply { isAccessible = true }
    }.getOrNull()
    private val captionCuesField = runCatching {
        SubtitleView::class.java.getDeclaredField("cues").apply { isAccessible = true }
    }.getOrNull()
    private var captionView: SubtitleView? = null
    private var captionNativeOutput: Any? = null
    private var captionWrappedOutput: Any? = null
    private var captionFailedView: SubtitleView? = null
    private var captionLayoutTree: ViewTreeObserver? = null
    private val captionLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        if (cleanExtraCaptions) fragment?.let(::attachCaptionOutput)
    }
    private var cleanExtraCaptions = false
    private val captionStyleListener: (SaveCaptionStyle) -> Unit = { style ->
        cleanExtraCaptions = style.removeCaptions
        monitorCaptionLayouts()
        if (cleanExtraCaptions) {
            fragment?.let(::attachCaptionOutput)
            refreshCaptionOutput()
        } else {
            restoreCaptionOutput()
            captionFailedView = null
        }
    }

    private val dialogField get() = ElevateHostAccess.sourceDialog
    private val selectedField get() = ElevateHostAccess.selected
    private val helperField = runCatching {
        CS3IPlayer::class.java.getDeclaredField("subtitleHelper")
            .apply { isAccessible = true }
    }.getOrNull()
    private val activeField = runCatching {
        PlayerSubtitleHelper::class.java.getDeclaredField("activeSubtitles")
            .apply { isAccessible = true }
    }.getOrNull()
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
        if (manageEmbedded) player?.currentTracks?.let { tracks ->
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
        if (!manageEmbedded) return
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
            val helper = helperField?.get(f?.player) as? PlayerSubtitleHelper
                ?: return@runCatching
            @Suppress("UNCHECKED_CAST")
            val active = activeField?.get(helper) as? Set<SubtitleData>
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


    /** Run once per emitted cue batch, after CloudStream's native ASCII caption filtering. */
    private fun cleanCaptionCues(cues: List<Cue>): List<Cue> {
        var cleaned: ArrayList<Cue>? = null
        cues.forEachIndexed { index, cue ->
            val original = cue.text
            val matches = if (cue.bitmap == null && original != null) {
                extraCaptionRegex.findAll(original).toList()
            } else emptyList()
            if (matches.isEmpty()) {
                cleaned?.add(cue)
                return@forEachIndexed
            }
            val result = SpannableStringBuilder(original ?: return@forEachIndexed)
            for (match in matches.asReversed()) {
                result.delete(match.range.first, match.range.last + 1)
            }
            val output = cleaned ?: ArrayList<Cue>(cues.size).also {
                it.addAll(cues.subList(0, index))
                cleaned = it
            }
            if (result.isNotBlank()) output.add(cue.buildUpon().setText(result).build())
        }
        return cleaned ?: cues
    }

    /** Only monitor layouts when both caption removal and Embedded Subtitle Management are on. */
    private fun monitorCaptionLayouts() {
        val next = if (cleanExtraCaptions) {
            host?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }
        } else null
        if (next === captionLayoutTree) return
        captionLayoutTree?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(captionLayoutListener)
        captionLayoutTree = next
        next?.addOnGlobalLayoutListener(captionLayoutListener)
    }

    private fun captionHookFailed(view: SubtitleView) {
        captionFailedView = view
    }

    /** Intercept Media3's existing subtitle output; never add a renderer or modify playback. */
    private fun attachCaptionOutput(f: GeneratorPlayer) {
        if (!cleanExtraCaptions) return
        val nativeView = f.subView ?: return
        val holder = nativeView.parent as? ViewGroup
        // The refreshed subtitle inherits native motion as a nested SubtitleView.
        val nested = (nativeView.childCount - 1 downTo 0).firstNotNullOfOrNull { index ->
            (nativeView.getChildAt(index) as? SubtitleView)?.takeIf { it.alpha > 0f }
        }
        val view = nested ?: (holder?.let { parent ->
            (parent.childCount - 1 downTo 0).firstNotNullOfOrNull { index ->
                (parent.getChildAt(index) as? SubtitleView)
                    ?.takeIf { it !== nativeView && it.alpha > 0f }
            }
        }) ?: nativeView
        if (captionFailedView === view) return
        val field = captionOutputField ?: return
        val currentOutput = runCatching { field.get(view) }.getOrElse {
            captionHookFailed(view)
            return
        } ?: return
        if (captionView === view && currentOutput === captionWrappedOutput) return
        restoreCaptionOutput()
        val update = runCatching {
            field.type.declaredMethods.first { it.name == "update" }.apply { isAccessible = true }
        }.getOrElse {
            captionHookFailed(view)
            return
        }
        val wrapper = runCatching {
            Proxy.newProxyInstance(field.type.classLoader, arrayOf(field.type)) { proxy, method, args ->
                when (method.name) {
                    "update" -> {
                        val parameters = args ?: return@newProxyInstance null
                        if (cleanExtraCaptions) {
                            @Suppress("UNCHECKED_CAST")
                            val cues = parameters.getOrNull(0) as? List<Cue>
                            if (cues != null) {
                                parameters[0] = cleanCaptionCues(cues)
                            }
                        }
                        runCatching { update.invoke(currentOutput, *parameters) }.getOrElse {
                            captionHookFailed(view)
                            view.post { if (captionView === view) restoreCaptionOutput() }
                            null
                        }
                    }
                    "equals" -> proxy === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "ElevateCaptionOutput"
                    else -> method.invoke(currentOutput, *(args ?: emptyArray()))
                }
            }
        }.getOrElse {
            captionHookFailed(view)
            return
        }
        if (runCatching { field.set(view, wrapper) }.onFailure {
                captionHookFailed(view)
            }.isFailure) return
        captionView = view
        captionNativeOutput = currentOutput
        captionWrappedOutput = wrapper
        refreshCaptionOutput()
    }

    private fun refreshCaptionOutput() {
        val view = captionView ?: return
        @Suppress("UNCHECKED_CAST")
        val cues = runCatching { captionCuesField?.get(view) as? List<Cue> }.getOrElse {
            captionHookFailed(view)
            return
        } ?: return
        if (runCatching { view.setCues(cues) }.onFailure {
                captionHookFailed(view)
            }.isFailure) restoreCaptionOutput()
    }

    private fun restoreCaptionOutput() {
        val view = captionView
        val native = captionNativeOutput
        val wrapper = captionWrappedOutput
        captionView = null
        captionNativeOutput = null
        captionWrappedOutput = null
        if (view != null && native != null && wrapper != null) {
            runCatching {
                val field = captionOutputField ?: return@runCatching
                if (field.get(view) === wrapper) {
                    field.set(view, native)
                    @Suppress("UNCHECKED_CAST")
                    val cues = captionCuesField?.get(view) as? List<Cue>
                    if (cues != null) view.setCues(cues)
                }
            }.onFailure { captionHookFailed(view) }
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
        if (changedSource || changedPlayer) ElevateSubtitleRefreshHook.active()?.bindSource()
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
        attachCaptionOutput(f)
    }


    private fun inspectDialogs() {
        val f = fragment ?: return
        if (f.playerView?.player?.let { it !== player } == true) synchronizeSource()
        attachCaptionOutput(f)
        trackDialog(f)
    }

    private fun markActive(f: GeneratorPlayer, embedded: Set<SubtitleData>): Boolean =
        runCatching {
            val helper = helperField?.get(f.player) as? PlayerSubtitleHelper
                ?: return@runCatching false
            @Suppress("UNCHECKED_CAST")
            val existing = activeField?.get(helper) as? Set<SubtitleData>
                ?: return@runCatching false
            val trackIds = embedded.mapTo(mutableSetOf<String>()) { it.url }
            val updated = existing.filterNot {
                it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it.url in trackIds
            }.toSet() + embedded
            if (updated != existing) helper.setActiveSubtitles(updated)
            true
        }.getOrDefault(false)

    private fun activeEmbedded(f: GeneratorPlayer, available: Map<String, Pair<Tracks.Group, Int>>): Set<SubtitleData> {
        val embedded = model?.state?.subtitles.orEmpty().filter {
            it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it.url in available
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
            ElevateSubtitleRefreshHook.active()?.isOverlaySelection(f) == true) return
        val choice = SubtitleLanguageNormalizer.manualChoice(f, instance)
        if (!manageEmbedded && choice == null) return
        val available = SubtitleLanguageNormalizer.textTracks(tracks)
        if (available.isEmpty()) return
        val embedded = if (manageEmbedded) activeEmbedded(f, available) else emptySet()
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
        if (manageEmbedded) {
            cleanExtraCaptions = SubtitlesFragment.getCurrentSavedStyle().removeCaptions
            SubtitlesFragment.applyStyleEvent += captionStyleListener
        }
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }

    fun stop() {
        if (activeController?.get() === this) activeController = null
        if (manageEmbedded) SubtitlesFragment.applyStyleEvent -= captionStyleListener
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
        if (manageEmbedded) settings = candidate.context?.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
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
        monitorCaptionLayouts()
        candidate.view?.post { inspectDialogs() }
    }

    private fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        ElevateJavaAllocationProfile.traceHook("EmbeddedSubtitleController", "DETACH", host, fragment)
        captionLayoutTree?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(captionLayoutListener)
        captionLayoutTree = null
        restoreCaptionOutput()
        captionFailedView = null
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
