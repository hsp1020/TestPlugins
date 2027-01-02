
package com.hsp1020.elevate

import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import android.animation.TimeInterpolator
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

private const val SUBTITLE_SPIN_MS = 1_200L
private const val SUBTITLE_CYCLE_MS = SUBTITLE_SPIN_MS + 300L

// Temporary selection diagnostics: do not log subtitle URLs, headers or credentials.
internal fun traceSubtitleReload(stage: String, sub: SubtitleData?, detail: String = "") {
    android.util.Log.i("ElevateSubReload", "$stage track=${sub?.url?.hashCode()?.toString(16)} origin=${sub?.origin} mime=${sub?.mimeType} $detail")
}

// One diagnostic per actual sync stage, not per player event. No URLs or subtitle text.
internal fun traceSubtitleSync(stage: String, url: String?, detail: String = "") {
    android.util.Log.i("ElevateSubtitleSync", "$stage track=${url?.hashCode()?.toString(16)} $detail")
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ElevateSubtitleController(
    private val pluginResources: Resources,
    private val onManualSubtitle: (GeneratorPlayer, Int, SubtitleData?) -> Unit,
    private val presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
    private val cast: (LoadResponse, Int?) -> List<String>?
) {
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var focusTree: ViewTreeObserver? = null
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        val target = fragment ?: return@OnWindowFocusChangeListener
        target.view?.post {
            if (fragment !== target) return@post
            inspectDialogs()
            // Cached aliases may arrive while a dialog owns focus. Reuse the
            // existing window callback after the explicit picker choice has
            // been reconciled, rather than waiting for another track event.
            if (hasFocus && target.view?.hasWindowFocus() == true)
                model?.let { considerRemembered(target, it) }
        }
    }
    private var lastInstance = -1

    private fun translationContext(vm: PlayerGeneratorViewModel): String =
        runCatching { SubtitleTranslationContext.build(vm, presentation, cast) }
            .onFailure { android.util.Log.w("ElevateSubContext", "Context unavailable", it) }
            .getOrDefault("")

    private var sortedDialog: Dialog? = null
    private data class MemoryPicker(val dialog: Dialog, val instance: Int, val source: Any?, val initial: String?)
    private var memoryPicker: MemoryPicker? = null
    private var pendingDialog: Dialog? = null
    private val refreshedOverlay = ElevateSubtitleOverlay()
    private var overlaySelection: ElevateHostAccess.SubtitleProjection? = null
    private var noReloadEnabled = false
    private var lastCustomRenderer = false
    private var lateSelectionJob: Job? = null
    private data class PendingExternal(
        val instance: Int, val videoId: Int?, val media: Player?,
        val track: SubtitleData, val prepared: ElevateSubtitleLoader.Prepared?
    )
    private var pendingExternal: PendingExternal? = null
    private var pickerStage: ElevateHostAccess.SubtitleStage? = null
    private var pickerStageDialog: Dialog? = null
    private val refreshedCues = linkedMapOf<String, ElevateSubtitleLoader.Prepared>()
    private var drawingReparseJob: Job? = null
    private fun cachedCues(url: String, analysis: Boolean = false) =
        refreshedCues[url]?.takeIf { (analysis || !it.analysisOnly) && it.matchesDecodingPolicy() }
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val remembered = RememberSubtitleSession(refreshScope)

    fun rememberExplicit(target: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData?) {
        if (fragment === target && model === vm) runCatching {
            remembered.explicit(target, vm, sub)
        }.onFailure { android.util.Log.w("ElevateSubtitleMemory", "Explicit selection capture failed", it) }
    }

    fun considerRemembered(target: GeneratorPlayer, vm: PlayerGeneratorViewModel) {
        if (fragment !== target || model !== vm || sortedDialog?.isShowing == true ||
            runCatching { (dialogField?.get(target) as? Dialog)?.isShowing }.getOrNull() == true) return
        runCatching { remembered.consider(target, vm, ready = { sub ->
            sub == null || !externalText(sub) || publishExternalSelection(target, sub) != null
        }) { sub ->
            val instance = vm.state.instance
            val prior = target.player.getCurrentPreferredSubtitle()
            val media = target.playerView?.player ?: return@consider false
            if (prior?.url == sub?.url) {
                // Guard the initial native match against later language-based upgrades.
                SubtitleLanguageNormalizer.markManualSubtitle(target, instance, sub)
                SubtitleLanguageNormalizer.manualChoice(target, instance)?.automatic = false
                return@consider true
            }
            val native = sub == null || SubtitleLanguageNormalizer.textTracks(media.currentTracks).let {
                val track = it[sub.url] ?: it[sub.getId()]
                track?.let { (group, index) -> group.isTrackSupported(index) } == true
            }
            SubtitleLanguageNormalizer.markManualSubtitle(target, instance, sub)
            val applied = runCatching {
                if (customRenderer(target) && sub != null && externalEnabled(target, sub))
                    ElevateSubtitleHook.needsReload(target, sub, "remembered") == false &&
                        (isOverlaySelection(target) || pendingExternal?.track?.url == sub.url)
                else if (native && ElevateHostAccess.select(target, sub, "remembered") == false) true
                else if (sub != null && sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO)
                    selectLateExternal(target, sub)
                else false
            }.getOrDefault(false)
            if (!applied) restoreRememberedFallback(target, vm, sub?.url ?: "off")
            applied
        } }.onFailure { android.util.Log.w("ElevateSubtitleMemory", "Remembered selection failed", it) }
    }

    private fun restoreRememberedFallback(target: GeneratorPlayer, vm: PlayerGeneratorViewModel, url: String) {
        if (!remembered.owns(target, vm, url)) return
        val prior = remembered.failed(target, vm, url)
        releaseOverlaySelection(clearNative = true)
        SubtitleLanguageNormalizer.restoreAutomatic(target)
        // Non-reloading selection only. No player recreation even if the host requests it.
        runCatching {
            if (customRenderer(target) && prior != null && externalEnabled(target, prior))
                ElevateSubtitleHook.needsReload(target, prior, "rememberedFallback")
            else if (ElevateHostAccess.select(target, prior, "rememberedFallback") == true)
                ElevateHostAccess.select(target, null, "rememberedFallback")
        }
    }

    fun isRememberedSelection(target: GeneratorPlayer, sub: SubtitleData): Boolean =
        fragment === target && model?.let { remembered.owns(target, it, sub.url) } == true

    private fun rememberConfirmed(decodedUrl: String? = null) {
        val target = fragment ?: return
        val vm = model ?: return
        runCatching { remembered.confirm(target, vm, decodedUrl) }
            .onFailure { android.util.Log.w("ElevateSubtitleMemory", "Selection confirmation failed", it) }
    }
    private val spins = mutableMapOf<ImageButton, ObjectAnimator>()
    // Main-thread only. A foreground choice owns selection, not the lifetime
    // of another track's extraction or translation.
    private class Translation(val source: String, val retranslate: Boolean, val sourceGeneration: Int, val language: String) {
        var extractionStarted = false
        lateinit var job: Job
        var output: String? = null
    }
    private val translations = mutableSetOf<Translation>()
    @Volatile private var foregroundTask: Translation? = null
    private fun running(url: String?) = translations.firstOrNull {
        url != null && (it.output == url || (it.source == url &&
            (it.sourceGeneration == embedded.generation)))
    }

    private fun revokeSelection() {
        foregroundTask = null
        clearPreview()
    }

    private fun finishTranslation(target: GeneratorPlayer, task: Translation) {
        if (foregroundTask === task) foregroundTask = null
        if (!translations.remove(task)) return
        if (task.sourceGeneration == embedded.generation)
            panelListener?.invoke(target, task.source)
        task.output?.takeIf { it != task.source }?.let { panelListener?.invoke(target, it) }
        refreshPickerIcons(selected(target), force = true)
    }

    private fun cancelTranslations() {
        foregroundTask = null
        val jobs = translations.toList()
        translations.clear()
        jobs.forEach {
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
    private var pendingTranslation = false

    private fun cancelMirrorSelection() {
        mirrorAwait?.cancel()
        mirrorAwait = null
        mirrorApply?.cancel()
        mirrorApply = null
        mirrorSelection = null
        pendingTranslation = false
    }

    // Called before stale numeric IDs are removed, or from the existing source
    // observer when a native picker changes the mirror. No new observer.
    fun prepareMirrorChange(target: GeneratorPlayer) {
        val vm = model ?: return
        if (target !== fragment || vm.state.instance != lastInstance || mirrorTransition) return
        drawingReparseJob?.cancel()
        drawingReparseJob = null
        reparseAttempt = null
        preview = null
        mirrorTransition = true
        mirrorPreviousPlayer = target.playerView?.player
        mirrorReady = false
        mirrorApply?.cancel()
        mirrorApply = null
        if (foregroundTask == null && mirrorSelection == null && mirrorAwait?.isActive != true) {
            val choice = SubtitleLanguageNormalizer.manualChoice(target, vm.state.instance)
            val chosen = if (choice != null) choice.subtitle else vm.state.subtitles.firstOrNull { it.url == selectedUrl }
            if (chosen != null && (chosen.origin == SubtitleOrigin.DOWNLOADED_FILE || ElevateSubtitleCacheHook.isLocal(chosen.url))) {
                mirrorSelection = chosen
            } else if (chosen?.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
                val extraction = embedded.portableSelection(chosen.url)
                if (extraction == null) Unit
                if (extraction != null) mirrorAwait = refreshScope.launch {
                    try {
                        val file = extraction.await()
                        mirrorSelection = file

                        applyMirrorSelection()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        Unit
                    }
                }
            }
            Unit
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
            Unit
        }
    }

    private fun applyMirrorSelection() {
        val target = fragment ?: return
        val vm = model ?: return
        val sub = mirrorSelection ?: return
        if (pendingTranslation && target.context?.let(ElevateSubtitleTranslation::translationEnabled) != true) {
            cancelMirrorSelection()
            clearPreview()
            return
        }
        val media = target.playerView?.player ?: return
        if (mirrorTransition || vm.state.instance != lastInstance ||
            media.playbackState != Player.STATE_READY ||
            (!mirrorReady && media === mirrorPreviousPlayer) || mirrorApply?.isActive == true) return
        val instance = vm.state.instance
        val epoch = embedded.generation
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val file = if (ElevateSubtitleCacheHook.isLocal(sub.url))
                    target.context?.let { ElevateSubtitleCacheHook.localTrack(it, sub.url) } ?: sub
                else sub
                val prepared = preview?.takeIf { it.url == sub.url && it.allowed() && it.cues.matchesDecodingPolicy() }?.cues
                    ?: cachedCues(sub.url) ?: prepareImported(file)
                if (fragment !== target || model !== vm || vm.state.instance != instance ||
                    embedded.generation != epoch || target.playerView?.player !== media ||
                    media.playbackState != Player.STATE_READY || mirrorSelection !== sub || mirrorTransition) return@launch
                mirrorSelection = null
                pendingTranslation = false
                mirrorApply = null
                val restored = sub.copy(mimeType = prepared?.mimeType ?: file.mimeType)
                if (vm.state.subtitles.none { it.url == restored.url && it.mimeType == restored.mimeType })
                    vm.modifyState { set(subtitles.filterNot { it.url == restored.url } + restored) }
                selectImported(target, restored, prepared = prepared)
                Unit
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mirrorSelection = null
                pendingTranslation = false
                Unit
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
    // In-memory preview never replaces the original sync data or a completed file.
    private class Preview(val url: String, val cues: ElevateSubtitleLoader.Prepared,
                          val allowed: () -> Boolean)
    private var preview: Preview? = null
    private fun clearPreview() {
        if (preview == null) return
        preview = null
        refreshedOverlay.detach()
    }
    private var autoEnabled = false
    private var autoJob: Job? = null
    // The selected auto-sync download can be handed to native 403 recovery.
    private var autoDownload: CompletableDeferred<ElevateSubtitleLoader.Prepared>? = null
    private var attemptedUrl: String? = null
    private var references: List<ElevateHostAccess.SyncTrack>? = null
    private val ttmlReferences = mutableMapOf<Int, ElevateHostAccess.SyncTrack>()
    private var corrected: ElevateSubtitleLoader.Prepared? = null
    private var correctedFit: AutomaticSubtitleSync.Fit? = null
    private val audioReference = AudioSubtitleReference(pluginResources)
    private var audioProfile: AudioSubtitleReference.Profile? = null
    private data class AudioAttempt(val generation: Int, val track: AudioSubtitleReference.Track)
    private var audioAttempt: AudioAttempt? = null
    private var audioActiveTrack: AudioSubtitleReference.Track? = null
    private var audioFitTrack: AudioSubtitleReference.Track? = null
    private var audioFitTextIds: Set<String> = emptySet()
    private var audioReferenceConsidered = false
    private var audioFirstFrame = false
    private var audioAwaitFrame = false


    // Main-thread selection state. Only an explicit user edit can write the
    // persistent manual entry; the automatic alignment never writes it.
    internal class ManualEdit internal constructor(internal val epoch: Long, internal val url: String,
                                                  internal var baseline: Long, internal val priorEdited: Boolean) {
        internal var dirty = false
    }
    private var activeManualEdit: ManualEdit? = null
    private var manualEpoch = 0L
    private var manualRevision = 0L
    private var manualEdited = false
    private var manualKey: String? = null
    private var manualKeyKnown = false
    private var manualRaw: ElevateSubtitleLoader.Prepared? = null
    private var manualRestored: ManualSubtitleSync.Saved? = null
    private var manualRestoreRevision = -1L
    private var manualOwnedOffset: Long? = null
    private var manualReference: String? = null
    private val manualIo = Mutex()

    private fun resetManualSelection(clearOffset: Boolean = true) {
        val target = fragment
        if (clearOffset && autoEnabled && target != null && manualOwnedOffset != null) {
            runCatching {
                if (target.player.getSubtitleOffset() == manualOwnedOffset) target.player.setSubtitleOffset(0L)
            }
        }
        manualEpoch++
        manualRevision++
        manualEdited = false
        activeManualEdit = null
        manualKey = null
        manualKeyKnown = false
        manualRaw = null
        manualRestored = null
        manualRestoreRevision = -1L
        manualOwnedOffset = null
        manualReference = null
    }

    private suspend fun manualFingerprint(raw: ElevateSubtitleLoader.Prepared): String? =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            ManualSubtitleSync.key(raw.cues.size) { i ->
                val cue = raw.cues[i]
                Triple(cue.startTimeMs, cue.endTimeMs, cue.cues.mapNotNull { it.text?.toString() })
            }
        }

    private fun manualSelectionMatches(target: GeneratorPlayer, epoch: Long, url: String): Boolean =
        autoEnabled && fragment === target && manualEpoch == epoch && !mirrorTransition &&
            model?.state?.instance == lastInstance && selected(target) == url &&
            target.player.getCurrentPreferredSubtitle()?.url == url

    fun beginManualEdit(target: GeneratorPlayer): ManualEdit? {
        if (!autoEnabled || fragment !== target || mirrorTransition) return null
        val sub = target.player.getCurrentPreferredSubtitle() ?: return null
        // Native embedded renderer queues may contain only a partial track.
        // Do not fingerprint or persist a numeric embedded-track id.
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return null
        if (!manualSelectionMatches(target, manualEpoch, sub.url)) return null
        return ManualEdit(manualEpoch, sub.url, target.player.getSubtitleOffset(), manualEdited)
            .also { activeManualEdit = it }
    }

    fun noteManualEdit(target: GeneratorPlayer, edit: ManualEdit?) {
        if (edit == null || activeManualEdit !== edit ||
            !manualSelectionMatches(target, edit.epoch, edit.url)) return
        if (!edit.dirty) {
            edit.dirty = true
            manualEdited = true
            manualRevision++
        }
    }

    fun cancelManualEdit(target: GeneratorPlayer, edit: ManualEdit?): Long? {
        if (edit == null || activeManualEdit !== edit ||
            !manualSelectionMatches(target, edit.epoch, edit.url)) return null
        activeManualEdit = null
        if (edit.dirty) {
            manualEdited = edit.priorEdited
            manualRevision++
            if (!manualEdited && manualRestored != null) manualRestoreRevision = manualRevision
        }
        if (!manualEdited && manualRestored != null) resumeManualAlignment(target, edit.epoch, edit.url)
        return edit.baseline
    }

    private fun resumeManualAlignment(target: GeneratorPlayer, epoch: Long, url: String) {
        // The existing Cancel/Reset code changes the offset immediately after
        // this call; retry only a previously skipped, completed matching job.
        target.view?.post {
            if (manualSelectionMatches(target, epoch, url) && manualReference == null &&
                autoJob?.isActive != true) {
                traceSubtitleSync("MANUAL_RETRY", url, "epoch=$epoch offset=${target.player.getSubtitleOffset()}")
                attemptedUrl = null
                alignSelected(target)
            }
        }
    }

    fun rememberManualEdit(target: GeneratorPlayer, edit: ManualEdit?) {
        if (edit == null || activeManualEdit !== edit ||
            !manualSelectionMatches(target, edit.epoch, edit.url)) return
        activeManualEdit = null
        if (!edit.dirty) return
        edit.dirty = false
        val sub = target.player.getCurrentPreferredSubtitle() ?: return
        val entry = ElevateSubtitleLoader.entryFor(sub) ?: return
        val residual = target.player.getSubtitleOffset()
        val initial = runCatching { Math.addExact(residual, autoOffset(target) ?: 0L) }.getOrNull() ?: return
        val saved = ManualSubtitleSync.Saved(initial, residual, manualReference)
        traceSubtitleSync("MANUAL_EDIT", edit.url, "residualMs=$residual initialMs=$initial restored=${manualRestored != null} reference=${manualReference != null} autoRunning=${autoJob?.isActive == true} reset=${residual == 0L}")
        // Reset explicitly discards the provisional cached correction.
        if (residual == 0L && manualRestored != null) {
            manualRestored = null
            resumeManualAlignment(target, edit.epoch, edit.url)
        }
        manualOwnedOffset = residual
        val known = manualKey
        val raw = cachedCues(edit.url, analysis = true)
        val pending = autoDownload
        refreshScope.launch {
            try {
                // Serialize completed edits, including Reset. A slower hash
                // of an earlier edit cannot overwrite a later saved value.
                manualIo.withLock {
                    val key = known ?: manualFingerprint(raw ?: pending?.await() ?: run {
                        if (!manualSelectionMatches(target, edit.epoch, edit.url)) return@withLock
                        loadExternal(target, sub, entry)
                    }) ?: return@withLock
                    if (residual == 0L) ElevateMetadataDiskCache.delete(ManualSubtitleSync.KIND, key)
                    else ElevateMetadataDiskCache.write(ManualSubtitleSync.KIND, key, saved.encode(),
                        ElevateSubtitleTranslation.CACHE_TTL_MS)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
            catch (_: LinkageError) { }
        }
    }

    private suspend fun restoreManual(target: GeneratorPlayer, url: String,
                                      raw: ElevateSubtitleLoader.Prepared) {
        if (manualKeyKnown && manualRaw === raw) return
        val epoch = manualEpoch
        val revision = manualRevision
        val key = manualFingerprint(raw)
        if (!manualSelectionMatches(target, epoch, url)) return
        manualRaw = raw
        if (manualKeyKnown && manualKey == key) return
        manualKeyKnown = true
        manualKey = key
        if (key == null || manualEdited || manualRevision != revision) return
        val saved = manualIo.withLock {
            ElevateMetadataDiskCache.read(ManualSubtitleSync.KIND, key)?.body?.let(ManualSubtitleSync::decode)
        } ?: return
        if (!manualSelectionMatches(target, epoch, url) || manualEdited || manualRevision != revision) return
        manualRestored = saved
        manualRestoreRevision = revision
        traceSubtitleSync("MANUAL_RESTORE", url, "initialMs=${saved.initial} residualMs=${saved.residual} reference=${saved.reference != null} revision=$revision")
        applyRememberedOffset(target, saved.initial)
    }

    private fun applyRememberedOffset(target: GeneratorPlayer, offset: Long, refreshHost: Boolean = true) {
        manualOwnedOffset = offset
        activeManualEdit?.takeUnless { it.dirty }?.baseline = offset
        if (target.player.getSubtitleOffset() == offset) return
        target.player.setSubtitleOffset(offset)
        refreshAppearance()
        // Same renderer refresh as the existing native/panel manual sync.
        if (refreshHost) target.player.seekTime(1L, PlayerEventSource.UI)
        selected(target)?.let { panelListener?.invoke(target, it) }
        refreshedOffsetDialog?.takeIf { it.isShowing }?.let(::syncNativeOffset)
    }

    private fun resolveRememberedOffset(target: GeneratorPlayer, key: String, refreshHost: Boolean = true) {
        manualReference = key
        val saved = manualRestored ?: return
        traceSubtitleSync("MANUAL_RESOLVE", selected(target), "sameReference=${saved.reference == key} residualMs=${saved.residual} proposedMs=${saved.afterAlignment(key)} currentMs=${target.player.getSubtitleOffset()} ownedMs=$manualOwnedOffset revision=$manualRevision restoredRevision=$manualRestoreRevision")
        if (manualRevision != manualRestoreRevision ||
            target.player.getSubtitleOffset() != manualOwnedOffset) return
        // Cues are retimed against their original timestamps. Remove the
        // provisional absolute value; keep only the explicit residual for the
        // same reference. Never add the previous source's full offset twice.
        applyRememberedOffset(target, saved.afterAlignment(key), refreshHost)
        // The provisional value has now been consumed. Later user edits
        // are ordinary manual residuals, not an override of a pending fit.
        manualRestored = null
    }

    // Retimed cues already contain the automatic correction. The host offset
    // always stays manual-only; the UI uses the inverse timeline displacement.
    fun autoOffset(candidate: GeneratorPlayer): Long? {
        if (candidate !== fragment || !autoEnabled) return null
        val result = corrected ?: return null
        val fit = correctedFit ?: return null
        val url = candidate.player.getCurrentPreferredSubtitle()?.url ?: return null
        if (attemptedUrl != url || !refreshedOverlay.usesTimeline(candidate, url, result.timeline)) return null
        if (preview?.let { it.allowed() && refreshedOverlay.isAttached(candidate, it.url) } == true) return null
        val position = (candidate.player.getPosition() ?: return null) + candidate.player.getSubtitleOffset()
        val cues = result.cues
        if (cues.isEmpty()) return null
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startTimeMs <= position) lo = mid + 1 else hi = mid
        }
        return fit.offsetAt(position, (lo - 1).coerceAtLeast(0))
    }

    private fun resetAlignment(sourceChanged: Boolean = false) {
        if (corrected != null) Unit
        autoJob?.cancel()
        autoJob = null
        autoDownload = null
        attemptedUrl = null
        corrected = null
        correctedFit = null
        audioActiveTrack = null
        audioFitTrack = null
        audioFitTextIds = emptySet()
        audioReferenceConsidered = false
        audioAwaitFrame = false
        manualReference = null
        if (sourceChanged) {
            audioProfile = null
            audioAttempt = null
            references = null
            ttmlReferences.clear()
        }
    }

    fun enableAlignment(enabled: Boolean) {

        if (enabled == autoEnabled) return
        resetManualSelection(clearOffset = false)
        autoEnabled = enabled
        val restore = corrected != null
        resetAlignment(true)
        if (restore) refreshedOverlay.detach()
        fragment?.let { target ->
            updateRefreshedSubtitle()
            if (restore) {
                selected(target)?.let { panelListener?.invoke(target, it) }
                refreshedOffsetDialog?.takeIf { it.isShowing }?.let(::showRefreshedCuesInOffsetDialog)
            }
        }
    }

    private fun alignSelected(f: GeneratorPlayer) {
        fun skip(reason: String) {
            Unit
        }
        if (!autoEnabled) return
        if (mirrorTransition) return skip("mirror")
        if (preview != null) return skip("preview")
        if (lateSelectionJob?.isActive == true) return skip("late-selection")
        val sub = f.player.getCurrentPreferredSubtitle() ?: return skip("no-selection")
        val url = sub.url
        if (attemptedUrl == url) return
        if (url != selectedUrl) return skip("selection-pending")
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return skip("embedded")
        val media = observedPlayer ?: return skip("no-player")
        if (media !== f.playerView?.player || media.playbackState != Player.STATE_READY) return skip("not-ready")
        val location = embedded.source
        val selectedAudio = AudioSubtitleReference.selected(media)
        val vm = model ?: return skip("no-model")
        val instance = vm.state.instance
        val epoch = embedded.generation
        val entry = ElevateSubtitleLoader.entryFor(sub) ?: return skip("no-entry")
        val tracks = SubtitleLanguageNormalizer.textTracks(media.currentTracks)
        val ids = tracks.mapNotNull { (id, track) -> id.toIntOrNull()?.let {
                val format = track.first.getTrackFormat(track.second)
                val suffix = vm.state.subtitles.firstOrNull { sub ->
                    sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && sub.url == id
                }?.nameSuffix
                val (sdh, forced) = SubtitleLanguageNormalizer.embeddedFlags(format,
                    listOfNotNull(suffix, format.label).joinToString(" "))
                it to ElevateHostAccess.SyncTrackInfo(format.language, sdh, forced)
            } }.toMap()
        val ttmlIds = ids.filterKeys { id ->
            tracks[id.toString()]?.let { (group, i) ->
                EmbeddedTextSession.originalMime(group.getTrackFormat(i)) == "application/ttml+xml"
            } == true
        }
        Unit
        attemptedUrl = url
        traceSubtitleSync("START", url, "instance=$instance origin=${sub.origin} sourceBound=${location != null} refIds=${ids.keys} ttmlIds=${ttmlIds.keys} offsetMs=${f.player.getSubtitleOffset()}")
        fun current() = autoEnabled && fragment === f && model === vm && vm.state.instance == instance &&
            embedded.generation == epoch && f.playerView?.player === media && !mirrorTransition &&
            selected(f) == url && f.player.getCurrentPreferredSubtitle()?.url == url
        autoJob = refreshScope.launch {
            var outcome = "unknown"
            var isAudio = false
            var audioManualRevision = -1L
            fun stop(reason: String) { outcome = reason }
            try {
                val mayRestore = manualIo.withLock { ElevateMetadataDiskCache.mayHaveManualSync() }
                traceSubtitleSync("CACHE_PROBE", url, "mayRestore=$mayRestore")
                if (!current()) return@launch stop("stale-before-reference")
                suspend fun referenceTracks(): List<ElevateHostAccess.SyncTrack>? {
                    if (location == null || (references == null && ids.isEmpty())) {
                        traceSubtitleSync("REFERENCE", url, "sourceBound=${location != null} trackCount=${ids.size} result=unavailable")
                        return null
                    }
                    val wasCached = references != null
                    val result = references ?: ElevateHostAccess.subtitleStarts(media, location, ids)?.let { arrays ->
                        kotlinx.coroutines.withContext(Dispatchers.Default) { arrays.onEach { it.starts.sort() } }
                            .also { if (current()) references = it }
                    }
                    traceSubtitleSync("REFERENCE", url, "cached=$wasCached count=${result?.size ?: -1} cues=${result?.joinToString(",") { "${it.id}:${it.starts.size}" }.orEmpty()}")
                    return result
                }
                fun audioCurrent(): Boolean = current() && selectedAudio != null &&
                    AudioSubtitleReference.selected(media) == selectedAudio
                suspend fun canReadAudio(): Boolean {
                    if (location == null || !audioCurrent()) return false
                    // No decoder work before the first video frame. If the plugin
                    // attached to a running player, its advanced position is sufficient.
                    if (!audioFirstFrame && !(media.isPlaying && media.currentPosition > 1000)) {
                        audioAwaitFrame = true
                        return false
                    }
                    audioReferenceConsidered = true
                    audioFitTextIds = ids.keys.map(Int::toString).toSet()
                    val key = AudioAttempt(epoch, selectedAudio!!)
                    if (audioProfile?.track == selectedAudio && audioAttempt == key) return true
                    if (audioAttempt == key) return false
                    val ok = audioReference.available(location, selectedAudio)
                    if (!audioCurrent()) return false
                    if (!ok) {
                        audioAttempt = key
                        audioFitTextIds = ids.keys.map(Int::toString).toSet()
                    }
                    return ok
                }
                // Preserve the embedded fast path; don't fetch an analysis-only
                // subtitle when neither reference nor safe local/cache audio exists.
                val earlyRefs = if (!mayRestore) referenceTracks() else null
                if (!current()) return@launch stop("stale-before-raw")
                if (!mayRestore && earlyRefs.isNullOrEmpty() && ttmlIds.isEmpty() &&
                    !canReadAudio()) return@launch stop("early-reference-unavailable")
                val cached = cachedCues(url, analysis = true)
                val raw = cached ?: run {
                    // Publish only this selected HTTP load, including decoding.
                    // The renderer can consume it without fetching again.
                    val pending = CompletableDeferred<ElevateSubtitleLoader.Prepared>()
                    autoDownload = pending
                    try {
                        val loaded = loadExternal(f, sub, entry)
                        pending.complete(loaded)
                        loaded.copy(analysisOnly = true)
                    } catch (e: Throwable) {
                        pending.completeExceptionally(e)
                        throw e
                    } finally {
                        if (autoDownload === pending) autoDownload = null
                    }
                }
                Unit
                if (!current() || cachedCues(url, analysis = true) !== cached)
                    return@launch stop("raw-changed")
                if (raw.cues.size !in 1..AutomaticSubtitleSync.MAX_CUES) return@launch stop("raw-cue-count")
                if (cached == null) cacheResult(url, raw)
                if (mayRestore) restoreManual(f, url, raw)
                traceSubtitleSync("RAW", url, "cues=${raw.cues.size} manualRestored=${manualRestored != null} offsetMs=${f.player.getSubtitleOffset()}")
                if (!current() || raw.cues.size < 10) return@launch stop("raw-too-short-or-stale")
                val refs = if (raw.cues.size >= 40) (earlyRefs ?: referenceTracks()).orEmpty() else emptyList()
                if (!current()) return@launch stop("reference-stale")
                val starts = LongArray(raw.cues.size) { raw.cues[it].startTimeMs }
                suspend fun choose(candidates: List<ElevateHostAccess.SyncTrack>) =
                    kotlinx.coroutines.withContext(Dispatchers.Default) {
                        if (candidates.isEmpty()) return@withContext null
                        val cacheKey = AutomaticSubtitleSync.cacheKey(starts, candidates)
                        val savedFit = ElevateMetadataDiskCache.read("subtitle_sync", cacheKey)
                            ?.let { AutomaticSubtitleSync.decodeFit(it.body, starts, candidates) }
                        traceSubtitleSync("FIT_CACHE", url, "hit=${savedFit != null} candidates=${candidates.size}")
                        if (savedFit != null) {
                            Unit
                            savedFit
                        } else {
                            Unit
                            AutomaticSubtitleSync.choose(starts, candidates)?.also { (ref, fit) ->
                                val body = AutomaticSubtitleSync.encodeFit(ref, fit)
                                ElevateMetadataDiskCache.write("subtitle_sync", cacheKey, body,
                                    ElevateSubtitleTranslation.CACHE_TTL_MS)
                                Unit
                            }
                        }
                    }
                var match = if (refs.isNotEmpty()) choose(refs) else null
                // TTML sample times identify documents, not actual dialogue. Read
                // only when timestamp-only candidates could not produce a valid fit.
                if (match == null && raw.cues.size >= 40 && ttmlIds.isNotEmpty() && current()) {
                    Unit
                    fun cachedTtml() = ttmlReferences.filterKeys { it in ttmlIds }.values.toList()
                    match = choose(cachedTtml())
                    for ((id, info) in ttmlIds) {
                        if (match != null) break
                        if (!current()) return@launch
                        if (id in ttmlReferences) continue
                        val candidate = vm.state.subtitles.firstOrNull {
                            it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it.url == id.toString()
                        } ?: continue
                        try {
                            val file = embedded.translationSource(f, vm, candidate, analysisOnly = true)
                            val parsed = ElevateSubtitleLoader.fromTranslation(file.url)
                            if (!current()) return@launch
                            if (parsed.cues.size in 40..AutomaticSubtitleSync.MAX_CUES) {
                                val times = LongArray(parsed.cues.size) { parsed.cues[it].startTimeMs }
                                times.sort()
                                ttmlReferences[id] = ElevateHostAccess.SyncTrack(id, info, times)
                            }
                            Unit
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { Unit }
                        catch (e: LinkageError) { Unit }
                        if (!current()) return@launch
                        if (id in ttmlReferences) match = choose(cachedTtml())
                    }
                }
                val referenceKey: String
                val fit: AutomaticSubtitleSync.Fit
                if (match != null) {
                    val (reference, nativeFit) = match
                    fit = nativeFit
                    referenceKey = kotlinx.coroutines.withContext(Dispatchers.Default) {
                        AutomaticSubtitleSync.referenceKey(starts, reference)
                    }
                    traceSubtitleSync("FIT", url, "ref=${reference.id} refCues=${reference.starts.size} score=${fit.score} rate=${fit.rate} shifts=${fit.shifts.size} minShiftMs=${fit.shifts.minOrNull()} maxShiftMs=${fit.shifts.maxOrNull()}")
                } else {
                    if (!canReadAudio() || location == null || selectedAudio == null ||
                        raw.cues.size > 2048 || raw.cues.none { timed -> timed.cues.any { it.text?.isNotBlank() == true } })
                        return@launch stop("no-usable-reference")
                    isAudio = true
                    audioManualRevision = manualRevision
                    audioActiveTrack = selectedAudio
                    audioFitTextIds = ids.keys.map(Int::toString).toSet()
                    val key = AudioAttempt(epoch, selectedAudio)
                    val cachedProfile = audioProfile?.takeIf { audioAttempt == key && it.track == selectedAudio }
                    val profile = cachedProfile ?: run {
                        audioAttempt = key
                        traceSubtitleSync("AUDIO_REFERENCE_START", url)
                        val context = f.context?.applicationContext ?: return@launch stop("audio-context")
                        val profile = audioReference.read(context, location, selectedAudio, media.duration)
                            ?: return@launch stop("audio-unavailable-or-incomplete")
                        if (!audioCurrent()) return@launch stop("audio-stale")
                        audioProfile = profile
                        profile
                    }
                    if (!audioCurrent()) return@launch stop("audio-stale")
                    val ends = LongArray(raw.cues.size) { raw.cues[it].endTimeMs }
                    referenceKey = kotlinx.coroutines.withContext(Dispatchers.Default) {
                        AutomaticSubtitleSync.audioReferenceKey(starts, ends, profile.referenceKey)
                    }
                    val cacheKey = "audio-fit-v1:$referenceKey"
                    fit = kotlinx.coroutines.withContext(Dispatchers.Default) {
                        ElevateMetadataDiskCache.read("subtitle_sync", cacheKey)
                            ?.let { AutomaticSubtitleSync.decodeAudioFit(it.body, starts, ends) }
                            ?: audioReference.align(starts, ends, profile.probabilities)?.also {
                                ElevateMetadataDiskCache.write("subtitle_sync", cacheKey,
                                    AutomaticSubtitleSync.encodeAudioFit(it), ElevateSubtitleTranslation.CACHE_TTL_MS)
                            }
                    } ?: return@launch stop("audio-insufficient-evidence")
                    if (!audioCurrent() || audioManualRevision != manualRevision)
                        return@launch stop("audio-fit-stale")
                    traceSubtitleSync("AUDIO_FIT", url, "frames=${profile.probabilities.size} score=${fit.score} rate=${fit.rate}")
                }
                if (!current() || (isAudio && (!audioCurrent() || manualRevision != audioManualRevision)) || cachedCues(url, analysis = true) !== raw)
                    return@launch stop("fit-source-changed")
                if (manualRestored != null && manualRevision != manualRestoreRevision) return@launch stop("manual-revision-changed-before-fit")
                if (fit.alreadyAligned()) {
                    if (isAudio) {
                        audioFitTrack = selectedAudio
                        audioFitTextIds = ids.keys.map(Int::toString).toSet()
                    }
                    resolveRememberedOffset(f, referenceKey, refreshHost = !isAudio)
                    return@launch stop("already-aligned")
                }
                val nativeAss = ElevateLibassOverlay.support(f.player) != null
                val result = kotlinx.coroutines.withContext(Dispatchers.Default) {
                    Unit
                    val cues = raw.cues.mapIndexed { i, cue ->
                        val start = fit.time(cue.startTimeMs, i)
                        val end = fit.time(cue.endTimeMs, i).coerceAtLeast(start + 1)
                        cue.copy(startTimeMs = start, endTimeMs = end)
                    }
                    val ass = if (nativeAss) raw.assScript?.let { script ->
                        val retimed = AssOverlayTiming.retime(script, starts, fit::time)
                        if (retimed == null) {
                            Unit
                            return@withContext null
                        }
                        retimed
                    } else raw.assScript
                    raw.copy(cues = cues, assScript = ass, timeline = SubtitleTimeline(
                        LongArray(cues.size) { cues[it].startTimeMs }, LongArray(cues.size) { cues[it].endTimeMs }))
                } ?: return@launch stop("retime-unavailable")
                val prepared = result
                if (!current() || (isAudio && (!audioCurrent() || manualRevision != audioManualRevision)) || cachedCues(url, analysis = true) !== raw || !prepared.matchesDecodingPolicy())
                    return@launch stop("retime-stale")
                if (manualRestored != null && manualRevision != manualRestoreRevision) return@launch stop("manual-revision-changed-after-fit")
                correctedFit = fit
                corrected = prepared
                // Set the host's manual component before attaching the already
                // retimed cues, so the initial restored value is never added twice.
                if (isAudio) {
                    audioFitTrack = selectedAudio
                    audioFitTextIds = ids.keys.map(Int::toString).toSet()
                }
                resolveRememberedOffset(f, referenceKey, refreshHost = !isAudio)
                applyOutput(f, url, prepared)
                outcome = "fit-applied"
                traceSubtitleSync("OUTPUT", url, "timelineActive=${refreshedOverlay.usesTimeline(f, url, prepared.timeline)} offsetMs=${f.player.getSubtitleOffset()} manualPending=${manualRestored != null}")
                Unit
                panelListener?.invoke(f, url)
                refreshedOffsetDialog?.takeIf { it.isShowing }?.let(::showRefreshedCuesInOffsetDialog)
            } catch (e: CancellationException) {
                outcome = "cancelled"
                Unit
                throw e
            } catch (e: Exception) {
                outcome = "exception:${e.javaClass.simpleName}"
                Unit
            } catch (e: LinkageError) {
                outcome = "linkage:${e.javaClass.simpleName}"
                Unit
            } finally {
                if (isAudio && autoJob === kotlinx.coroutines.currentCoroutineContext()[Job] && audioActiveTrack == selectedAudio) audioActiveTrack = null
                val resumeAfterFrame = audioAwaitFrame && audioFirstFrame && current() &&
                    autoJob === kotlinx.coroutines.currentCoroutineContext()[Job]
                if (resumeAfterFrame) {
                    audioAwaitFrame = false
                    attemptedUrl = null
                    autoJob = null
                }
                traceSubtitleSync("END", url, "outcome=$outcome instance=$instance")
                if (resumeAfterFrame) alignSelected(f)
            }
        }
    }

    private fun visibleCues(url: String) =
        preview?.takeIf { it.url == url && it.allowed() && it.cues.matchesDecodingPolicy() }?.cues
            ?: corrected?.takeIf { attemptedUrl == url && it.matchesDecodingPolicy() }
            ?: cachedCues(url)

    fun drawingFixChanged() { reparseChanged() }

    // Use the existing selection/reparse owner. A failed encoding change is
    // attempted once per cached source and policy, not once per player event.
    private data class ReparseAttempt(val previous: ElevateSubtitleLoader.Prepared,
                                      val encoding: String, val drawing: Boolean)
    private var reparseAttempt: ReparseAttempt? = null

    private fun reparseChanged(force: Boolean = false, explicit: Boolean = false): Boolean {
        val target = fragment ?: return false
        val url = selected(target) ?: return false
        val previous = refreshedCues[url] ?: return false
        if (preview != null || previous.sourceEntry == null ||
            (!force && !refreshedOverlay.isAttached(target, url))) return false
        if (previous.matchesDecodingPolicy()) {
            drawingReparseJob?.cancel()
            reparseAttempt = null
            return true
        }
        val media = target.playerView?.player ?: return false
        val instance = model?.state?.instance
        val attempt = ReparseAttempt(previous, ElevateSubtitleLoader.currentEncodingPolicy(), AssDrawingFix.enabled)
        val old = reparseAttempt
        if (!explicit && old != null && old.previous === previous && old.encoding == attempt.encoding &&
            old.drawing == attempt.drawing) return true
        drawingReparseJob?.cancel()
        reparseAttempt = attempt
        drawingReparseJob = refreshScope.launch {
            try {
                val result = ElevateSubtitleLoader.reparse(previous, sourcePageReferer(target)) ?: return@launch
                if (fragment === target && target.playerView?.player === media &&
                    model?.state?.instance == instance && selected(target) == url &&
                    preview == null && refreshedCues[url] === previous && result.matchesDecodingPolicy())
                    showResult(target, url, result)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
        return true
    }

    fun encodingChanged(target: GeneratorPlayer): Boolean {
        if (fragment !== target) return false
        val current = target.player.getCurrentPreferredSubtitle() ?: return false
        if (!externalText(current)) return false
        if (refreshedCues[current.url]?.encodingPolicy == null) return false
        return reparseChanged(explicit = true)
    }
    private var panelListener: ((GeneratorPlayer, String) -> Unit)? = null
    private var iconSelectionUrl: String? = null
    private data class DeferredRefresh(
        val entry: ElevateSubtitleLoader.Entry, val retranslate: Boolean,
        val instance: Int, val videoId: Int?
    )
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
                val events = args?.getOrNull(1) as? Player.Events
                if (args?.getOrNull(0) !== observedPlayer) return@newProxyInstance null
                updateRefreshedSubtitle(events?.contains(Player.EVENT_CUES) == true)
                if (events != null &&
                    (events.contains(Player.EVENT_TRACKS_CHANGED) || events.contains(Player.EVENT_CUES) ||
                        events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED))) {
                    rememberConfirmed()
                    if (!events.contains(Player.EVENT_CUES) || events.contains(Player.EVENT_TRACKS_CHANGED) || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED))
                        fragment?.let { f -> model?.let { vm -> considerRemembered(f, vm) } }
                }
                refreshedOffsetDialog?.takeIf { it.isShowing }?.let { dialog ->
                    val previous = nativeSyncState?.takeIf { it.dialog.get() === dialog }
                        ?.let { it.auto.takeIf { _ -> it.active } }
                    syncNativeOffset(dialog)
                    val next = nativeSyncState?.takeIf { it.dialog.get() === dialog }
                        ?.let { it.auto.takeIf { _ -> it.active } }
                    if (previous != next) showRefreshedCuesInOffsetDialog(dialog)
                }
                null
            }
            "onMediaItemTransition" -> {
                resetPlayerOutput()
                null
            }
            "onTracksChanged" -> {
                bindSource()
                val track = if (autoEnabled && audioReferenceConsidered)
                    AudioSubtitleReference.selected(observedPlayer) else null
                val changedAudio = (audioActiveTrack != null && audioActiveTrack != track) ||
                    (audioFitTrack != null && audioFitTrack != track)
                val lateEmbedded = audioReferenceConsidered && observedPlayer?.let {
                    SubtitleLanguageNormalizer.textTracks(it.currentTracks).keys.any { id ->
                        id.toIntOrNull() != null && id !in audioFitTextIds
                    }
                } == true
                if (changedAudio || lateEmbedded) {
                    // Same video/subtitle: preserve the user's current manual
                    // correction. Only the automatic reference becomes stale.
                    resetAlignment()
                    if (changedAudio) {
                        audioProfile = null
                        audioAttempt = null
                    }
                    references = null
                    refreshedOverlay.detach()
                } else if (audioReferenceConsidered && audioAttempt?.track != null && audioAttempt?.track != track) {
                    audioProfile = null
                    audioAttempt = null
                    if (autoEnabled && corrected == null && autoJob?.isActive != true) attemptedUrl = null
                }
                fragment?.let(::refreshOverlaySelection)
                embedded.onIndexEvent()
                if (autoEnabled && references == null && audioFitTrack == null && !audioReferenceConsidered && autoJob?.isActive != true) attemptedUrl = null
                if (!mirrorTransition && observedPlayer?.playbackState == Player.STATE_READY) {
                    mirrorReady = true
                    mirrorPreviousPlayer = null
                }
                applyMirrorSelection()
                verifySelection?.invoke()
                if (changedAudio || lateEmbedded) updateRefreshedSubtitle(false)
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
                    applyPendingExternal()
                    verifySelection?.invoke()
                }
                null
            }
            "onRenderedFirstFrame" -> {
                audioFirstFrame = true
                if (audioAwaitFrame && autoJob?.isActive != true) {
                    audioAwaitFrame = false
                    attemptedUrl = null
                }
                applyPendingExternal()
                updateRefreshedSubtitle(false)
                null
            }

            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevateSubtitlePlayerListener"
            else -> null
        }
    } as Player.Listener

    private fun sourcePageReferer(target: GeneratorPlayer): String? {
        if (!customRenderer(target)) return null
        val link = ElevateHostAccess.currentLink(target)?.first ?: return null
        return link.headers.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true) && it.value.isNotBlank()
        }?.value ?: link.referer.takeIf { it.isNotBlank() }
    }

    private fun selected(
        target: GeneratorPlayer, actual: String? = target.player.getCurrentPreferredSubtitle()?.url
    ): String? {
        val choice = SubtitleLanguageNormalizer.manualChoice(target, model?.state?.instance)
        return if (choice != null) choice.subtitle?.url else actual
    }

    fun onSelection(target: GeneratorPlayer, instance: Int, sub: SubtitleData?) {
        if (target !== fragment || model?.state?.instance != instance) {
            Unit
            return
        }

        val url = sub?.url
        if (pendingExternal?.track?.url != url) pendingExternal = null
        val previous = target.player.getCurrentPreferredSubtitle()
        if (previous != null && previous.url != url &&
            (previous.url == selectedUrl || overlaySelection?.track?.url == previous.url)) {
            // Only the outgoing manual switch owns these cues. Never clear a new track.
            target.subView?.setCues(emptyList())
        }
        cancelMirrorSelection()
        revokeSelection()
        changeSelection(url)
        if (sub != null && manageEmbedded(target) && EmbeddedTextSession.supports(sub, target.playerView?.player)) {
            bindSource()
            // Warming is best effort. A failed extraction never changes the playing track.
            runCatching { embedded.request(target, model ?: return, sub) }
        }
        if (appliedRefresh?.entry?.originalUrl != url) appliedRefresh = null
    }

    fun isOverlaySelection(target: GeneratorPlayer): Boolean =
        fragment === target && overlaySelection?.let { it.matches(target) && it.requested(target) } == true

    fun customRenderer(target: GeneratorPlayer) = target.context?.let {
        ElevateFeaturePrefs.enabled(it, ElevateFeature.CUSTOM_SUBTITLE_RENDERER)
    } == true

    fun refreshRendererPolicy() {
        val target = fragment ?: return
        val enabled = customRenderer(target)
        if (lastCustomRenderer && !enabled) {
            val selected = target.player.getCurrentPreferredSubtitle()
            if (selected != null && refreshedOverlay.usesLive(target, selected.url))
                refreshedOverlay.detach()
            val media = target.playerView?.player
            if (selected != null && isOverlaySelection(target) && media != null &&
                SubtitleLanguageNormalizer.textTracks(media.currentTracks).containsKey(selected.getId())) {
                if (corrected == null && preview == null) {
                    cancelLateSelection()
                    releaseOverlaySelection()
                    refreshedCues.remove(selected.url)
                    runCatching { ElevateHostAccess.select(target, selected, "rendererDisabled") }
                }
            }
        }
        lastCustomRenderer = enabled
        updateRefreshedSubtitle()
    }

    /** The selected external subtitle is decoded up front, regardless of whether
     * CloudStream already has a physical track. Embedded streaming tracks retain
     * their Media3 decoder but share the display owner. */
    private fun renderCustomSelection(target: GeneratorPlayer, sub: SubtitleData, cuesChanged: Boolean): Boolean {
        if (!customRenderer(target) || mirrorTransition) return false
        val media = target.playerView?.player ?: return false
        if (media !== observedPlayer || media.playbackState != Player.STATE_READY ||
            target.subView?.getChildAt(0) == null) return false
        if (externalEnabled(target, sub)) {
            if (isOverlaySelection(target) && refreshedOverlay.isAttached(target, sub.url)) return true
            if (lateSelectionJob?.isActive == true) return true
            val vm = model ?: return false
            val previous = SubtitleLanguageNormalizer.manualChoice(target, vm.state.instance)
            val automatic = previous == null || previous.automatic
            val handled = runCatching { selectLateExternal(target, sub) }
                .onFailure { android.util.Log.w("ElevateSubtitleOverlay", "Custom initial selection failed", it) }
                .getOrDefault(false)
            if (!handled) rejectCustomSelection(target, sub)
            if (automatic) SubtitleLanguageNormalizer.manualChoice(target, vm.state.instance)
                ?.takeIf { it.subtitle?.url == sub.url }?.automatic = true
            return handled
        }
        val tracks = SubtitleLanguageNormalizer.textTracks(media.currentTracks)
        val (group, index) = tracks[sub.url] ?: tracks[sub.getId()] ?: return false
        if (!group.isTrackSelected(index) || !group.isTrackSupported(index)) return false
        val mime = EmbeddedTextSession.originalMime(group.getTrackFormat(index)) ?: sub.mimeType
        val physicalAss = mime in setOf("text/x-ssa", "application/x-ssa") &&
            ElevateLibassOverlay.support(target.player) != null
        val attached = refreshedOverlay.attachLive(target, sub.url, mime, physicalAss, cuesChanged)
        if (attached && physicalAss && ElevateLibassOverlay.physicalTrackReady(target.player, media))
            rememberConfirmed(sub.url)
        return attached
    }

    /** Failure of a subtitle must never recreate the current video when the
     * custom renderer owns the selection. Keep the row available for retry. */
    fun rejectCustomSelection(target: GeneratorPlayer, sub: SubtitleData) {
        val vm = model ?: return
        if (fragment !== target || (selected(target) != sub.url &&
            runCatching { (nativeSelectedSubtitleField?.get(target) as? SubtitleData)?.url }.getOrNull() != sub.url)) return
        if (remembered.owns(target, vm, sub.url)) {
            restoreRememberedFallback(target, vm, sub.url)
            return
        }
        releaseOverlaySelection(clearNative = true)
        onManualSubtitle(target, vm.state.instance, null)
        runCatching { ElevateHostAccess.select(target, null, "subtitleOutputFailure") }
        panelListener?.invoke(target, sub.url)
        CommonActivity.showToast(target.activity, R.string.no_subtitles, android.widget.Toast.LENGTH_SHORT)
    }

    private fun externalText(sub: SubtitleData): Boolean =
        sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO && isSubtitleRequestUrl(sub.url) &&
            sub.mimeType in setOf("application/x-subrip", "text/vtt", "text/x-ssa", "application/x-ssa", "application/ttml+xml")

    fun noReloadEnabled(): Boolean = noReloadEnabled

    fun enableNoReload(enabled: Boolean) {
        noReloadEnabled = enabled
        if (!enabled) pendingExternal = null
        releaseInactiveOverlays()
    }

    /** The VM publishes subtitle results before GeneratorPlayer observes them.
     * Ensure the exact current row is visible to the native helper synchronously.
     * This is the same setActiveSubtitles call the host uses; it doesn't reload or fetch. */
    fun publishExternalSelection(target: GeneratorPlayer, sub: SubtitleData): SubtitleData? {
        if (!externalText(sub)) return sub
        val vm = model ?: return null
        if (fragment !== target) return null
        val rows = vm.state.subtitles
        val row = rows.firstOrNull { it.url == sub.url && it.getId() == sub.getId() }
            ?: rows.firstOrNull { it.url == sub.url } ?: return null
        val helper = ElevateHostAccess.subtitleHelper(target) ?: return null
        return runCatching {
            if (helper.getAllSubtitles().any { it == row }) return@runCatching row
            target.player.setActiveSubtitles(rows)
            val published = helper.getAllSubtitles().any { it == row }
            traceSubtitleReload("SUBTITLE_PUBLISHED", sub, "registered=$published count=${rows.size}")
            row.takeIf { published }
        }.onFailure { traceSubtitleReload("SUBTITLE_PUBLISH_FAILED", sub, "type=${it.javaClass.simpleName}") }
            .getOrNull()
    }

    fun externalEnabled(target: GeneratorPlayer, sub: SubtitleData): Boolean {
        if (!externalText(sub)) return false
        val ctx = target.context ?: return false
        if (ElevateSubtitleCacheHook.isOnline(sub.url)) return OnlineSubtitleResolver.enabled(ctx)
        if (!noReloadEnabled && !customRenderer(target) && model?.let { remembered.owns(target, it, sub.url) } != true) return false
        // A disabled embedded cache cannot supply its synthetic URL.
        return when {
            ElevateSubtitleCacheHook.isEmbedded(sub.url) -> ElevateSubtitleCacheHook.embeddedEnabled(ctx)
            ElevateSubtitleCacheHook.isAnissia(sub.url) -> ElevateSubtitleCacheHook.anissiaEnabled(ctx)
            ElevateSubtitleCacheHook.isLocalPack(sub.url) -> ElevateSubtitleCacheHook.localPackEnabled(ctx)
            else -> true
        }
    }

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
        if (!externalEnabled(target, projection.track)) {
            releaseInactiveOverlays()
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
        cancelLateSelection()
        releaseOverlaySelection()
        val instance = model?.state?.instance ?: return
        val epoch = embedded.generation
        target.view?.post {
            if (fragment === target && model?.state?.instance == instance &&
                embedded.generation == epoch && projection.matches(target) &&
                overlaySelection == null && target.player.getCurrentPreferredSubtitle()?.url != projection.track.url &&
                projection.requested(target) && selected(target) == projection.track.url &&
                externalEnabled(target, projection.track)) {
                runCatching {
                    if (customRenderer(target)) {
                        if (!selectLateExternal(target, projection.track))
                            rejectCustomSelection(target, projection.track)
                    } else reloadExternal(target)
                }
                    .onFailure { android.util.Log.w("ElevateSubtitleOverlay", "Subtitle selection reconciliation failed", it) }
            }
        }
    }

    fun releaseInactiveOverlays(force: Boolean = false) {
        val target = fragment ?: return
        if (force || target.context?.let(ElevateSubtitleTranslation::translationEnabled) != true) {
            appliedRefresh = null
            if (pendingTranslation) cancelMirrorSelection()
            revokeSelection()
        }
        if (force || pickerStage?.let { !externalEnabled(target, it.track) } == true) releasePickerStage()
        val projection = overlaySelection ?: return
        if (!force && externalEnabled(target, projection.track)) return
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
        audioFirstFrame = false
        resetManualSelection()
        resetAlignment(true)
        drawingReparseJob?.cancel()
        drawingReparseJob = null
        reparseAttempt = null
        if (model?.state?.instance != lastInstance) clearRefreshState()
        else {
            if (overlaySelection?.let { projection -> fragment?.let(projection::matches) != true } == true) {
                cancelLateSelection()
                releaseOverlaySelection()
            }
            preview = null
            refreshedOverlay.detach()
            refreshedOffsetDialog = null
        }
    }

    private fun changeSelection(url: String?) {
        if (url == selectedUrl) return
        resetManualSelection()
        resetAlignment()
        drawingReparseJob?.cancel()
        drawingReparseJob = null
        reparseAttempt = null
        preview = null
        // A host selection reset during a mirror change is not a user choice.
        // Explicit choices still revoke ownership in onSelection().
        if (!mirrorTransition && foregroundTask?.sourceGeneration?.let { it != embedded.generation } != true)
            revokeSelection()
        stopVerification()
        cancelLateSelection()
        embedded.cancelWaitingExcept(url)

        releaseOverlaySelection(url, clearNative = true)
        refreshedOverlay.detach(clearPreviousCues = true)
        selectedUrl = url
    }

    private fun clearRefreshState() {
        resetManualSelection()
        pendingExternal = null
        resetAlignment(true)
        cancelMirrorSelection()
        mirrorTransition = false
        mirrorReady = true
        mirrorPreviousPlayer = null
        syncJob?.cancel()
        syncUrl = null
        stopVerification()
        cancelLateSelection()
        releasePickerStage()
        cancelTranslations()
        embedded.reset(model)
        selectedUrl = null
        preview = null
        drawingReparseJob?.cancel()
        drawingReparseJob = null
        reparseAttempt = null
        refreshedCues.clear()
        releaseOverlaySelection()
        refreshedOverlay.detach()
        refreshedOffsetDialog = null
        iconSelectionUrl = null
        appliedRefresh = null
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
        audioFirstFrame = false
        resetManualSelection()
        resetAlignment(true)
        mirrorTransition = false
        stopVerification()
        syncJob?.cancel()
        syncUrl = null
        cancelLateSelection()
        releasePickerStage()
        // The previous native track ID cannot be used to start a new extraction,
        // but active extractions and translations belong to the episode.
        translations.toList().forEach { task ->
            val cancel = task.sourceGeneration != embedded.generation &&
                !task.extractionStarted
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
        if (!manageEmbedded(f) || !EmbeddedTextSession.supports(sub, f.playerView?.player)) return
        bindSource()
        if (sub.url in refreshedCues || (syncUrl == sub.url && syncJob?.isActive == true)) return
        syncJob?.cancel()
        syncUrl = sub.url
        val epoch = embedded.generation
        syncJob = refreshScope.launch {
            try {
                val file = embedded.request(f, vm, sub).await()
                val prepared = ElevateSubtitleLoader.fromTranslation(file.url, encodingSensitive = false)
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
        if (current === observedPlayer) { applyPendingExternal(); return }
        bindSource()
        observedPlayer?.removeListener(playerListener)
        resetPlayerOutput()

        observedPlayer = current
        lastCustomRenderer = fragment?.let(::customRenderer) == true
        current?.addListener(playerListener)
        if (!mirrorTransition && current != null && current !== mirrorPreviousPlayer &&
            current.playbackState == Player.STATE_READY) {
            mirrorReady = true
            mirrorPreviousPlayer = null
        }
        if (current != null) verifySelection?.invoke()
        if (current?.playbackState == Player.STATE_READY) updateRefreshedSubtitle()
        applyPendingExternal()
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
        requestSubtitleRefresh(deferred.entry, null, deferred.retranslate)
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

    private fun updateRefreshedSubtitle(cuesChanged: Boolean = true) {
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

        changeSelection(requested)
        preview?.let {
            if (it.allowed() && refreshedOverlay.isAttached(target, it.url)) {
                refreshedOverlay.bind(target)
                refreshedOverlay.onPlayerEvent()
                runAppliedRefresh()
                return
            }
            clearPreview()
        }
        if (currentUrl != requested) {
            refreshedOverlay.detach()
            runAppliedRefresh()
            return
        }
        refreshedOverlay.bind(target)
        val current = target.player.getCurrentPreferredSubtitle()
        // Stock encoding dialogs use the existing seek/player event route.
        // Reparse an active cached external track only, with no new observer.
        if (current != null && externalText(current)) {
            val raw = refreshedCues[current.url]
            if (raw?.matchesEncodingPolicy() == false ||
                (raw != null && reparseAttempt?.previous === raw &&
                    reparseAttempt?.encoding != ElevateSubtitleLoader.currentEncodingPolicy())) reparseChanged()
        }
        val prepared = currentUrl?.let(::visibleCues)
        if (current != null && customRenderer(target) && externalEnabled(target, current)) {
            if (renderCustomSelection(target, current, cuesChanged))
                visibleCues(current.url)?.let { applyOutput(target, current.url, it) }
        } else if (prepared != null && currentUrl != null) applyOutput(target, currentUrl, prepared)
        else if (current != null && customRenderer(target)) renderCustomSelection(target, current, cuesChanged)
        alignSelected(target)
        refreshedOverlay.onPlayerEvent(cuesChanged)
        confirmRenderedSelection(target)
        runAppliedRefresh()
    }
    private val nativeSelectedSubtitleField get() = ElevateHostAccess.selected
    private val dialogField get() = ElevateHostAccess.sourceDialog
    private val offsetDialogField get() = ElevateHostAccess.subtitleDialog

    private class NativeSyncState(val dialog: java.lang.ref.WeakReference<Dialog>,
                                  var auto: Long = 0L, var active: Boolean = false,
                                   var lastDisplayed: Long? = null,
                                   var edit: ManualEdit? = null)
    private var nativeSyncState: NativeSyncState? = null

    // The native dialog is paused and applies its edit only on Apply.
    // Keep its existing watcher, buttons and dismiss callback.
    private fun syncNativeOffset(dialog: Dialog) {
        val target = fragment ?: return
        val input = dialog.findViewById<android.widget.EditText>(R.id.subtitle_offset_input) ?: return
        val auto = autoOffset(target)
        var state = nativeSyncState?.takeIf { it.dialog.get() === dialog }
        if (state == null) {
            val edit = beginManualEdit(target)
            if (auto == null && edit == null) return
            val apply = dialog.findViewById<View>(R.id.apply_btt) ?: return
            val reset = dialog.findViewById<View>(R.id.reset_btt) ?: return
            val binding = NativeSyncState(java.lang.ref.WeakReference(dialog),
                lastDisplayed = target.player.getSubtitleOffset(), edit = edit)
            state = binding
            nativeSyncState = binding
            fun commit(manual: Long, reset: Boolean = false) {
                if (fragment !== target || !dialog.isShowing) return
                if (reset) traceSubtitleSync("RESET", selected(target), "panel=native beforeMs=${target.player.getSubtitleOffset()} autoMs=${binding.auto}")
                if (reset || target.player.getSubtitleOffset() != manual) noteManualEdit(target, binding.edit)
                target.player.setSubtitleOffset(manual)
                rememberManualEdit(target, binding.edit)
                refreshAppearance()
                dialog.dismiss()
                target.player.seekTime(1L, PlayerEventSource.UI)
            }
            apply.setOnClickListener {
                val total = input.text.toString().toLongOrNull()
                commit(total?.minus(binding.auto) ?: target.player.getSubtitleOffset())
            }
            reset.setOnClickListener { commit(0L, reset = true) }
        }
        val total = input.text.toString().toLongOrNull() ?: return
        val next = auto ?: 0L
        val untouched = state.lastDisplayed == total
        val liveManual = target.player.getSubtitleOffset()
        if (state.auto != next || state.active != (auto != null) ||
            (untouched && total != liveManual + next)) {
            val manual = if (untouched) liveManual else total - state.auto
            state.auto = next
            state.active = auto != null
            val displayed = manual + next
            state.lastDisplayed = displayed
            if (displayed != total) input.setText(displayed.toString())
        }
    }

    // Reuse the native offset adapter so its seek/offset and progress behavior stays intact.
    private fun showRefreshedCuesInOffsetDialog(dialog: Dialog) {
        val target = fragment ?: return
        val list = dialog.findViewById<RecyclerView>(R.id.subtitle_offset_recyclerview) ?: return
        val adapter = list.adapter as? SubtitleOffsetItemAdapter ?: return
        syncNativeOffset(dialog)
        val active = autoOffset(target)
        // The native adapter expects position + the displayed total. Express
        // all corrected cues in that same coordinate space, so even clicking a
        // cue in a different retimed section computes the right manual offset.
        val hadAlignment = nativeSyncState?.dialog?.get() === dialog
        val cues = refreshedCues(allowAnalysis = hadAlignment, forSync = true) ?: return
        val items = if (active == null || active == 0L) cues
            else cues.map { it.copy(startTimeMs = it.startTimeMs + active) }
        if (items.isEmpty()) return
        adapter.submitList(items)
        list.visibility = View.VISIBLE
        dialog.findViewById<View>(R.id.no_subtitles_loaded_notice)?.visibility = View.GONE
        val offset = dialog.findViewById<android.widget.EditText>(R.id.subtitle_offset_input)
            ?.text?.toString()?.toLongOrNull() ?: (target.player.getSubtitleOffset() + (active ?: 0L))
        val position = (target.player.getPosition() ?: 0L) + offset
        adapter.updateTime(position)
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
            memoryPicker = null
            clearRefreshState()
            syncPlayerObservers()
        }
        bindPlayer()
        refreshOverlaySelection(f)
        val popup = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
        memoryPicker?.takeIf { !it.dialog.isShowing }?.let { picker ->
            memoryPicker = null
            if (state.instance == picker.instance && ElevateHostAccess.currentLink(f) == picker.source) {
                runCatching { f.player.getCurrentPreferredSubtitle() }.onSuccess { chosen ->
                    model?.let { vm ->
                        if (chosen?.url != picker.initial) rememberExplicit(f, vm, chosen)
                    }
                }
                rememberConfirmed()
            }
        }
        if (popup != null && popup.isShowing &&
            popup !== sortedDialog && popup !== pendingDialog) {
            pendingDialog = popup
            f.view?.post {
                pendingDialog = null
                if (popup.isShowing && fragment === f) {
                    val ctx = f.requireContext()
                    val vm = model ?: return@post
                    if ((noReloadEnabled || ElevateSubtitleTranslation.translationEnabled(ctx)) &&
                        SubtitleLanguageNormalizer.sortPopup(popup, vm, f.playerView?.player?.currentTracks)) {
                        installRefreshIcons(popup)
                    } else if (ElevateFeaturePrefs.enabled(ctx, ElevateFeature.REMEMBER_PLAYBACK_SOURCE)) {
                        runCatching { f.player.getCurrentPreferredSubtitle() }.onSuccess { initial ->
                            memoryPicker = MemoryPicker(popup, vm.state.instance, ElevateHostAccess.currentLink(f), initial?.url)
                        }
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
        }
        currentModel.loadingLinks.observe(candidate.viewLifecycleOwner.isolatedElevateOwner(), observer)
        removeStateObserver = { currentModel.loadingLinks.removeObserver(observer) }
        inspectDialogs()
    }

    /**
     * Decorates only the native rows. Underlying ArrayAdapters, indices, selection
     * listeners and the StremioC order mapping remain unchanged.
     */
    private fun translationEntry(sub: SubtitleData): ElevateSubtitleLoader.Entry? {
        val context = fragment?.context ?: return null
        if (!ElevateSubtitleTranslation.canTranslate(context, sub, fragment?.playerView?.player)) return null
        return ElevateSubtitleLoader.entryFor(sub)
    }

    fun applyTranslationIcon(button: ImageButton) {
        val iconId = pluginResources.getIdentifier("elevate_subtitle_refresh", "drawable", "com.example")
        if (iconId != 0) button.setImageDrawable(pluginResources.getDrawable(iconId, null))
        button.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
        button.contentDescription = "Translate subtitle"
    }

    private fun translationTrack(target: GeneratorPlayer, vm: PlayerGeneratorViewModel,
                                 file: SubtitleData): SubtitleData {
        val alias = ElevateSubtitleCacheHook.aliasFor(file)
        val rows = vm.state.subtitles
        val existing = rows.filter { (it.url == alias || it.url == file.url) && it.mimeType == file.mimeType }
        if (existing.isEmpty()) return file
        val tracks = SubtitleLanguageNormalizer.textTracks(target.playerView?.player?.currentTracks)
        val active = existing.filter { row ->
            val (group, index) = tracks[row.getId()] ?: return@filter false
            group.isTrackSupported(index)
        }
        val selected = active.firstOrNull { it.url == file.url } ?: active.firstOrNull()
            ?: existing.firstOrNull { it.url == file.url } ?: file
        return selected
    }

    private fun registerTranslation(vm: PlayerGeneratorViewModel, file: SubtitleData, selected: SubtitleData) {
        val alias = ElevateSubtitleCacheHook.aliasFor(file)
        val other = if (selected.url == alias) file.url else alias
        if (vm.state.subtitles.any { it.url == other }) {
            vm.modifyState { set(subtitles.filterNot { it.url == other || it.url == selected.url } + selected) }
        } else if (vm.state.subtitles.none { it.url == selected.url && it.mimeType == selected.mimeType }) {
            vm.modifyState { set(subtitles.filterNot { it.url == selected.url } + selected) }
        }
    }

    private suspend fun prepareImported(
        sub: SubtitleData
    ): ElevateSubtitleLoader.Prepared? {
        if (!sub.url.startsWith("file://", true)) return null
        return try {
            ElevateSubtitleLoader.fromTranslation(sub.url)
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
        prepared: ElevateSubtitleLoader.Prepared
    ): Boolean {
        if (target.subView?.getChildAt(0) == null) {
            traceSubtitleReload("ATTACH_SKIP", sub, "reason=no_sub_view")
            return false
        }
        val projection = overlaySelection?.takeIf { it.track.url == sub.url && it.matches(target) }
            ?: ElevateHostAccess.projectSubtitle(target, sub) ?: return false
        overlaySelection = projection
        if (runCatching {
                refreshedOverlay.attach(target, sub.url, prepared)
                refreshedOverlay.isAttached(target, sub.url)
            }.getOrDefault(false)) {
            if (customRenderer(target)) {
                val media = projection.media
                val params = media.trackSelectionParameters
                if (androidx.media3.common.C.TRACK_TYPE_TEXT !in params.disabledTrackTypes) runCatching {
                    media.trackSelectionParameters = params.buildUpon()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true).build()
                }
            }
            return true
        }
        traceSubtitleReload("ATTACH_SKIP", sub, "reason=overlay_not_attached")
        releaseOverlaySelection()
        return false
    }

    private fun reloadExternal(target: GeneratorPlayer) {
        val vm = model
        val requested = selected(target)
        if (vm != null && requested != null && remembered.owns(target, vm, requested)) {
            restoreRememberedFallback(target, vm, requested)
            return
        }
        if (customRenderer(target)) {
            val sub = vm?.state?.subtitles?.firstOrNull { it.url == requested }
                ?: target.player.getCurrentPreferredSubtitle()
            if (sub != null) rejectCustomSelection(target, sub)
            return
        }
        traceSubtitleReload("RELOAD_EXTERNAL", runCatching { nativeSelectedSubtitleField?.get(target) as? SubtitleData }.getOrNull())

        val before = ElevateHostAccess.capturePlaybackIntent(target)
        val link = ElevateHostAccess.currentLink(target)
        if (link != null) ElevateHostAccess.loadLink.invoke(target, link, true)
        else {
            target.player.saveData()
            target.player.reloadPlayer(target.requireContext())
        }
        ElevateHostAccess.restorePlaybackIntent(target, before)
    }

    // Shared by the integrated panel and the native popup after Apply. Keep
    // the old text hidden while the one selected file is fetched and decoded.
    private suspend fun loadExternal(target: GeneratorPlayer, sub: SubtitleData,
        entry: ElevateSubtitleLoader.Entry): ElevateSubtitleLoader.Prepared =
        ElevateSubtitleLoader.loadExternal(target.context, sub, entry) { sourcePageReferer(target) }

    // Register new imported files in the same native list as translations, then
    // use the existing late-external projection instead of addAndSelectSubtitles().
    // Do not change the host's native fallback for an unready player/failed renderer.
    fun importLateExternal(target: GeneratorPlayer, rows: List<SubtitleData>): Boolean {
        val sub = rows.firstOrNull() ?: return false
        val vm = model ?: return false
        val media = target.playerView?.player
        if (fragment !== target || !externalEnabled(target, sub)) return false
        rememberExplicit(target, vm, sub)
        onManualSubtitle(target, vm.state.instance, sub)
        vm.addSubtitles(rows.toSet())
        val registered = vm.state.subtitles.any { it.url == sub.url }
        AnissiaTrace.track(sub.url)?.event("PLAYER_REGISTER", "exists=$registered total=${vm.state.subtitles.size} state=${media?.playbackState}")
        if (!registered) return false
        target.player.setActiveSubtitles(vm.state.subtitles)
        return ElevateSubtitleHook.needsReload(target, sub, "externalImport") == false
    }

    // A subtitle chosen while the existing video is still preparing must not
    // recreate its MediaSource. Keep only the latest current-session choice
    // and apply it using the existing READY/first-frame playback callbacks.
    fun deferExternal(target: GeneratorPlayer, sub: SubtitleData,
                      prepared: ElevateSubtitleLoader.Prepared?): Boolean {
        val vm = model ?: return false
        if (fragment !== target || !externalEnabled(target, sub)) return false
        val media = target.playerView?.player
        if (media?.playbackState == Player.STATE_READY && target.subView?.getChildAt(0) != null) return false
        if (SubtitleLanguageNormalizer.manualChoice(target, vm.state.instance)?.subtitle?.url != sub.url)
            onManualSubtitle(target, vm.state.instance, sub)
        pendingExternal = PendingExternal(vm.state.instance, vm.state.generatorState?.id, media, sub, prepared)
        traceSubtitleReload("DEFER", sub, "state=${media?.playbackState} prepared=${prepared != null}")

        return true
    }

    private fun applyPendingExternal() {
        val pending = pendingExternal ?: return
        val target = fragment ?: return
        val vm = model ?: return
        val media = target.playerView?.player ?: return
        if (vm.state.instance != pending.instance || vm.state.generatorState?.id != pending.videoId ||
            (pending.media != null && pending.media !== media) ||
            selected(target) != pending.track.url || !externalEnabled(target, pending.track)) {
            pendingExternal = null
            return
        }
        if (media.playbackState != Player.STATE_READY || target.subView?.getChildAt(0) == null) return
        pendingExternal = null
        runCatching {
            val reload = ElevateSubtitleHook.needsReload(target, pending.track, "deferred", pending.prepared)
            if (reload == true) reloadExternal(target)
            else if (reload == false && pending.prepared != null) showResult(target, pending.track.url, pending.prepared)
        }.onFailure { android.util.Log.w("ElevateSubtitleOverlay", "Deferred subtitle selection failed", it) }
    }

    fun selectLateExternal(target: GeneratorPlayer, requested: SubtitleData,
        prepared: ElevateSubtitleLoader.Prepared? = null): Boolean {
        fun skip(reason: String): Boolean {
            traceSubtitleReload("LATE_SKIP", requested, "reason=$reason")
            return false
        }
        if (fragment !== target) return skip("fragment_mismatch")
        if (!externalEnabled(target, requested)) return skip("external_disabled text=${externalText(requested)} noReload=$noReloadEnabled online=${ElevateSubtitleCacheHook.isOnline(requested.url)}")
        val vm = model ?: return skip("no_model")
        val media = target.playerView?.player ?: return skip("no_player")
        if (media.playbackState != Player.STATE_READY) return skip("not_ready state=${media.playbackState}")
        val sub = publishExternalSelection(target, requested) ?: return skip("subtitle_not_published")
        if (prepared == null && sub.getId() in SubtitleLanguageNormalizer.textTracks(media.currentTracks) &&
            !customRenderer(target) && !remembered.owns(target, vm, sub.url)) return skip("native_track_present")
        if (prepared == null && isOverlaySelection(target) && overlaySelection?.track?.url == sub.url) return true
        val instance = vm.state.instance
        val videoId = vm.state.generatorState?.id
        val epoch = embedded.generation
        if (SubtitleLanguageNormalizer.manualChoice(target, instance)?.subtitle?.url != sub.url)
            onManualSubtitle(target, instance, sub)
        // Every entry point, including remembered and initially native selections,
        // must update the host request only after its row is present.
        if (runCatching { nativeSelectedSubtitleField?.get(target) as? SubtitleData }.getOrNull() != sub)
            ElevateHostAccess.select(target, sub, "externalSelection")
        if (prepared != null) return attachProjected(target, sub, prepared)
        val entry = ElevateSubtitleLoader.entryFor(sub) ?: return skip("no_loader_entry")
        cancelLateSelection()
        val cached = cachedCues(sub.url, analysis = true)?.let {
            if (it.analysisOnly) it.copy(analysisOnly = false) else it
        }
        val empty = ElevateSubtitleLoader.Prepared(
            emptyList(), SubtitleTimeline(longArrayOf(), longArrayOf()))
        if (!attachProjected(target, sub, cached ?: empty)) return skip("projection_or_attach_failed")
        traceSubtitleReload("LATE_ATTACHED", sub, "cached=${cached != null}")
        if (cached != null) {
            showResult(target, sub.url, cached)

            return true
        }
        fun current() = fragment === target && model === vm &&
            vm.state.instance == instance && vm.state.generatorState?.id == videoId &&
            embedded.generation == epoch && target.playerView?.player === media &&
            selected(target) == sub.url && isOverlaySelection(target) && externalEnabled(target, sub)
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                AnissiaTrace.track(sub.url)?.event("PLAYER_DECODE_START", "mime=${sub.mimeType} instance=$instance")
                traceSubtitleReload("DECODE_START", sub)
                val shared = autoDownload?.takeIf { attemptedUrl == sub.url && autoJob?.isActive == true }
                val result = shared?.await() ?: loadExternal(target, sub, entry)
                traceSubtitleReload("DECODE_DONE", sub)
                if (!current()) {
                    AnissiaTrace.track(sub.url)?.event("PLAYER_DECODE_DROP", "reason=stale_selection")
                    return@launch
                }
                showResult(target, sub.url, result)
                // A different track's live translation may temporarily own the renderer.
                if (!refreshedOverlay.isAttached(target, sub.url) &&
                    preview?.let { it.allowed() && refreshedOverlay.isAttached(target, it.url) } != true)
                    error("External subtitle output unavailable")
                Unit
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {

                AnissiaTrace.track(sub.url)?.failure("PLAYER_OUTPUT_FAILED", e, "current=${current()}")
                traceSubtitleReload("DECODE_FAILED", sub, "type=${e.javaClass.simpleName} current=${current()}")
                val downloadError = ElevateSubtitleLoader.downloadFailure(e)
                if (current() && remembered.owns(target, vm, sub.url)) {
                    restoreRememberedFallback(target, vm, sub.url)
                    traceSubtitleReload("REJECTED_NO_RELOAD", sub, "reason=remembered_restore_failure")
                } else if (ElevateSubtitleCacheHook.isOnline(sub.url) && OnlineSubtitleResolver.isEpisodeMismatch(e)) {
                    val wasCurrent = current()
                    if (fragment === target && model === vm && vm.state.instance == instance &&
                        vm.state.generatorState?.id == videoId) {
                        if (wasCurrent) {
                            releaseOverlaySelection(clearNative = true)
                            if (lateSelectionJob === coroutineContext[Job]) lateSelectionJob = null
                            onManualSubtitle(target, instance, null)
                            // setSubtitles(null, false) clears the request without loading the video.
                            runCatching { ElevateHostAccess.select(target, null, "onlineEpisodeMismatch") }
                                .onFailure { android.util.Log.w("ElevateSubReload", "Invalid subtitle selection clear failed", it) }
                        }
                        target.context?.let { ElevateSubtitleCacheHook.removeOnline(it,vm,sub.url) }
                        if (wasCurrent) CommonActivity.showToast(target.activity, R.string.no_subtitles, android.widget.Toast.LENGTH_SHORT)
                    }
                    traceSubtitleReload("REJECTED_NO_RELOAD", sub, "reason=episode_mismatch current=$wasCurrent")
                } else if (downloadError != null) {
                    val wasCurrent = current()
                    if (wasCurrent) {
                        // A failed HTTP transfer cannot be repaired by recreating the video.
                        // Clear only the failed selection; keep its list entry available for retry.
                        releaseOverlaySelection(clearNative = true)
                        if (lateSelectionJob === coroutineContext[Job]) lateSelectionJob = null
                        onManualSubtitle(target, instance, null)
                        runCatching { ElevateHostAccess.select(target, null, "subtitleDownloadFailure") }
                            .onFailure { android.util.Log.w("ElevateSubReload", "Failed subtitle selection clear failed", it) }
                        panelListener?.invoke(target, sub.url)
                        target.context?.let { context ->
                            val localized = context.getString(R.string.download_failed)
                            val message = downloadError.httpStatus?.let { "$it $localized" } ?: localized
                            CommonActivity.showToast(message, android.widget.Toast.LENGTH_SHORT)
                        }
                    }
                    traceSubtitleReload("REJECTED_NO_RELOAD", sub, "reason=download_failure current=$wasCurrent")
                } else if (current()) {
                    if (customRenderer(target)) rejectCustomSelection(target, sub)
                    else {
                        traceSubtitleReload("FALLBACK", sub, "reason=decode_exception")
                        releaseOverlaySelection()
                        runCatching { reloadExternal(target) }.onFailure {
                            android.util.Log.w("ElevateSubtitleOverlay", "External subtitle fallback failed", it)
                        }
                    }
                }
            } catch (e: LinkageError) {

                AnissiaTrace.track(sub.url)?.failure("PLAYER_OUTPUT_FAILED", e, "current=${current()}")
                traceSubtitleReload("DECODE_FAILED", sub, "type=${e.javaClass.simpleName} current=${current()}")
                if (current() && remembered.owns(target, vm, sub.url)) {
                    restoreRememberedFallback(target, vm, sub.url)
                } else if (current()) {
                    if (customRenderer(target)) rejectCustomSelection(target, sub)
                    else {
                        traceSubtitleReload("FALLBACK", sub, "reason=linkage_error")
                        releaseOverlaySelection()
                        runCatching { reloadExternal(target) }.onFailure {
                            android.util.Log.w("ElevateSubtitleOverlay", "External subtitle fallback failed", it)
                        }
                    }
                }
            } finally {
                if (lateSelectionJob === coroutineContext[Job]) {
                    lateSelectionJob = null
                    if (autoEnabled && current()) alignSelected(target)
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
        target: GeneratorPlayer, selected: SubtitleData,
        prepared: ElevateSubtitleLoader.Prepared? = null
    ) {
        val vm = model ?: return
        rememberExplicit(target, vm, selected)
        onManualSubtitle(target, vm.state.instance, selected)
        // Keep the host's requested subtitle for a later real source change,
        // but use the existing renderer if the new file is not a native track.
        target.player.setActiveSubtitles(vm.state.subtitles)
        val before = ElevateHostAccess.capturePlaybackIntent(target)
        val reload = ElevateSubtitleHook.needsReload(target, selected, "translation", prepared)
        if (reload == true) {
            // Reflection/renderer mismatch or no prepared cues: native fallback.
            releaseOverlaySelection()
            target.player.saveData()
            target.player.reloadPlayer(target.requireContext())
            ElevateHostAccess.restorePlaybackIntent(target, before)
        } else if (reload == false && prepared != null && pendingExternal?.track?.url != selected.url) {
            // Native and projected tracks share the same translated cue cache.
            showResult(target, selected.url, prepared)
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
        var initial = true
        var early = false
        var retried = false
        verifySelection = verify@{
            if (fragment !== target || model !== vm || vm.state.instance != instance ||
                embedded.generation != epoch || selected(target) != sub.url ||
                target.context?.let(ElevateSubtitleTranslation::translationEnabled) != true) {
                stopVerification()
                return@verify
            }
            val player = observedPlayer ?: return@verify
            if (player !== target.playerView?.player) return@verify
            val ready = player.playbackState == Player.STATE_READY
            val (group, index) = SubtitleLanguageNormalizer.textTracks(player.currentTracks)[id]
                ?: return@verify
            if (!group.isTrackSupported(index)) return@verify
            if (group.isTrackSelected(index) && target.player.getCurrentPreferredSubtitle()?.url == sub.url) {
                if (ready) stopVerification()
            } else if (!retried && (ready || !early)) {
                // Correct the first mismatched track list before rendering. Keep
                // the READY retry if Media3 replaces it during preparation.
                early = true
                // The import may already have installed an override on a READY player.
                retried = ready && !initial
                runCatching { ElevateHostAccess.select(target, sub, if (retried) "readyRetry" else "verify") }
            }
        }
        verificationTimeout = refreshScope.launch {
            delay(10_000L)
            stopVerification()
        }
        verifySelection?.invoke()
        initial = false
    }

    private fun startTranslation(entry: ElevateSubtitleLoader.Entry,
                                 button: ImageButton?, retranslate: Boolean): Boolean {
        val target = fragment ?: return false
        val vm = model ?: return false
        val context = target.context ?: return false
        val sub = vm.state.subtitles.firstOrNull { it.url == entry.originalUrl } ?: return false
        if (!ElevateSubtitleTranslation.canTranslate(context, sub, target.playerView?.player)) return false
        val instance = vm.state.instance
        val videoId = vm.state.generatorState?.id
        val internalTrack = sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        bindSource()
        val epoch = embedded.generation
        val language = runCatching { ElevateSubtitleTranslation.targetLanguage(context) }.getOrElse {
            CommonActivity.showToast(target.activity, "Subtitle translation failed", android.widget.Toast.LENGTH_SHORT)
            return false
        }
        val existing = translations.firstOrNull {
            it.source == sub.url && it.sourceGeneration == epoch && it.language == language && it.job.isActive
        }
        if (existing != null) {
            // Tap toggles the current job. A long press never duplicates a paid request.
            if (!retranslate) existing.job.cancel()
            return false
        }
        val engine = ElevateSubtitleTranslation.engine(context)

        val promptContext = if (engine.isLlm) translationContext(vm) else ""
        val task = Translation(sub.url, retranslate, epoch, language)
        val job = refreshScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            fun current() = fragment === target && model === vm &&
                vm.state.instance == instance && vm.state.generatorState?.id == videoId &&
                task in translations &&
                ElevateSubtitleTranslation.translationEnabled(context) && ElevateSubtitleTranslation.engine(context) == engine
            var applying = false
            var requestedTranslation: String? = null
            var displayed: Preview? = null
            val updates = Channel<String>(Channel.CONFLATED)
            val initialChoice = selected(target)
            val initialPreferred = target.player.getCurrentPreferredSubtitle()?.url
            val initialPlayer = target.playerView?.player
            fun previewRejection(): String? = when {
                !current() -> "stale-task"
                mirrorTransition -> "mirror-transition"
                initialPlayer != null && target.playerView?.player !== initialPlayer -> "player-changed"
                foregroundTask !== task || epoch != embedded.generation -> "ownership-lost"
                selected(target) != initialChoice ||
                    target.player.getCurrentPreferredSubtitle()?.url != initialPreferred -> "selection-changed"
                else -> null
            }
            val allowed = { previewRejection() == null }
            val renderer = launch {
                for (text in updates) {
                    if (!allowed()) continue
                    val prepared = try {
                        ElevateSubtitleLoader.preview(text)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { continue }
                    if (!allowed()) continue
                    val next = Preview(sub.url, prepared, allowed)
                    try {
                        refreshedOverlay.attach(target, sub.url, prepared, allowed)
                    } catch (_: Exception) {
                        // A transient renderer failure must not abort the paid request.
                        if (refreshedOverlay.isAttached(target, sub.url)) refreshedOverlay.detach()
                        continue
                    }
                    if (!refreshedOverlay.isAttached(target, sub.url)) continue
                    preview = next
                    displayed = next
                }
            }
            try {
                if (!current()) return@launch
                val key = ElevateSubtitleCacheHook.mediaKey(context, vm)
                val embeddedAlias = ElevateSubtitleCacheHook.isEmbedded(sub.url)
                if (epoch != embedded.generation) return@launch
                task.extractionStarted = true
                val original = if (internalTrack) embedded.translationSource(target, vm, sub)
                    else if (embeddedAlias || ElevateSubtitleCacheHook.isAnissia(sub.url) || ElevateSubtitleCacheHook.isLocalPack(sub.url))
                        ElevateSubtitleCacheHook.localTrack(context, sub.url) ?: error("Original subtitle expired")
                    else sub
                if (!current()) return@launch
                val result = ElevateSubtitleTranslation.translate(context, original, language,
                    protectedUrls = vm.state.subtitles.map { it.url }.toSet(), media = key,
                    sourceBytes = if (!internalTrack && !embeddedAlias) (refreshedCues[sub.url] ?: refreshedCues[original.url])?.sourceBytes else null,
                    embeddedSource = internalTrack || embeddedAlias, promptContext = promptContext,
                    retranslate = retranslate, selectedEngine = engine,
                    sourceReferer = sourcePageReferer(target),
                    previewEnabled = { foregroundTask === task },
                    preview = { text -> updates.trySend(text) })
                renderer.cancel()
                if (!current()) return@launch
                if (retranslate) {
                    // The new file reuses both the local URL and the host alias.
                    refreshedCues.remove(result.url)
                    refreshedCues.remove(ElevateSubtitleCacheHook.aliasFor(result))
                }
                val translated = translationTrack(target, vm, result)
                requestedTranslation = translated.url
                val prepared = if (foregroundTask === task) prepareImported(result) else null
                if (!current()) return@launch
                task.output = translated.url
                if (foregroundTask === task) {
                    applying = true
                    sortedDialog?.takeIf { it.isShowing }?.dismiss()
                    registerTranslation(vm, result, translated)
                    if (!current() || foregroundTask !== task) return@launch
                    // Buffering during seek is temporary. Leave the host selection alone until READY.
                    val media = target.playerView?.player
                    if (epoch != embedded.generation || mirrorTransition || media == null ||
                        media.playbackState != Player.STATE_READY) {
                        mirrorSelection = translated
                        pendingTranslation = true
                        if (noReloadEnabled && prepared != null && media != null && !mirrorTransition &&
                            epoch == embedded.generation && media.playbackState == Player.STATE_BUFFERING) {
                            val pending = Preview(translated.url, prepared) {
                                noReloadEnabled && mirrorSelection === translated && target.playerView?.player === media &&
                                    fragment === target && vm.state.instance == instance &&
                                    ElevateSubtitleTranslation.translationEnabled(context)
                            }
                            runCatching {
                                refreshedOverlay.attach(target, translated.url, prepared, pending.allowed)
                                if (refreshedOverlay.isAttached(target, translated.url)) preview = pending
                            }
                        }
                        applyMirrorSelection()
                    } else {
                        selectImported(target, translated, prepared = prepared)
                        if (internalTrack && current() && selected(target) == translated.url)
                            verifyEmbeddedTranslation(target, vm, translated, instance, epoch)
                    }
                    applying = false
                } else {
                    val alias = ElevateSubtitleCacheHook.aliasFor(result)
                    if (vm.state.subtitles.none { it.url == translated.url || it.url == alias })
                        vm.modifyState { add(translated) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {

                if (current() || (applying && fragment === target &&
                        vm.state.instance == instance && selected(target) == requestedTranslation))
                    CommonActivity.showToast(target.activity, "Subtitle translation failed", android.widget.Toast.LENGTH_SHORT)
            } finally {
                updates.cancel()
                renderer.cancel()
                if (displayed != null && preview === displayed) {
                    clearPreview()
                    if (fragment === target) target.player.getCurrentPreferredSubtitle()?.url?.let { url ->
                        visibleCues(url)?.let { applyOutput(target, url, it) }
                    }
                }
                finishTranslation(target, task)
            }
        }
        task.job = job
        revokeSelection()
        cancelMirrorSelection()
        translations.add(task)
        foregroundTask = task
        if (button != null && button.isAttachedToWindow) startAutoSpin(button)
        job.start()
        panelListener?.invoke(target, entry.originalUrl)
        return true
    }

    private fun installRefreshIcons(dialog: Dialog) {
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
        if (adapter.count != groups.size + 1) return
        val selected = list.checkedItemPosition
        list.adapter = RefreshRowAdapter(adapter, sourceAt = { position ->
            val group = groupAt(position)
            val single = group?.singleOrNull()
            val separateOption = list.checkedItemPosition == position && options.visibility == View.VISIBLE && options.adapter?.count == 1
            val entry = single?.takeUnless { separateOption }?.let { translationEntry(it) }
            entry
        })
        if (selected >= 0) list.setItemChecked(selected, true)

        val optionsParent = (options.adapter as? HeaderViewListAdapter)?.wrappedAdapter
            ?: options.adapter
        val optionsAdapter = optionsParent as? ArrayAdapter<*> ?: return
        options.setTag(R.id.sort_subtitles_options, optionsAdapter)
        val optionSelected = options.checkedItemPosition
        fun optionLabel(position: Int): String? {
            val sub = optionAt(position) ?: return null
            val number = position + 1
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
            entry
        }, { position -> optionLabel(position) },
            { position -> optionOrder().getOrNull(position) ?: position })
        if (optionSelected >= 0) {
            val displayIndex = optionOrder().indexOf(optionSelected)
            options.setItemChecked(if (displayIndex >= 0) displayIndex else optionSelected, true)
        }
        iconSelectionUrl = fragment?.player?.getCurrentPreferredSubtitle()?.url

        val target = fragment ?: return
        val popupInstance = current.instance
        val projectedAtOpen = overlaySelection?.takeIf { it.matches(target) }?.track?.url
        val selectionAtOpen = target.player.getCurrentPreferredSubtitle()?.url
        val sourceAtOpen = ElevateHostAccess.currentLink(target)
        traceSubtitleReload("PICKER_HOOK", target.player.getCurrentPreferredSubtitle(), "instance=$popupInstance")
        fun stageCheckedSubtitle() {
            if (fragment !== target || model?.state?.instance != popupInstance || !dialog.isShowing) return
            releasePickerStage()
            val group = groupAt(list.checkedItemPosition) ?: return
            val sub = group.singleOrNull() ?: optionAt(options.checkedItemPosition) ?: return
            if (sub.url != selectionAtOpen && (externalEnabled(target, sub) ||
                customRenderer(target) && sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO)) {
                pickerStage = ElevateHostAccess.stageSubtitle(target, sub)
                if (pickerStage != null) pickerStageDialog = dialog
                traceSubtitleReload("PICKER_STAGE", sub, "staged=${pickerStage != null}")
            } else {
                traceSubtitleReload("PICKER_STAGE_SKIP", sub, "sameSelection=${sub.url == selectionAtOpen}")
            }
        }
        dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                val stage = pickerStage.takeIf { pickerStageDialog === dialog }
                if (pickerStageDialog === dialog) releasePickerStage()
                traceSubtitleReload("PICKER_DISMISS", stage?.track,
                    "staged=${stage != null} samePlayer=${stage != null && target.playerView?.player === stage.media} sameInstance=${model?.state?.instance == popupInstance}")
                if (fragment === target && model?.state?.instance == popupInstance) {
                    nativeSelectedSubtitleField?.let { field ->
                        runCatching { field.get(target) as? SubtitleData }.onSuccess { chosen ->
                            if (chosen?.url != selectionAtOpen) {
                                model?.let { rememberExplicit(target, it, chosen) }
                                if (customRenderer(target)) onManualSubtitle(target, popupInstance, chosen)
                            }
                        }
                    }
                    refreshOverlaySelection(target)
                    if (stage != null && target.playerView?.player === stage.media &&
                        ElevateHostAccess.currentLink(target) == sourceAtOpen &&
                        runCatching { (nativeSelectedSubtitleField?.get(target) as? SubtitleData)?.url }
                            .getOrNull() == stage.track.url) {
                        onManualSubtitle(target, popupInstance, stage.track)
                        if (ElevateSubtitleHook.needsReload(target, stage.track, "nativePicker") == true) {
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
                if (sortedDialog === dialog) sortedDialog = null
                rememberConfirmed()
                // This is the existing picker-detach callback. Defer once onto
                // the same view queue so native dismissal and explicit choice
                // reconciliation finish before a remembered candidate applies.
                target.view?.post {
                    if (fragment === target && model?.state?.instance == popupInstance)
                        model?.let { considerRemembered(target, it) }
                }
            }
        })

        // TV remotes long-press the focused ListView item, not necessarily its child button.
        val groupLongClick = list.onItemLongClickListener
        list.onItemLongClickListener = AdapterView.OnItemLongClickListener { parentView, row, position, id ->
            val entry = if (!(list.checkedItemPosition == position &&
                    options.visibility == View.VISIBLE && options.adapter?.count == 1))
                groupAt(position)?.singleOrNull()?.let { translationEntry(it) }
            else null
            val button = (row as? RefreshRow)?.getChildAt(1) as? ImageButton
            if (entry != null && button != null) {
                requestSubtitleRefresh(entry, button, retranslate = true)
                true
            } else groupLongClick?.onItemLongClick(parentView, row, position, id) ?: false
        }
        val optionLongClick = options.onItemLongClickListener
        options.onItemLongClickListener = AdapterView.OnItemLongClickListener { parentView, row, position, id ->
            val item = optionAt(position)
            val entry = item?.let { translationEntry(it) }
            val button = (row as? RefreshRow)?.getChildAt(1) as? ImageButton
            if (entry != null && button != null) {
                requestSubtitleRefresh(entry, button, retranslate = true)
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
            if (foregroundTask != null || mirrorSelection != null) {
                revokeSelection()
                cancelMirrorSelection()
            }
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
            if (foregroundTask != null || mirrorSelection != null) {
                revokeSelection()
                cancelMirrorSelection()
            }
            (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
            (options.adapter as? BaseAdapter)?.notifyDataSetChanged()
        }
    }

    private class RefreshRow(context: Context) : FrameLayout(context), Checkable {
        private var checked = false
        override fun isChecked() = checked
        override fun toggle() = setChecked(!checked)
        override fun setChecked(value: Boolean) {
            checked = value
            isActivated = value
            getChildAt(0)?.isActivated = value
            (getChildAt(0) as? Checkable)?.isChecked = value
        }
    }

    private inner class RefreshRowAdapter(
        private val source: ArrayAdapter<*>,
        private val sourceAt: (Int) -> ElevateSubtitleLoader.Entry?,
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
            val oldText = row.getChildAt(0) as? TextView
            val text = source.getView(sourcePosition(position), oldText, parent) as TextView
            displayAt(position)?.let { text.text = it }
            val entry = sourceAt(position)
            entry?.originalUrl?.let { url ->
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
                            running(view.tag as? String) != null) {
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
            val original = originalEndPadding.getOrPut(text) { text.paddingRight }
            if (button.tag != entry?.originalUrl) {
                button.animate().cancel()
                stopAutoSpin(button)
            }
            button.tag = entry?.originalUrl
            val right = original + if (entry != null) (48 * text.resources.displayMetrics.density).toInt() else 0
            if (text.paddingRight != right) text.setPadding(text.paddingLeft, text.paddingTop, right, text.paddingBottom)
            button.visibility = if (entry != null) View.VISIBLE else View.GONE
            button.isEnabled = entry != null
            button.alpha = 1f
            if (entry != null) syncPanelRefreshButton(entry.originalUrl, button) else stopAutoSpin(button)
            if (entry != null) {
                button.imageTintList = ColorStateList.valueOf(android.graphics.Color.WHITE)
                button.setOnClickListener { requestSubtitleRefresh(entry, button) }
                button.setOnLongClickListener {
                    requestSubtitleRefresh(entry, button, retranslate = true)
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
            duration = SUBTITLE_CYCLE_MS
            // Hold at 360 degrees for the last 300 ms of each cycle.
            interpolator = TimeInterpolator { fraction ->
                (fraction * SUBTITLE_CYCLE_MS / SUBTITLE_SPIN_MS).coerceAtMost(1f)
            }
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun applyOutput(target: GeneratorPlayer, url: String, result: ElevateSubtitleLoader.Prepared,
                            onFirstCue: ((Int, Boolean) -> Unit)? = null) {
        if (mirrorTransition || !result.matchesDecodingPolicy()) return
        preview?.let {
            if (it.allowed() && refreshedOverlay.isAttached(target, it.url)) return
            clearPreview()
        }
        val current = target.player.getCurrentPreferredSubtitle() ?: return
        if (current.url != url) return
        // Preserve native ASS layout when simply opening the sync list or resetting to zero.
        if (!customRenderer(target) && current.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && target.player.getSubtitleOffset() == 0L)
            refreshedOverlay.detach()
        else refreshedOverlay.attach(target, url, result, onFirstCue = onFirstCue)
    }

    private fun cacheResult(url: String, result: ElevateSubtitleLoader.Prepared) {
        if (url !in refreshedCues && refreshedCues.size >= 4) {
            refreshedCues.keys.firstOrNull { it != selectedUrl }?.let(refreshedCues::remove)
        }
        refreshedCues[url] = result
    }

    private fun confirmRenderedSelection(target: GeneratorPlayer) {
        if (preview != null) return
        val current = target.player.getCurrentPreferredSubtitle() ?: return
        val prepared = visibleCues(current.url) ?: return
        if (prepared.cues.isNotEmpty() && refreshedOverlay.usesTimeline(target, current.url, prepared.timeline))
            rememberConfirmed(current.url)
    }

    private fun showResult(target: GeneratorPlayer, url: String, result: ElevateSubtitleLoader.Prepared) {
        AnissiaTrace.track(url)?.event("PLAYER_DECODE", "id=${SubtitleDiagnostics.key(url)} cues=${result.cues.size}")
        if (attemptedUrl == url && refreshedCues[url] !== result) resetAlignment()
        cacheResult(url, result)
        if (!result.matchesDecodingPolicy()) reparseChanged(force = true)
        else applyOutput(target, url, corrected?.takeIf { attemptedUrl == url } ?: result)
        traceSubtitleSync("INPUT", url, "auto=$autoEnabled cues=${result.cues.size} selected=${url == selectedUrl} waiting=${lateSelectionJob?.isActive == true}")
        if (autoEnabled && lateSelectionJob == null && url == selectedUrl) alignSelected(target)
        confirmRenderedSelection(target)
        panelListener?.invoke(target, url)
    }

    private fun requestSubtitleRefresh(
        entry: ElevateSubtitleLoader.Entry, button: ImageButton?, retranslate: Boolean = false
    ): Boolean {
        val target = fragment ?: return false
        val instance = model?.state?.instance ?: return false
        if (target.context?.let(ElevateSubtitleTranslation::translationEnabled) != true) return false
        val pending = appliedRefresh
        if (pending?.entry?.originalUrl == entry.originalUrl && pending.instance == instance) {
            if (!retranslate) {
                appliedRefresh = null
                button?.let(::stopAutoSpin)
                panelListener?.invoke(target, entry.originalUrl)
                refreshPickerIcons(selected(target), force = true)
            }
            return false
        }
        appliedRefresh = null
        if (pending != null) {
            panelListener?.invoke(target, pending.entry.originalUrl)
            refreshPickerIcons(selected(target), force = true)
        }
        bindPlayer()
        val actual = selected(target)
        changeSelection(actual)
        if (lateSelectionJob?.isActive == true && !entry.embedded && actual == entry.originalUrl) {
            appliedRefresh = DeferredRefresh(entry, retranslate, instance, model?.state?.generatorState?.id)
            if (button != null && button.isAttachedToWindow) startAutoSpin(button)
            return true
        }
        return startTranslation(entry, button, retranslate)
    }

    fun extractionLabel(url: String, label: CharSequence): CharSequence =
        embedded.progressFor(url)?.let {
            if (label.isEmpty()) "$it%" else android.text.TextUtils.concat(label, " · $it%")
        } ?: label

    fun syncPanelRefreshButton(url: String, button: ImageButton) {
        val task = running(url)
        val active = task != null
        val queued = appliedRefresh?.let {
            it.entry.originalUrl == url && it.instance == model?.state?.instance
        } == true
        // A View is a disposable ListView child; the URL survives rebind/recreation.
        val spinning = active || queued
        if (!spinning) stopAutoSpin(button)
        button.isEnabled = true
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
            cachedCues(sub.url)?.let { applyOutput(target, sub.url, it) }
        refreshedOverlay.onSubtitleOffsetChanged()
    }

    /** Called directly from the integrated panel, never through a fake Dialog. */
    fun refreshSelected(retranslate: Boolean = false, button: ImageButton? = null,
                        expectedUrl: String? = null): Boolean {
        val target = fragment ?: run {
            return false
        }
        val url = expectedUrl ?: selected(target) ?: return false
        val subtitle = model?.state?.subtitles?.firstOrNull { it.url == url } ?: return false
        val entry = translationEntry(subtitle) ?: return false
        return requestSubtitleRefresh(entry, button, retranslate)
    }

    fun refreshedCues(candidate: GeneratorPlayer? = null, allowAnalysis: Boolean = false,
                      forSync: Boolean = false): List<SubtitleCue>? {
        if (candidate != null && fragment !== candidate) return null
        val target = fragment ?: return null
        val url = target.player.getCurrentPreferredSubtitle()?.url ?: return null
        val prepared = preview?.takeIf { it.url == url && it.allowed() && it.cues.matchesDecodingPolicy() }?.cues
            ?: corrected?.takeIf { attemptedUrl == url && it.matchesDecodingPolicy() && autoOffset(target) != null }
            ?: cachedCues(url, analysis = allowAnalysis) ?: return null
        val cues = prepared.cues.mapNotNull { segment ->
            val lines = segment.cues.mapNotNull { it.text?.toString()?.takeIf(String::isNotBlank) }
            if (lines.isEmpty()) null else SubtitleCue(
                segment.startTimeMs, (segment.endTimeMs - segment.startTimeMs).coerceAtLeast(1L), lines
            )
        }
        return if (forSync) SubtitleSyncCueRepair.displayCues(cues, prepared.mimeType) else cues
    }

    suspend fun summaryCues(target: GeneratorPlayer): List<SubtitleCue>? {
        val vm = model?.takeIf { fragment === target } ?: return null
        fun sameEmbeddedSource(): Boolean = ElevateHostAccess.currentLink(target)?.let { link ->
            val location = link.first?.url ?: link.second?.uri?.toString()
            location != null && location == embedded.source
        } == true
        return ElevateSummarySubtitles.read(target, vm, presentation,
            ownsPlayer = { fragment === target && model === vm },
            visible = {
                val sub = target.player.getCurrentPreferredSubtitle()
                if (sub?.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO || sameEmbeddedSource())
                    refreshedCues(target, allowAnalysis = true) else null
            },
            cached = {
                if (it.toIntOrNull() == null || sameEmbeddedSource()) cachedCues(it, analysis = true) else null
            },
            sourceReferer = { sourcePageReferer(target) },
            captured = { sub -> if (sameEmbeddedSource()) embedded.portableSelection(sub.url)?.await() else null })
    }

    fun ownsSummaryPlayer(player: GeneratorPlayer) = fragment === player


    fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        fragment?.let { Unit }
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
        clearRefreshState()
        nativeSyncState = null
        remembered.clear()
        memoryPicker = null
        fragment = null
        model = null
        lastInstance = -1
        sortedDialog = null
        pendingDialog = null
    }
}

/** A single refresh owner, separate from the optional four-tab player panel. */
internal class ElevateSubtitleHook(
    private val application: Application,
    pluginResources: Resources,
    onManualSubtitle: (GeneratorPlayer, Int, SubtitleData?) -> Unit,
    presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
    cast: (LoadResponse, Int?) -> List<String>?
) : Application.ActivityLifecycleCallbacks {
    private val controller = ElevateSubtitleController(pluginResources, onManualSubtitle, presentation, cast)
    fun enableAlignment(enabled: Boolean) = controller.enableAlignment(enabled)
    fun refreshRendererPolicy() = controller.refreshRendererPolicy()
    private var activity: FragmentActivity? = null
    private val lifecycle = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: Bundle?
        ) { ElevateSubtitleCacheHook.watch(fragment); controller.watch(fragment) }
        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) {
            ElevateSubtitleCacheHook.watch(fragment)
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
                if (fragment.view != null) ElevateSubtitleCacheHook.watch(fragment)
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
        ElevateSubtitleCacheHook.start(application)
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::bind)
    }
    fun stop() {
        controller.releaseInactiveOverlays(force = true)
        if (current === this) current = null
        ElevateSubtitleCacheHook.stop()
        application.unregisterActivityLifecycleCallbacks(this)
        unbind()
    }
    fun refreshSelected(retranslate: Boolean = false, button: ImageButton? = null,
                        expectedUrl: String? = null) =
        controller.refreshSelected(retranslate, button, expectedUrl)
    fun onSelection(player: GeneratorPlayer, instance: Int, sub: SubtitleData?) =
        controller.onSelection(player, instance, sub)
    fun considerRemembered(player: GeneratorPlayer, vm: PlayerGeneratorViewModel) = controller.considerRemembered(player, vm)
    fun rememberExplicit(player: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData?) = controller.rememberExplicit(player, vm, sub)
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
    fun beginManualEdit(player: GeneratorPlayer) = controller.beginManualEdit(player)
    fun noteManualEdit(player: GeneratorPlayer, edit: ElevateSubtitleController.ManualEdit?) =
        controller.noteManualEdit(player, edit)
    fun rememberManualEdit(player: GeneratorPlayer, edit: ElevateSubtitleController.ManualEdit?) =
        controller.rememberManualEdit(player, edit)
    fun cancelManualEdit(player: GeneratorPlayer, edit: ElevateSubtitleController.ManualEdit?) =
        controller.cancelManualEdit(player, edit)
    fun bindSource() = controller.bindSource()
    fun prepareMirrorChange(player: GeneratorPlayer) = controller.prepareMirrorChange(player)
    fun finishMirrorChange(player: GeneratorPlayer) = controller.finishMirrorChange(player)
    fun isOverlaySelection(player: GeneratorPlayer) = controller.isOverlaySelection(player)
    fun enableNoReload(enabled: Boolean) = controller.enableNoReload(enabled)
    fun noReloadEnabled(): Boolean = controller.noReloadEnabled()
    fun refreshedCues(candidate: GeneratorPlayer? = null): List<SubtitleCue>? = controller.refreshedCues(candidate, forSync = true)
    fun autoOffset(candidate: GeneratorPlayer) = controller.autoOffset(candidate)
    fun refreshAppearance() = controller.refreshAppearance()
    fun drawingFixChanged() = controller.drawingFixChanged()
    fun encodingChanged(target: GeneratorPlayer) = controller.encodingChanged(target)
    companion object {
        private var current: ElevateSubtitleHook? = null
        suspend fun summaryCues(
            candidate: GeneratorPlayer, vm: PlayerGeneratorViewModel,
            presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?
        ): List<SubtitleCue>? {
            val active = current?.controller?.takeIf { it.ownsSummaryPlayer(candidate) }
            if (active != null) return active.summaryCues(candidate)
            return ElevateSummarySubtitles.read(candidate, vm, presentation)
        }
        fun active(): ElevateSubtitleHook? = current
        fun customRendererEnabled(player: GeneratorPlayer): Boolean = player.context?.let {
            ElevateFeaturePrefs.enabled(it, ElevateFeature.CUSTOM_SUBTITLE_RENDERER)
        } == true

        fun tryImport(player: GeneratorPlayer, rows: List<SubtitleData>): Boolean {
            val sub = rows.firstOrNull() ?: return false
            val imported = runCatching { current?.controller?.importLateExternal(player, rows) == true }
                .onFailure { android.util.Log.w("ElevateSubtitleOverlay", "Subtitle import failed", it) }
                .getOrDefault(false)
            AnissiaTrace.track(sub.url)?.event("PLAYER_IMPORT", "handled=$imported count=${rows.size}")
            if (imported) CommonActivity.showToast(player.getString(R.string.player_loaded_subtitles, sub.name),
                android.widget.Toast.LENGTH_SHORT)
            return imported
        }

        // Custom output owns the request even when a native subtitle already exists.
        // With custom output disabled, retain the host's nullable selection result.
        fun needsReload(player: GeneratorPlayer, sub: SubtitleData?, reason: String,
            prepared: ElevateSubtitleLoader.Prepared? = null): Boolean? {
            val controller = current?.controller
            if (reason != "trackChange" && reason != "verify")
                traceSubtitleReload("SELECT", sub, "reason=$reason controller=${controller != null} prepared=${prepared != null}")
            if (sub != null && controller?.deferExternal(player, sub, prepared) == true) return false
            val effective = if (sub != null && controller?.externalEnabled(player, sub) == true)
                controller.publishExternalSelection(player, sub) ?: return false
            else sub
            val reload = ElevateHostAccess.select(player, effective, reason)
            if (customRendererEnabled(player)) {
                if (controller == null || effective == null) return false
                if (controller.externalEnabled(player, effective)) {
                    val handled = try {
                        controller.selectLateExternal(player, effective, prepared)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("ElevateSubtitleOverlay", "Custom subtitle selection failed", e)
                        false
                    } catch (e: LinkageError) {
                        android.util.Log.w("ElevateSubtitleOverlay", "Custom subtitle selection unavailable", e)
                        false
                    }
                    if (!handled) controller.rejectCustomSelection(player, effective)
                } else if (reload == true) controller.rejectCustomSelection(player, effective)
                return false
            }
            // Automatic remembered selections must not propagate a host reload request
            // through another native selection callback.
            if (reload == true && effective != null && controller?.isRememberedSelection(player, effective) == true)
                return false
            AnissiaTrace.track(effective?.url)?.event("PLAYER_SELECT", "reason=$reason nativeReload=$reload")
            if (reload == true || reason != "trackChange" && reason != "verify")
                traceSubtitleReload("NATIVE_RESULT", effective, "reason=$reason reload=$reload")
            if (reload != true || effective == null) return reload
            if (controller == null) {
                traceSubtitleReload("FALLBACK", effective, "reason=no_controller")
                return true
            }
            return try {
                (!controller.selectLateExternal(player, effective, prepared)).also {
                    traceSubtitleReload("LATE_RESULT", effective, "reason=$reason reload=$it")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                traceSubtitleReload("FALLBACK", effective, "reason=selection_exception type=${e.javaClass.simpleName}")
                android.util.Log.w("ElevateSubtitleOverlay", "Using native subtitle reload", e)
                true
            }
        }
    }
    override fun onActivityStarted(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::bind)
    }
    override fun onActivityResumed(activity: Activity) {
        ElevateSubtitleCacheHook.install()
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
