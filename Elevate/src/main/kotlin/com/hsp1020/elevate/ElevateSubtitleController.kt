
package com.hsp1020.elevate

import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel

import androidx.appcompat.content.res.AppCompatResources
import android.util.TypedValue
import android.content.SharedPreferences
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.R
import org.json.JSONArray
import org.json.JSONObject
import com.lagradost.cloudstream3.utils.getQualityFromName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.SyncWatchType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import kotlin.math.round
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.animation.LinearInterpolator
import android.content.Context
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.DataStore.getKey
import android.content.res.Resources
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import com.google.android.material.chip.Chip
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.ImageSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import android.widget.FrameLayout
import android.widget.Checkable
import androidx.media3.common.Player
import com.google.android.material.chip.ChipGroup
import androidx.core.content.ContextCompat
import androidx.appcompat.widget.AppCompatSpinner
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.NavOptions
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.result.ActorAdaptor
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import kotlin.math.roundToInt
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.HeaderViewListAdapter
import android.widget.ListView
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.database.DataSetObserver
import android.view.MotionEvent
import java.util.WeakHashMap
import com.lagradost.cloudstream3.ui.player.SubtitleCue
import com.lagradost.cloudstream3.ui.player.SubtitleOffsetItemAdapter
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin

internal class ElevateSubtitleController(
    private val pluginResources: Resources,
    private val onManualSubtitle: (GeneratorPlayer, Int, SubtitleData?) -> Unit
) {
    private companion object {
        const val AUTO_REFRESH_INTERVAL_MS = 10_000L
        const val AUTO_REFRESH_DURATION_MS = 300_000L
        const val AUTO_REFRESH_MAX_REQUESTS = 30
    }
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var focusTree: ViewTreeObserver? = null
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
        fragment?.view?.post { inspectDialogs() }
    }
    private var lastInstance = -1
    private var sortedDialog: Dialog? = null
    private var searchJob: Job? = null
    private var searchInstance: Int? = null
    private var searchVideoId: Int? = null
    private var pendingDialog: Dialog? = null
    private val refreshedOverlay = ElevateRefreshedSubtitleOverlay()
    private var overlaySelection: ElevateHostAccess.SubtitleProjection? = null
    private var externalProjection = false
    private var lateSelectionJob: Job? = null
    private var pickerStage: ElevateHostAccess.SubtitleStage? = null
    private var pickerStageDialog: Dialog? = null
    private val switchProbe = SubtitleSwitchDiagnostics.Probe()
    private val refreshedCues = linkedMapOf<String, ElevateSubtitleRefreshRegistry.Prepared>()
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null
    private var activeRefreshUrl: String? = null
    private var refreshGeneration = 0L
    private var autoRefreshUrl: String? = null
    private val spins = mutableMapOf<ImageButton, ObjectAnimator>()
    // Main-thread only. A foreground choice owns selection, not the lifetime
    // of another track's extraction, translation or bridge polling.
    private class Translation(val source: String, var automatic: Boolean, val sourceGeneration: Int? = null) {
        val id = System.identityHashCode(this)
        var extractionStarted = false
        lateinit var job: Job
        var language: String? = null
        var maySelect = true
        var output: String? = null
    }
    private val translations = mutableSetOf<Translation>()
    private var foregroundTask: Translation? = null
    private fun running(url: String?) = translations.firstOrNull {
        url != null && (it.output == url || (it.source == url &&
            (it.sourceGeneration == null || it.sourceGeneration == embedded.generation)))
    }

    private fun revokeSelection() {
        foregroundTask = null
        translations.forEach { it.maySelect = false }
    }

    private fun finishTranslation(target: GeneratorPlayer, task: Translation) {
        if (foregroundTask === task) foregroundTask = null
        if (!translations.remove(task)) return
        SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_END",
            "job=${task.id} sourceGeneration=${task.sourceGeneration} generation=${embedded.generation} output=${SubtitleSwitchDiagnostics.key(task.output)} canceled=${task.job.isCancelled}")
        if (task.sourceGeneration == null || task.sourceGeneration == embedded.generation)
            panelListener?.invoke(target, task.source)
        task.output?.takeIf { it != task.source }?.let { panelListener?.invoke(target, it) }
        refreshPickerIcons(selected(target), force = true)
    }

    private fun cancelTranslations(reason: String) {
        foregroundTask = null
        val jobs = translations.toList()
        translations.clear()
        jobs.forEach {
            SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_CANCEL", "job=${it.id} reason=$reason")
            it.job.cancel()
        }
        spins.keys.toList().forEach { stopAutoSpin(it) }
    }

    private val embedded = EmbeddedTextSession { url ->
        fragment?.let { target ->
            panelListener?.invoke(target, url)
            refreshPickerIcons(selected(target), force = true)
        }
    }
    private var mirrorTransition = false
    private var mirrorPreviousPlayer: Player? = null
    private var mirrorReady = true
    private var mirrorAwait: Job? = null
    private var mirrorApply: Job? = null
    private var mirrorSelection: SubtitleData? = null

    private fun cancelMirrorSelection() {
        mirrorAwait?.cancel()
        mirrorAwait = null
        mirrorApply?.cancel()
        mirrorApply = null
        mirrorSelection = null
    }

    // Called before stale numeric IDs are removed, or from the existing source
    // observer when a native picker changes the mirror. No new observer.
    fun prepareMirrorChange(target: GeneratorPlayer) {
        val vm = model ?: return
        if (target !== fragment || vm.state.instance != lastInstance || mirrorTransition) return
        mirrorTransition = true
        mirrorPreviousPlayer = target.playerView?.player
        mirrorReady = false
        mirrorApply?.cancel()
        mirrorApply = null
        if (foregroundTask == null && mirrorSelection == null && mirrorAwait?.isActive != true) {
            val choice = SubtitleLanguageNormalizer.manualChoice(target, vm.state.instance)
            val chosen = if (choice != null) choice.subtitle else vm.state.subtitles.firstOrNull { it.url == selectedUrl }
            if (chosen != null && (chosen.origin == SubtitleOrigin.DOWNLOADED_FILE || ElevateSubMakerHook.isLocal(chosen.url))) {
                mirrorSelection = chosen
            } else if (chosen?.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
                val extraction = embedded.portableSelection(chosen.url)
                if (extraction == null) SubtitleSwitchDiagnostics.log("MIRROR_SELECTION_SKIP",
                    "reason=index-not-captured track=${SubtitleSwitchDiagnostics.key(chosen.url)}")
                if (extraction != null) mirrorAwait = refreshScope.launch {
                    try {
                        val file = extraction.await()
                        mirrorSelection = file
                        SubtitleSwitchDiagnostics.log("MIRROR_SELECTION_READY",
                            "instance=${vm.state.instance} file=${SubtitleSwitchDiagnostics.key(file.url)}")
                        applyMirrorSelection()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        SubtitleSwitchDiagnostics.log("MIRROR_SELECTION_SKIP", "reason=extraction-failed")
                    }
                }
            }
            SubtitleSwitchDiagnostics.log("MIRROR_SELECTION_CAPTURE",
                "instance=${vm.state.instance} generation=${embedded.generation} chosen=${SubtitleSwitchDiagnostics.key(chosen?.url)} pending=${mirrorAwait?.isActive == true} file=${SubtitleSwitchDiagnostics.key(mirrorSelection?.url)}")
        }
        releaseOverlaySelection()
        refreshedOverlay.detach()
    }

    fun finishMirrorChange(target: GeneratorPlayer) {
        if (target !== fragment) return
        bindSource()
        if (mirrorTransition) {
            // The host did not actually change its source (e.g. loadLink failed).
            mirrorTransition = false
            mirrorReady = true
            mirrorPreviousPlayer = null
            cancelMirrorSelection()
            SubtitleSwitchDiagnostics.log("MIRROR_SELECTION_SKIP", "reason=no-source-change")
        }
    }

    private fun applyMirrorSelection() {
        val target = fragment ?: return
        val vm = model ?: return
        val sub = mirrorSelection ?: return
        val media = target.playerView?.player ?: return
        if (mirrorTransition || vm.state.instance != lastInstance ||
            media.playbackState != Player.STATE_READY ||
            (!mirrorReady && media === mirrorPreviousPlayer) || mirrorApply?.isActive == true) return
        val instance = vm.state.instance
        val epoch = embedded.generation
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val file = if (ElevateSubMakerHook.isLocal(sub.url))
                    target.context?.let { ElevateSubMakerHook.localTrack(it, sub.url) } ?: sub
                else sub
                val prepared = refreshedCues[sub.url] ?: prepareImported(file,
                    ElevateSubtitleRefreshRegistry.find(file.url)?.bridge != true)
                if (fragment !== target || model !== vm || vm.state.instance != instance ||
                    embedded.generation != epoch || target.playerView?.player !== media ||
                    media.playbackState != Player.STATE_READY || mirrorSelection !== sub || mirrorTransition) return@launch
                mirrorSelection = null
                mirrorApply = null
                val restored = sub.copy(mimeType = prepared?.mimeType ?: file.mimeType)
                if (vm.state.subtitles.none { it.url == restored.url && it.mimeType == restored.mimeType })
                    vm.modifyState { set(subtitles.filterNot { it.url == restored.url } + restored) }
                selectImported(target, restored, embeddedTranslation = true, prepared = prepared)
                SubtitleSwitchDiagnostics.log("MIRROR_RESELECT",
                    "instance=$instance generation=$epoch file=${SubtitleSwitchDiagnostics.key(sub.url)} selected=${SubtitleSwitchDiagnostics.key(selected(target))} preferred=${SubtitleSwitchDiagnostics.key(target.player.getCurrentPreferredSubtitle()?.url)}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mirrorSelection = null
                SubtitleSwitchDiagnostics.log("MIRROR_SELECTION_SKIP", "reason=apply-failed file=${SubtitleSwitchDiagnostics.key(sub.url)}")
            } finally {
                if (mirrorApply === coroutineContext[Job]) mirrorApply = null
            }
        }
        mirrorApply = job
        job.start()
    }

    private var syncJob: Job? = null
    private var syncUrl: String? = null
    private var observedPlayer: Player? = null
    private var verifySelection: (() -> Unit)? = null
    private var verificationTimeout: Job? = null
    private var observedRoot: View? = null
    private val playerLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        bindPlayer()
    }
    private var selectedUrl: String? = null
    private var translatedSource: String? = null
    private var panelListener: ((GeneratorPlayer, String) -> Unit)? = null
    private var iconSelectionUrl: String? = null
    private data class DeferredRefresh(
        val entry: ElevateSubtitleRefreshRegistry.Entry, val automatic: Boolean,
        val instance: Int, val videoId: Int?
    )
    private var queuedRefresh: DeferredRefresh? = null
    private var appliedRefresh: DeferredRefresh? = null
    private var refreshedOffsetDialog: Dialog? = null
    private var removeStateObserver: (() -> Unit)? = null
    private var removeLinksObserver: (() -> Unit)? = null
    private val playerListener = java.lang.reflect.Proxy.newProxyInstance(
        Player.Listener::class.java.classLoader,
        arrayOf(Player.Listener::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "onEvents" -> {
                updateRefreshedSubtitle()
                switchProbe.sample("EVENTS")
                null
            }
            "onCues" -> {
                switchProbe.sample("CUES")
                null
            }
            "onMediaItemTransition" -> {
                resetPlayerOutput()
                null
            }
            "onTracksChanged" -> {
                bindSource()
                fragment?.let(::refreshOverlaySelection)
                embedded.onIndexEvent()
                if (!mirrorTransition && observedPlayer?.playbackState == Player.STATE_READY) {
                    mirrorReady = true
                    mirrorPreviousPlayer = null
                }
                applyMirrorSelection()
                verifySelection?.invoke()
                switchProbe.sample("TRACKS")
                null
            }
            "onPlaybackStateChanged" -> {
                if (observedPlayer?.playbackState == Player.STATE_READY) {
                    embedded.onIndexEvent()
                    if (!mirrorTransition) {
                        mirrorReady = true
                        mirrorPreviousPlayer = null
                    }
                    applyMirrorSelection()
                    verifySelection?.invoke()
                }
                null
            }
            "onRenderedFirstFrame" -> {
                null
            }
            "onPlayerError" -> {
                null
            }
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevateSubtitlePlayerListener"
            else -> null
        }
    } as Player.Listener

    private fun selected(
        target: GeneratorPlayer, actual: String? = target.player.getCurrentPreferredSubtitle()?.url
    ): String? {
        val choice = SubtitleLanguageNormalizer.manualChoice(target, model?.state?.instance)
        return if (choice != null) choice.subtitle?.url else actual
    }

    fun onSelection(target: GeneratorPlayer, instance: Int, sub: SubtitleData?) {
        if (target !== fragment || model?.state?.instance != instance) {
            SubtitleSwitchDiagnostics.log("SELECT_IGNORED", "instance=$instance bound=${target === fragment} modelInstance=${model?.state?.instance} " + SubtitleSwitchDiagnostics.sub(sub))
            return
        }
        SubtitleSwitchDiagnostics.log("SELECT", "instance=$instance " + SubtitleSwitchDiagnostics.sub(sub) +
            " preferred=${SubtitleSwitchDiagnostics.key(target.player.getCurrentPreferredSubtitle()?.url)}")
        val url = sub?.url
        val previous = target.player.getCurrentPreferredSubtitle()
        if (previous != null && previous.url != url &&
            (previous.url == selectedUrl || overlaySelection?.track?.url == previous.url)) {
            // Only the outgoing manual switch owns these cues. Never clear a new track.
            target.subView?.setCues(emptyList())
        }
        cancelMirrorSelection()
        revokeSelection()
        changeSelection(url)
        if (sub?.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && manageEmbedded(target)) {
            bindSource()
            // Warming is best effort. A failed extraction never changes the playing track.
            runCatching { embedded.request(target, model ?: return, sub) }
        }
        if (appliedRefresh?.entry?.originalUrl != url) appliedRefresh = null
        if (sub?.origin == SubtitleOrigin.URL && ElevateSubMaker.isTranslationAction(sub) &&
            target.context?.let(ElevateSubMaker::translationEnabled) == true &&
            target.player.getCurrentPreferredSubtitle()?.url != url &&
            (refreshedCues[url]?.complete != true ||
                sub.getId() in SubtitleLanguageNormalizer.textTracks(target.playerView?.player?.currentTracks))) {
            SubtitleSwitchDiagnostics.log("SELECT_TRANSLATION_ACTION", "id=${SubtitleSwitchDiagnostics.key(url)}")
            ElevateSubMakerDownloads.selectPlayback(url)
        }
    }

    fun isOverlaySelection(target: GeneratorPlayer): Boolean =
        fragment === target && overlaySelection?.let { it.matches(target) && it.requested(target) } == true

    private fun externalEnabled(target: GeneratorPlayer, sub: SubtitleData): Boolean {
        val ctx = target.context ?: return false
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO || !isSubtitleRequestUrl(sub.url)) return false
        if (sub.mimeType !in setOf("application/x-subrip", "text/vtt", "text/x-ssa", "application/x-ssa")) return false
        if (ElevateSubMaker.isTranslationAction(sub) || ElevateSubMakerHook.isLocal(sub.url) ||
            sub.origin == SubtitleOrigin.DOWNLOADED_FILE) return ElevateSubMaker.translationEnabled(ctx)
        return ElevateSubMaker.searchEnabled(ctx) || ElevateSubMaker.translationEnabled(ctx)
    }

    private fun projectionEnabled(target: GeneratorPlayer, sub: SubtitleData, external: Boolean) =
        if (external) externalEnabled(target, sub)
        else target.context?.let(ElevateSubMaker::translationEnabled) == true

    private fun cancelLateSelection() {
        val job = lateSelectionJob
        lateSelectionJob = null
        job?.cancel()
    }

    private fun releasePickerStage() {
        val stage = pickerStage
        pickerStage = null
        pickerStageDialog = null
        if (stage != null) fragment?.let(stage::release)
    }

    private fun releaseOverlaySelection(nextUrl: String? = null, clearNative: Boolean = false) {
        val projection = overlaySelection ?: return
        overlaySelection = null
        externalProjection = false
        projection.release()
        val target = fragment
        if (clearNative && target != null && projection.matches(target) &&
            target.player.getCurrentPreferredSubtitle()?.url != nextUrl) {
            target.subView?.setCues(emptyList())
        }
        refreshedOverlay.detach()
    }

    // A native picker selection may change without a new Media3 track event
    // (e.g. choosing the actual backing track). Reconcile it on existing events
    // and dialog dismissal, before the logical selection is projected again.
    private fun refreshOverlaySelection(target: GeneratorPlayer) {
        val projection = overlaySelection ?: return
        if (!projection.matches(target)) {
            cancelLateSelection()
            releaseOverlaySelection()
            return
        }
        if (!projectionEnabled(target, projection.track, externalProjection)) {
            releaseTranslationOverlay()
            return
        }
        if (!projection.requested(target)) {
            cancelLateSelection()
            val chosen = runCatching {
                nativeSelectedSubtitleField?.get(target) as? SubtitleData
            }.getOrNull()
            releaseOverlaySelection(chosen?.url, clearNative = true)
            val instance = model?.state?.instance ?: return
            if (SubtitleLanguageNormalizer.manualChoice(target, instance)?.subtitle?.url == projection.track.url)
                onManualSubtitle(target, instance, chosen)
            return
        }
        val needsProjection = target.player.getCurrentPreferredSubtitle()?.url != projection.track.url
        if (projection.refresh(target)) {
            if (needsProjection) panelListener?.invoke(target, projection.track.url)
            return
        }
        // Host changed its selection implementation. Fall back only for the
        // same still-requested subtitle, never after a user/episode/source switch.
        val external = externalProjection
        cancelLateSelection()
        releaseOverlaySelection()
        val instance = model?.state?.instance ?: return
        val epoch = embedded.generation
        target.view?.post {
            if (fragment === target && model?.state?.instance == instance &&
                embedded.generation == epoch && projection.matches(target) &&
                overlaySelection == null && target.player.getCurrentPreferredSubtitle()?.url != projection.track.url &&
                projection.requested(target) && selected(target) == projection.track.url &&
                projectionEnabled(target, projection.track, external)) {
                runCatching {
                    if (external) reloadExternal(target)
                    else selectImported(target, projection.track, embeddedTranslation = true)
                }
                    .onFailure { android.util.Log.w("ElevateSubtitleOverlay", "Native fallback failed", it) }
            }
        }
    }

    fun releaseTranslationOverlay(force: Boolean = false) {
        val target = fragment ?: return
        if (force || pickerStage?.let { !externalEnabled(target, it.track) } == true) releasePickerStage()
        val projection = overlaySelection ?: return
        if (!force && projectionEnabled(target, projection.track, externalProjection)) return
        val restore = projection.matches(target) && projection.requested(target)
        cancelLateSelection()
        releaseOverlaySelection()
        if (!restore) return
        val instance = model?.state?.instance ?: return
        val actual = target.player.getCurrentPreferredSubtitle()
        onManualSubtitle(target, instance, actual)
        runCatching { ElevateHostAccess.select(target, actual, "overlayStop") }
    }

    // Player replacement during the same episode invalidates only the display.
    private fun resetPlayerOutput() {
        if (model?.state?.instance != lastInstance) clearRefreshState()
        else {
            if (overlaySelection?.let { projection -> fragment?.let(projection::matches) != true } == true) {
                cancelLateSelection()
                releaseOverlaySelection()
            }
            refreshedOverlay.detach()
            refreshedOffsetDialog = null
        }
    }

    private fun changeSelection(url: String?) {
        if (url == selectedUrl) return
        // A host selection reset during a mirror change is not a user choice.
        // Explicit choices still revoke ownership in onSelection().
        if (!mirrorTransition && foregroundTask?.sourceGeneration?.let { it != embedded.generation } != true)
            revokeSelection()
        stopVerification()
        cancelLateSelection()
        embedded.cancelWaitingExcept(url)
        SubtitleSwitchDiagnostics.log("SWITCH", "old=${SubtitleSwitchDiagnostics.key(selectedUrl)} new=${SubtitleSwitchDiagnostics.key(url)} " +
            "active=${SubtitleSwitchDiagnostics.key(activeRefreshUrl)} translated=${SubtitleSwitchDiagnostics.key(translatedSource)} generation=$refreshGeneration")
        fragment?.let { switchProbe.begin(it, url) }
        cancelRefresh()
        ElevateSubMakerDownloads.selectPlayback(null)
        translatedSource?.let { refreshedCues.remove(it) }
        translatedSource = null
        releaseOverlaySelection(url, clearNative = true)
        refreshedOverlay.detach(clearPreviousCues = true)
        selectedUrl = url
        switchProbe.sample("AFTER_DETACH")
    }

    private fun cancelRefresh() {
        val previous = activeRefreshUrl
        if (previous != null) SubtitleSwitchDiagnostics.log("CANCEL_REFRESH",
            "id=${SubtitleSwitchDiagnostics.key(previous)} generation=$refreshGeneration running=${refreshJob?.isActive}")
        refreshGeneration++
        refreshJob?.cancel()
        refreshJob = null
        activeRefreshUrl = null
        endAutoRefresh()
        if (previous?.toIntOrNull() != null) fragment?.let { panelListener?.invoke(it, previous) }
    }

    private fun clearRefreshState(reason: String = "episode-change") {
        cancelMirrorSelection()
        mirrorTransition = false
        mirrorReady = true
        mirrorPreviousPlayer = null
        syncJob?.cancel()
        syncUrl = null
        stopVerification()
        cancelLateSelection()
        releasePickerStage()
        cancelTranslations(reason)
        embedded.reset(model)
        cancelRefresh()
        ElevateSubMakerDownloads.selectPlayback(null)
        selectedUrl = null
        translatedSource = null
        if (searchInstance != model?.state?.instance ||
            searchVideoId != model?.state?.generatorState?.id) cancelSearch()
        refreshedCues.clear()
        releaseOverlaySelection()
        refreshedOverlay.detach()
        refreshedOffsetDialog = null
        iconSelectionUrl = null
        queuedRefresh = null
        appliedRefresh = null
    }

    private fun cancelSearch() {
        searchJob?.cancel()
        searchJob = null
        searchInstance = null
        searchVideoId = null
    }

    private fun manageEmbedded(f: GeneratorPlayer) = f.context?.let {
        ElevateFeaturePrefs.enabled(it, ElevateFeature.EMBEDDED_SUBTITLES)
    } == true

    fun bindSource() {
        val f = fragment ?: return
        val vm = model ?: return
        val manage = manageEmbedded(f)
        if (embedded.willChange(f, vm, manage)) prepareMirrorChange(f)
        if (!embedded.bind(f, vm, manage)) return
        mirrorTransition = false
        stopVerification()
        syncJob?.cancel()
        syncUrl = null
        cancelLateSelection()
        releasePickerStage()
        // The previous native track ID cannot be used to start a new extraction,
        // but already-started extraction/translation and local bridge polling
        // belong to the episode, not the Media3 source.
        translations.toList().forEach { task ->
            val cancel = task.sourceGeneration != null && task.sourceGeneration != embedded.generation &&
                !task.extractionStarted
            SubtitleSwitchDiagnostics.log("TRANSLATION_SOURCE_SWITCH",
                "job=${task.id} from=${task.sourceGeneration} to=${embedded.generation} output=${SubtitleSwitchDiagnostics.key(task.output)} automatic=${task.automatic} action=${if (cancel) "cancel-before-extraction" else "retain"}")
            if (cancel) task.job.cancel()
        }
        refreshedCues.keys.removeAll { it.toIntOrNull() != null }
        releaseOverlaySelection()
        refreshedOverlay.detach()
        refreshedOffsetDialog = null
    }

    fun prepareSync() {
        val f = fragment ?: return
        val vm = model ?: return
        val sub = f.player.getCurrentPreferredSubtitle() ?: return
        if (!manageEmbedded(f) || sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO) return
        bindSource()
        if (sub.url in refreshedCues || (syncUrl == sub.url && syncJob?.isActive == true)) return
        syncJob?.cancel()
        syncUrl = sub.url
        val epoch = embedded.generation
        syncJob = refreshScope.launch {
            try {
                val file = embedded.request(f, vm, sub).await()
                val prepared = ElevateSubtitleRefreshRegistry.fromTranslation(file.url, true)
                if (fragment !== f || epoch != embedded.generation || vm.state.instance != lastInstance ||
                    f.player.getCurrentPreferredSubtitle()?.url != sub.url) return@launch
                showResult(f, sub.url, prepared)
                refreshedOffsetDialog?.takeIf { it.isShowing }?.let(::showRefreshedCuesInOffsetDialog)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }

    private fun bindPlayer() {
        val current = fragment?.playerView?.player
        if (current === observedPlayer) return
        bindSource()
        observedPlayer?.removeListener(playerListener)
        resetPlayerOutput()
        SubtitleSwitchDiagnostics.log("PLAYER_BIND", "fragment=${System.identityHashCode(fragment)} " +
            "instance=$lastInstance old=${System.identityHashCode(observedPlayer)} new=${System.identityHashCode(current)} " +
            "lifecycle=${fragment?.lifecycle?.currentState} source=${embedded.generation}")
        observedPlayer = current
        current?.addListener(playerListener)
        if (!mirrorTransition && current != null && current !== mirrorPreviousPlayer &&
            current.playbackState == Player.STATE_READY) {
            mirrorReady = true
            mirrorPreviousPlayer = null
        }
        if (current != null) verifySelection?.invoke()
        applyMirrorSelection()
        runAppliedRefresh()
        appliedRefresh?.let { pending ->
            fragment?.let { panelListener?.invoke(it, pending.entry.originalUrl) }
        }
    }

    private fun runAppliedRefresh() {
        val deferred = appliedRefresh ?: return
        val target = fragment ?: return
        if (model?.state?.instance != deferred.instance ||
            model?.state?.generatorState?.id != deferred.videoId) {
            appliedRefresh = null
            return
        }
        if (selected(target) != deferred.entry.originalUrl || lateSelectionJob?.isActive == true) return
        appliedRefresh = null
        requestSubtitleRefresh(deferred.entry, null, deferred.automatic)
    }

    private fun refreshPickerIcons(url: String?, force: Boolean = false) {
        if (!force && iconSelectionUrl == url) return
        iconSelectionUrl = url
        val dialog = sortedDialog?.takeIf { it.isShowing } ?: return
        (dialog.findViewById<ListView>(R.id.sort_subtitles)?.adapter as? BaseAdapter)
            ?.notifyDataSetChanged()
        (dialog.findViewById<ListView>(R.id.sort_subtitles_options)?.adapter as? BaseAdapter)
            ?.notifyDataSetChanged()
    }

    private fun updateRefreshedSubtitle() {
        val target = fragment ?: return
        if (model?.state?.instance != lastInstance) {
            clearRefreshState()
            return
        }
        if (mirrorTransition || selected(target) != selectedUrl) bindSource()
        applyMirrorSelection()
        refreshOverlaySelection(target)
        val currentUrl = target.player.getCurrentPreferredSubtitle()?.url
        refreshPickerIcons(currentUrl)
        val requested = selected(target, currentUrl)
        SubtitleSwitchDiagnostics.changed("SELECTION_STATE", System.identityHashCode(target).toString(),
            "instance=${model?.state?.instance} preferred=${SubtitleSwitchDiagnostics.key(currentUrl)} requested=${SubtitleSwitchDiagnostics.key(requested)} " +
                "stored=${SubtitleSwitchDiagnostics.key(selectedUrl)} active=${SubtitleSwitchDiagnostics.key(activeRefreshUrl)}")
        changeSelection(requested)
        if (currentUrl != requested) {
            refreshedOverlay.detach()
            runAppliedRefresh()
            return
        }
        refreshedOverlay.bind(target)
        currentUrl?.let { url -> refreshedCues[url]?.let { applyOutput(target, url, it) } }
        refreshedOverlay.onPlayerEvent()
        runAppliedRefresh()
    }
    private val nativeSelectedSubtitleField get() = ElevateHostAccess.selected
    private val dialogField get() = ElevateHostAccess.sourceDialog
    private val offsetDialogField get() = ElevateHostAccess.subtitleDialog

    // Reuse the native offset adapter so its seek/offset and progress behavior stays intact.
    private fun showRefreshedCuesInOffsetDialog(dialog: Dialog) {
        val target = fragment ?: return
        val list = dialog.findViewById<RecyclerView>(R.id.subtitle_offset_recyclerview) ?: return
        val adapter = list.adapter as? SubtitleOffsetItemAdapter ?: return
        val items = refreshedCues() ?: return
        if (items.isEmpty()) return
        adapter.submitList(items)
        list.visibility = View.VISIBLE
        dialog.findViewById<View>(R.id.no_subtitles_loaded_notice)?.visibility = View.GONE
        val position = (target.player.getPosition() ?: 0L) + target.player.getSubtitleOffset()
        val index = items.indexOfLast { it.startTimeMs <= position }.coerceAtLeast(0)
        list.post { if (dialog.isShowing && list.adapter === adapter) list.scrollToPosition(index) }
    }

    private fun syncPlayerObservers() {
        val f = fragment ?: return
        val vm = model ?: return
        if (removeLinksObserver == null) {
            val observer = Observer<com.lagradost.cloudstream3.ui.player.VideoLive<Set<com.lagradost.cloudstream3.ui.player.VideoLink>>> {
                if (model === vm && vm.state.instance == lastInstance) bindPlayer()
            }
            vm.currentLinks.observe(f.viewLifecycleOwner.isolatedElevateOwner(), observer)
            removeLinksObserver = { vm.currentLinks.removeObserver(observer) }
        }
        if (focusTree == null) {
            f.activity?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.let {
                focusTree = it
                it.addOnWindowFocusChangeListener(focusListener)
            }
        }
    }

    // Run only when a dialog changes window focus or player state changes.
    private fun inspectDialogs() {
        val f = fragment ?: return
        val state = model?.state ?: return
        if (lastInstance != state.instance) {
            lastInstance = state.instance
            sortedDialog = null
            clearRefreshState()
            syncPlayerObservers()
        }
        bindPlayer()
        refreshOverlaySelection(f)
        val popup = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
        if (popup != null && popup.isShowing &&
            popup !== sortedDialog && popup !== pendingDialog) {
            pendingDialog = popup
            f.view?.post {
                pendingDialog = null
                if (popup.isShowing && fragment === f) {
                    val ctx = f.requireContext()
                    val vm = model ?: return@post
                    if ((ElevateSubMaker.translationEnabled(ctx) || ElevateSubMaker.searchEnabled(ctx)) &&
                        SubtitleLanguageNormalizer.sortPopup(popup, vm, f.playerView?.player?.currentTracks)) {
                        installRefreshIcons(popup, labelsOnly = !ElevateSubMaker.translationEnabled(ctx))
                    }
                    sortedDialog = popup
                }
            }
        }
        refreshPickerIcons(f.player.getCurrentPreferredSubtitle()?.url)
        val offsetDialog = runCatching { offsetDialogField?.get(f) as? Dialog }.getOrNull()
        if (offsetDialog != null && offsetDialog.isShowing &&
            offsetDialog !== refreshedOffsetDialog) {
            refreshedOffsetDialog = offsetDialog
            prepareSync()
            showRefreshedCuesInOffsetDialog(offsetDialog)
        }
    }

    fun watch(candidate: Fragment) {
        if (candidate !is GeneratorPlayer || candidate === fragment) return
        detach()
        fragment = candidate
        observedRoot = candidate.view?.also { it.addOnLayoutChangeListener(playerLayoutListener) }
        model = ViewModelProvider(candidate)[PlayerGeneratorViewModel::class.java]
        val currentModel = model ?: return
        val observer = Observer<com.lagradost.cloudstream3.ui.player.VideoLive<Resource<Unit>>> { event ->
            if (lastInstance != currentModel.state.instance) {
                clearRefreshState()
                lastInstance = currentModel.state.instance
                sortedDialog = null
                syncPlayerObservers()
            }
            bindPlayer()
            startAutomaticSearch(candidate)
        }
        currentModel.loadingLinks.observe(candidate.viewLifecycleOwner.isolatedElevateOwner(), observer)
        removeStateObserver = { currentModel.loadingLinks.removeObserver(observer) }
        inspectDialogs()
        // Also cover a player that was already loaded when the feature was enabled.
        startAutomaticSearch(candidate)
    }

    /**
     * Decorates only the native rows. Underlying ArrayAdapters, indices, selection
     * listeners and the StremioC order mapping remain unchanged.
     */
    private fun translationEntry(sub: SubtitleData): ElevateSubtitleRefreshRegistry.Entry? {
        val context = fragment?.context ?: return null.also {
            SubtitleSwitchDiagnostics.changed("NATIVE_ENTRY", SubtitleSwitchDiagnostics.key(sub.url), SubtitleSwitchDiagnostics.sub(sub) + " reason=NO_CONTEXT")
        }
        if (!ElevateSubMaker.canTranslate(context, sub)) return null.also {
            SubtitleSwitchDiagnostics.changed("NATIVE_ENTRY", SubtitleSwitchDiagnostics.key(sub.url), SubtitleSwitchDiagnostics.sub(sub) + " reason=INELIGIBLE")
        }
        return ElevateSubtitleRefreshRegistry.entryFor(sub).also {
            SubtitleSwitchDiagnostics.changed("NATIVE_ENTRY", SubtitleSwitchDiagnostics.key(sub.url),
                SubtitleSwitchDiagnostics.sub(sub) + " entry=${it != null}")
        }
    }

    fun applyTranslationIcon(button: ImageButton) {
        val iconId = pluginResources.getIdentifier("elevate_subtitle_refresh", "drawable", "com.example")
        if (iconId != 0) button.setImageDrawable(pluginResources.getDrawable(iconId, null))
        button.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
        button.contentDescription = "Translate subtitle"
    }

    private fun startAutomaticSearch(target: GeneratorPlayer) {
        val vm = model ?: return
        val context = target.context ?: return
        if (target !== fragment || !ElevateSubMaker.searchEnabled(context)) return
        val root = target.view ?: return
        val state = vm.state
        val generatorState = state.generatorState ?: return
        val manifest = ElevateSubMaker.manifest(context) ?: return
        val instance = state.instance
        val videoId = generatorState.id
        // Loading and success both notify the same observer. A completed or empty
        // search is also an attempt: never repeat it on player reload or panel access.
        if (searchInstance == instance && searchVideoId == videoId) return
        cancelSearch()
        searchInstance = instance
        searchVideoId = videoId
        fun current(): Boolean = fragment === target && target.view === root &&
            vm.state.instance == instance && vm.state.generatorState?.id == videoId &&
            ElevateSubMaker.searchEnabled(context) &&
            ElevateSubMaker.manifest(context) == manifest
        searchJob = refreshScope.launch {
            try {
                ElevateSubMaker.search(context, vm) { rows ->
                    withContext(Dispatchers.Main.immediate) {
                        if (!current()) throw CancellationException("Subtitle search context changed")
                        (generatorState.meta as? ResultEpisode)?.let {
                            ElevateSubMakerHook.addToCache(it.apiName to it.id, rows)
                        }
                        // Use the native state update once per response. Do not call
                        // addAndSelectSubtitles: that path reloads and selects a track.
                        vm.modifyState {
                            if (this.instance != instance ||
                                this.generatorState?.id != videoId) return@modifyState this
                            val seen = subtitles.mapTo(HashSet<String>()) { it.url }
                            val fresh = rows.filter { sub ->
                                val filterRow = if (ElevateSubMaker.isTranslationAction(sub))
                                    sub.copy(originalName = SubtitleLanguageNormalizer.displayName(sub.originalName))
                                else sub
                                when {
                                    !SubtitleLanguageNormalizer.isSelectable(filterRow) ||
                                        !vm.isValidSubtitle(filterRow) -> false
                                    !seen.add(sub.url) -> false
                                    else -> true
                                }
                            }
                            if (fresh.isEmpty()) this else add(fresh)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    private fun translationTrack(target: GeneratorPlayer, vm: PlayerGeneratorViewModel,
                                 result: ElevateSubMaker.Result): SubtitleData {
        val file = result.subtitle
        val alias = ElevateSubMakerHook.aliasFor(file)
        val rows = vm.state.subtitles
        val existing = rows.filter { (it.url == alias || it.url == file.url) && it.mimeType == file.mimeType }
        if (existing.isEmpty()) return file
        // A restored alias is a real Media3 track. Only reuse it for completed
        // results: progressive refresh and sync are keyed to the writable file.
        val tracks = SubtitleLanguageNormalizer.textTracks(target.playerView?.player?.currentTracks)
        val active = existing.filter { row ->
            val (group, index) = tracks[row.getId()] ?: return@filter false
            group.isTrackSupported(index) && (!result.progressive || row.url == file.url)
        }
        val selected = active.firstOrNull { it.url == file.url } ?: active.firstOrNull()
            ?: existing.firstOrNull { it.url == file.url } ?: file
        SubtitleSwitchDiagnostics.log("TRANSLATION_TRACK", "id=${SubtitleSwitchDiagnostics.key(selected.url)} " +
            "matches=${existing.size} active=${active.size} alias=${selected.url == alias}")
        return selected
    }

    private fun registerTranslation(vm: PlayerGeneratorViewModel, file: SubtitleData, selected: SubtitleData) {
        val alias = ElevateSubMakerHook.aliasFor(file)
        val other = if (selected.url == alias) file.url else alias
        if (vm.state.subtitles.any { it.url == other }) {
            vm.modifyState { set(subtitles.filterNot { it.url == other || it.url == selected.url } + selected) }
        } else if (vm.state.subtitles.none { it.url == selected.url && it.mimeType == selected.mimeType }) {
            vm.modifyState { set(subtitles.filterNot { it.url == selected.url } + selected) }
        }
    }

    private suspend fun prepareImported(
        sub: SubtitleData, complete: Boolean
    ): ElevateSubtitleRefreshRegistry.Prepared? {
        if (!sub.url.startsWith("file://", true)) return null
        return try {
            ElevateSubtitleRefreshRegistry.fromTranslation(sub.url, complete)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LinkageError) {
            null
        } catch (_: Exception) {
            null // Native import remains available if overlay decoding fails.
        }
    }

    private fun attachProjected(
        target: GeneratorPlayer, sub: SubtitleData,
        prepared: ElevateSubtitleRefreshRegistry.Prepared, external: Boolean
    ): Boolean {
        if (target.subView?.getChildAt(0) == null) return false
        val projection = overlaySelection?.takeIf { it.track.url == sub.url && it.matches(target) }
            ?: ElevateHostAccess.projectSubtitle(target, sub) ?: return false
        overlaySelection = projection
        externalProjection = external
        if (runCatching {
                refreshedOverlay.attach(target, sub.url, prepared)
                refreshedOverlay.isAttached(target, sub.url)
            }.getOrDefault(false)) return true
        releaseOverlaySelection()
        return false
    }

    private fun reloadExternal(target: GeneratorPlayer) {
        val before = ElevateHostAccess.captureSubtitlePlayback(target)
        val link = ElevateHostAccess.currentLink(target)
        if (link != null) ElevateHostAccess.loadLink.invoke(target, link, true)
        else {
            target.player.saveData()
            target.player.reloadPlayer(target.requireContext())
        }
        ElevateHostAccess.restoreSubtitlePlayback(target, before)
    }

    // Shared by the integrated panel and the native popup after Apply. Keep
    // the old text hidden while the one selected file is fetched and decoded.
    fun selectLateExternal(target: GeneratorPlayer, sub: SubtitleData): Boolean {
        val vm = model ?: return false
        val media = target.playerView?.player ?: return false
        if (fragment !== target || !externalEnabled(target, sub) ||
            media.playbackState != Player.STATE_READY ||
            sub.getId() in SubtitleLanguageNormalizer.textTracks(media.currentTracks)) return false
        if (isOverlaySelection(target) && overlaySelection?.track?.url == sub.url) return true
        val entry = ElevateSubtitleRefreshRegistry.entryFor(sub) ?: return false
        val instance = vm.state.instance
        val videoId = vm.state.generatorState?.id
        val epoch = embedded.generation
        if (SubtitleLanguageNormalizer.manualChoice(target, instance)?.subtitle?.url != sub.url)
            onManualSubtitle(target, instance, sub)
        cancelLateSelection()
        val make = ElevateSubMaker.isTranslationAction(sub)
        val cached = refreshedCues[sub.url]?.takeIf { !make || it.complete }
        val empty = ElevateSubtitleRefreshRegistry.Prepared(
            emptyList(), SubtitleTimeline(longArrayOf(), longArrayOf()))
        if (!attachProjected(target, sub, cached ?: empty, external = true)) return false
        if (cached != null) {
            showResult(target, sub.url, cached)
            SubtitleSwitchDiagnostics.log("EXTERNAL_NO_RELOAD",
                "id=${SubtitleSwitchDiagnostics.key(sub.url)} cache=true")
            return true
        }
        fun current() = fragment === target && model === vm &&
            vm.state.instance == instance && vm.state.generatorState?.id == videoId &&
            embedded.generation == epoch && target.playerView?.player === media &&
            selected(target) == sub.url && isOverlaySelection(target) && externalEnabled(target, sub)
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val result = when {
                    ElevateSubMakerHook.isLocal(sub.url) -> {
                        val context = target.context ?: error("Player detached")
                        val local = ElevateSubMakerHook.localTrack(context, sub.url)
                            ?: error("Translation expired")
                        ElevateSubtitleRefreshRegistry.fromTranslation(local.url,
                            ElevateSubtitleRefreshRegistry.find(local.url)?.bridge != true)
                    }
                    sub.origin == SubtitleOrigin.DOWNLOADED_FILE ->
                        ElevateSubtitleRefreshRegistry.fromTranslation(sub.url, !entry.bridge)
                    else -> ElevateSubtitleRefreshRegistry.refresh(entry, checkList = false, keepSource = !make)
                }
                if (!current()) return@launch
                showResult(target, sub.url, result)
                if (!refreshedOverlay.isAttached(target, sub.url)) error("External subtitle output unavailable")
                SubtitleSwitchDiagnostics.log("EXTERNAL_NO_RELOAD",
                    "id=${SubtitleSwitchDiagnostics.key(sub.url)} cache=false cues=${result.cues.size}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) {
                    releaseOverlaySelection()
                    runCatching { reloadExternal(target) }.onFailure {
                        android.util.Log.w("ElevateSubtitleOverlay", "External subtitle fallback failed", it)
                    }
                }
            } catch (e: LinkageError) {
                if (current()) {
                    releaseOverlaySelection()
                    runCatching { reloadExternal(target) }.onFailure {
                        android.util.Log.w("ElevateSubtitleOverlay", "External subtitle fallback failed", it)
                    }
                }
            } finally {
                if (lateSelectionJob === coroutineContext[Job]) {
                    lateSelectionJob = null
                    panelListener?.invoke(target, sub.url)
                    runAppliedRefresh()
                }
            }
        }
        lateSelectionJob = job
        job.start()
        return true
    }

    private fun selectImported(
        target: GeneratorPlayer, selected: SubtitleData, embeddedTranslation: Boolean = false,
        prepared: ElevateSubtitleRefreshRegistry.Prepared? = null
    ) {
        val vm = model ?: return
        onManualSubtitle(target, vm.state.instance, selected)
        if (embeddedTranslation || prepared != null || ElevateSubMakerHook.isLocal(selected.url)) {
            // Keep the host's requested subtitle for a later real source change,
            // but use the existing renderer if the new file is not a native track.
            target.player.setActiveSubtitles(vm.state.subtitles)
            checkNotNull(target.playerView?.player)
            val before = ElevateHostAccess.captureSubtitlePlayback(target)
            val reload = ElevateHostAccess.select(target, selected, "translation")
            if (reload == true) {
                if (prepared != null && attachProjected(target, selected, prepared, external = false)) {
                    showResult(target, selected.url, prepared)
                    SubtitleSwitchDiagnostics.log("TRANSLATION_NO_RELOAD",
                        "id=${SubtitleSwitchDiagnostics.key(selected.url)} complete=${prepared.complete}")
                    return
                }
                // Reflection/renderer mismatch or no prepared cues: native fallback.
                releaseOverlaySelection()
                target.player.saveData()
                target.player.reloadPlayer(target.requireContext())
                ElevateHostAccess.restoreSubtitlePlayback(target, before)
            } else if (prepared != null) {
                // The translated file was already present in the native media source.
                showResult(target, selected.url, prepared)
            }
        } else {
            val before = ElevateHostAccess.captureSubtitlePlayback(target)
            GeneratorPlayer::class.java.getDeclaredMethod("addAndSelectSubtitles", Array<SubtitleData>::class.java)
                .apply { isAccessible = true }.invoke(target, arrayOf(selected) as Any)
            ElevateHostAccess.restoreSubtitlePlayback(target, before)
        }
    }

    private fun stopVerification() {
        verifySelection = null
        verificationTimeout?.cancel()
        verificationTimeout = null
    }

    private fun verifyEmbeddedTranslation(target: GeneratorPlayer, vm: PlayerGeneratorViewModel,
                                          sub: SubtitleData, instance: Int, epoch: Int) {
        stopVerification()
        if (isOverlaySelection(target)) return
        bindPlayer()
        val id = sub.getId()
        val prefix = Regex("""^\d+:""")
        var initial = true
        var early = false
        var retried = false
        verifySelection = verify@{
            if (fragment !== target || model !== vm || vm.state.instance != instance ||
                embedded.generation != epoch || selected(target) != sub.url ||
                target.context?.let(ElevateSubMaker::translationEnabled) != true) {
                stopVerification()
                return@verify
            }
            val player = observedPlayer ?: return@verify
            if (player !== target.playerView?.player) return@verify
            val ready = player.playbackState == Player.STATE_READY
            for (group in player.currentTracks.groups) {
                if (group.type != androidx.media3.common.C.TRACK_TYPE_TEXT) continue
                for (i in 0 until group.length) {
                    if (group.getTrackFormat(i).id?.replace(prefix, "") != id) continue
                    if (group.isTrackSelected(i) && target.player.getCurrentPreferredSubtitle()?.url == sub.url) {
                        if (ready) stopVerification()
                    } else if (!retried && (ready || !early)) {
                        // Correct the first mismatched track list before rendering. Keep
                        // the READY retry if Media3 replaces it during preparation.
                        early = true
                        // The import may already have installed an override on a READY player.
                        retried = ready && !initial
                        runCatching { ElevateHostAccess.select(target, sub, if (retried) "readyRetry" else "verify") }
                    }
                    return@verify
                }
            }
        }
        verificationTimeout = refreshScope.launch {
            delay(10_000L)
            stopVerification()
        }
        verifySelection?.invoke()
        initial = false
    }

    private suspend fun chooseTarget(context: Context, languages: List<String>): String? {
        if (languages.size == 1) return languages.first()
        return suspendCancellableCoroutine { continuation ->
            val dialog = AlertDialog.Builder(context)
                .setTitle("Translation language")
                .setItems(languages.map(ElevateSubMaker::targetName).toTypedArray()) { _, which ->
                    if (continuation.isActive) continuation.resume(languages[which])
                }.setNegativeButton(android.R.string.cancel, null).create()
            dialog.setOnDismissListener {
                if (continuation.isActive) continuation.resume(null)
            }
            continuation.invokeOnCancellation { Handler(Looper.getMainLooper()).post { dialog.dismiss() } }
            dialog.show()
        }
    }

    private fun startTranslation(entry: ElevateSubtitleRefreshRegistry.Entry,
                                 button: ImageButton?, automatic: Boolean): Boolean {
        val target = fragment ?: return false
        val vm = model ?: return false
        val context = target.context ?: return false
        val sub = vm.state.subtitles.firstOrNull { it.url == entry.originalUrl } ?: return false.also {
            SubtitleSwitchDiagnostics.log("TRANSLATE_REJECT", "reason=SUBTITLE_NOT_FOUND id=${SubtitleSwitchDiagnostics.key(entry.originalUrl)}")
        }
        if (!ElevateSubMaker.canTranslate(context, sub)) return false
        SubtitleSwitchDiagnostics.log("TRANSLATE_START", SubtitleSwitchDiagnostics.sub(sub) + " automatic=$automatic instance=${vm.state.instance}")
        val instance = vm.state.instance
        val videoId = vm.state.generatorState?.id
        val internalTrack = sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        if (internalTrack) bindSource()
        val epoch = embedded.generation
        val task = if (internalTrack) Translation(sub.url, automatic, epoch) else null
        val pending = !internalTrack && target.player.getCurrentPreferredSubtitle()?.url != entry.originalUrl
        val generation = if (internalTrack) refreshGeneration else ++refreshGeneration
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            fun current() = fragment === target && model === vm &&
                vm.state.instance == instance && vm.state.generatorState?.id == videoId &&
                (if (task != null) task in translations
                 else generation == refreshGeneration && selected(target) == entry.originalUrl) &&
                ElevateSubMaker.translationEnabled(context)
            var applying = false
            var requestedTranslation: String? = null
            try {
                val languages = ElevateSubMaker.targets(context)
                if (!current()) return@launch
                val language = chooseTarget(context, languages) ?: return@launch
                SubtitleSwitchDiagnostics.log("TRANSLATE_TARGET", "id=${SubtitleSwitchDiagnostics.key(sub.url)} lang=$language")
                if (!current()) return@launch
                if (task != null) {
                    if (epoch != embedded.generation) {
                        SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_CANCEL", "job=${task.id} reason=source-changed-before-extraction")
                        return@launch
                    }
                    val existing = translations.firstOrNull {
                        it !== task && it.source == task.source && it.sourceGeneration == task.sourceGeneration && it.language == language
                    }
                    if (existing != null) {
                        if (automatic && existing.automatic) {
                            SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_CANCEL", "job=${existing.id} reason=user-toggle")
                            existing.job.cancel()
                            return@launch
                        }
                        if (automatic) existing.automatic = true
                        if (task.maySelect) {
                            cancelMirrorSelection()
                            existing.maySelect = true
                            val output = existing.output
                            if (output == null) foregroundTask = existing
                            else vm.state.subtitles.firstOrNull { it.url == output }?.let {
                                val prepared = refreshedCues[it.url] ?: prepareImported(it, false)
                                if (current() && task.maySelect) {
                                    selectImported(target, it, embeddedTranslation = true, prepared = prepared)
                                    verifyEmbeddedTranslation(target, vm, it, instance, epoch)
                                }
                            }
                        }
                        return@launch
                    }
                    task.language = language
                }
                if (task == null || task.maySelect) {
                    cancelMirrorSelection()
                    foregroundTask = task
                }
                val media = vm.state.generatorState
                val episode = media?.meta as? ResultEpisode
                val offline = media?.meta as? ExtractorUri
                val key = episode?.let { it.apiName to it.id } ?: offline?.parentId?.let { parent ->
                    val header = context.getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE, parent.toString())
                    val id = media?.id
                    if (header != null && id != null) header.apiName to id else null
                }
                if (task != null) {
                    if (epoch != embedded.generation) return@launch
                    task.extractionStarted = true
                    SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_START", "job=${task.id} instance=$instance generation=$epoch track=${SubtitleSwitchDiagnostics.key(sub.url)} automatic=${task.automatic}")
                }
                val original = if (internalTrack) embedded.translationSource(target, vm, sub) else sub
                if (!current()) return@launch
                task?.let {
                    SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_SOURCE", "job=${it.id} file=${SubtitleSwitchDiagnostics.key(original.url)} generation=${embedded.generation}")
                }
                SubtitleSwitchDiagnostics.log("TRANSLATE_CALL", "selected=${SubtitleSwitchDiagnostics.key(sub.url)} source=${SubtitleSwitchDiagnostics.key(original.url)}")
                val result = ElevateSubMaker.translate(context, original, language,
                    protectedUrls = vm.state.subtitles.map { it.url }.toSet(), media = key,
                    sourceBytes = if (!internalTrack) refreshedCues[original.url]?.sourceBytes else null,
                    embeddedSource = internalTrack,
                    legacySourceHash = embedded.legacySourceHash(original.url))
                if (!current()) return@launch
                val translated = translationTrack(target, vm, result)
                SubtitleSwitchDiagnostics.log("TRANSLATE_RESULT", SubtitleSwitchDiagnostics.sub(translated) + " progressive=${result.progressive}")
                requestedTranslation = translated.url
                val next = if ((task?.automatic ?: automatic) && result.progressive)
                    ElevateSubtitleRefreshRegistry.entryFor(translated) else null
                if (task != null) {
                    val prepared = if (foregroundTask === task) prepareImported(translated, !result.progressive) else null
                    if (!current()) return@launch
                    task.output = translated.url
                    if (foregroundTask === task) {
                        applying = true
                        sortedDialog?.takeIf { it.isShowing }?.dismiss()
                        registerTranslation(vm, result.subtitle, translated)
                        if (epoch != embedded.generation || mirrorTransition) {
                            mirrorSelection = translated
                            applyMirrorSelection()
                        } else {
                            selectImported(target, translated, embeddedTranslation = true, prepared = prepared)
                            if (current() && selected(target) == translated.url)
                                verifyEmbeddedTranslation(target, vm, translated, instance, epoch)
                        }
                        applying = false
                    } else {
                        val alias = ElevateSubMakerHook.aliasFor(result.subtitle)
                        if (vm.state.subtitles.none { it.url == translated.url || it.url == alias })
                            vm.modifyState { add(translated) }
                    }
                    SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_PUBLISH",
                        "job=${task.id} from=$epoch generation=${embedded.generation} file=${SubtitleSwitchDiagnostics.key(translated.url)} registered=${vm.state.subtitles.any { it.url == translated.url || it.url == ElevateSubMakerHook.aliasFor(result.subtitle) }} pendingSelection=${mirrorSelection?.url == translated.url} progressive=${result.progressive}")
                    // Different track IDs can resolve to the same content and writable file.
                    if (next != null && translations.none {
                            it !== task && it.automatic && it.output == translated.url
                        }) {
                        delay(AUTO_REFRESH_INTERVAL_MS)
                        poll(target, next, translated.url, true, ::current, task.id)
                    }
                    return@launch
                }
                // Native import unconditionally reloads the video. During startup
                // use the selected source for timing and display the translated cues.
                if (pending) {
                    val prepared = ElevateSubtitleRefreshRegistry.fromTranslation(translated.url, !result.progressive)
                    if (!current()) return@launch
                    translatedSource = entry.originalUrl
                    showResult(target, entry.originalUrl, prepared)
                    registerTranslation(vm, result.subtitle, translated)
                    if (next != null) {
                        delay(AUTO_REFRESH_INTERVAL_MS)
                        poll(target, next, entry.originalUrl, true, ::current)
                    }
                    return@launch
                }
                val prepared = prepareImported(translated, !result.progressive)
                if (!current()) return@launch
                activeRefreshUrl = null
                refreshJob = null
                endAutoRefresh()
                sortedDialog?.takeIf { it.isShowing }?.dismiss()
                if (next != null) appliedRefresh = DeferredRefresh(next, true, instance, videoId)
                registerTranslation(vm, result.subtitle, translated)
                selectImported(target, translated, prepared = prepared)
                if (next != null) target.view?.post { runAppliedRefresh() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                task?.let { SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_FAILED",
                    "job=${it.id} generation=${embedded.generation} error=${e.javaClass.simpleName}") }
                if (current() || (internalTrack && applying && fragment === target &&
                        vm.state.instance == instance && selected(target) == requestedTranslation))
                    CommonActivity.showToast(target.activity, "Subtitle translation failed", android.widget.Toast.LENGTH_SHORT)
            } finally {
                if (task != null) {
                    finishTranslation(target, task)
                } else if (generation == refreshGeneration) {
                    activeRefreshUrl = null
                    refreshJob = null
                    endAutoRefresh()
                    panelListener?.invoke(target, entry.originalUrl)
                }
            }
        }
        if (task != null) {
            task.job = job
            revokeSelection()
            cancelMirrorSelection()
            translations.add(task)
            foregroundTask = task
            SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_CREATE", "job=${task.id} instance=$instance generation=$epoch track=${SubtitleSwitchDiagnostics.key(task.source)} automatic=$automatic")
        } else {
            refreshJob = job
            activeRefreshUrl = entry.originalUrl
            if (automatic) autoRefreshUrl = entry.originalUrl
        }
        button?.let {
            if (automatic && it.isAttachedToWindow) startAutoSpin(it)
            else if (!automatic) {
                it.animate().cancel()
                it.rotation = 0f
                it.animate().rotation(360f).setDuration(800L).withEndAction { it.rotation = 0f }.start()
            }
        }
        job.start()
        panelListener?.invoke(target, entry.originalUrl)
        return true
    }

    private fun installRefreshIcons(dialog: Dialog, labelsOnly: Boolean = false) {
        val current = model?.state ?: return
        val list = dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return
        val options = dialog.findViewById<ListView>(R.id.sort_subtitles_options) ?: return
        val popup = SubtitleLanguageNormalizer.popupGroups(list, current.subtitles)
        val groups = popup.groups
        val order = popup.order

        fun groupAt(position: Int): List<SubtitleData>? {
            if (position !in 1..groups.size) return null
            return groups.getOrNull(order[position - 1])
        }

        // Keep the native adapter and Apply button's option indices unchanged.
        // Only reorder visible rows, and translate interactions back to native indices.
        val nativeOptions = groups.map { SubtitleLanguageNormalizer.nativeOptions(it) }
        val activeRanks = model?.let { SubtitleLanguageNormalizer.activeStremioRanks(it) }
        val mediaTracks = SubtitleLanguageNormalizer.textTracks(fragment?.playerView?.player?.currentTracks)
        val visibleOptions = nativeOptions.map { items ->
            SubtitleLanguageNormalizer.subtitleOptionOrder(items, mediaTracks, activeRanks)
        }
        fun optionOrder(): List<Int> {
            val checked = list.checkedItemPosition
            val index = order.getOrNull(checked - 1) ?: return emptyList()
            return visibleOptions.getOrNull(index) ?: emptyList()
        }
        fun optionAt(position: Int): SubtitleData? {
            val checked = list.checkedItemPosition
            val index = order.getOrNull(checked - 1) ?: return null
            return nativeOptions[index].getOrNull(optionOrder().getOrNull(position) ?: return null)
        }

        val parent = (list.adapter as? HeaderViewListAdapter)?.wrappedAdapter
            ?: list.adapter
        val adapter = parent as? ArrayAdapter<*> ?: return
        SubtitleSwitchDiagnostics.log("NATIVE_PICKER", "labelsOnly=$labelsOnly groupCount=${groups.size} adapterCount=${adapter.count}")
        if (adapter.count != groups.size + 1) return
        val selected = list.checkedItemPosition
        if (!labelsOnly) list.adapter = RefreshRowAdapter(adapter, sourceAt = { position ->
            val group = groupAt(position)
            val single = group?.singleOrNull()
            val separateOption = options.visibility == View.VISIBLE && options.adapter?.count == 1
            val entry = single?.takeUnless { separateOption }?.let { translationEntry(it) }
            SubtitleSwitchDiagnostics.changed("NATIVE_GROUP", "${System.identityHashCode(dialog)}:$position",
                "position=$position checked=${list.checkedItemPosition} size=${group?.size} separateOption=$separateOption " +
                    SubtitleSwitchDiagnostics.sub(single) + " entry=${entry != null}")
            entry
        })
        if (!labelsOnly && selected >= 0) list.setItemChecked(selected, true)

        val optionsParent = (options.adapter as? HeaderViewListAdapter)?.wrappedAdapter
            ?: options.adapter
        val optionsAdapter = optionsParent as? ArrayAdapter<*> ?: return
        options.setTag(R.id.sort_subtitles_options, optionsAdapter)
        val optionSelected = options.checkedItemPosition
        fun optionLabel(position: Int): String? {
            val sub = optionAt(position) ?: return null
            val number = position + 1
            ElevateSubMaker.optionLabel(sub.url, number)?.let { return it }
            if (labelsOnly) return null
            if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
                val embedded = dialog.context.getString(R.string.subtitles_from_embedded)
                return "$number ($embedded" +
                    (if (sub.nameSuffix.isNotBlank()) " · ${sub.nameSuffix}" else "") + ")"
            }
            val detail = sub.nameSuffix.takeIf { it.isNotBlank() && it.toIntOrNull() == null }
            return "$number" + (detail?.let { "($it)" } ?: "")
        }
        options.adapter = RefreshRowAdapter(optionsAdapter, { position ->
            val item = optionAt(position)
            val entry = item?.let { translationEntry(it) }
            SubtitleSwitchDiagnostics.changed("NATIVE_OPTION", "${System.identityHashCode(dialog)}:$position",
                "position=$position nativeIndex=${optionOrder().getOrNull(position)} checked=${options.checkedItemPosition} " +
                    SubtitleSwitchDiagnostics.sub(item) + " entry=${entry != null}")
            entry
        }, { position -> optionLabel(position) },
            { position -> optionOrder().getOrNull(position) ?: position })
        if (optionSelected >= 0) {
            val displayIndex = optionOrder().indexOf(optionSelected)
            options.setItemChecked(if (displayIndex >= 0) displayIndex else optionSelected, true)
        }
        iconSelectionUrl = fragment?.player?.getCurrentPreferredSubtitle()?.url

        fun checkedEntry(): ElevateSubtitleRefreshRegistry.Entry? {
            return optionAt(options.checkedItemPosition)
                ?.let { translationEntry(it) }
        }

        val target = fragment ?: return
        val popupInstance = current.instance
        val projectedAtOpen = overlaySelection?.takeIf { it.matches(target) }?.track?.url
        val selectionAtOpen = target.player.getCurrentPreferredSubtitle()?.url
        val sourceAtOpen = ElevateHostAccess.currentLink(target)
        fun stageCheckedSubtitle() {
            if (fragment !== target || model?.state?.instance != popupInstance || !dialog.isShowing) return
            releasePickerStage()
            val group = groupAt(list.checkedItemPosition) ?: return
            val sub = group.singleOrNull() ?: optionAt(options.checkedItemPosition) ?: return
            if (sub.url != selectionAtOpen && externalEnabled(target, sub)) {
                pickerStage = ElevateHostAccess.stageSubtitle(target, sub)
                if (pickerStage != null) pickerStageDialog = dialog
            }
        }
        dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                val stage = pickerStage.takeIf { pickerStageDialog === dialog }
                if (pickerStageDialog === dialog) releasePickerStage()
                if (fragment === target && model?.state?.instance == popupInstance) {
                    refreshOverlaySelection(target)
                    if (stage != null && target.playerView?.player === stage.media &&
                        ElevateHostAccess.currentLink(target) == sourceAtOpen &&
                        runCatching { (nativeSelectedSubtitleField?.get(target) as? SubtitleData)?.url }
                            .getOrNull() == stage.track.url) {
                        if (!selectLateExternal(target, stage.track)) {
                            runCatching { reloadExternal(target) }.onFailure {
                                android.util.Log.w("ElevateSubtitleOverlay", "Native selection fallback failed", it)
                            }
                        }
                    }
                    // Native Apply can replace the player before the dialog
                    // detaches. Preserve its explicit choice even when the
                    // projection was already released by the source callback.
                    if (projectedAtOpen != null &&
                        SubtitleLanguageNormalizer.manualChoice(target, popupInstance)?.subtitle?.url == projectedAtOpen) {
                        runCatching {
                            nativeSelectedSubtitleField?.get(target) as? SubtitleData
                        }.onSuccess { chosen ->
                            if (chosen?.url != projectedAtOpen)
                                onManualSubtitle(target, popupInstance, chosen)
                        }
                    }
                }
                val queued = queuedRefresh
                queuedRefresh = null
                if (queued != null && fragment === target &&
                    model?.state?.instance == queued.instance &&
                    model?.state?.generatorState?.id == queued.videoId &&
                    (runCatching {
                        nativeSelectedSubtitleField?.get(target) as? SubtitleData
                    }.getOrNull()?.url == queued.entry.originalUrl)) {
                    appliedRefresh = queued
                    updateRefreshedSubtitle()
                }
                if (sortedDialog === dialog) sortedDialog = null
            }
        })

        // TV remotes long-press the focused ListView item, not necessarily its child button.
        val groupLongClick = list.onItemLongClickListener
        list.onItemLongClickListener = AdapterView.OnItemLongClickListener { parentView, row, position, id ->
            val entry = if (list.checkedItemPosition == position &&
                !(options.visibility == View.VISIBLE && options.adapter?.count == 1))
                groupAt(position)?.singleOrNull()?.let { translationEntry(it) }
            else null
            val button = (row as? RefreshRow)?.getChildAt(1) as? ImageButton
            if (entry != null && button != null) {
                requestOrQueueRefresh(entry, button, automatic = true)
                true
            } else groupLongClick?.onItemLongClick(parentView, row, position, id) ?: false
        }
        val optionLongClick = options.onItemLongClickListener
        options.onItemLongClickListener = AdapterView.OnItemLongClickListener { parentView, row, position, id ->
            val item = if (options.checkedItemPosition == position) optionAt(position) else null
            val entry = item?.let { translationEntry(it) }
            val button = (row as? RefreshRow)?.getChildAt(1) as? ImageButton
            if (entry != null && button != null) {
                requestOrQueueRefresh(entry, button, automatic = true)
                true
            } else optionLongClick?.onItemLongClick(parentView, row, position, id) ?: false
        }

        // The native group listener updates options before StremioC's visual
        // reorder mapping updates the checked index. Rebind icons afterwards.
        val nativeClick = list.onItemClickListener
        list.onItemClickListener = AdapterView.OnItemClickListener { parentView, row, position, id ->
            val previous = list.checkedItemPosition
            nativeClick?.onItemClick(parentView, row, position, id)
            if (position in 0..groups.size) list.setItemChecked(position, true)
            val nativeIndex = options.checkedItemPosition
            val displayIndex = optionOrder().indexOf(nativeIndex)
            if (displayIndex >= 0) options.setItemChecked(displayIndex, true)
            if (position in 0..groups.size) stageCheckedSubtitle()
            (list.getChildAt(previous - list.firstVisiblePosition) as? RefreshRow)
                ?.setChecked(list.isItemChecked(previous))
            (row as? RefreshRow)?.setChecked(list.isItemChecked(position))
            if (queuedRefresh?.entry?.originalUrl != checkedEntry()?.originalUrl) queuedRefresh = null
            (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
            (options.adapter as? BaseAdapter)?.notifyDataSetChanged()
        }
        val nativeOptionClick = options.onItemClickListener
        options.onItemClickListener = AdapterView.OnItemClickListener { parentView, row, position, id ->
            val previous = options.checkedItemPosition
            val nativeIndex = optionOrder().getOrNull(position) ?: position
            nativeOptionClick?.onItemClick(parentView, row, nativeIndex, optionsAdapter.getItemId(nativeIndex))
            if (position in 0 until optionsAdapter.count) {
                options.setItemChecked(position, true)
                stageCheckedSubtitle()
            }
            (options.getChildAt(previous - options.firstVisiblePosition) as? RefreshRow)
                ?.setChecked(options.isItemChecked(previous))
            (row as? RefreshRow)?.setChecked(options.isItemChecked(position))
            if (queuedRefresh?.entry?.originalUrl != checkedEntry()?.originalUrl) queuedRefresh = null
            (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
            (options.adapter as? BaseAdapter)?.notifyDataSetChanged()
        }
    }

    private class RefreshRow(context: Context) : FrameLayout(context), Checkable {
        private var checked = false
        var onCheckedChanged: (() -> Unit)? = null
        override fun isChecked() = checked
        override fun toggle() = setChecked(!checked)
        override fun setChecked(value: Boolean) {
            checked = value
            isActivated = value
            getChildAt(0)?.isActivated = value
            (getChildAt(0) as? Checkable)?.isChecked = value
            onCheckedChanged?.invoke()
        }
    }

    private inner class RefreshRowAdapter(
        private val source: ArrayAdapter<*>,
        private val sourceAt: (Int) -> ElevateSubtitleRefreshRegistry.Entry?,
        private val displayAt: (Int) -> String? = { null },
        private val sourcePosition: (Int) -> Int = { it }
    ) : BaseAdapter() {
        private val originalEndPadding = WeakHashMap<TextView, Int>()
        private val observer = object : DataSetObserver() {
            override fun onChanged() = notifyDataSetChanged()
            override fun onInvalidated() = notifyDataSetInvalidated()
        }
        init { source.registerDataSetObserver(observer) }
        override fun getCount(): Int = source.count
        override fun getItem(position: Int): Any? = source.getItem(sourcePosition(position))
        override fun getItemId(position: Int): Long = source.getItemId(sourcePosition(position))
        override fun hasStableIds(): Boolean = source.hasStableIds()
        override fun isEnabled(position: Int): Boolean = source.isEnabled(sourcePosition(position))

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? RefreshRow) ?: RefreshRow(parent.context)
            row.onCheckedChanged = null
            val oldText = row.getChildAt(0) as? TextView
            val text = source.getView(sourcePosition(position), oldText, parent) as TextView
            displayAt(position)?.let { text.text = it }
            sourceAt(position)?.originalUrl?.let { url ->
                text.text = extractionLabel(url, text.text)
            }
            if (text !== oldText) {
                (text.parent as? ViewGroup)?.removeView(text)
                if (oldText != null) row.removeView(oldText)
                row.addView(text, 0, FrameLayout.LayoutParams(-1, -2))
            }
            row.setChecked((parent as? ListView)?.isItemChecked(position) == true)
            text.isActivated = row.isChecked
            (text as? Checkable)?.isChecked = row.isChecked
            // A focusable refresh button must not consume the native name action.
            text.setOnClickListener {
                (parent as? ListView)?.performItemClick(row, position, getItemId(position))
            }
            val button = (row.getChildAt(1) as? ImageButton) ?: ImageButton(parent.context).apply {
                val iconId = pluginResources.getIdentifier(
                    "elevate_subtitle_refresh", "drawable", "com.example"
                )
                setImageDrawable(
                    runCatching {
                        if (iconId != 0) pluginResources.getDrawable(iconId, null) else null
                    }.getOrNull() ?: parent.context.getDrawable(android.R.drawable.ic_popup_sync)
                )
                background = null
                foreground = null
                stateListAnimator = null
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                isFocusable = true
                contentDescription = getPluginSubtitleString(
                    "elevate_translate_subtitle", "Translate subtitle"
                )
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(view: View) {
                        if (view.visibility == View.VISIBLE &&
                            (running(view.tag as? String)?.automatic == true || (autoRefreshUrl != null && view.tag == autoRefreshUrl) ||
                                (queuedRefresh?.automatic == true &&
                                    view.tag == queuedRefresh?.entry?.originalUrl))) {
                            startAutoSpin(view as ImageButton)
                        }
                    }
                    override fun onViewDetachedFromWindow(view: View) {
                        stopAutoSpin(view as ImageButton)
                    }
                })
                row.addView(this, FrameLayout.LayoutParams(
                    (48 * resources.displayMetrics.density).toInt(), -1, Gravity.END or Gravity.CENTER_VERTICAL
                ))
            }
            val entry = sourceAt(position)
            val original = originalEndPadding.getOrPut(text) { text.paddingRight }
            if (button.tag != entry?.originalUrl) {
                button.animate().cancel()
                stopAutoSpin(button)
            }
            button.tag = entry?.originalUrl
            // ListView can update Checkable rows without rebinding the adapter.
            // Update the refresh action on the same event as the native checkmark.
            row.onCheckedChanged = {
                val selected = entry != null && (row.isChecked || entry.embedded)
                val queued = queuedRefresh?.takeIf {
                    selected && it.instance == model?.state?.instance &&
                        it.entry.originalUrl == entry?.originalUrl
                }
                val spinning = selected &&
                    (running(entry?.originalUrl)?.automatic == true || autoRefreshUrl == entry?.originalUrl || queued?.automatic == true)
                val right = original + if (selected) (48 * text.resources.displayMetrics.density).toInt() else 0
                if (text.paddingRight != right) {
                    text.setPadding(text.paddingLeft, text.paddingTop, right, text.paddingBottom)
                }
                button.visibility = if (selected) View.VISIBLE else View.GONE
                val playing = fragment?.player?.getCurrentPreferredSubtitle()?.url == entry?.originalUrl
                button.isEnabled = selected && (entry?.embedded == true || !playing ||
                    autoRefreshUrl == entry?.originalUrl || refreshJob?.isActive != true)
                button.alpha = if (button.isEnabled) 1f else 0.35f
                SubtitleSwitchDiagnostics.changed("NATIVE_BUTTON", "${System.identityHashCode(parent)}:$position",
                    "position=$position id=${SubtitleSwitchDiagnostics.key(entry?.originalUrl)} checked=${row.isChecked} embedded=${entry?.embedded} " +
                        "playing=$playing visible=${button.visibility == View.VISIBLE} enabled=${button.isEnabled} " +
                        "running=${refreshJob?.isActive} active=${SubtitleSwitchDiagnostics.key(activeRefreshUrl)} spinning=$spinning")
                if (!spinning) stopAutoSpin(button)
                if (spinning) {
                    if (button.isAttachedToWindow) startAutoSpin(button)
                } else if (button !in spins) {
                    if (queued == null) button.rotation = 0f
                }
            }
            row.onCheckedChanged?.invoke()
            if (entry != null) {
                button.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                button.setOnClickListener { requestOrQueueRefresh(entry, button) }
                button.setOnLongClickListener {
                    requestOrQueueRefresh(entry, button, automatic = true)
                    true
                }
            } else {
                button.setOnClickListener(null)
                button.setOnLongClickListener(null)
            }
            return row
        }
    }

    private fun getPluginSubtitleString(name: String, fallback: String): String {
        val id = pluginResources.getIdentifier(
            name, "string", "com.example"
        )
        return if (id != 0) runCatching { pluginResources.getString(id) }.getOrDefault(fallback)
        else fallback
    }

    private fun stopAutoSpin(button: ImageButton) {
        spins.remove(button)?.cancel() ?: return
        button.rotation = 0f
    }

    private fun startAutoSpin(button: ImageButton) {
        if (spins[button]?.isRunning == true) return
        button.animate().cancel()
        button.rotation = 0f
        spins[button] = ObjectAnimator.ofFloat(button, View.ROTATION, 0f, 360f).apply {
            duration = 800L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun endAutoRefresh() {
        autoRefreshUrl = null
        spins.keys.toList().filterNot { running(it.tag as? String)?.automatic == true }.forEach { stopAutoSpin(it) }
    }

    private fun requestOrQueueRefresh(
        entry: ElevateSubtitleRefreshRegistry.Entry, button: ImageButton, automatic: Boolean = false
    ) {
        val target = fragment ?: return
        val instance = model?.state?.instance ?: return
        SubtitleSwitchDiagnostics.log("NATIVE_BUTTON_CLICK", "id=${SubtitleSwitchDiagnostics.key(entry.originalUrl)} selected=${SubtitleSwitchDiagnostics.key(selected(target))} automatic=$automatic")
        if (entry.embedded || selected(target) == entry.originalUrl) {
            queuedRefresh = null
            requestSubtitleRefresh(entry, button, automatic)
        } else if (sortedDialog?.isShowing == true) {
            val previous = queuedRefresh
            val cancel = automatic && previous?.entry?.originalUrl == entry.originalUrl &&
                previous.automatic
            queuedRefresh = if (cancel) null else DeferredRefresh(
                entry, automatic, instance, model?.state?.generatorState?.id
            )
            stopAutoSpin(button)
            button.animate().cancel()
            button.rotation = 0f
            if (!cancel) {
                if (automatic) {
                    if (button.isAttachedToWindow) startAutoSpin(button)
                } else {
                    button.animate().rotation(360f).setDuration(800L)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .withEndAction { button.rotation = 0f }
                        .start()
                }
            }
        }
    }

    private fun applyOutput(target: GeneratorPlayer, url: String, result: ElevateSubtitleRefreshRegistry.Prepared) {
        if (mirrorTransition) return
        val current = target.player.getCurrentPreferredSubtitle() ?: return
        if (current.url != url) return
        // Preserve native ASS layout when simply opening the sync list or resetting to zero.
        if (current.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && target.player.getSubtitleOffset() == 0L)
            refreshedOverlay.detach()
        else refreshedOverlay.attach(target, url, result)
    }

    private fun showResult(target: GeneratorPlayer, url: String, result: ElevateSubtitleRefreshRegistry.Prepared) {
        if (url !in refreshedCues && refreshedCues.size >= 4) {
            refreshedCues.keys.firstOrNull { it != selectedUrl }?.let(refreshedCues::remove)
        }
        refreshedCues[url] = result
        applyOutput(target, url, result)
        panelListener?.invoke(target, url)
    }

    private suspend fun poll(
        target: GeneratorPlayer, entry: ElevateSubtitleRefreshRegistry.Entry, displayUrl: String,
        automatic: Boolean, current: () -> Boolean, taskId: Int? = null
    ) {
        val deadline = SystemClock.elapsedRealtime() + AUTO_REFRESH_DURATION_MS
        val attempts = if (automatic) AUTO_REFRESH_MAX_REQUESTS else 1
        for (attempt in 0 until attempts) {
            if (!current()) {
                break
            }
            val previous = refreshedCues[displayUrl]
            val starting = attempt == 0 && target.player.getCurrentPreferredSubtitle()?.url != displayUrl
            val result = if (automatic) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                // Joining the initial translation may outlast a normal polling request.
                withTimeout(if (starting) remaining else minOf(30_000L, remaining)) {
                    ElevateSubtitleRefreshRegistry.refresh(entry, previous, checkList = !starting && attempt % 3 == 0)
                }
            } else ElevateSubtitleRefreshRegistry.refresh(entry, previous, checkList = !starting)
            if (!current()) {
                break
            }
            if (entry.bridge && result.mimeType != previous?.mimeType) {
                val vm = model
                val uri = entry.originalUrl
                val alias = ElevateSubMakerHook.aliasForUrl(uri)
                if (vm != null && vm.state.subtitles.any {
                        (it.url == uri || it.url == alias) && it.mimeType != result.mimeType
                    }) vm.modifyState {
                    set(subtitles.map { row ->
                        if (row.url == uri || row.url == alias) row.copy(mimeType = result.mimeType) else row
                    }.toSet())
                }
            }
            if (result !== previous) showResult(target, displayUrl, result)
            else panelListener?.invoke(target, displayUrl)
            if (taskId != null) SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_REFRESH",
                "job=$taskId generation=${embedded.generation} file=${SubtitleSwitchDiagnostics.key(displayUrl)} attempt=${attempt + 1} complete=${result.complete} cues=${result.cues.size} selected=${selected(target) == displayUrl}")
            if (result.complete || !automatic || attempt + 1 >= attempts ||
                SystemClock.elapsedRealtime() + AUTO_REFRESH_INTERVAL_MS >= deadline) break
            delay(AUTO_REFRESH_INTERVAL_MS)
        }
    }

    private fun requestSubtitleRefresh(
        entry: ElevateSubtitleRefreshRegistry.Entry, button: ImageButton?, automatic: Boolean = false
    ): Boolean {
        val target = fragment ?: run {
            return false
        }
        val instance = model?.state?.instance ?: run {
            return false
        }
        if (target.context?.let(ElevateSubMaker::translationEnabled) != true) return false.also {
            SubtitleSwitchDiagnostics.log("REFRESH_REJECT", "reason=DISABLED id=${SubtitleSwitchDiagnostics.key(entry.originalUrl)}")
        }
        bindPlayer()
        val actual = selected(target)
        SubtitleSwitchDiagnostics.log("REFRESH_REQUEST", "id=${SubtitleSwitchDiagnostics.key(entry.originalUrl)} selected=${SubtitleSwitchDiagnostics.key(actual)} " +
            "embedded=${entry.embedded} bridge=${entry.bridge} automatic=$automatic running=${refreshJob?.isActive}")
        if (actual != entry.originalUrl && !entry.embedded) {
            SubtitleSwitchDiagnostics.log("REFRESH_REJECT", "reason=SELECTION_MISMATCH")
            return false
        }
        changeSelection(actual)
        if (lateSelectionJob?.isActive == true && !entry.embedded) {
            appliedRefresh = DeferredRefresh(entry, automatic, instance, model?.state?.generatorState?.id)
            return true
        }
        val active = running(entry.originalUrl)
        if (entry.embedded) {
            if (active != null && active.language == null) return false
            return startTranslation(entry, button, automatic)
        }
        if (active != null) {
            if (automatic && active.automatic) {
                SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_CANCEL", "job=${active.id} reason=user-toggle")
                active.job.cancel()
            }
            return false
        }
        if (automatic && autoRefreshUrl == entry.originalUrl) {
            cancelRefresh()
            panelListener?.invoke(target, entry.originalUrl)
            button?.isEnabled = true
            button?.alpha = 1f
            return false
        }
        val bridgeTask = if (entry.bridge && automatic) Translation(entry.originalUrl, true) else null
        if (bridgeTask == null && refreshJob?.isActive == true) {
            SubtitleSwitchDiagnostics.log("REFRESH_REJECT", "reason=BUSY active=${SubtitleSwitchDiagnostics.key(activeRefreshUrl)}")
            return false
        }
        if (!entry.bridge && !ElevateSubMaker.isMakeUrl(entry.originalUrl)) {
            return startTranslation(entry, button, automatic)
        }
        revokeSelection()
        val videoId = model?.state?.generatorState?.id
        val generation = if (bridgeTask == null) ++refreshGeneration else refreshGeneration
        if (bridgeTask == null) activeRefreshUrl = entry.originalUrl
        val originalTint = button?.imageTintList
        button?.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
        if (automatic) {
            if (bridgeTask == null) autoRefreshUrl = entry.originalUrl
            button?.let {
                if (it.isAttachedToWindow && it.visibility == View.VISIBLE) startAutoSpin(it)
            }
        } else {
            button?.let {
                it.isEnabled = false
                it.animate().cancel()
                it.rotation = 0f
                it.animate().rotation(360f).setDuration(800L)
                    .withEndAction { it.rotation = 0f }.start()
            }
        }
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            fun current(): Boolean = fragment === target && model?.state?.instance == instance &&
                model?.state?.generatorState?.id == videoId &&
                (if (bridgeTask == null) generation == refreshGeneration && selected(target) == entry.originalUrl
                 else bridgeTask in translations && target.context?.let(ElevateSubMaker::translationEnabled) == true)
            try {
                poll(target, entry, entry.originalUrl, automatic, ::current, bridgeTask?.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current()) {
                    CommonActivity.showToast(
                        target.activity, getPluginSubtitleString(
                            "elevate_translate_failed", "Subtitle translation failed"
                        ), android.widget.Toast.LENGTH_SHORT
                    )
                }
            } finally {
                if (bridgeTask != null) {
                    finishTranslation(target, bridgeTask)
                } else if (generation == refreshGeneration) {
                    activeRefreshUrl = null
                    if (automatic) endAutoRefresh()
                    refreshJob = null
                    if (button != null && button.tag == entry.originalUrl) {
                        val visible = fragment === target && model?.state?.instance == instance &&
                            selected(target) == entry.originalUrl
                        button.visibility = if (visible) View.VISIBLE else View.GONE
                        button.isEnabled = visible
                        button.alpha = if (visible) 1f else 0.35f
                        button.imageTintList = originalTint
                    }
                    panelListener?.invoke(target, entry.originalUrl)
                }
            }
        }
        if (bridgeTask != null) {
            bridgeTask.output = entry.originalUrl
            bridgeTask.job = job
            translations.add(bridgeTask)
            SubtitleSwitchDiagnostics.log("TRANSLATION_TASK_CREATE", "job=${bridgeTask.id} instance=$instance bridge=true file=${SubtitleSwitchDiagnostics.key(entry.originalUrl)} automatic=$automatic")
        } else refreshJob = job
        job.start()
        panelListener?.invoke(target, entry.originalUrl)
        return true
    }

    fun extractionLabel(url: String, label: CharSequence): CharSequence =
        embedded.progressFor(url)?.let {
            if (label.isEmpty()) "$it%" else android.text.TextUtils.concat(label, " · $it%")
        } ?: label

    fun syncPanelRefreshButton(url: String, button: ImageButton) {
        val task = running(url)
        val active = task != null || (activeRefreshUrl == url && refreshJob?.isActive == true)
        val queued = appliedRefresh?.let {
            it.entry.originalUrl == url && it.instance == model?.state?.instance
        } == true
        // A View is a disposable ListView child; the URL survives rebind/recreation.
        val running = active || queued
        val spinning = task?.automatic == true || autoRefreshUrl == url || (queued && appliedRefresh?.automatic == true)
        if (!spinning) stopAutoSpin(button)
        button.isEnabled = !running || spinning || (task != null && task.source == url && task.language != null)
        SubtitleSwitchDiagnostics.changed("PANEL_BUTTON_SYNC", SubtitleSwitchDiagnostics.key(url),
            "id=${SubtitleSwitchDiagnostics.key(url)} active=$active queued=$queued spinning=$spinning enabled=${button.isEnabled} visible=${button.visibility == View.VISIBLE}")
        if (spinning && button.isAttachedToWindow && button.visibility == View.VISIBLE &&
            button.isShown) {
            startAutoSpin(button)
        }
    }

    fun releasePanelRefreshButton(button: ImageButton) {
        stopAutoSpin(button)
    }

    fun setPanelListener(listener: ((GeneratorPlayer, String) -> Unit)?) {
        panelListener = listener
    }

    fun refreshAppearance() {
        val target = fragment ?: return
        val sub = target.player.getCurrentPreferredSubtitle()
        if (sub?.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO)
            refreshedCues[sub.url]?.let { applyOutput(target, sub.url, it) }
        refreshedOverlay.onSubtitleOffsetChanged()
    }

    /** Called directly from the integrated panel, never through a fake Dialog. */
    fun refreshSelected(automatic: Boolean = false, button: ImageButton? = null,
                        expectedUrl: String? = null): Boolean {
        val target = fragment ?: run {
            return false
        }
        val url = expectedUrl ?: selected(target) ?: return false
        SubtitleSwitchDiagnostics.log("PANEL_BUTTON_CLICK", "id=${SubtitleSwitchDiagnostics.key(url)} selected=${SubtitleSwitchDiagnostics.key(selected(target))} automatic=$automatic")
        val subtitle = model?.state?.subtitles?.firstOrNull { it.url == url } ?: run {
            SubtitleSwitchDiagnostics.log("REFRESH_REJECT", "reason=SUBTITLE_NOT_FOUND id=${SubtitleSwitchDiagnostics.key(url)}")
            return false
        }
        val entry = translationEntry(subtitle) ?: run {
            SubtitleSwitchDiagnostics.log("REFRESH_REJECT", "reason=NO_ENTRY id=${SubtitleSwitchDiagnostics.key(url)}")
            return false
        }
        return requestSubtitleRefresh(entry, button, automatic)
    }

    fun refreshedCues(candidate: GeneratorPlayer? = null): List<SubtitleCue>? {
        if (candidate != null && fragment !== candidate) return null
        val url = fragment?.player?.getCurrentPreferredSubtitle()?.url ?: return null
        return refreshedCues[url]?.cues?.mapNotNull { segment ->
            val lines = segment.cues.mapNotNull { it.text?.toString()?.takeIf(String::isNotBlank) }
            if (lines.isEmpty()) null else SubtitleCue(
                segment.startTimeMs, (segment.endTimeMs - segment.startTimeMs).coerceAtLeast(1L), lines
            )
        }
    }

    fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        fragment?.let { SubtitleSwitchDiagnostics.log("PLAYER_DETACH",
            "fragment=${System.identityHashCode(it)} instance=$lastInstance player=${System.identityHashCode(observedPlayer)} " +
                "lifecycle=${it.lifecycle.currentState} config=${it.activity?.isChangingConfigurations}") }
        switchProbe.stop()
        ElevateJavaAllocationProfile.traceHook("SubtitleController", "DETACH", fragment?.activity, fragment)
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        focusTree = null
        removeStateObserver?.invoke()
        removeStateObserver = null
        removeLinksObserver?.invoke()
        removeLinksObserver = null
        observedRoot?.removeOnLayoutChangeListener(playerLayoutListener)
        observedRoot = null
        observedPlayer?.removeListener(playerListener)
        observedPlayer = null
        selectedUrl = null
        cancelSearch()
        clearRefreshState("player-detach")
        fragment = null
        model = null
        lastInstance = -1
        sortedDialog = null
        pendingDialog = null
    }
}

/** A single refresh owner, separate from the optional four-tab player panel. */
internal class ElevateSubtitleRefreshHook(
    private val application: Application,
    pluginResources: Resources,
    onManualSubtitle: (GeneratorPlayer, Int, SubtitleData?) -> Unit
) : Application.ActivityLifecycleCallbacks {
    private val controller = ElevateSubtitleController(pluginResources, onManualSubtitle)
    private var activity: FragmentActivity? = null
    private val lifecycle = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: Bundle?
        ) { ElevateSubMakerHook.watch(fragment); controller.watch(fragment) }
        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) {
            ElevateSubMakerHook.watch(fragment)
            controller.watch(fragment)
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            controller.detach(fragment)
        }
    }
    private fun bind(next: FragmentActivity) {
        if (activity === next) return
        ElevateJavaAllocationProfile.traceHook("SubtitleRefresh", "ACTIVITY_ATTACH", next)
        unbind()
        activity = next
        next.supportFragmentManager.registerFragmentLifecycleCallbacks(lifecycle, true)
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { fragment ->
                if (fragment.view != null) ElevateSubMakerHook.watch(fragment)
                if (fragment is GeneratorPlayer && fragment.view != null) controller.watch(fragment)
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(next.supportFragmentManager)
    }
    private fun unbind() {
        ElevateJavaAllocationProfile.traceHook("SubtitleRefresh", "ACTIVITY_DETACH", activity)
        activity?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(lifecycle)
        controller.detach()
        activity = null
    }
    fun start() {
        current = this
        ElevateSubMakerHook.start(application)
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::bind)
    }
    fun stop() {
        controller.releaseTranslationOverlay(force = true)
        if (current === this) current = null
        ElevateSubMakerHook.stop()
        application.unregisterActivityLifecycleCallbacks(this)
        unbind()
    }
    fun refreshSelected(automatic: Boolean = false, button: ImageButton? = null,
                        expectedUrl: String? = null) =
        controller.refreshSelected(automatic, button, expectedUrl)
    fun onSelection(player: GeneratorPlayer, instance: Int, sub: SubtitleData?) =
        controller.onSelection(player, instance, sub)
    fun applyTranslationIcon(button: ImageButton) = controller.applyTranslationIcon(button)
    fun releasePanelRefreshButton(button: ImageButton) =
        controller.releasePanelRefreshButton(button)
    fun syncPanelRefreshButton(url: String, button: ImageButton) =
        controller.syncPanelRefreshButton(url, button)
    fun extractionLabel(url: String, label: CharSequence): CharSequence =
        controller.extractionLabel(url, label)
    fun setPanelListener(listener: ((GeneratorPlayer, String) -> Unit)?) =
        controller.setPanelListener(listener)
    fun prepareSync() = controller.prepareSync()
    fun bindSource() = controller.bindSource()
    fun prepareMirrorChange(player: GeneratorPlayer) = controller.prepareMirrorChange(player)
    fun finishMirrorChange(player: GeneratorPlayer) = controller.finishMirrorChange(player)
    fun isOverlaySelection(player: GeneratorPlayer) = controller.isOverlaySelection(player)
    fun selectLateExternal(player: GeneratorPlayer, sub: SubtitleData) = controller.selectLateExternal(player, sub)
    fun releaseTranslationOverlay() = controller.releaseTranslationOverlay()
    fun refreshedCues(candidate: GeneratorPlayer? = null): List<SubtitleCue>? = controller.refreshedCues(candidate)
    fun refreshAppearance() = controller.refreshAppearance()
    companion object {
        private var current: ElevateSubtitleRefreshHook? = null
        fun active(): ElevateSubtitleRefreshHook? = current
    }
    override fun onActivityStarted(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::bind)
    }
    override fun onActivityResumed(activity: Activity) {
        ElevateSubMakerHook.install()
        PipLibraryNavigation.playerHost(activity)?.let(::bind)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (this.activity === activity) unbind()
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
