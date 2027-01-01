package com.hsp1020.elevate

import android.app.Activity
import android.os.Build
import android.util.Log
import androidx.cardview.widget.CardView
import androidx.appcompat.widget.AppCompatSpinner
import androidx.appcompat.content.res.AppCompatResources
import android.widget.Spinner
import android.widget.ImageView
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.util.TypedValue
import android.text.TextUtils
import android.graphics.drawable.ColorDrawable
import android.graphics.Color
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.view.LayoutInflater
import com.google.android.material.button.MaterialButton
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup
import com.lagradost.cloudstream3.ui.player.FullScreenPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ACTION_CLICK_DEFAULT
import com.lagradost.cloudstream3.ui.result.EpisodeAdapter
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MenuItem
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import com.google.android.material.navigation.NavigationBarView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate

@CloudstreamPlugin
class ElevatePlugin : Plugin() {
    private var hook: NativeDetailSearchHook? = null
    private var donationPopupBlocker: DonationPopupBlocker? = null
    private var pipSubtitles: PipSubtitleLifecycle? = null
    private var pipLibrary: PipLibraryNavigation? = null
    private var externalDownloaderLifecycle: ExternalDownloaderLifecycle? = null
    private var externalQueueBridge: ExternalQueueBridge? = null
    private var watchProgressReporter: ElevateWatchProgressReporter? = null
    private var playbackPositionHook: ElevatePlaybackPositionHook? = null
    private var playbackConnectionTimeout: ElevatePlaybackConnectionTimeout? = null
    private var watchHistoryHook: ElevateWatchHistoryHook? = null
    private var enhancedRatings: ElevateEnhancedRatings? = null
    private var sourcePickerPresentation: SourcePickerPresentationHook? = null
    private var episodeProgress: EpisodeProgressHook? = null
    private var nativeRecyclerGuard: NativeRecyclerListenerGuard? = null
    private var searchProviderOrder: SearchProviderOrderHook? = null
    private var searchSuggestions: ElevateSearchSuggestionsHook? = null
    private var audioSelector: ElevateAudioTrackSelector? = null
    private var skipController: ElevateSkipController? = null
    private var downloadMetadataCapture: ElevateDownloadMetadataCapture? = null
    private var embeddedSubtitles: EmbeddedSubtitleController? = null
    private var subtitleLanguageNormalizer: SubtitleLanguageNormalizer? = null
    private var subtitleSyncListRecovery: SubtitleSyncCueRepair? = null
    private var assDrawingFix: AssDrawingFix? = null
    private var artworkHook: ElevateArtworkHook? = null
    private var libraryPosters: LibraryPosterHook? = null
    private var recommendationPosters: RecommendationPosterHook? = null
    private var actorHook: ElevateActorHook? = null
    private var metadataSwap: ElevateMetadataSwap? = null
    private var plotTranslation: ElevatePlotTranslationHook? = null
    private var actorTranslation: ElevateTranslation? = null
    private var thumbnailRatios: OriginalThumbnailRatioHook? = null
    private var composeHome: ElevateComposeHome? = null
    private var composeHomeFeatures: List<Any?>? = null
    private var httpResponseGuard: ElevateHttpResponseGuard? = null
    private var nativeEpisodeOverlay: NativeEpisodeOverlayHook? = null
    private var compactPlayerControls: CompactPlayerControls? = null
    private var upscaling: UpscalingController? = null
    private var nativePanelEnabled = false
    private var nativeEpisodeListEnabled = false
    private var subtitleHook: ElevateSubtitleHook? = null
    private var downloadedPlayerStability: DownloadedPlayerStabilityHook? = null
    private var activeSettingsDialog: ElevateSettingsFragment? = null
    private var featurePrefs: SharedPreferences? = null
    private var featureListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var app: Application? = null
    private val main = Handler(Looper.getMainLooper())
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    override fun load(context: Context) {
        val application = context.applicationContext as? Application ?: return
        val token = generation.incrementAndGet()
        openSettings = { ctx ->
            val host = ctx as? FragmentActivity
            main.post {
                if (generation.get() != token || host == null || host.isFinishing || host.isDestroyed) return@post
                if (activeSettingsDialog != null) return@post
                fun accountChanged(accountEngine: TranslationEngine) {
                    if (generation.get() == token && app === application) {
                        try { refreshTranslationCredentials(application, accountEngine) }
                        catch (failure: Exception) { Log.e("Elevate", "Translation authentication update failed", failure) }
                    }
                }
                val settings = ElevateSettingsFragment(host,
                    onGptAccountChanged = { accountChanged(TranslationEngine.GptAccount) },
                    onAntigravityAccountChanged = { accountChanged(TranslationEngine.GeminiAccount) })
                activeSettingsDialog = settings
                try {
                    settings.show { if (activeSettingsDialog === settings) activeSettingsDialog = null }
                } catch (failure: Exception) {
                    settings.dismiss()
                    if (activeSettingsDialog === settings) activeSettingsDialog = null
                    Log.e("Elevate", "Unable to open settings", failure)
                }
            }
        }
        main.post {
            if (generation.get() != token) return@post
            stopAll()
            app = application
            runCatching {
                playbackConnectionTimeout = ElevatePlaybackConnectionTimeout(application)
                playbackConnectionTimeout?.start()
            }
            clearRetiredUpscalingCache(application)
            try {
                val preferences = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
                featurePrefs = preferences
                featureListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    val credentialEngine = when (key) {
                        ElevateFeaturePrefs.GEMINI_API_KEY -> TranslationEngine.Gemini
                        ElevateFeaturePrefs.GPT_API_KEY -> TranslationEngine.GptApi
                        else -> null
                    }
                    if (ElevateFeature.entries.any { it.preferenceKey == key } ||
                        ElevateFeaturePrefs.isSubtitleKey(key) ||
                        key == ElevateFeaturePrefs.METADATA_SWAP_PROVIDER ||
                        key == ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL ||
                        key == ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE ||
                        key == ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE ||
                        credentialEngine != null) {
                        main.post {
                            if (generation.get() == token) {
                                try {
                                    val actorChanged = key == ElevateFeature.ACTOR_INFORMATION.name
                                    if (actorChanged) metadataSwap?.refresh()
                                    if (credentialEngine != null) {
                                        refreshTranslationCredentials(application, credentialEngine)
                                    } else if (key == ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE) {
                                        plotTranslation?.stop()
                                        plotTranslation = null
                                        app?.let(::syncPlotTranslation)
                                    } else if (key == ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE) {
                                        app?.let { syncActorTranslation(it, restart = true) }
                                    } else {
                                        if (key == ElevateFeature.EMBEDDED_SUBTITLES.name ||
                                            ElevateFeaturePrefs.isSubtitleKey(key)) {
                                            subtitleHook?.stop()
                                            subtitleHook = null
                                        }
                                        syncFeatures()
                                        if (key == ElevateFeature.ARTWORK_TRAILERS.name) metadataSwap?.refreshTrailerPresentation()
                                    }
                                    syncComposeHome(application)
                                    if (key == ElevateFeaturePrefs.METADATA_SWAP_PROVIDER ||
                                        key == ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL) {
                                        metadataSwap?.refresh()
                                        nativeEpisodeOverlay?.refreshEpisodes()
                                        plotTranslation?.refreshPlayers()
                                    }
                                } catch (failure: Exception) {
                                    android.util.Log.e("Elevate", "Feature update failed", failure)
                                }
                            }
                        }
                    }
                }.also(preferences::registerOnSharedPreferenceChangeListener)
                syncFeatures()
            } catch (failure: Exception) {
                stopAll()
                android.util.Log.e("Elevate", "Feature initialization failed", failure)
            }
        }
    }

    private fun enabled(feature: ElevateFeature): Boolean =
        featurePrefs?.getBoolean(feature.preferenceKey, ElevateFeaturePrefs.defaultEnabled(feature))
            ?: ElevateFeaturePrefs.defaultEnabled(feature)

    private fun playerPresentation(response: LoadResponse) = metadataSwap?.playerPresentation(response)

    private fun refreshTranslationCredentials(application: Application, engine: TranslationEngine) {
        if (enabled(ElevateFeature.PLOT_TRANSLATION) && TranslationEngine.fromPreference(
                featurePrefs?.getString(ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE, null)) == engine) {
            plotTranslation?.stop()
            plotTranslation = null
            syncPlotTranslation(application)
        }
        if (enabled(ElevateFeature.ACTOR_INFORMATION) && TranslationEngine.fromPreference(
                featurePrefs?.getString(ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE, null), actor = true) == engine)
            syncActorTranslation(application, restart = true)
        if (ElevateSubtitleTranslation.translationEnabled(application) &&
            ElevateSubtitleTranslation.engine(application) == engine) {
            subtitleHook?.stop()
            subtitleHook = null
            syncSubtitleHook(application)
        }
    }

    private fun syncPlotTranslation(application: Application) {
        val translate = enabled(ElevateFeature.PLOT_TRANSLATION)
        val engine = if (translate) TranslationEngine.fromPreference(
            featurePrefs?.getString(ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE, null))
        else TranslationEngine.None
        if (translate || enabled(ElevateFeature.METADATA_SWAP)) {
            if (plotTranslation?.engine != engine) {
                plotTranslation?.stop()
                plotTranslation = ElevatePlotTranslationHook(application, engine,
                    ::playerPresentation) { fragment, episodes ->
                    metadataSwap?.plotReady(fragment, episodes) ?: true
                }.also { it.start() }
            } else plotTranslation?.refreshPlayers()
        } else {
            plotTranslation?.stop()
            plotTranslation = null
        }
    }

    private fun syncActorTranslation(application: Application, restart: Boolean = false) {
        val engine = TranslationEngine.fromPreference(
            featurePrefs?.getString(ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE, null), actor = true)
        val active = enabled(ElevateFeature.ACTOR_INFORMATION) && engine != TranslationEngine.None
        if (active && (actorTranslation == null || restart)) {
            val previous = actorTranslation
            actorTranslation = ElevateTranslation(application, engine)
            ElevateActorInformation.setDescriptionTranslator(actorTranslation)
            previous?.stop()
        } else if (!active) stopActorTranslation()
    }

    private fun stopActorTranslation() {
        ElevateActorInformation.setDescriptionTranslator(null)
        actorTranslation?.stop()
        actorTranslation = null
    }

    private fun manualSubtitle(player: GeneratorPlayer, instance: Int, subtitle: SubtitleData?) {
        SubtitleLanguageNormalizer.markManualSubtitle(player, instance, subtitle)
        embeddedSubtitles?.onPanelSubtitleSelected(player)
    }

    private fun syncSubtitleHook(application: Application) {
        val manageEmbedded = enabled(ElevateFeature.EMBEDDED_SUBTITLES)
        if (!manageEmbedded && subtitleHook != null) ElevateSubtitleCacheHook.pruneEmbedded(application, include = false)
        if (!enabled(ElevateFeature.ONLINE_SUBTITLES_ENHANCED) && subtitleHook != null)
            ElevateSubtitleCacheHook.pruneOnline(application,false)
        if (!enabled(ElevateFeature.ANISSIA_SUBTITLES) && subtitleHook != null)
            ElevateSubtitleCacheHook.pruneAnissia(application, include = false)
        // All active subtitle-selection features use one late-selection path.
        // Alignment/retry alone do not change stock selection policy.
        val panel = enabled(ElevateFeature.PLAYER_PANEL)
        if (!panel && subtitleHook != null) ElevateSubtitleCacheHook.pruneLocalPack(application, include = false)
        if (panel || manageEmbedded || enabled(ElevateFeature.REMEMBER_PLAYBACK_SOURCE) || enabled(ElevateFeature.SUBTITLE_SYNC_ENHANCED) ||
            enabled(ElevateFeature.SUBTITLE_RETRY) || enabled(ElevateFeature.ANISSIA_SUBTITLES) ||
            enabled(ElevateFeature.ONLINE_SUBTITLES_ENHANCED) ||
            ElevateSubtitleTranslation.translationEnabled(application)) {
            val existing = subtitleHook
            val hook = existing ?: ElevateSubtitleHook(application,
                resources ?: application.resources, ::manualSubtitle, ::playerPresentation,
                { response, season -> actorHook?.playerCharacters(response, season) })
            hook.enableNoReload(panel || manageEmbedded || enabled(ElevateFeature.ANISSIA_SUBTITLES) ||
                enabled(ElevateFeature.ONLINE_SUBTITLES_ENHANCED) || ElevateSubtitleTranslation.translationEnabled(application))
            if (existing == null) {
                subtitleHook = hook
                hook.start()
            }
            hook.enableAlignment(enabled(ElevateFeature.SUBTITLE_SYNC_ENHANCED))
            hook.enableRefererRetry(enabled(ElevateFeature.SUBTITLE_RETRY))
        } else {
            subtitleHook?.stop()
            subtitleHook = null
        }
    }

    private fun syncFeatures() {
        val application = app ?: run {
            return
        }
        if (enabled(ElevateFeature.BLOCK_DONATION_POPUPS)) {
            if (donationPopupBlocker == null) {
                donationPopupBlocker = DonationPopupBlocker(application).also { it.start() }
            }
        } else {
            donationPopupBlocker?.stop()
            donationPopupBlocker = null
        }
        val historySyncEnabled = enabled(ElevateFeature.WATCH_HISTORY_SYNC)
        if (historySyncEnabled) {
            if (watchHistoryHook == null) {
                watchHistoryHook = ElevateWatchHistoryHook(application).also { it.start() }
            }
        } else {
            watchHistoryHook?.stop()
            watchHistoryHook = null
        }
        val autoMarkEnabled = enabled(ElevateFeature.AUTO_MARK_WATCHED)
        val openingSkipEnabled = enabled(ElevateFeature.OPENING_SKIP_BUTTON)
        val progressSyncEnabled = enabled(ElevateFeature.WATCH_PROGRESS_SYNC)
        val rememberPlayback = enabled(ElevateFeature.REMEMBER_PLAYBACK_SOURCE)
        if (autoMarkEnabled || openingSkipEnabled || progressSyncEnabled || rememberPlayback) {
            val positionHook = playbackPositionHook ?: ElevatePlaybackPositionHook(application).also { playbackPositionHook = it }
            positionHook.configure(autoMarkEnabled, openingSkipEnabled, progressSyncEnabled, rememberPlayback)
            positionHook.start()
        } else {
            playbackPositionHook?.stop()
            playbackPositionHook = null
        }
        if (historySyncEnabled || progressSyncEnabled) {
            if (watchProgressReporter == null) {
                watchProgressReporter = ElevateWatchProgressReporter(application).also {
                    it.configure(historySyncEnabled, progressSyncEnabled)
                    it.start()
                }
            } else watchProgressReporter?.configure(historySyncEnabled, progressSyncEnabled)
        } else {
            watchProgressReporter?.stop()
            watchProgressReporter = null
        }
        if (enabled(ElevateFeature.ENHANCED_RATINGS)) {
            if (enhancedRatings == null) {
                enhancedRatings = ElevateEnhancedRatings(application, resources).also { it.start() }
            }
        } else {
            enhancedRatings?.stop()
            enhancedRatings = null
        }
        if (enabled(ElevateFeature.AUDIO_TRACKS) || enabled(ElevateFeature.SKIP) ||
            (enabled(ElevateFeature.ANISSIA_SUBTITLES) || enabled(ElevateFeature.ONLINE_SUBTITLES_ENHANCED)) || progressSyncEnabled || autoMarkEnabled) {
            if (downloadMetadataCapture == null) {
                downloadMetadataCapture = ElevateDownloadMetadataCapture(application)
                    .also { it.start() }
            }
        } else {
            downloadMetadataCapture?.stop()
            downloadMetadataCapture = null
        }
        if (enabled(ElevateFeature.EXTERNAL_DOWNLOADS)) {
            if (externalDownloaderLifecycle == null) {
                externalDownloaderLifecycle = ExternalDownloaderLifecycle(application).also { it.start() }
            }
            if (externalQueueBridge == null) {
                externalQueueBridge = ExternalQueueBridge(application).also { it.start() }
            }
        } else {
            externalQueueBridge?.stop()
            externalQueueBridge = null
            externalDownloaderLifecycle?.stop()
            externalDownloaderLifecycle = null
        }
        if (enabled(ElevateFeature.SOURCE_ORDERING) || enabled(ElevateFeature.SUBTITLE_LANGUAGE_NAMES) ||
            enabled(ElevateFeature.PLAYER_PANEL) || enabled(ElevateFeature.EXTERNAL_DOWNLOADS) ||
            enabled(ElevateFeature.EMBEDDED_SUBTITLES) || ElevateSubtitleTranslation.translationEnabled(application) ||
            enabled(ElevateFeature.ANISSIA_SUBTITLES) || enabled(ElevateFeature.ONLINE_SUBTITLES_ENHANCED)) {
            if (sourcePickerPresentation == null)
                sourcePickerPresentation = SourcePickerPresentationHook(application, ::playerPresentation).also { it.start() }
        } else {
            sourcePickerPresentation?.stop()
            sourcePickerPresentation = null
        }
        if (enabled(ElevateFeature.DOWNLOADED_PLAYER_STABILITY)) {
            if (downloadedPlayerStability == null)
                downloadedPlayerStability = DownloadedPlayerStabilityHook(application).also { it.start() }
        } else {
            downloadedPlayerStability?.stop()
            downloadedPlayerStability = null
        }
        if (enabled(ElevateFeature.PIP_LIBRARY_BROWSE)) {
            if (pipLibrary == null) pipLibrary = PipLibraryNavigation(application)
            pipLibrary?.start()
        } else {
            pipLibrary?.stop()
        }
        if (enabled(ElevateFeature.HTTP_RESPONSE_CLEANUP)) {
            if (httpResponseGuard == null) {
                httpResponseGuard = ElevateHttpResponseGuard(application).also { it.start() }
            }
        } else {
            httpResponseGuard?.stop()
            httpResponseGuard = null
        }
        if (enabled(ElevateFeature.NATIVE_LISTENER_CLEANUP)) {
            if (nativeRecyclerGuard == null) {
                nativeRecyclerGuard = NativeRecyclerListenerGuard(application).also { it.start() }
            }
        } else {
            nativeRecyclerGuard?.stop()
            nativeRecyclerGuard = null
        }
        val drawingWasEnabled = AssDrawingFix.enabled
        val drawing = enabled(ElevateFeature.ASS_DRAWING_FIX)
        val sami = enabled(ElevateFeature.SMI_SUBTITLES)
        val layout = enabled(ElevateFeature.SRT_LAYOUT_FIX)
        if (drawing || sami || layout) {
            val filters = assDrawingFix ?: AssDrawingFix(application).also { assDrawingFix = it }
            filters.configure(drawing, sami, layout)
        } else {
            assDrawingFix?.stop()
            assDrawingFix = null
        }
        if (drawingWasEnabled != AssDrawingFix.enabled) subtitleHook?.drawingFixChanged()
        if (enabled(ElevateFeature.SUBTITLE_SYNC_ENHANCED)) {
            if (subtitleSyncListRecovery == null) {
                subtitleSyncListRecovery = SubtitleSyncCueRepair(application).also { it.start() }
            }
        } else {
            subtitleSyncListRecovery?.stop()
            subtitleSyncListRecovery = null
        }
        if (enabled(ElevateFeature.METADATA_SWAP)) {
            if (metadataSwap == null) {
                metadataSwap = ElevateMetadataSwap(application, onPlayerTitlesChanged = {
                    subtitleLanguageNormalizer?.onAnissiaTitlesChanged()
                }) { fragment ->
                    nativeEpisodeOverlay?.refreshEpisodes()
                    plotTranslation?.refresh(fragment)
                }.also { it.start() }
            }
        } else if (metadataSwap != null) {
            metadataSwap?.stop()
            metadataSwap = null
            nativeEpisodeOverlay?.refreshEpisodes()
        }
        ElevateAnimeTrace.emit("HOOKS", "FEATURE_STATE") {
            "swap=${metadataSwap != null} ratings=${enhancedRatings != null} history=${watchHistoryHook != null} " +
                "progress=$progressSyncEnabled skip=${enabled(ElevateFeature.SKIP)} autoMark=$autoMarkEnabled"
        }
        syncPlotTranslation(application)
        syncActorTranslation(application)
        if (enabled(ElevateFeature.ACTOR_INFORMATION)) {
            if (actorHook == null) actorHook = ElevateActorHook(application, resources)
                .also { it.start() }
        } else {
            actorHook?.stop()
            actorHook = null
        }
        if (enabled(ElevateFeature.DETAIL_SEARCH)) {
            if (hook == null) hook = NativeDetailSearchHook(application).also { it.start() }
        } else {
            hook?.stop()
            hook = null
        }
        if (enabled(ElevateFeature.PROVIDER_ORDER)) {
            if (searchProviderOrder == null) {
                searchProviderOrder = SearchProviderOrderHook(application).also { it.start() }
            }
        } else {
            searchProviderOrder?.stop()
            searchProviderOrder = null
        }
        if (enabled(ElevateFeature.LOCALIZED_SEARCH_SUGGESTIONS)) {
            if (searchSuggestions == null) {
                searchSuggestions = ElevateSearchSuggestionsHook(application).also { it.start() }
            }
        } else {
            searchSuggestions?.stop()
            searchSuggestions = null
        }
        val detailArtworkEnabled = enabled(ElevateFeature.ARTWORK_TRAILERS)
        if (detailArtworkEnabled) {
            if (artworkHook == null) artworkHook = ElevateArtworkHook(application).also { it.start() }
            artworkHook?.setFeatures(detailArtworkEnabled)
        } else {
            artworkHook?.stop()
            artworkHook = null
        }
        if (enabled(ElevateFeature.LIBRARY_POSTERS)) {
            if (libraryPosters == null) libraryPosters = LibraryPosterHook(application).also { it.start() }
            if (recommendationPosters == null)
                recommendationPosters = RecommendationPosterHook(application).also { it.start() }
        } else {
            recommendationPosters?.stop()
            recommendationPosters = null
            libraryPosters?.stop()
            libraryPosters = null
        }
        if (enabled(ElevateFeature.ORIGINAL_THUMBNAIL_RATIOS)) {
            if (thumbnailRatios == null) {
                thumbnailRatios = OriginalThumbnailRatioHook(application).also { it.start() }
            }
        } else {
            thumbnailRatios?.stop()
            thumbnailRatios = null
        }
        syncComposeHome(application)
        val showEpisodeProgress = enabled(ElevateFeature.EPISODE_PROGRESS)
        val blurUnwatchedEpisodes = enabled(ElevateFeature.EPISODE_SPOILERS)
        if (showEpisodeProgress || blurUnwatchedEpisodes) {
            if (episodeProgress == null) {
                episodeProgress = EpisodeProgressHook(application, showEpisodeProgress, blurUnwatchedEpisodes)
                    .also { it.start() }
            } else {
                episodeProgress?.setFeatures(showEpisodeProgress, blurUnwatchedEpisodes)
            }
        } else {
            episodeProgress?.stop()
            episodeProgress = null
        }
        if (enabled(ElevateFeature.COMPACT_PLAYER_CONTROLS)) {
            if (compactPlayerControls == null) {
                compactPlayerControls = CompactPlayerControls(application).also { it.start() }
            }
        } else {
            compactPlayerControls?.stop()
            compactPlayerControls = null
        }
        if (enabled(ElevateFeature.UPSCALING)) {
            if (upscaling == null) resources?.let { upscaling = UpscalingController(application, it).also { hook -> hook.start() } }
        } else {
            upscaling?.stop()
            upscaling = null
        }
        val panelEnabled = enabled(ElevateFeature.PLAYER_PANEL)
        val episodeListEnabled = enabled(ElevateFeature.EPISODE_OVERLAY)
        val summaryEnabled = enabled(ElevateFeature.AI_SUMMARY)
        if (nativeEpisodeOverlay != null && (nativePanelEnabled != panelEnabled ||
                (nativeEpisodeListEnabled || nativePanelEnabled) != (episodeListEnabled || panelEnabled))) {
            nativeEpisodeOverlay?.stop()
            nativeEpisodeOverlay = null
        }
        nativePanelEnabled = panelEnabled
        nativeEpisodeListEnabled = episodeListEnabled
        if (episodeListEnabled || panelEnabled || summaryEnabled) {
            if (nativeEpisodeOverlay == null) {
                nativeEpisodeOverlay = NativeEpisodeOverlayHook(application, panelEnabled,
                    ::manualSubtitle, ::playerPresentation, episodeListEnabled, summaryEnabled, resources)
                    .also { it.start() }
            } else nativeEpisodeOverlay?.setSummaryEnabled(summaryEnabled)
        } else {
            nativeEpisodeOverlay?.stop()
            nativeEpisodeOverlay = null
        }
        syncSubtitleHook(application)
        if (enabled(ElevateFeature.AUDIO_TRACKS)) {
            if (audioSelector == null) {
                audioSelector = ElevateAudioTrackSelector(application, ::playerPresentation).also { it.start() }
            }
        } else {
            audioSelector?.stop()
            audioSelector = null
        }
        if (enabled(ElevateFeature.SKIP)) {
            if (skipController == null) {
                skipController = ElevateSkipController(application).also { it.start() }
            }
        } else {
            skipController?.stop()
            skipController = null
        }
        if (enabled(ElevateFeature.REMEMBER_PLAYBACK_SOURCE) || enabled(ElevateFeature.SUBTITLE_LANGUAGE_NAMES) || panelEnabled || sami ||
            subtitleHook?.noReloadEnabled() == true || enabled(ElevateFeature.EXTERNAL_DOWNLOADS) || enabled(ElevateFeature.ANISSIA_SUBTITLES) ||
            enabled(ElevateFeature.ONLINE_SUBTITLES_ENHANCED)) {
            if (subtitleLanguageNormalizer == null) {
                subtitleLanguageNormalizer = SubtitleLanguageNormalizer(application, ::playerPresentation).also { it.start() }
            }
            subtitleLanguageNormalizer?.syncPanel(panelEnabled)
            subtitleLanguageNormalizer?.syncAnissia()
            subtitleLanguageNormalizer?.syncOnlineSubtitles()
        } else {
            subtitleLanguageNormalizer?.stop()
            subtitleLanguageNormalizer = null
        }
        // Native embedded-track selection protects the same post-prepare gate,
        // independent of whether the optional panel is visible.
        if (subtitleHook?.noReloadEnabled() == true) {
            if (embeddedSubtitles == null)
                embeddedSubtitles = EmbeddedSubtitleController(application).also { it.start() }
        } else {
            embeddedSubtitles?.stop()
            embeddedSubtitles = null
        }
        if (enabled(ElevateFeature.PIP_BUTTON) || enabled(ElevateFeature.PIP_SUBTITLES)) {
            if (pipSubtitles == null) {
                pipSubtitles = PipSubtitleLifecycle(
                    application, { enabled(ElevateFeature.PIP_SUBTITLES) },
                    { enabled(ElevateFeature.PIP_BUTTON) }
                ).also { it.start() }
            }
            pipSubtitles?.refresh()
        } else {
            pipSubtitles?.stop()
            pipSubtitles = null
        }
    }

    private fun syncComposeHome(application: Application) {
        val originalRatios = enabled(ElevateFeature.ORIGINAL_THUMBNAIL_RATIOS)
        val liveAutoplay = enabled(ElevateFeature.LIVE_HOME_AUTOPLAY)
        val providerOrder = searchProviderOrder
        val ratings = enhancedRatings
        val metadata = metadataSwap
        val plot = plotTranslation?.takeIf { it.engine != TranslationEngine.None }
        val heroConfig = listOf(metadata, plot, featurePrefs?.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB"),
            featurePrefs?.getString(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, null))
        val selected = listOf(originalRatios, liveAutoplay, providerOrder, ratings) + heroConfig
        if (composeHomeFeatures == selected) return
        composeHomeFeatures = selected
        if (!originalRatios && !liveAutoplay && providerOrder == null && ratings == null && metadata == null && plot == null) {
            runCatching { composeHome?.close() }
            composeHome = null
            return
        }
        // Keep the existing participant while an independent feature is still enabled.
        runCatching {
            val existing = composeHome
            if (existing != null) existing.update(originalRatios, liveAutoplay, providerOrder, ratings, metadata, plot, heroConfig)
            else {
                // Validate the installed host before registering the Compose adapter.
                Class.forName("com.lagradost.cloudstream3.ui.home.HomeFragment2", false,
                    application.classLoader)
                composeHome = ElevateComposeHome(application, originalRatios, liveAutoplay, providerOrder, ratings, metadata, plot, heroConfig)
            }
        }.onFailure { Log.d("Elevate", "Compose home unavailable", it) }
    }

    private fun stopAll() {
        runCatching { playbackConnectionTimeout?.stop() }
        playbackConnectionTimeout = null
        upscaling?.stop()
        upscaling = null
        activeSettingsDialog?.dismiss()
        activeSettingsDialog = null
        donationPopupBlocker?.stop()
        donationPopupBlocker = null
        downloadedPlayerStability?.stop()
        downloadedPlayerStability = null
        featureListener?.let { featurePrefs?.unregisterOnSharedPreferenceChangeListener(it) }
        featureListener = null
        featurePrefs = null
        hook?.stop()
        hook = null
        pipLibrary?.stop()
        pipLibrary = null
        sourcePickerPresentation?.stop()
        sourcePickerPresentation = null
        externalQueueBridge?.stop()
        externalQueueBridge = null
        watchHistoryHook?.stop()
        watchHistoryHook = null
        watchProgressReporter?.stop()
        watchProgressReporter = null
        playbackPositionHook?.stop()
        playbackPositionHook = null
        enhancedRatings?.stop()
        enhancedRatings = null
        externalDownloaderLifecycle?.stop()
        externalDownloaderLifecycle = null
        pipSubtitles?.stop()
        pipSubtitles = null
        episodeProgress?.stop()
        episodeProgress = null
        nativeRecyclerGuard?.stop()
        nativeRecyclerGuard = null
        searchProviderOrder?.stop()
        searchProviderOrder = null
        searchSuggestions?.stop()
        searchSuggestions = null
        audioSelector?.stop()
        audioSelector = null
        skipController?.stop()
        skipController = null
        downloadMetadataCapture?.stop()
        downloadMetadataCapture = null
        embeddedSubtitles?.stop()
        embeddedSubtitles = null
        subtitleLanguageNormalizer?.stop()
        subtitleLanguageNormalizer = null
        subtitleSyncListRecovery?.stop()
        subtitleSyncListRecovery = null
        assDrawingFix?.stop()
        assDrawingFix = null
        artworkHook?.stop()
        artworkHook = null
        recommendationPosters?.stop()
        recommendationPosters = null
        actorHook?.stop()
        actorHook = null
        stopActorTranslation()
        plotTranslation?.stop()
        plotTranslation = null
        metadataSwap?.stop()
        metadataSwap = null
        libraryPosters?.stop()
        libraryPosters = null
        thumbnailRatios?.stop()
        thumbnailRatios = null
        runCatching { composeHome?.close() }
        composeHome = null
        composeHomeFeatures = null
        httpResponseGuard?.stop()
        httpResponseGuard = null
        nativeEpisodeOverlay?.stop()
        nativeEpisodeOverlay = null
        compactPlayerControls?.stop()
        compactPlayerControls = null
        if (subtitleHook != null) subtitleHook?.stop()
        else ElevateSubtitleDownloads.stop() // external-only requests have no subtitle hook
        subtitleHook = null
        nativePanelEnabled = false
        nativeEpisodeListEnabled = false
        ElevateJavaAllocationProfile.shutdown()
        app = null
    }

    override fun beforeUnload() {
        val token = generation.incrementAndGet()
        openSettings = null
        main.post {
            if (generation.get() == token) stopAll()
        }
        super.beforeUnload()
    }
}

private class NativeDetailSearchHook(private val app: Application) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private var host: FragmentActivity? = null
    private val details = mutableMapOf<Fragment, DetailBinding>()
    private var lastSearchQuery: String? = null
    private var searchSession = false
    private var freshSearchPending = false
    private var homeMenuOwner: Fragment? = null
    private var homeMenuItems = emptyList<MenuItem>()
    private var detailRevealEnd: (() -> Unit)? = null

    fun start() {
        app.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? MainActivity)?.let(::use)
    }

    fun stop() {
        app.unregisterActivityLifecycleCallbacks(this)
        detach()
    }

    private fun detach() {
        detailRevealEnd?.invoke()
        detailRevealEnd = null
        releaseHomeMenu()
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallback)
        details.values.toList().forEach { it.detach() }
        details.clear()
        host = null
        lastSearchQuery = null
        searchSession = false
        freshSearchPending = false
    }

    private fun use(activity: FragmentActivity) {
        if (host === activity) return
        detach()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallback, true)
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { fragment ->
                fragment.view?.let { view ->
                    if (fragment.javaClass.name == SEARCH_CLASS) attachSearch(fragment, view)
                    else attachDetail(fragment, view)
                }
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun openSearch(fragment: Fragment, root: View, query: String) {
        if (query.isBlank()) return
        val activity = fragment.activity ?: return
        val id = root.resources.getIdentifier("navigation_search", "id", root.context.packageName)
        if (id == 0) return
        val enter = root.resources.getIdentifier("enter_anim", "anim", root.context.packageName)
        val exit = root.resources.getIdentifier("exit_anim", "anim", root.context.packageName)
        searchSession = true
        freshSearchPending = true
        lastSearchQuery = query
        activity.navigate(id, Bundle().apply {
            putString("search_query", query)
            putBoolean(MARKER, true)
        }, NavOptions.Builder()
            .setEnterAnim(enter).setExitAnim(exit)
            .setPopEnterAnim(enter).setPopExitAnim(exit)
            .build())
    }

    private inner class DetailBinding(
        private val fragment: Fragment,
        private val root: View,
        private val button: View
    ) {
        private val titleView: TextView? =
            root.resources.getIdentifier("result_title", "id", root.context.packageName)
                .takeIf { it != 0 }?.let { root.findViewById<TextView>(it) }
        private val click = View.OnClickListener {
            val shown = titleView?.text?.toString()?.trim().orEmpty()
            val argument = fragment.arguments?.getString("name")?.trim().orEmpty()
            val title = shown.ifEmpty { argument }

            openSearch(fragment, root, title)
        }
        private val tree = root.viewTreeObserver
        private val preDraw = ViewTreeObserver.OnPreDrawListener {
            if (fragment.isAdded && fragment.view === root && button.isShown) {
                button.setOnClickListener(click)
            }
            true
        }

        fun attach() {
            button.setOnClickListener(click)
            if (tree.isAlive) tree.addOnPreDrawListener(preDraw)
        }

        fun detach() {
            if (tree.isAlive) tree.removeOnPreDrawListener(preDraw)
            if (fragment.view === root && root.isAttachedToWindow) {
                button.setOnClickListener {
                    fragment.activity?.let { activity ->
                        val title = titleView?.text?.toString()?.trim().orEmpty()
                            .ifEmpty { fragment.arguments?.getString("name").orEmpty() }
                        QuickSearchFragment.pushSearch(activity, title)
                    }
                }
            }
        }
    }

    private fun attachDetail(fragment: Fragment, root: View) {
        if (fragment.javaClass.name !in DETAIL_CLASSES || details.containsKey(fragment)) return
        val button = listOf("result_search_Button", "result_search").firstNotNullOfOrNull { name ->
            val id = root.resources.getIdentifier(name, "id", root.context.packageName)
            if (id == 0) null else root.findViewById<View>(id)
        } ?: return
        details[fragment] = DetailBinding(fragment, root, button).also { it.attach() }
    }

    private fun releaseHomeMenu(owner: Fragment? = null) {
        if (owner != null && homeMenuOwner !== owner) return
        homeMenuItems.forEach { it.setOnMenuItemClickListener(null) }
        homeMenuItems = emptyList()
        homeMenuOwner = null
    }

    private fun attachSearch(fragment: Fragment, root: View) {
        val marked = fragment.arguments?.getBoolean(MARKER) == true
        if (!marked && !searchSession) return
        searchSession = true
        val fresh = marked && freshSearchPending
        freshSearchPending = false
        val activity = fragment.activity ?: return
        fun id(name: String) = root.resources.getIdentifier(name, "id", root.context.packageName)
        val search = id("main_search").takeIf { it != 0 }?.let { root.findViewById<SearchView>(it) }
        if (!fresh && search?.query.isNullOrEmpty() &&
            fragment.arguments?.getString("search_query").isNullOrBlank() &&
            MainActivity.nextSearchQuery.isNullOrBlank()) {
            lastSearchQuery?.let { search?.setQuery(it, false) }
        }
        if (marked && isLayout(PHONE)) {
            search?.post {
                if (fragment.isAdded && fragment.view === root) {
                    search.clearFocus()
                    hideKeyboard(search)
                }
            }
        }
        val homeId = id("navigation_home")
        val searchId = id("navigation_search")
        val hostId = id("nav_host_fragment")
        if (homeId == 0 || searchId == 0 || hostId == 0) return
        val navHost = activity.supportFragmentManager.findFragmentById(hostId) as? NavHostFragment ?: return
        releaseHomeMenu()
        homeMenuOwner = fragment
        homeMenuItems = listOf("nav_view", "nav_rail_view").mapNotNull { name ->
            val barId = id(name)
            val bar = if (barId == 0) null else activity.findViewById<NavigationBarView>(barId)
            bar?.menu?.findItem(homeId)?.apply {
                setOnMenuItemClickListener {
                    if (!fragment.isAdded || fragment.view !== root ||
                        navHost.navController.currentDestination?.id != searchId) {
                        false
                    } else {
                        runCatching {
                            val nav = navHost.navController
                            if (!nav.popBackStack(homeId, false, false)) {
                                nav.navigate(homeId, null, NavOptions.Builder()
                                    .setLaunchSingleTop(true)
                                    .setRestoreState(false)
                                    .build())
                            }
                            true
                        }.getOrDefault(false)
                    }
                }
            }
        }
    }

    private fun holdDetailReveal(search: Fragment) {
        if (search.arguments?.getBoolean(MARKER) != true) return
        val activity = search.activity ?: return
        fun find(name: String): View? {
            val id = activity.resources.getIdentifier(name, "id", activity.packageName)
            return if (id == 0) null else activity.findViewById(id)
        }
        if (listOf("nav_view", "nav_rail_view").any { find(it)?.visibility == View.VISIBLE }) return
        val nav = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
            as? NavHostFragment ?: return
        if (nav.navController.currentDestination?.id !in setOf(
                R.id.navigation_results_phone, R.id.navigation_results_tv
            )) return
        val content = find("nav_host_fragment") ?: return
        val bounds = content.parent as? android.view.ViewGroup ?: return
        val observer = content.viewTreeObserver
        if (!observer.isAlive) return
        detailRevealEnd?.invoke()
        val started = SystemClock.uptimeMillis()
        var stable = 0
        lateinit var listener: ViewTreeObserver.OnPreDrawListener
        lateinit var timeout: Runnable
        lateinit var release: () -> Unit
        release = {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            main.removeCallbacks(timeout)
            if (detailRevealEnd === release) detailRevealEnd = null
        }
        listener = ViewTreeObserver.OnPreDrawListener {
            val elapsed = SystemClock.uptimeMillis() - started
            val full = content.visibility == View.VISIBLE &&
                content.left <= bounds.paddingLeft &&
                content.top <= bounds.paddingTop &&
                content.right >= bounds.width - bounds.paddingRight &&
                content.bottom >= bounds.height - bounds.paddingBottom &&
                !content.isLayoutRequested
            stable = if (full) stable + 1 else 0
            if (stable >= 2 || elapsed >= 600L) {
                release()
                true
            } else {
                content.postInvalidateOnAnimation()
                false
            }
        }
        timeout = Runnable {
            if (detailRevealEnd === release) {
                release()
                content.postInvalidateOnAnimation()
            }
        }
        detailRevealEnd = release
        observer.addOnPreDrawListener(listener)
        main.postDelayed(timeout, 650L)
    }

    private val fragmentCallback = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: Bundle?
        ) {
            if (fragment.javaClass.name == SEARCH_CLASS) attachSearch(fragment, view)
            else attachDetail(fragment, view)
        }

        override fun onFragmentPaused(fm: FragmentManager, fragment: Fragment) {
            if (fragment.javaClass.name != SEARCH_CLASS) return
            if (searchSession) {
                val root = fragment.view
                val id = root?.resources?.getIdentifier("main_search", "id", root.context.packageName) ?: 0
                val query = if (id == 0) null else root?.findViewById<SearchView>(id)?.query?.toString()
                if (query != null) lastSearchQuery = query.takeIf { it.isNotBlank() }
            }
            holdDetailReveal(fragment)
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            releaseHomeMenu(fragment)
            details.remove(fragment)?.detach()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) use(activity)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) detach()
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private companion object {
        const val MARKER = "global_detail_search"
        const val SEARCH_CLASS = "com.lagradost.cloudstream3.ui.search.SearchFragment"
        val DETAIL_CLASSES = setOf(
            "com.lagradost.cloudstream3.ui.result.ResultTrailerPlayer",
            "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone",
            "com.lagradost.cloudstream3.ui.result.ResultFragmentTv"
        )
    }
}


/**
 * Changes only the native episode overlay. The native player, episode loading,
 * overlay animation, and controls remain owned by CloudStream.
 */
internal class NativeEpisodeOverlayHook(
    private val application: Application,
    private val playerPanelEnabled: Boolean = false,
    private val onManualSubtitle: (GeneratorPlayer, Int, SubtitleData?) -> Unit,
    private val presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
    episodeListEnabled: Boolean = true,
    private var summaryEnabled: Boolean = false,
    private val pluginResources: android.content.res.Resources? = null
) :
    Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private var activity: FragmentActivity? = null
    private val screens = LinkedHashMap<GeneratorPlayer, Screen>()
    private val standardOverlay = episodeListEnabled || playerPanelEnabled

    fun setSummaryEnabled(enabled: Boolean) {
        if (summaryEnabled == enabled) return
        summaryEnabled = enabled
        screens.values.forEach { it.refreshSummaryButton() }
    }

    fun refreshEpisodes() = screens.values.forEach { it.refreshEpisodes() }

    private val previousPlayStatusField by lazy {
        runCatching {
            FullScreenPlayer::class.java.getDeclaredField("previousPlayStatus")
                .apply { isAccessible = true }
        }.getOrNull()
    }
    private val overlayShownField by lazy {
        runCatching {
            FullScreenPlayer::class.java.getDeclaredField("isShowingEpisodeOverlay")
                .apply { isAccessible = true }
        }.getOrNull()
    }
    private val overlayAnimator by lazy {
        runCatching {
            FullScreenPlayer::class.java.getDeclaredMethod(
                "animateEpisodesOverlay", Boolean::class.javaPrimitiveType!!
            ).apply { isAccessible = true }
        }.getOrNull()
    }
    private val summaryIconId by lazy {
        pluginResources?.getIdentifier("ic_elevate_ai_summary", "drawable", "com.example") ?: 0
    }

    private val lockedField by lazy {
        runCatching {
            FullScreenPlayer::class.java.getDeclaredField("isLocked")
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private data class NativePanelButton(
        val view: View,
        val parent: ViewGroup,
        val next: View?
    )

    private fun Context.dp(size: Int) = (size * resources.displayMetrics.density).toInt()

    private fun Context.themeColor(attribute: Int): Int {
        val array = obtainStyledAttributes(intArrayOf(attribute))
        return try {
            array.getColor(0, Color.WHITE)
        } finally {
            array.recycle()
        }
    }

    private inner class Screen(val fragment: GeneratorPlayer, val root: View) {
        private val overlay = root.findViewById<LinearLayout>(R.id.player_episode_overlay)
        private val title = root.findViewById<TextView>(R.id.player_episode_overlay_title)
        private val titlePosition = title?.let { overlay?.indexOfChild(it) }?.takeIf { it >= 0 } ?: 0
        private val list = root.findViewById<RecyclerView>(R.id.player_episode_list)
        private val oldBackground: Drawable? = overlay?.background
        private val oldNextFocusUpId = list?.nextFocusUpId
        private val episodeButton = root.findViewById<View>(R.id.player_episodes_button)
        private val episodeButtonRoot = root.findViewById<View>(R.id.player_episodes_button_root)
        private val nativeControls = root.findViewById<View>(R.id.player_top_holder)
        private var nativeFocusListener: View.OnFocusChangeListener? = null
        private var guardedFocusListener: View.OnFocusChangeListener? = null
        private var nativeKeyListener: ((Pair<KeyEvent?, Boolean>) -> Boolean)? = null
        private var guardedKeyListener: ((Pair<KeyEvent?, Boolean>) -> Boolean)? = null
        private val touchGuard = View.OnTouchListener { button, event ->
            val opened = event.actionMasked == MotionEvent.ACTION_UP && button.isPressed &&
                event.x >= 0 && event.x < button.width && event.y >= 0 && event.y < button.height &&
                openWithoutPause()
            if (opened) button.isPressed = false
            // Consume UP only after a successful open: native onClick would close it again.
            opened
        }
        private val originalCardColors = LinkedHashMap<CardView, ColorStateList>()
        private var selector: View? = null
        private var selectorSeasons = emptyList<Int>()
        private var tvSeasonButtons = emptyList<Pair<Int, MaterialButton>>()
        private val tree = root.viewTreeObserver
        private var overlayCheckQueued = false
        private var lastNativeAdapter: RecyclerView.Adapter<*>? = null
        private var overlayWasShown = false
        private val overlayCheck = Runnable {
            overlayCheckQueued = false
            if (!fragment.isAdded || fragment.view !== root) return@Runnable
            val showing = overlay?.isShown == true
            summaryPanel?.let { summary ->
                summary.checkPlayback()
                if (!showing) clearSummary()
                return@Runnable
            }
            if (!standardOverlay) return@Runnable
            if (!showing) {
                if (overlayWasShown) playerPanel?.onClosed()
                overlayWasShown = false
                return@Runnable
            }
            if (playerPanel != null && !fragment.isThereEpisodes()) {
                if (!overlayWasShown) {
                    overlayWasShown = true
                    playerPanel.onOpened()
                }
                return@Runnable
            }
            val nativeAdapter = list?.adapter as? EpisodeAdapter ?: return@Runnable
            if (nativeAdapter === filteredAdapter || nativeAdapter === lastNativeAdapter) {
                if (!overlayWasShown && playerPanel != null) {
                    overlayWasShown = true
                    playerPanel.onOpened()
                }
                return@Runnable
            }
            lastNativeAdapter = nativeAdapter
            overlayWasShown = true
            overlayOpening()
        }

        private fun scheduleOverlayCheck() {
            if (overlayCheckQueued) return
            overlayCheckQueued = true
            main.post(overlayCheck)
        }

        private val overlayLayout = ViewTreeObserver.OnGlobalLayoutListener {
            syncPanelArrow()
            if (summaryEnabled && summaryButton == null) refreshSummaryButton()
            syncSummaryButtonLabel()
            if (summaryPanel != null) {
                scheduleOverlayCheck()
                return@OnGlobalLayoutListener
            }
            if (!standardOverlay) return@OnGlobalLayoutListener
            val showing = overlay?.isShown == true
            val currentAdapter = list?.adapter
            val nativeChanged = currentAdapter is EpisodeAdapter &&
                currentAdapter !== filteredAdapter && currentAdapter !== lastNativeAdapter
            if (showing != overlayWasShown || nativeChanged)
                scheduleOverlayCheck()
        }
        private var model: PlayerGeneratorViewModel? = null
        private var fullEpisodes = emptyList<ResultEpisode>()
        private var selectedSeason: Int? = null
        private var filteredAdapter: EpisodeAdapter? = null
        private val speedControls = if (playerPanelEnabled)
            ElevatePlaybackSpeedControl(fragment, root) else null
        private val resizeControls = if (playerPanelEnabled)
            ElevatePlayerResizeControl(fragment, root) { callbackHook.host } else null
        private val playerPanel: ElevatePlayerPanel? =
            if (playerPanelEnabled && overlay != null) ElevatePlayerPanel(
                fragment, root, overlay, title, list, { selector }, { openWithoutPause() },
                { instance, subtitle -> onManualSubtitle(fragment, instance, subtitle) }, presentation
            ) else null
        private val summarySession = ElevateSummarySession()
        private var summaryPanel: ElevateSummaryPanel? = null
        private var summarySideInstance: Int? = null
        private var summaryButton: MaterialButton? = null
        private var summaryPrevious: View? = null
        private var summaryNext: View? = null
        private var previousRight = View.NO_ID
        private var nextLeft = View.NO_ID
        private var summaryOverlayWidth = ViewGroup.LayoutParams.WRAP_CONTENT
        private var summaryOverlayBackground: Drawable? = null
        private val summaryHiddenChildren = LinkedHashMap<View, Int>()

        fun refreshSummaryButton() {
            if (!summaryEnabled) {
                summarySession.clear()
                if (summaryPanel != null) {
                    closeSummary()
                    // A toggle-off must not briefly expose restored native children mid-animation.
                    overlay?.animate()?.cancel()
                    overlay?.isGone = true
                    clearSummary()
                }
                removeSummaryButton()
                return
            }
            if (summaryButton != null || overlay == null || overlayShownField == null ||
                previousPlayStatusField == null || overlayAnimator == null) return
            val scroll = root.findViewById<View>(R.id.player_controls_scroll) ?: return
            if (scroll.visibility == View.GONE) return
            val holder = root.findViewById<LinearLayout>(R.id.player_lock_holder) ?: return
            val sample = holder.findViewById<MaterialButton>(R.id.player_resize_btt)
                ?.takeIf { it.parent === holder && it.layoutParams is LinearLayout.LayoutParams } ?: return
            val resources = pluginResources ?: return
            val iconId = summaryIconId
            if (iconId == 0) return
            val icon = runCatching { resources.getDrawable(iconId, null) }.getOrNull() ?: return
            // PiP inserts before Speed. Insert after it so neither button owns the
            // same directional focus link or restores the other's saved state.
            val previous = holder.findViewById<View>(R.id.player_speed_btt)
                ?.takeIf { it.parent === holder }
            val insertion = previous?.let { holder.indexOfChild(it) + 1 } ?: holder.childCount
            val next = holder.getChildAt(insertion)
                ?.takeIf { it.isFocusable && it.id != View.NO_ID }
            summaryButton = nativeExtraPlayerButton(root.context, sample, elevateRecapLabel(root.context), icon).apply {
                tag = ELEVATE_RECAP_BUTTON_TAG
                setOnClickListener { openSummary() }
                // A currently hidden resize label is already in native icon-only mode.
                nextFocusLeftId = previous?.id ?: View.NO_ID
                nextFocusRightId = next?.id ?: previous?.nextFocusRightId ?: View.NO_ID
            }
            val button = summaryButton ?: return
            summaryPrevious = previous
            summaryNext = next
            previousRight = previous?.nextFocusRightId ?: View.NO_ID
            nextLeft = next?.nextFocusLeftId ?: View.NO_ID
            holder.addView(button, insertion)
            previous?.nextFocusRightId = button.id
            next?.nextFocusLeftId = button.id
        }

        private fun syncSummaryButtonLabel() {
            val button = summaryButton ?: return
            val sample = root.findViewById<MaterialButton>(R.id.player_resize_btt) ?: return
            if (button.textSize == sample.textSize && button.iconGravity == sample.iconGravity &&
                button.iconPadding == sample.iconPadding) return
            button.setTextSize(TypedValue.COMPLEX_UNIT_PX, sample.textSize)
            button.iconPadding = sample.iconPadding
            button.iconGravity = sample.iconGravity
            button.setPadding(sample.paddingLeft, sample.paddingTop, sample.paddingRight, sample.paddingBottom)
        }

        private fun removeSummaryButton() {
            val button = summaryButton ?: return
            summaryPrevious?.takeIf { it.nextFocusRightId == button.id }?.nextFocusRightId = previousRight
            summaryNext?.takeIf { it.nextFocusLeftId == button.id }?.nextFocusLeftId = nextLeft
            if (button.hasFocus()) summaryPrevious?.requestFocus()
            (button.parent as? ViewGroup)?.removeView(button)
            button.setOnClickListener(null)
            summaryButton = null
            summaryPrevious = null
            summaryNext = null
        }

        private fun summaryIsOpen(): Boolean = summaryPanel != null &&
            fragment.isResumed && fragment.view === root && overlay?.isShown == true &&
            summaryEnabled && runCatching { overlayShownField?.getBoolean(fragment) == true }.getOrDefault(false)

        private fun openSummary() {
            val surface = overlay ?: return
            if (!summaryEnabled || !fragment.isResumed || fragment.view !== root ||
                !fragment.player.isActive() || summaryPanel != null) return
            val shown = overlayShownField ?: return
            val previous = previousPlayStatusField ?: return
            val animate = overlayAnimator ?: return
            val alreadyShowing = runCatching { shown.getBoolean(fragment) }.getOrNull() ?: return
            val oldStatus = runCatching { previous.getBoolean(fragment) }.getOrNull() ?: return
            val vm = ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]
            val panel = ElevateSummaryPanel(fragment, vm, summarySession, presentation, {
                val state = vm.state.generatorState
                val current = state?.meta as? ResultEpisode
                // A filtered adapter only has the selected season; never use it as the
                // complete series. For a fresh overlay reuse the underlying panel data.
                fullEpisodes.takeIf { known -> current != null && known.any { it.id == current.id } }
                    ?: state?.allMeta?.filterIsInstance<ResultEpisode>().orEmpty()
            }, ::summaryIsOpen, playerPanel == null, playerPanel?.summaryActionStyle(), ::closeSummary)
            summaryPanel = panel
            summarySideInstance = vm.state.instance.takeIf { alreadyShowing }
            try {
                if (playerPanel != null) {
                    playerPanel.installSummaryContent(panel.view, ::closeSummary)
                } else {
                    summaryOverlayWidth = surface.layoutParams.width
                    summaryOverlayBackground = surface.background
                    if (!playerPanelEnabled) surface.layoutParams = surface.layoutParams.apply {
                        width = maxOf(width, surface.context.dp(360))
                    }
                    if (!standardOverlay) summaryOverlayBackground?.constantState
                        ?.newDrawable(surface.resources)?.mutate()?.let {
                            it.alpha = (255 * 0.85f).toInt()
                            surface.background = it
                        }
                    for (i in 0 until surface.childCount) {
                        val child = surface.getChildAt(i)
                        summaryHiddenChildren[child] = child.visibility
                        child.visibility = View.GONE
                    }
                    surface.addView(panel.view, LinearLayout.LayoutParams(-1, 0, 1f))
                }
                if (!standardOverlay) {
                    guardAutoHide()
                    if (fragment.isThereEpisodes()) installRemoteGuard()
                }
                // The existing episode-overlay flags and animation own back/close.
                // Do not call native showEpisodesOverlay(); summary needs no adapter refresh.
                if (!alreadyShowing) {
                    previous.setBoolean(fragment, false)
                    shown.setBoolean(fragment, true)
                    animate.invoke(fragment, true)
                }
                panel.opened()
            } catch (failure: Exception) {
                runCatching {
                    shown.setBoolean(fragment, alreadyShowing)
                    previous.setBoolean(fragment, oldStatus)
                    if (!alreadyShowing) {
                        surface.animate().cancel()
                        surface.isGone = true
                    }
                }
                clearSummary()
                Log.w("ElevateSummary", "Unable to open player summary", failure)
            }
        }

        private fun closeSummary() {
            summaryPanel?.cancel()
            if (fragment.isAdded && fragment.view === root) fragment.onTouchDown()
        }

        private fun clearSummary(restoreButtonFocus: Boolean = true) {
            val panel = summaryPanel ?: return
            panel.cancel()
            val restoreFocus = panel.view.hasFocus()
            if (playerPanel != null) playerPanel.removeSummaryContent()
            else overlay?.removeView(panel.view)
            summaryHiddenChildren.forEach { (child, visibility) ->
                if (child.parent === overlay) child.visibility = visibility
            }
            summaryHiddenChildren.clear()
            overlay?.let {
                if (!playerPanelEnabled) it.layoutParams = it.layoutParams.apply { width = summaryOverlayWidth }
                if (!standardOverlay) it.background = summaryOverlayBackground
            }
            summaryOverlayBackground = null
            summaryPanel = null
            summarySideInstance = null
            overlayWasShown = false
            if (!standardOverlay) {
                removeRemoteGuard()
                callbackHook.detach()
            }
            if (restoreButtonFocus && restoreFocus && fragment.isResumed) summaryButton?.requestFocus()
        }

        fun pauseSummary() = summaryPanel?.invalidatePlayback()

        private val nativePanelButtons = if (playerPanel != null) listOf(
            R.id.player_subtitle_offset_btt, R.id.player_sources_btt, R.id.player_tracks_btt
        ).mapNotNull { id ->
            root.findViewById<View>(id)?.let { view ->
                (view.parent as? ViewGroup)?.let { parent ->
                    NativePanelButton(
                        view, parent, parent.getChildAt(parent.indexOfChild(view) + 1)
                    )
                }
            }
        } else emptyList()

        // Keep the native bound View instances alive, but outside the measured button row.
        // Native visibility updates cannot shift the compact controls during playback.
        private fun removeNativePanelButtons() {
            nativePanelButtons.forEach { (view, parent) ->
                if (view.parent === parent) parent.removeView(view)
            }
        }

        private fun restoreNativePanelButtons() {
            // Reinsert before the original next sibling; PiP may have been inserted meanwhile.
            nativePanelButtons.asReversed().forEach { (view, parent, next) ->
                if (view.parent == null) {
                    val index = next?.takeIf { it.parent === parent }
                        ?.let(parent::indexOfChild) ?: parent.childCount
                    parent.addView(view, index)
                }
            }
        }

        private fun syncPanelArrow() {
            if (!playerPanelEnabled || fragment.isThereEpisodes()) return
            // Mirror the native player's controls/lock visibility, not playback state.
            val visible = nativeControls?.visibility == View.VISIBLE
            val target = if (visible) View.VISIBLE else View.GONE
            if (episodeButtonRoot?.visibility != target) episodeButtonRoot?.visibility = target
            if (episodeButton?.visibility != target) episodeButton?.visibility = target
        }

        private val callbackHook = ElevatePlayerCallbacks()

        private val cardListener = object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                fadeCard(view)
                scheduleOverlayCheck()
            }
            override fun onChildViewDetachedFromWindow(view: View) = restoreCard(view)
        }

        private fun fadeCard(view: View) {
            val card = view as? CardView ?: return
            val oldColor = originalCardColors.getOrPut(card) { card.cardBackgroundColor }
            // The panel supplies the 85% opacity. A second opaque card layer
            // would darken it further.
            // Keep the card shape, ripple and contents, but eliminate its
            // redundant solid fill so video remains visible behind every row.
            card.setCardBackgroundColor(Color.TRANSPARENT)
        }

        private fun restoreCard(view: View) {
            val card = view as? CardView ?: return
            originalCardColors.remove(card)?.let { card.setCardBackgroundColor(it) }
        }

        private fun guardAutoHide() {
            val target = ElevatePlayerCallbacks.hostOf(fragment) ?: return
            callbackHook.bind(target) { original, method, args ->
                when (method.name) {
                    "onAutoHideUI" -> {
                        if (overlay?.isShown != true) original.onAutoHideUI()
                        null
                    }
                    "onTracksInfoChanged" -> {
                        original.onTracksInfoChanged()
                        playerPanel?.onTracksChanged()
                        summaryPanel?.checkPlayback()
                        null
                    }
                    "playerUpdated" -> {
                        original.playerUpdated(args?.get(0))
                        resizeControls?.onVideoChanged()
                        summaryPanel?.checkPlayback()
                        null
                    }
                    "playerDimensionsLoaded" -> {
                        original.playerDimensionsLoaded(args!![0] as Int, args[1] as Int)
                        resizeControls?.onVideoChanged()
                        null
                    }
                    "nextMirror" -> {
                        summaryPanel?.invalidatePlayback()
                        original.nextMirror()
                        playerPanel?.onMirrorChanged()
                        null
                    }
                    else -> ElevatePlayerCallbacks.forward(original, method, args)
                }
            }
        }

        // Only the native overlay toggle's Pause is avoided. The player object is
        // never replaced, so CS3IPlayer-only preview and compressor APIs still work.
        private fun openWithoutPause(): Boolean {
            if (!fragment.isAdded || fragment.view !== root ||
                (!playerPanelEnabled && !fragment.isThereEpisodes())) return false
            val shown = overlayShownField ?: return false
            val previous = previousPlayStatusField ?: return false
            val animate = overlayAnimator ?: return false
            val alreadyShowing = runCatching { shown.getBoolean(fragment) }.getOrNull() ?: return false
            if (summaryPanel != null) {
                // A side-panel request switches modes in place, without the
                // native toggle closing the overlay or changing playback.
                return try {
                    val restorePrevious = summarySideInstance ==
                        ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java].state.instance
                    clearSummary(restoreButtonFocus = false)
                    if (!restorePrevious && fragment.isThereEpisodes()) fragment.showEpisodesOverlay()
                    playerPanel?.onOpened()
                    // A new side request can arrive during the native close animation.
                    if (!alreadyShowing) {
                        previous.setBoolean(fragment, false)
                        shown.setBoolean(fragment, true)
                        animate.invoke(fragment, true)
                    }
                    if (standardOverlay) scheduleOverlayCheck()
                    true
                } catch (failure: Exception) {
                    Log.w("ElevateSummary", "Unable to switch to player panel", failure)
                    false // Let the existing native close path recover.
                }
            }
            if (alreadyShowing || !standardOverlay) return false
            val oldStatus = runCatching { previous.getBoolean(fragment) }.getOrNull() ?: return false
            return try {
                // Standalone videos need the panel, not an unused EpisodeAdapter.
                if (fragment.isThereEpisodes()) fragment.showEpisodesOverlay()
                // Select the tab before the overlay's first visible frame.
                playerPanel?.onOpened()
                previous.setBoolean(fragment, false) // Native close must not issue a redundant Play.
                shown.setBoolean(fragment, true)
                animate.invoke(fragment, true)
                true
            } catch (_: Exception) {
                // Fail closed: let the original click/focus/key callback open normally.
                runCatching {
                    shown.setBoolean(fragment, false)
                    previous.setBoolean(fragment, oldStatus)
                    overlay?.animate()?.cancel()
                    overlay?.isGone = true
                }
                false
            }
        }

        private fun installButtonGuards() {
            val button = episodeButton ?: return
            nativeFocusListener = button.onFocusChangeListener
            val original = nativeFocusListener
            guardedFocusListener = View.OnFocusChangeListener { view, focused ->
                val opened = focused && isLayout(TV or EMULATOR) && openWithoutPause()
                if (opened) {
                    // Native focus callback would immediately toggle the new overlay closed.
                    root.findViewById<TextView>(R.id.player_episodes_button_text)?.apply {
                        isSelected = true
                        isVisible = true
                    }
                } else {
                    original?.onFocusChange(view, focused)
                }
            }.also { button.onFocusChangeListener = it }
            button.setOnTouchListener(touchGuard)
        }

        fun installRemoteGuard() {
            refreshSummaryButton()
            if ((!standardOverlay && (summaryPanel == null || !fragment.isThereEpisodes())) ||
                !fragment.isResumed || fragment.view !== root) return
            val current = CommonActivity.keyEventListener ?: return
            if (current === guardedKeyListener) return
            removeRemoteGuard()
            val wrapper: (Pair<KeyEvent?, Boolean>) -> Boolean = { input ->
                val event = input.first
                val opened = !input.second && event?.action == KeyEvent.ACTION_DOWN &&
                    (event.keyCode == KeyEvent.KEYCODE_MENU ||
                        event.keyCode == KeyEvent.KEYCODE_SETTINGS) &&
                    fragment.player.isActive() && (playerPanelEnabled || fragment.isThereEpisodes()) &&
                    runCatching { lockedField?.getBoolean(fragment) == false }.getOrDefault(false) &&
                    openWithoutPause()
                val resized = !input.second && event?.action == KeyEvent.ACTION_DOWN &&
                    event.repeatCount == 0 && (event.keyCode == KeyEvent.KEYCODE_R ||
                        event.keyCode == KeyEvent.KEYCODE_NUMPAD_0 ||
                        event.keyCode == KeyEvent.KEYCODE_0) &&
                    resizeControls?.nextFromShortcut() == true
                // Keep the native key handler for every other shortcut.
                resized || opened || current(input)
            }
            nativeKeyListener = current
            guardedKeyListener = wrapper
            CommonActivity.keyEventListener = wrapper
        }

        fun removeRemoteGuard() {
            if (CommonActivity.keyEventListener === guardedKeyListener)
                CommonActivity.keyEventListener = nativeKeyListener
            nativeKeyListener = null
            guardedKeyListener = null
        }

        fun attach() {
            refreshSummaryButton()
            if (!standardOverlay) {
                if (tree.isAlive) tree.addOnGlobalLayoutListener(overlayLayout)
                return
            }
            // Preserve concrete CS3IPlayer for preview scrubbing and compressor.
            speedControls?.attach()
            resizeControls?.attach()
            playerPanel?.attach()
            installButtonGuards()
            installRemoteGuard()
            if (tree.isAlive) tree.addOnGlobalLayoutListener(overlayLayout)
            scheduleOverlayCheck()
            removeNativePanelButtons()
            syncPanelArrow()

            // Only the panel surface is translucent; text and images stay opaque.
            oldBackground?.constantState?.newDrawable(root.resources)?.mutate()?.let {
                it.alpha = (255 * 0.85f).toInt()
                overlay?.background = it
            }
            list?.addOnChildAttachStateChangeListener(cardListener)
            list?.let { recycler ->
                for (i in 0 until recycler.childCount) fadeCard(recycler.getChildAt(i))
            }
            guardAutoHide()
        }

        private fun removeSelector() {
            selector?.let { (it.parent as? ViewGroup)?.removeView(it) }
            selector = null
            selectorSeasons = emptyList()
            tvSeasonButtons = emptyList()
            title?.let {
                if (it.parent !== overlay) overlay?.addView(it, if (playerPanelEnabled) 1 else titlePosition)
                it.isVisible = true
            }
            oldNextFocusUpId?.let { list?.nextFocusUpId = it }
        }

        fun restoreNativeSpeedLimit() = speedControls?.restoreNativeLimit()

        fun detach() {
            summarySession.clear()
            if (summaryPanel != null) {
                closeSummary()
                overlay?.animate()?.cancel()
                overlay?.isGone = true
                clearSummary()
            }
            removeSummaryButton()
            if (tree.isAlive) tree.removeOnGlobalLayoutListener(overlayLayout)
            main.removeCallbacks(overlayCheck)
            overlayCheckQueued = false
            if (!standardOverlay) return
            val standalone = playerPanelEnabled && !fragment.isThereEpisodes()
            val restoreNativeList = fragment.isAdded && fragment.view === root &&
                overlay?.isShown == true && filteredAdapter != null &&
                list?.adapter === filteredAdapter
            // Stop a standalone-only overlay before releasing its panel.
            if (standalone && overlay?.isShown == true) fragment.onTouchDown()
            removeRemoteGuard()
            episodeButton?.setOnTouchListener(null)
            if (episodeButton?.onFocusChangeListener === guardedFocusListener)
                episodeButton.onFocusChangeListener = nativeFocusListener
            guardedFocusListener = null
            nativeFocusListener = null
            callbackHook.detach()
            list?.removeOnChildAttachStateChangeListener(cardListener)
            originalCardColors.toMap().forEach { (card, color) ->
                card.setCardBackgroundColor(color)
            }
            originalCardColors.clear()
            removeSelector()
            playerPanel?.detach()
            speedControls?.detach()
            resizeControls?.detach()
            restoreNativePanelButtons()
            if (standalone) {
                episodeButtonRoot?.visibility = View.GONE
                episodeButton?.visibility = View.GONE
            }
            overlay?.background = oldBackground
            if (restoreNativeList) fragment.showEpisodesOverlay()
            filteredAdapter = null
            model = null
            lastNativeAdapter = null
            overlayWasShown = false
            fullEpisodes = emptyList()
        }

        fun overlayOpening() {
            // Native and pause-free openings share the same season UI setup.
            main.post {
                if (!fragment.isAdded || fragment.view !== root ||
                    overlay?.isVisible != true || summaryPanel != null) return@post
                guardAutoHide()
                configureSeasons()
                playerPanel?.onOpened()
            }
        }

        private fun seasonOf(episode: ResultEpisode): Int =
            episode.seasonIndex ?: episode.season ?: 0

        private fun seasonLabel(episode: ResultEpisode, context: Context): String =
            ResultViewModel2.seasonToTxt(episode.seasonData, seasonOf(episode))
                ?.asStringNull(context) ?: context.getString(R.string.season)

        private fun syncTvSeasonButtons() {
            tvSeasonButtons.forEach { (season, button) ->
                button.isSelected = season == selectedSeason
            }
            list?.nextFocusUpId = tvSeasonButtons.firstOrNull { it.first == selectedSeason }
                ?.second?.id ?: selector?.id ?: View.NO_ID
        }

        private fun seasonHeaderHeight(context: Context) =
            context.dp(if (playerPanelEnabled) ELEVATE_PLAYER_HEADER_DP else 44)

        // Reuse CloudStream's native TV season button style instead of a phone Spinner.
        private fun makeTvSeasonSelector(context: Context): View {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            tvSeasonButtons = fullEpisodes.distinctBy(::seasonOf).map { episode ->
                val season = seasonOf(episode)
                val button = LayoutInflater.from(context).inflate(
                    R.layout.result_selection, row, false
                ) as MaterialButton
                button.id = View.generateViewId()
                button.text = seasonLabel(episode, context)
                button.isFocusable = true
                button.isFocusableInTouchMode = true
                button.isSelected = season == selectedSeason
                if (playerPanelEnabled) {
                    button.layoutParams = button.layoutParams.apply { height = ViewGroup.LayoutParams.MATCH_PARENT }
                    button.minHeight = 0
                    button.minimumHeight = 0
                    button.insetTop = 0
                    button.insetBottom = 0
                    button.setPaddingRelative(button.paddingStart, 0, button.paddingEnd, 0)
                    button.gravity = (button.gravity and Gravity.VERTICAL_GRAVITY_MASK.inv()) or Gravity.CENTER_VERTICAL
                }
                button.setOnClickListener {
                    if (selectedSeason != season) {
                        selectedSeason = season
                        syncTvSeasonButtons()
                        // Leave focus on the selected TV button for repeated season navigation.
                        renderSeason(focusEpisode = false)
                    }
                }
                row.addView(button)
                season to button
            }
            return HorizontalScrollView(context).apply {
                id = View.generateViewId()
                isHorizontalScrollBarEnabled = false
                addView(row, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
            }
        }

        private fun makeSeasonSpinner(context: Context): AppCompatSpinner {
            val choices = fullEpisodes.distinctBy(::seasonOf)
            val labels = choices.map { seasonLabel(it, context) }
            val normalTextColor = title?.currentTextColor ?: context.themeColor(R.attr.textColor)
            val nativeBackground = context.themeColor(R.attr.primaryGrayBackground)
            val spinner = AppCompatSpinner(
                context, null, androidx.appcompat.R.attr.spinnerStyle, Spinner.MODE_DROPDOWN
            )
            spinner.id = View.generateViewId()
            spinner.isFocusable = true
            spinner.minimumHeight = seasonHeaderHeight(context)
            spinner.background = ColorDrawable(Color.TRANSPARENT)
            val rippleValue = TypedValue()
            if (context.theme.resolveAttribute(
                    android.R.attr.selectableItemBackground, rippleValue, true
                ) && rippleValue.resourceId != 0) {
                if (android.os.Build.VERSION.SDK_INT >= 23) {
                    spinner.foreground = AppCompatResources.getDrawable(
                        context, rippleValue.resourceId
                    )
                }
            }
            spinner.setPopupBackgroundDrawable(ColorDrawable(nativeBackground))
            spinner.dropDownWidth = list?.layoutParams?.width?.takeIf { it > 0 }
                ?: context.dp(350)
            spinner.adapter = object : ArrayAdapter<String>(
                context, android.R.layout.simple_spinner_item, labels
            ) {
                private fun seasonText(position: Int) = TextView(context).apply {
                    text = labels[position]
                    setTextColor(normalTextColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, title?.textSize ?: context.dp(15).toFloat())
                    applyElevateNativeFont(reference = title?.typeface ?: typeface,
                        bold = title?.typeface?.isBold ?: true)
                    gravity = Gravity.CENTER_VERTICAL
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }

                override fun getView(
                    position: Int, convertView: View?, parent: ViewGroup
                ): View = seasonText(position).apply {
                    setPadding(context.dp(10), 0, context.dp(10), 0)
                    minimumHeight = seasonHeaderHeight(context)
                    val arrow = AppCompatResources.getDrawable(
                        context, R.drawable.ic_baseline_keyboard_arrow_down_24
                    )?.mutate()
                    arrow?.setTint(normalTextColor)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, arrow, null)
                    compoundDrawablePadding = context.dp(6)
                }

                override fun getDropDownView(
                    position: Int, convertView: View?, parent: ViewGroup
                ): View = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    orientation = LinearLayout.HORIZONTAL
                    minimumHeight = context.dp(48)
                    setPadding(context.dp(16), 0, context.dp(12), 0)
                    setBackgroundColor(nativeBackground)
                    val ripple = TypedValue()
                    if (context.theme.resolveAttribute(
                            android.R.attr.selectableItemBackground, ripple, true
                        ) && ripple.resourceId != 0) {
                        if (android.os.Build.VERSION.SDK_INT >= 23) {
                            foreground = AppCompatResources.getDrawable(context, ripple.resourceId)
                        }
                    }
                    addView(seasonText(position), LinearLayout.LayoutParams(0, context.dp(48), 1f))
                    addView(ImageView(context).apply {
                        if (position == spinner.selectedItemPosition) {
                            setImageResource(R.drawable.ic_baseline_check_24)
                            imageTintList = ColorStateList.valueOf(normalTextColor)
                        }
                    }, LinearLayout.LayoutParams(context.dp(28), context.dp(24)))
                }
            }
            val current = choices.indexOfFirst { seasonOf(it) == selectedSeason }
                .takeIf { it >= 0 } ?: 0
            spinner.setSelection(current, false)
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, position: Int, id: Long
                ) {
                    val newSeason = choices.getOrNull(position)?.let(::seasonOf) ?: return
                    if (selectedSeason != newSeason) {
                        selectedSeason = newSeason
                        renderSeason()
                    }
                }
            }
            return spinner
        }

        private fun configureSeasons() {
            val vm = ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]
            model = vm
            val state = vm.state.generatorState ?: return
            // CloudStream has JUST refreshed every episode's watch progress
            // in showEpisodesOverlay() and submitted it to this native adapter.
            // Reuse that snapshot instead of re-reading preferences per episode
            // on the main thread. The fallback only handles an empty adapter.
            val nativeEpisodes = (list?.adapter as? EpisodeAdapter)?.immutableCurrentList
            fullEpisodes = nativeEpisodes?.takeIf { it.isNotEmpty() }
                ?: state.allMeta?.filterIsInstance<ResultEpisode>().orEmpty()
            val distinct = fullEpisodes.distinctBy(::seasonOf)
            if (distinct.size <= 1) {
                removeSelector()
                filteredAdapter = null
                refreshEpisodes()
                return
            }

            // Keep the native label position; TV uses individual native selection buttons.
            val seasons = distinct.map(::seasonOf)
            if (selector != null && selectorSeasons != seasons) removeSelector()
            selectedSeason = seasonOf(fullEpisodes.getOrNull(state.index) ?: distinct.first())
            if (selector == null) {
                val context = overlay?.context ?: return
                selector = if (isLayout(TV or EMULATOR)) makeTvSeasonSelector(context)
                    else makeSeasonSpinner(context)
                selectorSeasons = seasons
                title?.let { overlay.removeView(it) }
                overlay.addView(selector, if (playerPanelEnabled) 1 else titlePosition,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, seasonHeaderHeight(context)))
            } else {
                val position = distinct.indexOfFirst { seasonOf(it) == selectedSeason }
                if (position >= 0) (selector as? AppCompatSpinner)?.setSelection(position, false)
            }
            if (tvSeasonButtons.isNotEmpty()) syncTvSeasonButtons()
            else list?.nextFocusUpId = selector?.id ?: View.NO_ID

            if (filteredAdapter == null) filteredAdapter = EpisodeAdapter(false, { click ->
                if (click.action == ACTION_CLICK_DEFAULT) {
                    // Native adapter positions become season-local after filtering.
                    // Resolve the original generator list index before playback.
                    val index = fullEpisodes.indexOfFirst {
                        it.id == click.data.id && it.index == click.data.index
                    }
                    if (index >= 0) {
                        runCatching {
                            GeneratorPlayer::class.java.getDeclaredField("isNextEpisode")
                                .apply { isAccessible = true }
                                .setBoolean(fragment, false)
                        }
                        fragment.releasePlayer()
                        overlay?.isGone = true
                        vm.loadThisEpisode(index)
                    }
                }
            }, { download -> DownloadButtonSetup.handleDownloadClick(download) })
            list?.adapter = filteredAdapter
            renderSeason()
        }

        private fun presented(rows: List<ResultEpisode>): List<ResultEpisode> {
            val snapshot = model?.state?.generatorState?.response?.let(presentation) ?: return rows
            return if (snapshot.episodes.isEmpty()) rows else rows.map(snapshot::present)
        }

        // A late metadata result must not reset the user's season, scroll or TV focus.
        fun refreshEpisodes() {
            if (fragment.view !== root || overlay?.isShown != true ||
                summaryPanel != null || fullEpisodes.isEmpty()) return
            val adapter = list?.adapter as? EpisodeAdapter ?: return
            val rows = when (adapter) {
                filteredAdapter -> fullEpisodes.filter { seasonOf(it) == selectedSeason }
                lastNativeAdapter -> fullEpisodes
                else -> return
            }
            val updated = presented(rows)
            if (updated != adapter.immutableCurrentList) adapter.submitList(updated)
        }

        private fun renderSeason(focusEpisode: Boolean = true) {
            val season = selectedSeason ?: return
            val visible = fullEpisodes.filter { seasonOf(it) == season }
            val currentId = (model?.state?.generatorState?.meta as? ResultEpisode)?.id
            val currentPosition = visible.indexOfFirst { it.id == currentId }
                .takeIf { it >= 0 } ?: 0
            filteredAdapter?.submitList(presented(visible)) {
                if (selectedSeason != season || fragment.view !== root) return@submitList
                list?.scrollToPosition(currentPosition)
                if (focusEpisode && isLayout(TV or EMULATOR)) {
                    list?.post {
                        if (selectedSeason == season && fragment.view === root) {
                            list?.findViewHolderForAdapterPosition(currentPosition)
                                ?.itemView?.requestFocus()
                        }
                    }
                }
            }
        }
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, savedInstanceState: Bundle?
        ) {
            if (fragment is GeneratorPlayer) main.post {
                if (fragment.isAdded && fragment.view === view) watch(fragment, view)
            }
        }

        override fun onFragmentResumed(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let { screens[it]?.installRemoteGuard() }
        }

        override fun onFragmentPaused(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let {
                screens[it]?.removeRemoteGuard()
                screens[it]?.pauseSummary()
            }
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            (fragment as? GeneratorPlayer)?.let {
                if (screens.containsKey(it))
                    ElevateJavaAllocationProfile.traceHook("NativeEpisodeOverlay", "SCREEN_DETACH", activity, it)
                screens.remove(it)?.detach()
            }
        }
    }

    private fun watch(fragment: GeneratorPlayer, view: View) {
        if (screens[fragment]?.root === view) return
        screens.remove(fragment)?.detach()
        screens[fragment] = Screen(fragment, view).also { it.attach() }
        ElevateJavaAllocationProfile.traceHook("NativeEpisodeOverlay", "SCREEN_ATTACH", activity, fragment)
    }

    private fun use(next: FragmentActivity) {
        if (activity === next) return
        unbind()
        activity = next
        next.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
        next.supportFragmentManager.visitElevatePlayers(::watch)
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        PipLibraryNavigation.currentPlayerHost()?.let(::use)
    }

    fun stop() {
        if (playerPanelEnabled) {
            screens.values.forEach { it.restoreNativeSpeedLimit() }
            if (com.lagradost.cloudstream3.utils.DataStoreHelper.playBackSpeed > 2f)
                com.lagradost.cloudstream3.utils.DataStoreHelper.playBackSpeed = 2f
        }
        application.unregisterActivityLifecycleCallbacks(this)
        unbind()
    }

    private fun unbind() {
        ElevateJavaAllocationProfile.traceHook("NativeEpisodeOverlay", "UNBIND", activity,
            detail = "screens=${screens.size}")
        activity?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        screens.values.forEach { it.detach() }
        screens.clear()
        activity = null
    }

    override fun onActivityStarted(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::use)
    }
    override fun onActivityResumed(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::use)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (this.activity === activity) {
            ElevateJavaAllocationProfile.traceHook("NativeEpisodeOverlay", "ACTIVITY_DESTROY", activity)
            unbind()
        }
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

