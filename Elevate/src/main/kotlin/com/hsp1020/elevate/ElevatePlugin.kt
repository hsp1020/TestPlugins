package com.hsp1020.elevate

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Process
import android.util.Log
import com.lagradost.cloudstream3.ui.player.PlayerView
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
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
    private var autoWatched: ElevateAutoWatchedHook? = null
    private var watchHistoryHook: ElevateWatchHistoryHook? = null
    private var mdbRatings: ElevateMdbRatings? = null
    private var downloadPickerPresentation: DownloadPickerPresentationHook? = null
    private var episodeProgress: EpisodeProgressHook? = null
    private var homeRecyclerGuard: HomeRecyclerCacheGuard? = null
    private var liveHomeAutoplay: LiveHomeAutoplayHook? = null
    private var nativeRecyclerGuard: NativeRecyclerListenerGuard? = null
    private var searchProviderOrder: SearchProviderOrderHook? = null
    private var searchSuggestions: ElevateSearchSuggestionsHook? = null
    private var audioSelector: ElevateAudioTrackSelector? = null
    private var skipController: ElevateSkipController? = null
    private var downloadMetadataCapture: ElevateDownloadMetadataCapture? = null
    private var embeddedSubtitles: EmbeddedSubtitleController? = null
    private var subtitleLanguageNormalizer: SubtitleLanguageNormalizer? = null
    private var subtitleSyncRepair: SubtitleSyncCueRepair? = null
    private var homeHero: HomeHeroToggle? = null
    private var artworkHook: ElevateArtworkHook? = null
    private var libraryPosters: LibraryPosterHook? = null
    private var recommendationPosters: RecommendationPosterHook? = null
    private var actorHook: ElevateActorHook? = null
    private var metadataSwap: ElevateMetadataSwap? = null
    private var plotTranslation: ElevatePlotTranslationHook? = null
    private var actorTranslation: ElevateTranslation? = null
    private var thumbnailRatios: OriginalThumbnailRatioHook? = null
    private var httpResponseGuard: ElevateHttpResponseGuard? = null
    private var nativeEpisodeOverlay: NativeEpisodeOverlayHook? = null
    private var compactPlayerControls: CompactPlayerControls? = null
    private var nativePanelEnabled = false
    private var subtitleRefresh: ElevateSubtitleRefreshHook? = null
    private var subtitleSourceObserver: ElevateSubtitleSourceObserver? = null
    private var playbackTrace: ElevatePlaybackTrace? = null
    private var featurePrefs: SharedPreferences? = null
    private var featureListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var app: Application? = null
    private val main = Handler(Looper.getMainLooper())
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    override fun load(context: Context) {
        val application = context.applicationContext as? Application ?: return
        logProcessExitHistoryOnce(application)
        val token = generation.incrementAndGet()
        openSettings = { ctx ->
            (ctx as? FragmentActivity)?.takeUnless { it.isFinishing || it.isDestroyed }?.let { host ->
                if (host.supportFragmentManager.findFragmentByTag("ElevateSettings") == null) {
                    ElevateSettingsFragment().show(host.supportFragmentManager, "ElevateSettings")
                }
            }
        }
        main.post {
            if (generation.get() != token) return@post
            stopAll()
            app = application
            ElevateJavaAllocationProfile.initialize(application)
            playbackTrace = ElevatePlaybackTrace(application).also { it.start() }
            try {
                val preferences = application.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
                featurePrefs = preferences
                featureListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (ElevateFeature.entries.any { it.name == key } ||
                        key == ElevateFeaturePrefs.METADATA_SWAP_PROVIDER ||
                        key == ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL ||
                        key == ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE ||
                        key == ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE ||
                        (key == ElevateFeaturePrefs.GEMINI_API_KEY &&
                            TranslationEngine.fromPreference(preferences.getString(
                                ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE, null)) == TranslationEngine.Gemini) ||
                        (key == ElevateFeaturePrefs.ACTOR_GEMINI_API_KEY &&
                            TranslationEngine.fromPreference(preferences.getString(
                                ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE, null), actor = true) == TranslationEngine.Gemini)) {
                        main.post {
                            if (generation.get() == token) {
                                try {
                                    val actorChanged = key == ElevateFeature.ACTOR_INFORMATION.name
                                    if (actorChanged) metadataSwap?.refresh()
                                    if (key == ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE ||
                                        key == ElevateFeaturePrefs.GEMINI_API_KEY) {
                                        plotTranslation?.stop()
                                        plotTranslation = null
                                        app?.let(::syncPlotTranslation)
                                    } else if (key == ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE ||
                                        key == ElevateFeaturePrefs.ACTOR_GEMINI_API_KEY) {
                                        app?.let { syncActorTranslation(it, restart = true) }
                                    } else syncFeatures()
                                    if (key == ElevateFeaturePrefs.METADATA_SWAP_PROVIDER ||
                                        key == ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL)
                                        metadataSwap?.refresh()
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

    /** One diagnostic snapshot per app process; plugin reloads in the same process do not repeat it. */
    private fun logProcessExitHistoryOnce(application: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pid = Process.myPid()
        val processKey = "$pid:${Process.getStartElapsedRealtime()}"
        val prefs = application.getSharedPreferences("ElevateExitHistory", Context.MODE_PRIVATE)
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            Application.getProcessName() else application.applicationInfo.processName
        val processType = if (processName == application.packageName) "MAIN" else "SECONDARY"
        val previousKey = prefs.getString("logged_process", null)
        // Java system properties are process-wide, including across plugin class loaders.
        // Saved preferences alone may contain an older PID after a hot plugin reload.
        val marker = "${application.packageName}.ElevateExitHistory.processKey"
        val alreadyLoggedHere = synchronized(System.getProperties()) {
            if (System.getProperty(marker) == processKey) true
            else {
                System.setProperty(marker, processKey)
                false
            }
        }
        if (alreadyLoggedHere || previousKey == processKey) {
            if (previousKey != processKey) {
                prefs.edit().putString("logged_process", processKey).apply()
            }
            Log.i("ElevateExitHistory", "PROCESS_REUSE pid=$pid process=$processName " +
                "processType=$processType reason=PLUGIN_RELOAD_SAME_PID")
            return
        }
        val previousPid = previousKey?.substringBefore(':') ?: "none"
        val startType = when {
            previousKey == null -> "FIRST_OBSERVED"
            previousPid == pid.toString() -> "PID_REUSED_NEW_PROCESS"
            else -> "NEW_PID_SINCE_PREVIOUS_LOAD"
        }
        Log.i("ElevateExitHistory", "PROCESS_START pid=$pid process=$processName " +
            "processType=$processType startType=$startType previousPid=$previousPid " +
            "startElapsedMs=${Process.getStartElapsedRealtime()} cause=UNKNOWN_UNTIL_EXIT_HISTORY")
        prefs.edit().putString("logged_process", processKey).apply()

        Thread({
            try {
                val manager = application.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val records = manager.getHistoricalProcessExitReasons(application.packageName, 0, 0)
                Log.i("ElevateExitHistory", "currentPid=$pid historyCount=${records.size} (newest first; PSS/RSS are last samples, not peak memory)")
                records.take(32).forEachIndexed { index, info ->
                    val reason = when (info.reason) {
                        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                        ApplicationExitInfo.REASON_CRASH -> "CRASH"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                        ApplicationExitInfo.REASON_ANR -> "ANR"
                        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
                        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
                        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                        ApplicationExitInfo.REASON_OTHER -> "OTHER"
                        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
                        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
                        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
                        else -> "UNKNOWN"
                    }
                    val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", java.util.Locale.US)
                        .format(java.util.Date(info.timestamp))
                    val description = info.description?.replace('\n', ' ')?.replace('\r', ' ')?.take(240) ?: "-"
                    val reasonType = when (info.reason) {
                        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH"
                        ApplicationExitInfo.REASON_ANR -> "ANR"
                        ApplicationExitInfo.REASON_LOW_MEMORY,
                        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "SYSTEM_RESOURCE"
                        ApplicationExitInfo.REASON_EXIT_SELF -> "SELF_EXIT"
                        ApplicationExitInfo.REASON_SIGNALED -> "SIGNAL"
                        ApplicationExitInfo.REASON_USER_REQUESTED,
                        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_ACTION"
                        else -> "OTHER_OR_UNKNOWN"
                    }
                    val exitedType = if (info.processName == application.packageName) "MAIN" else "SECONDARY"
                    Log.i("ElevateExitHistory",
                        "exit[$index] pid=${info.pid} process=${info.processName} processType=$exitedType " +
                            "matchesPreviousPid=${info.pid.toString() == previousPid} time=$time " +
                            "timestampMs=${info.timestamp} reasonType=$reasonType " +
                            "reason=$reason(${info.reason}) status=${info.status} " +
                            "importance=${info.importance} pssKb=${info.pss} rssKb=${info.rss} description=$description")
                }
            } catch (failure: Throwable) {
                Log.w("ElevateExitHistory", "Unable to query process exit history", failure)
            }
        }, "ElevateExitHistory").start()
    }

    private fun enabled(feature: ElevateFeature): Boolean =
        featurePrefs?.getBoolean(feature.name, ElevateFeaturePrefs.defaultEnabled(feature))
            ?: ElevateFeaturePrefs.defaultEnabled(feature)

    private fun syncPlotTranslation(application: Application) {
        if (enabled(ElevateFeature.PLOT_TRANSLATION)) {
            if (plotTranslation == null) {
                val engine = TranslationEngine.fromPreference(
                    featurePrefs?.getString(ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE, null))
                plotTranslation = ElevatePlotTranslationHook(application, engine) { fragment, episodes ->
                    metadataSwap?.plotReady(fragment, episodes) ?: true
                }.also { it.start() }
            }
        } else {
            plotTranslation?.stop()
            plotTranslation = null
        }
        nativeEpisodeOverlay?.refreshTranslations()
    }

    private fun syncActorTranslation(application: Application, restart: Boolean = false) {
        val engine = TranslationEngine.fromPreference(
            featurePrefs?.getString(ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE, null), actor = true)
        val active = enabled(ElevateFeature.ACTOR_INFORMATION) && engine != TranslationEngine.None
        if (active && (actorTranslation == null || restart)) {
            val previous = actorTranslation
            actorTranslation = ElevateTranslation(application, engine, ElevateFeaturePrefs.ACTOR_GEMINI_API_KEY)
            ElevateActorInformation.setDescriptionTranslator(actorTranslation)
            previous?.stop()
        } else if (!active) stopActorTranslation()
    }

    private fun stopActorTranslation() {
        ElevateActorInformation.setDescriptionTranslator(null)
        actorTranslation?.stop()
        actorTranslation = null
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
        if (enabled(ElevateFeature.WATCH_HISTORY_SYNC)) {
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
        if (autoMarkEnabled || openingSkipEnabled || progressSyncEnabled) {
            val positionHook = autoWatched ?: ElevateAutoWatchedHook(application).also { autoWatched = it }
            positionHook.configure(autoMarkEnabled, openingSkipEnabled, progressSyncEnabled)
            positionHook.start()
        } else {
            autoWatched?.stop()
            autoWatched = null
        }
        if (progressSyncEnabled) {
            if (watchProgressReporter == null) {
                watchProgressReporter = ElevateWatchProgressReporter(application).also { it.start() }
            }
        } else {
            watchProgressReporter?.stop()
            watchProgressReporter = null
        }
        if (enabled(ElevateFeature.PMDB_RATINGS)) {
            if (mdbRatings == null) {
                mdbRatings = ElevateMdbRatings(application, resources).also { it.start() }
            }
        } else {
            mdbRatings?.stop()
            mdbRatings = null
        }
        if (enabled(ElevateFeature.AUDIO_TRACKS) || enabled(ElevateFeature.SKIP) ||
            progressSyncEnabled || autoMarkEnabled) {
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
            if (downloadPickerPresentation == null) {
                downloadPickerPresentation = DownloadPickerPresentationHook(application).also { it.start() }
            }
        } else {
            downloadPickerPresentation?.stop()
            downloadPickerPresentation = null
            externalQueueBridge?.stop()
            externalQueueBridge = null
            externalDownloaderLifecycle?.stop()
            externalDownloaderLifecycle = null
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
        if (enabled(ElevateFeature.SUBTITLE_SYNC_REPAIR)) {
            if (subtitleSyncRepair == null) {
                subtitleSyncRepair = SubtitleSyncCueRepair(application).also { it.start() }
            }
        } else {
            subtitleSyncRepair?.stop()
            subtitleSyncRepair = null
        }
        if (enabled(ElevateFeature.METADATA_SWAP)) {
            if (metadataSwap == null) {
                metadataSwap = ElevateMetadataSwap(application) { fragment ->
                    plotTranslation?.refresh(fragment)
                }.also { it.start() }
            }
        } else {
            metadataSwap?.stop()
            metadataSwap = null
        }
        syncPlotTranslation(application)
        syncActorTranslation(application)
        if (enabled(ElevateFeature.ACTOR_INFORMATION)) {
            if (actorHook == null) actorHook = ElevateActorHook(application, resources).also { it.start() }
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
        val hideHomeHero = enabled(ElevateFeature.HERO_CAROUSEL)
        if (hideHomeHero) {
            if (homeHero == null) homeHero = HomeHeroToggle(application).also { it.start() }
            homeHero?.setHidden(true)
        } else {
            homeHero?.stop()
            homeHero = null
        }
        // Metadata Swap needs the existing StremioC-derived title/logo and trailer
        // presentation even when the optional artwork picker toggle is OFF.
        val detailArtworkEnabled = enabled(ElevateFeature.ARTWORK_TRAILERS) ||
            enabled(ElevateFeature.METADATA_SWAP)
        val phoneHeroLayoutEnabled = enabled(ElevateFeature.PHONE_HERO_LAYOUT) && !hideHomeHero
        if (detailArtworkEnabled || phoneHeroLayoutEnabled) {
            if (artworkHook == null) artworkHook = ElevateArtworkHook(application).also { it.start() }
            artworkHook?.setFeatures(detailArtworkEnabled, phoneHeroLayoutEnabled)
        } else {
            artworkHook?.stop()
            artworkHook = null
        }
        // Original pre-merge behavior: the dedicated poster guard owns its
        // provider/page observers only while Home Poster Refresh is enabled.
        // Native scroll-listener cleanup is independent.
        if (enabled(ElevateFeature.HOME_REPAIR)) {
            if (homeRecyclerGuard == null) {
                homeRecyclerGuard = HomeRecyclerCacheGuard(application).also { it.start() }
            }
        } else {
            homeRecyclerGuard?.stop()
            homeRecyclerGuard = null
        }
        if (enabled(ElevateFeature.LIVE_HOME_AUTOPLAY)) {
            if (liveHomeAutoplay == null) liveHomeAutoplay = LiveHomeAutoplayHook(application).also { it.start() }
        } else {
            liveHomeAutoplay?.stop()
            liveHomeAutoplay = null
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
        val panelEnabled = enabled(ElevateFeature.PLAYER_PANEL)
        if (nativeEpisodeOverlay != null && nativePanelEnabled != panelEnabled) {
            nativeEpisodeOverlay?.stop()
            nativeEpisodeOverlay = null
        }
        nativePanelEnabled = panelEnabled
        if (enabled(ElevateFeature.EPISODE_OVERLAY) || panelEnabled) {
            if (nativeEpisodeOverlay == null) {
                nativeEpisodeOverlay = NativeEpisodeOverlayHook(application, panelEnabled, { plotTranslation }) { player, subtitle ->
                    embeddedSubtitles?.onPanelSubtitleSelected(player, subtitle)
                }.also { it.start() }
            }
        } else {
            nativeEpisodeOverlay?.stop()
            nativeEpisodeOverlay = null
        }
        if (enabled(ElevateFeature.SUBTITLE_REFRESH)) {
            if (subtitleSourceObserver == null) {
                subtitleSourceObserver = ElevateSubtitleSourceObserver().also { it.start() }
            }
            if (subtitleRefresh == null) {
                subtitleRefresh = ElevateSubtitleRefreshHook(application,
                    resources ?: application.resources).also { it.start() }
            }
        } else {
            subtitleRefresh?.stop()
            subtitleRefresh = null
            subtitleSourceObserver?.stop()
            subtitleSourceObserver = null
        }
        if (enabled(ElevateFeature.AUDIO_TRACKS)) {
            if (audioSelector == null) {
                audioSelector = ElevateAudioTrackSelector(application).also { it.start() }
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
        if (enabled(ElevateFeature.SUBTITLE_LANGUAGE_NAMES) || panelEnabled ||
            enabled(ElevateFeature.EXTERNAL_DOWNLOADS)) {
            if (subtitleLanguageNormalizer == null) {
                subtitleLanguageNormalizer = SubtitleLanguageNormalizer(application).also { it.start() }
            }
        } else {
            subtitleLanguageNormalizer?.stop()
            subtitleLanguageNormalizer = null
        }
        if (enabled(ElevateFeature.EMBEDDED_SUBTITLES)) {
            if (embeddedSubtitles == null) {
                embeddedSubtitles = EmbeddedSubtitleController(application).also { it.start() }
            }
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

    private fun stopAll() {
        donationPopupBlocker?.stop()
        donationPopupBlocker = null
        playbackTrace?.stop()
        playbackTrace = null
        featureListener?.let { featurePrefs?.unregisterOnSharedPreferenceChangeListener(it) }
        featureListener = null
        featurePrefs = null
        hook?.stop()
        hook = null
        pipLibrary?.stop()
        pipLibrary = null
        downloadPickerPresentation?.stop()
        downloadPickerPresentation = null
        externalQueueBridge?.stop()
        externalQueueBridge = null
        watchHistoryHook?.stop()
        watchHistoryHook = null
        watchProgressReporter?.stop()
        watchProgressReporter = null
        autoWatched?.stop()
        autoWatched = null
        mdbRatings?.stop()
        mdbRatings = null
        externalDownloaderLifecycle?.stop()
        externalDownloaderLifecycle = null
        pipSubtitles?.stop()
        pipSubtitles = null
        episodeProgress?.stop()
        episodeProgress = null
        homeRecyclerGuard?.stop()
        homeRecyclerGuard = null
        liveHomeAutoplay?.stop()
        liveHomeAutoplay = null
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
        subtitleSyncRepair?.stop()
        subtitleSyncRepair = null
        homeHero?.stop()
        homeHero = null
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
        httpResponseGuard?.stop()
        httpResponseGuard = null
        nativeEpisodeOverlay?.stop()
        nativeEpisodeOverlay = null
        compactPlayerControls?.stop()
        compactPlayerControls = null
        subtitleRefresh?.stop()
        subtitleRefresh = null
        subtitleSourceObserver?.stop()
        subtitleSourceObserver = null
        nativePanelEnabled = false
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
            val type = fragment.arguments?.getString("url")
                ?.substringAfter("/meta/", "")?.substringBefore('/')
            if (!type.isNullOrBlank() && type != "movie" && type != "series")
                android.util.Log.i("StremioQuickSearchTrace",
                    "phase=ELEVATE_SEARCH_CLICK type=$type displayedTitle=$shown" +
                        " argumentName=$argument query=$title")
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
    private val plotTranslation: () -> ElevatePlotTranslationHook? = { null },
    private val onManualSubtitle: (GeneratorPlayer, SubtitleData?) -> Unit
) :
    Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private var activity: FragmentActivity? = null
    private val screens = LinkedHashMap<GeneratorPlayer, Screen>()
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
        private var translationOwner: ElevatePlotTranslationHook? = null
        private var translationPresentation: ElevatePlotTranslationHook.PlayerPresentation? = null

        fun refreshTranslation() {
            val next = plotTranslation()
            if (translationOwner !== next) {
                translationPresentation?.close()
                translationOwner = next
                translationPresentation = next?.PlayerPresentation(fragment, root)
            }
            translationPresentation?.refresh()
        }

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
            if (!showing) {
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
            refreshTranslation()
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
            ElevatePlayerResizeControl(fragment, root) { host } else null
        private val playerPanel: ElevatePlayerPanel? =
            if (playerPanelEnabled && overlay != null) ElevatePlayerPanel(
                fragment, root, overlay, title, list, { selector }, { openWithoutPause() },
                { subtitle -> onManualSubtitle(fragment, subtitle) }
            ) else null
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

        private var host: PlayerView? = null
        private var callbacks: PlayerView.Callbacks? = null
        private var guardedCallbacks: PlayerView.Callbacks? = null

        private val cardListener = object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                fadeCard(view)
                scheduleOverlayCheck()
                refreshTranslation()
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
            // The native timer dispatches via PlayerView.Callbacks; intercept only its
            // auto-hide event while the native episodes panel is visible.
            val target = runCatching {
                AbstractPlayerFragment::class.java.getDeclaredField("playerHostView")
                    .apply { isAccessible = true }.get(fragment) as? PlayerView
            }.getOrNull() ?: return
            if (target === host && target.callbacks === guardedCallbacks) return
            val original = target.callbacks ?: return
            val guard = object : PlayerView.Callbacks by original {
                override fun onAutoHideUI() {
                    if (overlay?.isShown != true) original.onAutoHideUI()
                }

                override fun onTracksInfoChanged() {
                    original.onTracksInfoChanged()
                    playerPanel?.onTracksChanged()
                }

                override fun playerUpdated(player: Any?) {
                    original.playerUpdated(player)
                    resizeControls?.onVideoChanged()
                    refreshTranslation()
                }

                override fun playerDimensionsLoaded(width: Int, height: Int) {
                    original.playerDimensionsLoaded(width, height)
                    resizeControls?.onVideoChanged()
                }

                override fun nextMirror() {
                    original.nextMirror()
                    playerPanel?.onMirrorChanged()
                }
            }
            if (host?.callbacks === guardedCallbacks) host?.callbacks = callbacks
            host = target
            callbacks = original
            guardedCallbacks = guard
            target.callbacks = guard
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
            if (alreadyShowing) return false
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
            if (!fragment.isResumed || fragment.view !== root) return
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
            refreshTranslation()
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
            translationPresentation?.close()
            translationPresentation = null
            translationOwner = null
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
            if (tree.isAlive) tree.removeOnGlobalLayoutListener(overlayLayout)
            main.removeCallbacks(overlayCheck)
            overlayCheckQueued = false
            if (host?.callbacks === guardedCallbacks) host?.callbacks = callbacks
            host = null
            callbacks = null
            guardedCallbacks = null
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
                    overlay?.isVisible != true) return@post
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
            spinner.minimumHeight = context.dp(44)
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
                override fun getView(
                    position: Int, convertView: View?, parent: ViewGroup
                ): View = TextView(context).apply {
                    text = labels[position]
                    setTextColor(normalTextColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, title?.textSize ?: context.dp(15).toFloat())
                    applyElevateNativeFont(reference = title?.typeface ?: typeface,
                        bold = title?.typeface?.isBold ?: true)
                    gravity = Gravity.CENTER_VERTICAL
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(context.dp(10), 0, context.dp(10), 0)
                    minimumHeight = context.dp(44)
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
                    addView(TextView(context).apply {
                        text = labels[position]
                        setTextColor(normalTextColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, title?.textSize ?: context.dp(15).toFloat())
                        applyElevateNativeFont(reference = title?.typeface ?: typeface,
                        bold = title?.typeface?.isBold ?: true)
                        gravity = Gravity.CENTER_VERTICAL
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, context.dp(48), 1f))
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
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(44)))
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

        private fun renderSeason(focusEpisode: Boolean = true) {
            val season = selectedSeason ?: return
            val visible = fullEpisodes.filter { seasonOf(it) == season }
            val currentId = (model?.state?.generatorState?.meta as? ResultEpisode)?.id
            val currentPosition = visible.indexOfFirst { it.id == currentId }
                .takeIf { it >= 0 } ?: 0
            filteredAdapter?.submitList(visible) {
                if (selectedSeason != season || fragment.view !== root) return@submitList
                refreshTranslation()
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
            (fragment as? GeneratorPlayer)?.let { screens[it]?.removeRemoteGuard() }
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
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { fragment ->
                if (fragment is GeneratorPlayer) fragment.view?.let { watch(fragment, it) }
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(next.supportFragmentManager)
    }

    fun refreshTranslations() {
        screens.values.forEach { it.refreshTranslation() }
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
