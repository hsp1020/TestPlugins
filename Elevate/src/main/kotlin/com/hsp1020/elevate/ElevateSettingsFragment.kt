package com.hsp1020.elevate

import android.graphics.Typeface
import android.graphics.Color
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.Deflater
import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.EditText
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.text.TextWatcher
import android.text.Editable
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import android.widget.Spinner
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.content.ComponentName
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.activity.result.ActivityResultLauncher
import java.util.UUID
import androidx.core.widget.TextViewCompat

internal enum class ElevateFeature(
    val section: String,
    val label: String,
    val description: String
) {
    DETAIL_SEARCH("Navigation & Search", "Native Detail Search",
        "Open CloudStream search from title details."),
    ACTOR_INFORMATION("Navigation & Search", "Actor Information",
        "Show actor details, characters, voice actors, creators and directors."),
    PROVIDER_ORDER("Navigation & Search", "Provider Ordering",
        "Apply saved provider order to Home and Search."),
    LOCALIZED_SEARCH_SUGGESTIONS("Navigation & Search", "Localized Search Suggestions",
        "Show TMDB search suggestions in the app language."),
    ARTWORK_TRAILERS("Home & Library", "Detail Backdrop & Trailer Picker",
        "Keep detail backgrounds and logos visible, and play trailers from a separate picker instead of replacing the artwork."),
    HERO_CAROUSEL("Home & Library", "Hide Home Hero Carousel",
        "Hide the featured Home banner while keeping search and profile controls available."),
    PHONE_HERO_LAYOUT("Home & Library", "Phone Home Hero Layout",
        "Rearrange the phone Home hero artwork, title, ratings and plot. Unavailable when Hide Home Hero Carousel is enabled."),
    LIVE_HOME_AUTOPLAY("Home & Library", "Live Home Autoplay",
        "Play live streams directly from Home."),
    HOME_REPAIR("Home & Library", "Home Poster Refresh",
        "Repair stale Home cards when switching providers."),
    ORIGINAL_THUMBNAIL_RATIOS("Home & Library", "Original Thumbnail Ratios",
        "Preserve landscape thumbnails in Search and Continue Watching; leave YouTube and portrait posters unchanged."),
    WATCH_HISTORY_SYNC("Home & Library", "Watch History Sync",
        "View and edit season-specific watch status, episode progress and ratings on MAL, AniList, Kitsu and Simkl."),
    WATCH_PROGRESS_SYNC("Home & Library", "Watch Progress Sync",
        "Report playback progress and watched history to the configured AIOMetadata addon."),
    METADATA_SWAP("Home & Library", "Metadata Swap",
        "Swap displayed detail metadata from TMDB or an AIOMetadata addon without changing playback and sync data."),
    PLOT_TRANSLATION("Home & Library", "Plot Translation",
        "Translate content descriptions, episode titles and episode descriptions into the app language, retaining original episode titles in parentheses."),
    ENHANCED_RATINGS("Home & Library", "Enhanced Ratings",
        "Show PublicMetaDB ratings on home previews and detail pages, plus IMDb and TMDB episode ratings."),
    EXTERNAL_DOWNLOADS("Home & Library", "External Downloads",
        "Download videos using an external app and recognize downloaded files in CloudStream."),
    LIBRARY_POSTERS("Home & Library", "Custom Posters",
        "Replace library and detail recommendation covers via RPDB, XRDB, OPDB, AIORatings, TOP Posters or EasyRatingsDB."),
    AUTO_MARK_WATCHED("Home & Library", "Auto Mark Episodes Watched at 80%",
        "Mark episodes watched and resume the next episode after 80% playback."),
    EPISODE_PROGRESS("Home & Library", "Episode Progress Indicators",
        "Show watched progress on large episode thumbnails."),
    EPISODE_SPOILERS("Home & Library", "Blur Unwatched Episodes",
        "Blur episode thumbnails until 90% watched or manually marked watched."),
    EPISODE_OVERLAY("Playback & Subtitles", "Player Episode List",
        "Keep playback running when browsing episodes, with a season dropdown and translucent cards."),
    PLAYER_PANEL("Playback & Subtitles", "Unified Player Panel",
        "Browse sources, audio, subtitles and episodes without pausing. Order and auto-select subtitles, and switch supported subtitles without reloading playback."),
    AI_SUMMARY("Playback & Subtitles", "AI Summary",
        "Summarize previous episodes or a selected playback range with the configured AI engine. Runs only on demand."),
    UPSCALING("Playback & Subtitles", "Video Upscaling",
        "Enhance video with real-time GPU upscaling. Select the method in the player. Reopen the video after toggling."),
    SOURCE_ORDERING("Playback & Subtitles", "Source Ordering",
        "Apply CloudStream quality profiles to download, external player and Chromecast source lists."),
    COMPACT_PLAYER_CONTROLS("Playback & Subtitles", "Compact Player Controls",
        "Show compact icon-only player controls when player button names are hidden."),
    ONLINE_SUBTITLES_ENHANCED("Playback & Subtitles", "Online Subtitles Enhanced",
        "Automatically find, rank and cache subtitles from OpenSubtitles, SubDL and SubSource."),
    ANISSIA_SUBTITLES("Playback & Subtitles", "Anissia Subtitles",
        "Automatically add available Korean anime subtitles to the player. Use the Anissia menu for manual downloads."),
    SUBTITLE_TRANSLATION("Playback & Subtitles", "Subtitle Translation",
        "Translate external and embedded text subtitles into the app language."),
    AUTOMATIC_SUBTITLE_SYNC("Playback & Subtitles", "Automatic Subtitle Sync",
        "Align external subtitles across languages using indexed MKV subtitle tracks. Manual timing adjustments still apply."),
    EMBEDDED_SUBTITLES("Playback & Subtitles", "Embedded Subtitle Management",
        "Extract, cache and reuse embedded subtitles across video sources for the same episode."),
    SUBTITLE_LANGUAGE_NAMES("Playback & Subtitles", "Subtitle Language Names",
        "Localize subtitle language names to the app language."),
    AUDIO_TRACKS("Playback & Subtitles", "Automatic Audio Language",
        "Select app-language audio, then the title's original language, then English. Keep the default if none match."),
    SKIP("Playback & Subtitles", "Unified Skip Intervals",
        "Provide skip segments using native timestamps, AniSkip, Anime Skip, IntroDb and TheIntroDB. Configure automatic skipping separately below."),
    OPENING_SKIP_BUTTON("Playback & Subtitles", "Opening Skip Button",
        "Show the opening skip button for TV series."),
    PIP_LIBRARY_BROWSE("Playback & Subtitles", "Browse Library in PiP",
        "Keep native Android PiP playback while browsing CloudStream Home, Search and Library."),
    PIP_BUTTON("Playback & Subtitles", "Picture-in-Picture Button",
        "Show a native-style PiP player button when PiP is enabled in CloudStream."),
    PIP_SUBTITLES("Playback & Subtitles", "PiP Subtitle Styling",
        "Adjust subtitle scale and placement while in Picture-in-Picture."),
    SMI_SUBTITLES("Playback & Subtitles", "SMI/SAMI Subtitles",
        "Convert SAMI subtitles to UTF-8 SRT for playback, Anissia and translation. Reopen the video after changing this setting."),
    SUBTITLE_RETRY("Playback & Subtitles", "Subtitle Referer Retry",
        "Retry selected subtitle downloads after HTTP 403 using the source page or subtitle origin."),
    DOWNLOADED_PLAYER_STABILITY("Stability & Repairs", "Downloaded Player Stability Fix",
        "Restore activity result ownership and release leaked callbacks when the downloaded player closes."),
    BLOCK_DONATION_POPUPS("Stability & Repairs", "Block Donation Popups",
        "Prevent extension donation dialogs from appearing."),
    HTTP_RESPONSE_CLEANUP("Stability & Repairs", "HTTP Response Cleanup",
        "Help prevent network connection leaks."),
    NATIVE_LISTENER_CLEANUP("Stability & Repairs", "List Scroll Listener Cleanup",
        "Prevent scrolling issues caused by duplicate listeners."),
    SUBTITLE_SYNC_REPAIR("Stability & Repairs", "Subtitle Sync List Recovery",
        "Restore missing subtitle sync lists."),
    ASS_DRAWING_FIX("Stability & Repairs", "ASS/SSA Fix",
        "Fix ASS/SSA drawing artifacts and use the selected subtitle font when libass needs a fallback."),
    SRT_LAYOUT_FIX("Stability & Repairs", "SRT Layout Fix",
        "Preserve spacing and blank lines used to position SRT subtitles. Reopen the video after changing this setting.")
}

internal object ElevateFeaturePrefs {
    const val FILE = "ElevateFeatures"
    const val JAVA_ALLOCATION_DIAGNOSTICS = "JAVA_ALLOCATION_DIAGNOSTICS"
    const val WATCH_PROGRESS_SYNC_URL = "WATCH_PROGRESS_SYNC_URL"
    const val METADATA_SWAP_PROVIDER = "METADATA_SWAP_PROVIDER"
    const val PLOT_TRANSLATION_ENGINE = "PLOT_TRANSLATION_ENGINE"
    const val GEMINI_API_KEY = "GEMINI_API_KEY"
    const val ACTOR_TRANSLATION_ENGINE = "ACTOR_TRANSLATION_ENGINE"
    const val SUBTITLE_TRANSLATION_ENGINE = "SUBTITLE_TRANSLATION_ENGINE"
    const val AI_SUMMARY_ENGINE = "AI_SUMMARY_ENGINE"
    const val GPT_API_KEY = "GPT_API_KEY"
    const val METADATA_SWAP_ADDON_URL = "METADATA_SWAP_ADDON_URL"
    fun isSubtitleKey(key: String?) = key == ElevateFeature.SUBTITLE_TRANSLATION.name ||
        key == SUBTITLE_TRANSLATION_ENGINE

    fun defaultEnabled(@Suppress("UNUSED_PARAMETER") feature: ElevateFeature): Boolean = false
    fun enabled(context: Context, feature: ElevateFeature): Boolean {
        val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return preferences.getBoolean(feature.name, defaultEnabled(feature))
    }
}

// Settings-only typography; do not change the shared native font helper or other screens.
internal fun TextView.applyElevateSettingsText(sizeSp: Float, weight: Int = 400, lineHeightSp: Float? = null) {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    val reference = if (modern) Typeface.create(Typeface.DEFAULT, weight, false) else Typeface.DEFAULT
    applyElevateNativeFont(reference = reference, bold = weight >= 700 || (!modern && weight >= 600))
    if (lineHeightSp != null) {
        includeFontPadding = false
        TextViewCompat.setLineHeight(this, (TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, lineHeightSp, resources.displayMetrics
        ) + 0.5f).toInt())
    }
}

private fun View.elevateSettingsDp(value: Int): Int =
    elevateDp(value, resources.displayMetrics.density)

internal const val ELEVATE_SETTINGS_FIELD_HEIGHT_DP = 40
internal const val ELEVATE_SETTINGS_LABEL_GAP_DP = 4
internal const val ELEVATE_SETTINGS_GROUP_GAP_DP = 8

internal fun TextView.applyElevateSettingsField() {
    applyElevateSettingsText(14f)
    minHeight = elevateSettingsDp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)
    minimumHeight = elevateSettingsDp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)
    includeFontPadding = false
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    setPaddingRelative(paddingStart, elevateSettingsDp(3), paddingEnd, elevateSettingsDp(3))
}

/** The same native-font dropdown and background as the Elevate settings dialog. */
internal fun Spinner.useElevateSettingsDropdown(
    context: Context, labels: List<String>, settingsStyle: Boolean = false,
    initialLabel: (() -> String?)? = null
) {
    val surface = context.colorFromAttribute(R.attr.primaryGrayBackground)
    val textColor = context.colorFromAttribute(R.attr.textColor)
    setPopupBackgroundDrawable(ColorDrawable(surface))
    if (settingsStyle) {
        minimumHeight = elevateSettingsDp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)
        setPaddingRelative(paddingStart, 0, paddingEnd, 0)
        // Draw the host's bounded ripple over the entire closed selector, not behind its text.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val attr = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, attr, true) &&
                attr.resourceId != 0) {
                (context.getDrawable(attr.resourceId) as? RippleDrawable)?.let { ripple ->
                    (background?.mutate() as? RippleDrawable)?.setColor(ColorStateList.valueOf(Color.TRANSPARENT))
                    foreground = ripple
                    foregroundGravity = Gravity.FILL
                }
            }
        }
    }
    adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, labels) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getView(position, convertView, parent).also {
                (it as? TextView)?.apply {
                    if (settingsStyle) {
                        applyElevateSettingsField()
                    } else applyElevateNativeFont()
                    setBackgroundColor(if (settingsStyle) Color.TRANSPARENT else surface)
                    setTextColor(textColor)
                    initialLabel?.invoke()?.let { text = it }
                }
            }

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
            super.getDropDownView(position, convertView, parent).also {
                (it as? TextView)?.apply {
                    if (settingsStyle) {
                        applyElevateSettingsText(14f)
                        minHeight = elevateSettingsDp(48)
                    } else applyElevateNativeFont()
                    setBackgroundColor(surface)
                    setTextColor(textColor)
                }
            }
    }
}

// Plugin dialogs must not be restored by the host FragmentManager.
class ElevateSettingsFragment(private val host: FragmentActivity,
                              private val onGptAccountChanged: () -> Unit = {},
                              private val onAntigravityAccountChanged: () -> Unit = {}) {
    private val authScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var dialog: AlertDialog? = null
    private val childDialogs = mutableSetOf<AlertDialog>()
    private var onClosed: (() -> Unit)? = null
    private val closeOnDestroy = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) dismiss()
    }
    private var exportAllocation: ActivityResultLauncher<String>? = null
    private var pendingAllocationExport: Pair<File, File>? = null

    private fun launchAllocationExport(source: Pair<File, File>) {
        if (pendingAllocationExport != null) return
        val app = host.applicationContext
        val launcher = exportAllocation ?: host.activityResultRegistry.register(
            "elevate-allocation-" + UUID.randomUUID(),
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            val selected = pendingAllocationExport
            pendingAllocationExport = null
            if (uri != null && selected != null) exportAllocationZip(app, uri, selected)
        }.also { exportAllocation = it }
        pendingAllocationExport = source
        try {
            launcher.launch(source.first.name.removeSuffix(".perfetto-trace") + ".zip")
        } catch (failure: Exception) {
            pendingAllocationExport = null
            com.lagradost.cloudstream3.CommonActivity.showToast("Export failed: " + failure.javaClass.simpleName, Toast.LENGTH_LONG)
        }
    }

    private fun exportAllocationZip(app: Context, uri: android.net.Uri, source: Pair<File, File>) {
        Thread({
            val result = runCatching {
                val output = app.contentResolver.openOutputStream(uri)
                    ?: error("Destination unavailable")
                ZipOutputStream(output.buffered()).use { zip ->
                    zip.setLevel(Deflater.BEST_SPEED)
                    val files = listOf(source.first, source.second) +
                        listOfNotNull(ElevateJavaAllocationProfile.timingFile(app, source.first))
                    for (file in files) {
                        zip.putNextEntry(ZipEntry(file.name))
                        file.inputStream().buffered().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            Handler(Looper.getMainLooper()).post {
                com.lagradost.cloudstream3.CommonActivity.showToast(if (result.isSuccess) "Perfetto + HPROF ZIP exported"
                    else "Export failed: " + result.exceptionOrNull()?.javaClass?.simpleName, Toast.LENGTH_LONG)
            }
        }, "ElevateJavaAllocExport").start()
    }

    private val initialSubtitleTranslation = ElevateSubtitleTranslation.translationEnabled(host)

    fun show(onDismiss: () -> Unit) {
        if (host.isFinishing || host.isDestroyed || host.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            onDismiss()
            return
        }
        val alert = createDialog()
        dialog = alert
        onClosed = onDismiss
        alert.setOnDismissListener { finish() }
        host.lifecycle.addObserver(closeOnDestroy)
        try {
            alert.show()
            alert.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.apply {
                applyElevateSettingsText(15f, 700)
                minHeight = elevateSettingsDp(48)
            }
        } catch (failure: Exception) {
            dismiss()
            throw failure
        }
    }

    fun dismiss() {
        dialog?.dismiss()
        finish()
    }

    private fun finish() {
        if (dialog == null) return
        dialog = null
        authScope.cancel()
        childDialogs.toList().forEach { it.dismiss() }
        childDialogs.clear()
        exportAllocation?.unregister()
        exportAllocation = null
        pendingAllocationExport = null
        host.lifecycle.removeObserver(closeOnDestroy)
        val callback = onClosed
        onClosed = null
        callback?.invoke()
        if (!host.isFinishing && !host.isDestroyed && host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            initialSubtitleTranslation != ElevateSubtitleTranslation.translationEnabled(host)) {
            AlertDialog.Builder(host).setTitle("Subtitles")
                .setMessage("Restart CloudStream completely to refresh cached subtitles after changing subtitle settings.")
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun showChild(child: AlertDialog) {
        childDialogs.add(child)
        child.setOnDismissListener { childDialogs.remove(child) }
        child.show()
    }

    private fun createDialog(): AlertDialog {
        val ctx = host
        fun dp(value: Int): Int = elevateDp(value, ctx.resources.displayMetrics.density)
        val scroll = ScrollView(ctx).apply {
            isFillViewport = false
            clipToPadding = false
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        scroll.addView(content)
        val preferences = ctx.applicationContext.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
        fun urlInput(key: String, label: String) = EditText(ctx).apply {
            hint = label
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            applyElevateSettingsField()
            setText(preferences.getString(key, "").orEmpty())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    preferences.edit().putString(key, s.toString().trim()).apply()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }

        var phoneHeroSwitch: SwitchCompat? = null
        var phoneHeroLabels: LinearLayout? = null
        fun updatePhoneHeroAvailability() {
            val available = !preferences.getBoolean(ElevateFeature.HERO_CAROUSEL.name, false)
            phoneHeroSwitch?.isEnabled = available
            phoneHeroLabels?.alpha = if (available) 1f else 0.65f
        }
        var savePosterSettings: (() -> Unit)? = null
        val keyInputs = mutableMapOf<String, MutableList<EditText>>()
        val pendingKeys = mutableMapOf<String, String>()
        var updatingKeys = false
        val credentialStores = mutableMapOf<String,android.content.SharedPreferences>()
        fun apiKeyField(keyPreference: String, label: String,
            storage: android.content.SharedPreferences=preferences): View {
            credentialStores[keyPreference]=storage
            val keyInput = EditText(ctx).apply {
                hint = label
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
                applyElevateSettingsField()
                setText(storage.getString(keyPreference, "").orEmpty())
            }
            keyInputs.getOrPut(keyPreference) { mutableListOf() }.add(keyInput)
            keyInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (updatingKeys) return
                    val value = s?.toString().orEmpty()
                    pendingKeys[keyPreference] = value.trim()
                    updatingKeys = true
                    try {
                        keyInputs[keyPreference].orEmpty().filter { it !== keyInput }.forEach { input ->
                            if (input.text.toString() != value) input.setText(value)
                        }
                    } finally { updatingKeys = false }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            return elevateApiKeyField(keyInput)
        }

        fun settingsActionButton() = MaterialButton(
            android.view.ContextThemeWrapper(ctx, R.style.Theme_AlertDialog),
            null, androidx.appcompat.R.attr.buttonBarPositiveButtonStyle
        ).apply {
            isAllCaps = false
            applyElevateSettingsText(15f, 700)
            minHeight = dp(48)
            gravity = Gravity.CENTER
        }

        data class AccountRow(val status: TextView, val auth: MaterialButton, val limit: MaterialButton?)
        data class AccountState(
            var label: String?,
            val rows: MutableList<AccountRow> = mutableListOf(),
            var busy: Boolean = false,
            var quota: String? = null,
            var quotaLoading: Boolean = false,
            var quotaGeneration: Int = 0,
            var quotaJob: kotlinx.coroutines.Job? = null
        )
        val accountStates = mapOf(
            TranslationEngine.GptAccount to AccountState(ElevateGptAuth.accountLabel(host)),
            TranslationEngine.GeminiAccount to AccountState(ElevateAntigravityAuth.accountLabel(host))
        )
        fun accountSupported(engine: TranslationEngine) =
            if (engine == TranslationEngine.GptAccount) ElevateGptAuth.supported else ElevateAntigravityAuth.supported
        fun refreshAccountRows(engine: TranslationEngine) {
            val state = accountStates.getValue(engine)
            state.rows.forEach { (status, button, limit) ->
                status.text = if (!accountSupported(engine)) "Requires Android 6 or later"
                    else state.label?.let { email ->
                        val quota = state.quota ?: if (state.quotaLoading) "Checking limit…" else null
                        "Connected · $email" + (quota?.let { " ($it)" } ?: "")
                    } ?: if (engine == TranslationEngine.GeminiAccount && ElevateAntigravityAuth.configured(host))
                        "Connection unavailable; sign out to reconnect" else "Not connected on this device"
                button.text = if (state.busy) "Please wait…" else if (state.label != null ||
                    (engine == TranslationEngine.GeminiAccount && ElevateAntigravityAuth.configured(host))) "Sign out"
                    else if (engine == TranslationEngine.GptAccount) "Continue with ChatGPT" else "Continue with Google"
                button.isEnabled = accountSupported(engine) && !state.busy
                limit?.apply {
                    visibility = if (state.label != null) View.VISIBLE else View.GONE
                    isEnabled = accountSupported(engine) && !state.busy
                    text = "Check limit"
                }
            }
        }
        fun openGptUsage() {
            val state = accountStates.getValue(TranslationEngine.GptAccount)
            if (state.label == null || state.busy) return
            // SIWC exposes no numeric quota endpoint. Follow its official usage link.
            try {
                host.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://chatgpt.com/settings/usage")))
            } catch (_: Exception) {
                Toast.makeText(ctx, "Could not open ChatGPT usage", Toast.LENGTH_LONG).show()
            }
        }

        // One shared read per dialog/account session; no periodic refresh.
        fun refreshAntigravityQuota() {
            val engine = TranslationEngine.GeminiAccount
            val state = accountStates.getValue(engine)
            if (!authScope.isActive || !accountSupported(engine) || state.label == null ||
                state.busy || state.quotaLoading || state.quota != null) return
            val generation = ++state.quotaGeneration
            state.quotaLoading = true
            refreshAccountRows(engine)
            state.quotaJob = authScope.launch {
                try {
                    val result = ElevateAccountQuota.status(host)
                    if (generation == state.quotaGeneration) state.quota = result
                } finally {
                    if (generation == state.quotaGeneration) {
                        state.quotaLoading = false
                        refreshAccountRows(engine)
                    }
                }
            }
        }
        fun authenticate(engine: TranslationEngine, signOut: Boolean,
                         registration: ElevateGptAuth.Registration? = null) {
            val state = accountStates.getValue(engine)
            if (state.busy) return
            state.busy = true
            ++state.quotaGeneration
            state.quotaJob?.cancel()
            state.quotaJob = null
            state.quota = null
            state.quotaLoading = false
            refreshAccountRows(engine)
            authScope.launch {
                val previouslyConnected = state.label != null
                var succeeded = false
                try {
                    if (engine == TranslationEngine.GptAccount) {
                        if (signOut) {
                            if (!ElevateGptAuth.signOut(host))
                                Toast.makeText(ctx, "Signed out locally; remote revocation not confirmed", Toast.LENGTH_LONG).show()
                        } else ElevateGptAuth.signIn(host, registration)
                    } else {
                        if (signOut) {
                            if (!ElevateAntigravityAuth.signOut(host))
                                Toast.makeText(ctx, "Signed out locally; remote revocation not confirmed", Toast.LENGTH_LONG).show()
                        } else ElevateAntigravityAuth.signIn(host)
                    }
                    succeeded = true
                } catch (cancelled: CancellationException) { throw cancelled }
                  catch (failure: Exception) {
                      val message = if (failure is AccountHttpFailure) "Authorization failed (HTTP ${failure.status})"
                          else if (engine == TranslationEngine.GptAccount) "ChatGPT authorization failed. Check account access and try again."
                          else "Google authorization failed. Check the registered OAuth client, callback and AICode access."
                      Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                  } finally {
                      state.busy = false
                      state.label = if (engine == TranslationEngine.GptAccount) ElevateGptAuth.accountLabel(host)
                          else ElevateAntigravityAuth.accountLabel(host)
                      refreshAccountRows(engine)
                      if (engine == TranslationEngine.GeminiAccount) refreshAntigravityQuota()
                      if (succeeded || previouslyConnected != (state.label != null)) {
                          if (engine == TranslationEngine.GptAccount) onGptAccountChanged()
                          else onAntigravityAccountChanged()
                      }
                  }
            }
        }
        fun accountControls(engine: TranslationEngine): View = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val state = accountStates.getValue(engine)
            val status = TextView(ctx).apply { applyElevateSettingsText(14f, 400, 18f) }
            val button = settingsActionButton().apply {
                setOnClickListener {
                    if (state.label != null || (engine == TranslationEngine.GeminiAccount &&
                        ElevateAntigravityAuth.configured(host))) authenticate(engine, true)
                    else if (engine == TranslationEngine.GeminiAccount) {
                        if (ElevateAntigravityAuth.clientConfigured()) authenticate(engine, false)
                        else Toast.makeText(ctx, "Google OAuth client is not configured", Toast.LENGTH_LONG).show()
                    } else {
                        val registrations = ElevateGptAuth.registrations(host)
                        if (registrations.isEmpty()) authenticate(engine, false)
                        else showChild(AlertDialog.Builder(host).setTitle("Choose ChatGPT account")
                            .setItems((registrations.map { it.label } + "Use another account").toTypedArray()) { _, index ->
                                authenticate(engine, false, registrations.getOrNull(index))
                            }.setNegativeButton(android.R.string.cancel, null).create())
                    }
                }
            }
            val limit = if (engine == TranslationEngine.GptAccount) settingsActionButton().apply {
                minWidth = 0
                minimumWidth = 0
                setOnClickListener { openGptUsage() }
            } else null
            state.rows.add(AccountRow(status, button, limit))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                limit?.let {
                    addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
                }
            })
            addView(button, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) })
            refreshAccountRows(engine)
        }
        ElevateFeature.entries.groupBy { it.section }.forEach { (section, features) ->
            content.addView(TextView(ctx).apply {
                text = section
                applyElevateSettingsText(18f, 700, 22f)
                setPadding(0, dp(16), 0, dp(8))
            })
            features.forEach { feature ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPaddingRelative(dp(12), dp(8), 0, dp(8))
                }
                val labels = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                }
                labels.addView(TextView(ctx).apply {
                    text = feature.label
                    applyElevateSettingsText(16f, 500, 20f)
                })
                labels.addView(TextView(ctx).apply {
                    text = feature.description
                    applyElevateSettingsText(13f, 400, 17f)
                    alpha = 0.80f
                    setPadding(0, dp(2), 0, 0)
                })
                row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (feature == ElevateFeature.PHONE_HERO_LAYOUT) phoneHeroLabels = labels
                val posterControls = if (feature == ElevateFeature.LIBRARY_POSTERS) {
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPaddingRelative(dp(24), 0, 0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP))
                    }
                } else null
                val skipControls = if (feature == ElevateFeature.SKIP) {
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPaddingRelative(dp(24), 0, 0, dp(2))
                        // Automatic skipping only controls seeking; manual native buttons stay enabled.
                        addView(TextView(ctx).apply {
                            text = "Automatic Skipping"
                            applyElevateSettingsText(15f, 600, 19f)
                            setPadding(0, dp(10), 0, dp(5))
                        })
                        // Keep existing preference keys, only match Nuvio's labels and descriptions.
                        val skipItems = listOf(
                            Triple(
                                "AUTO_SKIP_OPENING",
                                "Intro / Opening",
                                "Skip intros and anime openings automatically."
                            ),
                            Triple(
                                "AUTO_SKIP_RECAP",
                                "Recap",
                                "Skip recap segments automatically."
                            ),
                            Triple(
                                "AUTO_SKIP_ENDING",
                                "Outro / Ending",
                                "Skip outros and anime endings automatically."
                            ),
                            Triple(
                                "AUTO_SKIP_MOVIE_CREDITS",
                                "End Credits",
                                "Skip movie credits, keeping post-credits scenes."
                            )
                        )
                        for ((key, title, description) in skipItems) {
                            val itemRow = LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                minimumHeight = dp(48)
                                setPaddingRelative(dp(12), dp(6), 0, dp(6))
                            }
                            val itemLabels = LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                            }
                            itemLabels.addView(TextView(ctx).apply {
                                text = title
                                applyElevateSettingsText(14f, 400, 18f)
                            })
                            itemLabels.addView(TextView(ctx).apply {
                                text = description
                                applyElevateSettingsText(13f, 400, 17f)
                                alpha = 0.80f
                                setPadding(0, dp(2), 0, 0)
                            })
                            itemRow.addView(
                                itemLabels,
                                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            )
                            itemRow.addView(SwitchCompat(ctx).apply {
                                contentDescription = title
                                isChecked = preferences.getBoolean(key, false)
                                setOnCheckedChangeListener { _, checked ->
                                    preferences.edit().putBoolean(key, checked).apply()
                                }
                            }, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = dp(12) })
                            addView(itemRow, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ))
                        }
                    }
                } else null
                val progressControls = if (feature == ElevateFeature.WATCH_PROGRESS_SYNC) {
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPaddingRelative(dp(24), 0, 0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP))
                        addView(urlInput(ElevateFeaturePrefs.WATCH_PROGRESS_SYNC_URL, "AIOMetadata Addon URL"),
                            LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)
                        ))
                    }
                } else null
                val metadataControls = if (feature == ElevateFeature.METADATA_SWAP) {
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPaddingRelative(dp(24), 0, 0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP))
                        val addonInput = urlInput(ElevateFeaturePrefs.METADATA_SWAP_ADDON_URL, "AIOMetadata manifest.json URL")
                        addView(Spinner(ctx).apply {
                            useElevateSettingsDropdown(ctx, listOf("TMDB", "Aiometadata Addon"), settingsStyle = true)
                            val selected = preferences.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB")
                            setSelection(if (selected == "AIO") 1 else 0)
                            addonInput.visibility = if (selected == "AIO") View.VISIBLE else View.GONE
                            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                                override fun onItemSelected(parent: AdapterView<*>?, view: View?,
                                    position: Int, id: Long) {
                                    val provider = if (position == 1) "AIO" else "TMDB"
                                    addonInput.visibility = if (position == 1) View.VISIBLE else View.GONE
                                    if (preferences.getString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, "TMDB") != provider)
                                        preferences.edit().putString(ElevateFeaturePrefs.METADATA_SWAP_PROVIDER, provider).apply()
                                }
                            }
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)))
                        addView(addonInput, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)
                        ).apply { topMargin = dp(ELEVATE_SETTINGS_GROUP_GAP_DP) })
                    }
                } else null
                val translationControls = if (feature == ElevateFeature.PLOT_TRANSLATION ||
                    feature == ElevateFeature.ACTOR_INFORMATION || feature == ElevateFeature.SUBTITLE_TRANSLATION ||
                    feature == ElevateFeature.AI_SUMMARY) {
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPaddingRelative(dp(24), 0, 0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP))
                        val actor = feature == ElevateFeature.ACTOR_INFORMATION
                        val subtitle = feature == ElevateFeature.SUBTITLE_TRANSLATION
                        val summary = feature == ElevateFeature.AI_SUMMARY
                        val enginePreference = when {
                            summary -> ElevateFeaturePrefs.AI_SUMMARY_ENGINE
                            subtitle -> ElevateFeaturePrefs.SUBTITLE_TRANSLATION_ENGINE
                            actor -> ElevateFeaturePrefs.ACTOR_TRANSLATION_ENGINE
                            else -> ElevateFeaturePrefs.PLOT_TRANSLATION_ENGINE
                        }
                        val engines = when {
                            summary -> ElevateSummary.engines
                            subtitle -> ElevateSubtitleTranslation.engines
                            else -> TranslationEngine.options(actor)
                        }
                        fun selectedEngine(): TranslationEngine {
                            val value = preferences.getString(enginePreference, null)
                            return when {
                                summary -> ElevateSummary.engineFromPreference(value)
                                subtitle -> ElevateSubtitleTranslation.engineFromPreference(value)
                                else -> TranslationEngine.fromPreference(value, actor)
                            }
                        }
                        val selected = selectedEngine()
                        addView(TextView(ctx).apply {
                            text = if (summary) "AI Provider" else "Translator"
                            applyElevateSettingsText(14f, 400, 18f)
                            setPadding(0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP), 0, dp(ELEVATE_SETTINGS_LABEL_GAP_DP))
                        })
                        val geminiField = apiKeyField(ElevateFeaturePrefs.GEMINI_API_KEY, "Gemini API Key")
                        val gptField = apiKeyField(ElevateFeaturePrefs.GPT_API_KEY, "OpenAI API Key")
                        val account = accountControls(TranslationEngine.GptAccount)
                        val googleAccount = accountControls(TranslationEngine.GeminiAccount)
                        fun updateAuthFields(engine: TranslationEngine) {
                            geminiField.visibility = if (engine == TranslationEngine.Gemini) View.VISIBLE else View.GONE
                            gptField.visibility = if (engine == TranslationEngine.GptApi) View.VISIBLE else View.GONE
                            account.visibility = if (engine == TranslationEngine.GptAccount) View.VISIBLE else View.GONE
                            googleAccount.visibility = if (engine == TranslationEngine.GeminiAccount) View.VISIBLE else View.GONE
                        }
                        updateAuthFields(selected)
                        addView(Spinner(ctx).apply {
                            useElevateSettingsDropdown(ctx, engines.map { it.label }, settingsStyle = true)
                            setSelection(engines.indexOf(selected))
                            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                                override fun onItemSelected(parent: AdapterView<*>?, view: View?,
                                    position: Int, id: Long) {
                                    val engine = engines[position]
                                    updateAuthFields(engine)
                                    if (selectedEngine() != engine)
                                        preferences.edit().putString(enginePreference, engine.name).apply()
                                }
                            }
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)))
                        listOf(geminiField, gptField).forEach { field ->
                            addView(field, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP)
                            ).apply { topMargin = dp(ELEVATE_SETTINGS_GROUP_GAP_DP) })
                        }
                        listOf(account, googleAccount).forEach { controls ->
                            addView(controls, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(ELEVATE_SETTINGS_GROUP_GAP_DP) })
                        }
                    }
                } else null
                val externalControls = if (feature == ElevateFeature.EXTERNAL_DOWNLOADS) {
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPaddingRelative(dp(24), 0, 0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP))
                        addView(TextView(ctx).apply {
                            text = "Download App"
                            applyElevateSettingsText(14f, 400, 18f)
                            setPadding(0, dp(ELEVATE_SETTINGS_GROUP_GAP_DP), 0, dp(ELEVATE_SETTINGS_LABEL_GAP_DP))
                        })
                        val apps = listOf(
                            Triple("1DM", "idm.internet.download.manager", "idm.internet.download.manager.Downloader"),
                            Triple("1DM+", "idm.internet.download.manager.plus", "idm.internet.download.manager.Downloader"),
                            Triple("1DM Lite", "idm.internet.download.manager.adm.lite", "idm.internet.download.manager.Downloader"),
                            Triple("ADM", "com.dv.adm", "com.dv.adm.AEditor")
                        )
                        val activePackage = ComponentName.unflattenFromString(
                            ExternalDownloads.selected(ctx)?.component.orEmpty()
                        )?.packageName
                        var unselected = apps.none { it.second == activePackage }
                        val selectorRow = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        selectorRow.addView(object : Spinner(ctx) {
                            private var openedByUser = false
                            override fun performClick(): Boolean {
                                openedByUser = true
                                return super.performClick()
                            }
                            override fun setSelection(position: Int) {
                                // Ignore Android's automatic first-row selection on initial layout.
                                if (!openedByUser || position !in apps.indices) {
                                    super.setSelection(position)
                                    return
                                }
                                val (label, pkg, component) = apps[position]
                                openedByUser = false
                                if (!ExternalDownloads.isInstalled(ctx, pkg)) {
                                    val previous = ComponentName.unflattenFromString(
                                        ExternalDownloads.selected(ctx)?.component.orEmpty()
                                    )?.packageName
                                    val previousIndex = apps.indexOfFirst { it.second == previous }
                                    unselected = previousIndex < 0
                                    super.setSelection(previousIndex.coerceAtLeast(0))
                                    (adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
                                    com.lagradost.cloudstream3.CommonActivity.showToast("Please install $label.", Toast.LENGTH_LONG)
                                    return
                                }
                                super.setSelection(position)
                                ExternalDownloads.select(
                                    ctx, ExternalDownloads.App(
                                        ComponentName(pkg, component).flattenToString(), label, "direct"
                                    )
                                )
                                unselected = false
                                (adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
                            }
                        }.apply {
                            useElevateSettingsDropdown(ctx, apps.map { it.first }, settingsStyle = true) {
                                if (unselected) "Select app" else null
                            }
                            setSelection(apps.indexOfFirst { it.second == activePackage }.coerceAtLeast(0))
                        }, LinearLayout.LayoutParams(
                            0, dp(ELEVATE_SETTINGS_FIELD_HEIGHT_DP), 1f
                        ))
                        selectorRow.addView(settingsActionButton().apply {
                            text = "Sync Download Files"
                            setOnClickListener { ExternalDownloads.syncNow(ctx.applicationContext) }
                        }, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(10) })
                        addView(selectorRow)
                    }
                } else null
                val onlineControls = if (feature==ElevateFeature.ONLINE_SUBTITLES_ENHANCED)
                    apiKeyField(OnlineSubtitleResolver.SUBSOURCE_KEY,"SubSource API Key (optional)",
                        ctx.getSharedPreferences(OnlineSubtitleResolver.AUTH_PREFS,Context.MODE_PRIVATE)) else null
                row.addView(SwitchCompat(ctx).apply {
                    isChecked = ElevateFeaturePrefs.enabled(ctx, feature)
                    contentDescription = feature.label
                    if (feature == ElevateFeature.PHONE_HERO_LAYOUT) {
                        phoneHeroSwitch = this
                        updatePhoneHeroAvailability()
                    }
                    onlineControls?.visibility = if (isChecked) View.VISIBLE else View.GONE
                    posterControls?.visibility = if (isChecked) android.view.View.VISIBLE else android.view.View.GONE
                    skipControls?.visibility = if (isChecked) android.view.View.VISIBLE else android.view.View.GONE
                    externalControls?.visibility = if (isChecked) android.view.View.VISIBLE else android.view.View.GONE
                    progressControls?.visibility = if (isChecked) android.view.View.VISIBLE else android.view.View.GONE

                    metadataControls?.visibility = if (isChecked) View.VISIBLE else View.GONE
                    translationControls?.visibility = if (isChecked) View.VISIBLE else View.GONE
                    setOnCheckedChangeListener { _, checked ->
                        preferences.edit().putBoolean(feature.name, checked).apply()
                        if (feature == ElevateFeature.HERO_CAROUSEL) updatePhoneHeroAvailability()
                        onlineControls?.visibility = if (checked) View.VISIBLE else View.GONE
                        posterControls?.visibility =
                            if (checked) android.view.View.VISIBLE else android.view.View.GONE
                        skipControls?.visibility =
                            if (checked) android.view.View.VISIBLE else android.view.View.GONE
                        externalControls?.visibility =
                            if (checked) android.view.View.VISIBLE else android.view.View.GONE
                        progressControls?.visibility =
                            if (checked) android.view.View.VISIBLE else android.view.View.GONE
                        metadataControls?.visibility = if (checked) View.VISIBLE else View.GONE
                        translationControls?.visibility = if (checked) View.VISIBLE else View.GONE
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
                content.addView(row)
                onlineControls?.let { content.addView(it) }
                progressControls?.let { content.addView(it) }
                metadataControls?.let { content.addView(it) }
                translationControls?.let { content.addView(it) }
                externalControls?.let { content.addView(it) }
                skipControls?.let { content.addView(it) }
                posterControls?.let { container ->
                    savePosterSettings = LibraryPosterPrefs.controls(ctx, container, ::dp)
                    content.addView(container)
                }
            }
        }
        // Manual diagnostics are a UI-only preference; changing it must not restart playback hooks.
        val allocationControls = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(24), 0, 0, dp(8))
            visibility = if (preferences.getBoolean(ElevateFeaturePrefs.JAVA_ALLOCATION_DIAGNOSTICS, false))
                View.VISIBLE else View.GONE
        }
        val allocationStatus = TextView(ctx).apply {
            text = if (allocationControls.visibility == View.VISIBLE)
                ElevateJavaAllocationProfile.statusText() else ""
            applyElevateSettingsText(13f, 400, 17f)
        }
        val allocationRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPaddingRelative(dp(12), dp(8), 0, dp(8))
        }
        val allocationLabels = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        allocationLabels.addView(TextView(ctx).apply {
            text = "Java Allocation & Memory Diagnostics"
            applyElevateSettingsText(16f, 500, 20f)
        })
        allocationLabels.addView(TextView(ctx).apply {
            text = "Manually capture Perfetto and HPROF diagnostics on Android 15+."
            applyElevateSettingsText(13f, 400, 17f)
            alpha = 0.80f
            setPadding(0, dp(2), 0, 0)
        })
        allocationRow.addView(allocationLabels,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        allocationRow.addView(SwitchCompat(ctx).apply {
            contentDescription = "Java Allocation & Memory Diagnostics"
            isChecked = allocationControls.visibility == View.VISIBLE
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(ElevateFeaturePrefs.JAVA_ALLOCATION_DIAGNOSTICS, checked).apply()
                allocationControls.visibility = if (checked) View.VISIBLE else View.GONE
                if (checked) allocationStatus.text = ElevateJavaAllocationProfile.statusText()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        content.addView(allocationRow)
        content.addView(allocationControls)
        allocationControls.addView(TextView(ctx).apply {
            text = "Start the 10-minute allocation sampling, reproduce the issue, " +
                "then press Stop or let recording finish automatically. A Java heap " +
                "dump may pause the app. Export both files and timing notes together as one ZIP."
            applyElevateSettingsText(13f, 400, 17f)
            alpha = 0.80f
            setPadding(0, 0, 0, dp(6))
        })
        allocationControls.addView(allocationStatus)
        fun allocationButton(title: String, action: () -> Unit) {
            allocationControls.addView(settingsActionButton().apply {
                text = title
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            })
        }
        allocationButton("Start Java allocation profile (600s)") {
            val result = ElevateJavaAllocationProfile.start(ctx.applicationContext)
            allocationStatus.text = result
            com.lagradost.cloudstream3.CommonActivity.showToast(result, Toast.LENGTH_LONG)
            if (result.startsWith("Recording requested")) dismiss()
        }
        allocationButton("Stop / save Perfetto + HPROF") {
            val result = ElevateJavaAllocationProfile.stop(ctx.applicationContext)
            allocationStatus.text = result
            com.lagradost.cloudstream3.CommonActivity.showToast(result, Toast.LENGTH_LONG)
        }
        allocationButton("Export Perfetto + HPROF ZIP") {
            val sessions = ElevateJavaAllocationProfile.completedSessions(ctx)
            if (sessions.isEmpty()) {
                com.lagradost.cloudstream3.CommonActivity.showToast("No complete pair yet. Check profiling status.", Toast.LENGTH_LONG)
            } else {
                AlertDialog.Builder(ctx)
                    .setTitle("Choose memory diagnostic session")
                    .setItems(sessions.map { it.first.name.removeSuffix(".perfetto-trace") }.toTypedArray()) { _, index ->
                        launchAllocationExport(sessions[index])
                    }.create().also(::showChild)
            }
        }
        allocationButton("Refresh profiling status") {
            allocationStatus.text = ElevateJavaAllocationProfile.statusText()
        }
        allocationButton("Delete saved profiling files") {
            AlertDialog.Builder(ctx)
                .setTitle("Delete saved profiling files?")
                .setMessage("Delete all saved Perfetto, HPROF, timing notes and temporary profiling files? This cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    val result = ElevateJavaAllocationProfile.deleteSavedProfiles(ctx.applicationContext)
                    allocationStatus.text = result
                    com.lagradost.cloudstream3.CommonActivity.showToast(result, Toast.LENGTH_LONG)
                }.create().also(::showChild)
        }
        return AlertDialog.Builder(ctx)
            .setTitle("Elevate Settings")
            .setCustomTitle(TextView(ctx).apply {
                text = "Elevate Settings"
                applyElevateSettingsText(20f, 500)
                setPaddingRelative(dp(8), dp(20), dp(20), dp(4))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isAccessibilityHeading = true
            })
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                savePosterSettings?.invoke()
                pendingKeys.entries.groupBy { credentialStores[it.key] ?: preferences }.forEach { (storage, entries) ->
                    storage.edit().apply { entries.forEach { putString(it.key,it.value) } }.apply()
                }
            }
            .create().also { alert ->
                alert.setOnShowListener { refreshAntigravityQuota() }
            }
    }
}

