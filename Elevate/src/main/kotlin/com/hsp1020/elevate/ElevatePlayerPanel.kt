package com.hsp1020.elevate

import android.graphics.Color
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.view.Gravity
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.text.TextWatcher
import android.text.Editable
import android.text.TextUtils
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import android.util.TypedValue
import androidx.preference.PreferenceManager
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.media3.common.Player
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.addAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.getAniListId
import com.lagradost.cloudstream3.LoadResponse.Companion.getImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.getMalId
import com.lagradost.cloudstream3.LoadResponse.Companion.getTMDbId
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleSearch
import com.lagradost.cloudstream3.ui.player.DownloadFileGenerator
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showDialog
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.CustomDecoder.Companion.updateForcedEncoding
import com.lagradost.cloudstream3.ui.player.source_priority.LinkSource
import com.lagradost.cloudstream3.ui.player.source_priority.QualityProfileDialog
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.ui.player.VideoTrack
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.SubtitleOffsetItemAdapter
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import java.text.Normalizer

internal const val ELEVATE_PLAYER_HEADER_DP = 36

/** Context-aware tabs in the existing native right-side episode overlay. */
internal class ElevatePlayerPanel(
    private val fragment: GeneratorPlayer,
    private val root: View,
    private val overlay: LinearLayout,
    private val episodeTitle: TextView?,
    private val episodeList: RecyclerView?,
    private val seasonSelector: () -> View?,
    private val openNative: () -> Boolean,
    private val onManualSubtitle: (Int, SubtitleData?) -> Unit,
    private val presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?
) {
    enum class Tab { SOURCES, AUDIO, SUBTITLES, EPISODES }
    private data class Row(val label: String, val action: () -> Unit,
        val refresh: ((ImageButton) -> Unit)? = null, val retranslate: ((ImageButton) -> Unit)? = null,
        val richText: Boolean = false, val selected: Boolean = false,
        val header: Boolean = false, val refreshUrl: String? = null)
    private val ctx = overlay.context
    private var restoreNativeSpeedup: (() -> Unit)? = null
    private val dp: (Int) -> Int = { (it * ctx.resources.displayMetrics.density + .5f).toInt() }
    private val textColor = episodeTitle?.currentTextColor ?: Color.WHITE
    private val tvControls = isLayout(TV or EMULATOR)
    private fun View.enableTvFocus() {
        if (!tvControls) return
        isFocusable = true
        isFocusableInTouchMode = true
        if (foreground == null) foreground =
            androidx.appcompat.content.res.AppCompatResources.getDrawable(
                ctx, R.drawable.outline_drawable_forced
            )
    }
    private val standardTextColor by lazy {
        (LayoutInflater.from(ctx).inflate(R.layout.sort_bottom_single_choice, null, false) as TextView).textColors
    }
    private var chosenLink: VideoLink? = null
    private var chosenVideo: VideoTrack? = null
    private var nativeWidth = overlay.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT
    private val vm = ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]
    private data class OfflineEpisode(val index: Int, val file: ExtractorUri)
    private fun downloadedEpisodes(): List<OfflineEpisode> =
        if (vm.generator !is DownloadFileGenerator ||
            (vm.state.generatorState?.meta as? ExtractorUri)?.tvType?.isMovieType() == true)
            emptyList()
        else vm.state.generatorState?.allMeta.orEmpty().mapIndexedNotNull { index, meta ->
            (meta as? ExtractorUri)?.let { OfflineEpisode(index, it) }
        }.takeIf { it.size > 1 }.orEmpty()

    private var offlineRows = emptyList<OfflineEpisode>()
    private class OfflineHolder(val label: TextView) : RecyclerView.ViewHolder(label)
    private val offlineAdapter = object : RecyclerView.Adapter<OfflineHolder>() {
        override fun getItemCount() = offlineRows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): OfflineHolder {
            val label = TextView(ctx).apply {
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(12), 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                applyElevateNativeFont()
                enableTvFocus()
            }
            return OfflineHolder(label)
        }
        override fun onBindViewHolder(holder: OfflineHolder, position: Int) {
            val row = offlineRows[position]
            val file = row.file
            val number = if (file.episode != null)
                "S%02dE%02d".format(file.season ?: 1, file.episode) else ""
            holder.label.text = listOf(number, file.name).filter { it.isNotBlank() }
                .joinToString("  ·  ")
            val current = row.index == vm.state.generatorState?.index
            holder.label.alpha = if (current) 1f else .75f
            holder.label.setOnClickListener {
                if (row.index == vm.state.generatorState?.index) return@setOnClickListener
                fragment.releasePlayer()
                overlay.visibility = View.GONE
                vm.loadThisEpisode(row.index)
            }
        }
    }
    private val offlineEpisodeList = RecyclerView(ctx).apply {
        layoutManager = LinearLayoutManager(ctx)
        adapter = offlineAdapter
        visibility = View.GONE
    }
    private fun renderOfflineEpisodes() {
        offlineRows = downloadedEpisodes().sortedWith(
            compareBy<OfflineEpisode> { it.file.season ?: 0 }
                .thenBy { it.file.episode ?: 0 }.thenBy { it.index }
        )
        offlineAdapter.notifyDataSetChanged()
        val selected = offlineRows.indexOfFirst { it.index == vm.state.generatorState?.index }
        if (selected >= 0) offlineEpisodeList.scrollToPosition(selected)
    }
    private val tabs = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    private val buttons = LinkedHashMap<Tab, TextView>()
    private val filters = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val groupScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(filters)
    }
    // Keep the native profile selector while centering its label independently of the settings icon.
    private val panelHeaderHeight = dp(ELEVATE_PLAYER_HEADER_DP)
    private val sourceProfileButton = TextView(ctx).apply {
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        applyElevateNativeFont()
        gravity = Gravity.CENTER
        setPadding(dp(10), 0, dp(10), 0)
        minimumHeight = panelHeaderHeight
        setOnClickListener { showQualityProfiles() }
        enableTvFocus()
    }
    private val sourceSettingsButton = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_outline_settings_24)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(6), dp(10), dp(6))
        foreground = androidx.appcompat.content.res.AppCompatResources.getDrawable(
            ctx, R.drawable.outline_drawable_forced
        )
        contentDescription = "Source profile settings"
        setOnClickListener { showQualityProfiles() }
        enableTvFocus()
    }
    private val sourceActions = FrameLayout(ctx).apply {
        visibility = View.GONE
        addView(sourceProfileButton, FrameLayout.LayoutParams(-2, panelHeaderHeight, Gravity.CENTER))
        addView(sourceSettingsButton, FrameLayout.LayoutParams(
            dp(44), panelHeaderHeight, Gravity.END or Gravity.CENTER_VERTICAL
        ))
    }
    private val rows = ArrayList<Row>()
    private var pendingRefreshRebindUrl: String? = null
    private var refreshRebindPosted = false
    private var pendingSubtitleUrl: String? = null
    private var pendingSubtitleInstance = -1
    private val list = ListView(ctx).apply {
        choiceMode = AbsListView.CHOICE_MODE_NONE
        divider = null
        if (tvControls) {
            isFocusable = true
            isFocusableInTouchMode = true
            setSelector(R.drawable.outline_drawable_forced)
            setDrawSelectorOnTop(true)
        }
    }
    private fun scheduleRefreshRebind(url: String) {
        pendingRefreshRebindUrl = url
        if (refreshRebindPosted) return
        refreshRebindPosted = true
        subtitleOptions.post {
            refreshRebindPosted = false
            pendingRefreshRebindUrl?.let {
                pendingRefreshRebindUrl = null
                rebindVisibleRefreshButton(it)
            }
        }
    }

    private fun rebindVisibleRefreshButton(url: String) {
        for (index in 0 until subtitleOptions.childCount) {
            val row = subtitleOptions.getChildAt(index) as? LinearLayout ?: continue
            val button = row.getChildAt(2) as? ImageButton ?: continue
            if (button.tag != url || button.visibility != View.VISIBLE) continue
            if (subtitleOptions.isAttachedToWindow && row.isAttachedToWindow &&
                button.isAttachedToWindow && button.isShown) {
                val hook = ElevateSubtitleHook.active()
                hook?.syncPanelRefreshButton(url, button)
                val label = row.getChildAt(1) as? TextView
                val original = label?.tag as? CharSequence
                if (label != null && original != null) {
                    label.text = hook?.extractionLabel(url, original) ?: original
                    OnlineSubtitleIcons.bind(label, url.takeIf { OnlineSubtitleResolver.enabled(ctx) }
                        ?.let { ElevateSubtitleCacheHook.onlineInfo(ctx, it) })
                }
            }
        }
    }

    private fun styleRow(text: TextView, selected: Boolean, header: Boolean = false,
                         highlighted: Boolean = false) {
        // CheckLabel defines drawableStartCompat (24dp) plus a drawable gap.
        // Clear it and reserve the checkmark in an independent fixed-width view.
        text.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, null, null)
        text.compoundDrawablePadding = 0
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        text.applyElevateNativeFont(reference = buttons.values.firstOrNull()?.typeface ?: text.typeface,
            bold = true)
        text.setPadding(0, dp(2), 0, dp(2))
        text.minHeight = 0
        text.includeFontPadding = false
        text.gravity = if (header) Gravity.CENTER else Gravity.CENTER_VERTICAL
        text.setTextColor(if (selected) ColorStateList.valueOf(Color.WHITE) else standardTextColor)
        text.isActivated = highlighted
        text.isSelected = false
    }

    private fun bindRow(
        reuse: View?, parent: ViewGroup, position: Int, label: CharSequence, checked: Boolean,
        compact: Boolean, refresh: ((ImageButton) -> Unit)? = null,
        refreshUrl: String? = null,
        highlighted: Boolean = false
    ): View {
        val row = (reuse as? LinearLayout)?.takeIf { it.childCount == 3 }
            ?: LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_baseline_check_24_listview)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                }, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(LayoutInflater.from(ctx).inflate(
                    R.layout.sort_bottom_single_choice, this, false
                ), LinearLayout.LayoutParams(0, -2, 1f))
                addView(ImageButton(ctx).apply {
                    setImageResource(android.R.drawable.ic_popup_sync)
                    contentDescription = "Translate subtitle"
                    background = null
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    isFocusable = false
                    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                        override fun onViewAttachedToWindow(view: View) {
                            (view.tag as? String)?.let { url ->
                                if (view.isShown)
                                    ElevateSubtitleHook.active()?.syncPanelRefreshButton(url, view as ImageButton)
                            }
                        }
                        override fun onViewDetachedFromWindow(view: View) {
                            ElevateSubtitleHook.active()?.releasePanelRefreshButton(view as ImageButton)
                        }
                    })
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
            }
        val height = if (compact) dp(48) else -2
        row.layoutParams = if (parent is RecyclerView) RecyclerView.LayoutParams(-1, height)
            else AbsListView.LayoutParams(-1, height)
        row.minimumHeight = if (compact || tab == Tab.SUBTITLES) dp(48) else dp(28)
        if (parent is RecyclerView) row.enableTvFocus()
        (row.getChildAt(0) as ImageView).apply {
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            visibility = if (checked) View.VISIBLE else View.INVISIBLE
        }
        (row.getChildAt(1) as TextView).apply {
            tag = label
            text = refreshUrl?.let { ElevateSubtitleHook.active()?.extractionLabel(it, label) } ?: label
            styleRow(this, checked, highlighted = highlighted)
            OnlineSubtitleIcons.bind(this,refreshUrl?.takeIf { OnlineSubtitleResolver.enabled(ctx) }
                ?.let { ElevateSubtitleCacheHook.onlineInfo(ctx,it) })
            maxLines = if (compact) 2 else Int.MAX_VALUE
            ellipsize = if (compact) TextUtils.TruncateAt.END else null
            // ListView handles selection; detached recycled child views cannot post clicks.
            setOnClickListener(null)
            isClickable = false
            isFocusable = false
        }
        (row.getChildAt(2) as ImageButton).apply {
            visibility = if (refresh != null) View.VISIBLE else View.GONE
            tag = refreshUrl
            isEnabled = refresh != null
            // The owning adapter installs actions after binding the current row.
            setOnTouchListener(null)
            setOnClickListener(null)
            setOnLongClickListener(null)
            // Only real attached RecyclerView subtitle actions need D-pad focus.
            isFocusable = false
            if (tvControls && refresh != null && parent is RecyclerView) enableTvFocus()
            isClickable = false
            isLongClickable = false
            if (refresh != null && refreshUrl != null) {
                ElevateSubtitleHook.active()?.applyTranslationIcon(this)
                ElevateSubtitleHook.active()?.syncPanelRefreshButton(refreshUrl, this)
            } else {
                ElevateSubtitleHook.active()?.releasePanelRefreshButton(this)
            }
        }
        return row
    }

    private val adapter = object : ArrayAdapter<Row>(ctx, android.R.layout.simple_list_item_1, rows) {
        override fun isEnabled(position: Int): Boolean = getItem(position)?.header != true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val value = getItem(position) ?: return View(ctx)
            if (value.header) {
                val text = (convertView as? TextView)
                    ?: (LayoutInflater.from(ctx).inflate(
                        R.layout.sort_bottom_single_choice, parent, false
                    ) as TextView)
                text.text = value.label
                styleRow(text, false, true)
                text.minHeight = if (value.label.isEmpty()) dp(48) else panelHeaderHeight
                return text
            }
            return bindRow(convertView, parent, position,
                if (value.richText) value.label.html() else value.label,
                value.selected, false, value.refresh,
                value.refreshUrl)
        }
    }
    private data class LanguageRow(val label: CharSequence, val action: (() -> Unit)? = null)
    private var visibleImports = emptyList<LanguageRow>()
    private val languageAdapter = object : ArrayAdapter<LanguageRow>(
        ctx, R.layout.sort_bottom_single_choice, ArrayList()
    ) {
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (getItem(position)?.action != null) 1 else 0

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = getItem(position) ?: return View(ctx)
            if (item.action != null) return bindImportRow(convertView, item.label)
            val selectedUrl = visibleSubtitleUrl()
            val checked = if (position == 0) selectedUrl == null
                else subtitleGroups.getOrNull(position - 1)?.second?.any {
                    it.url == selectedUrl
                } == true
            return bindRow(convertView, parent, position, item.label,
                checked, compact = true, highlighted = position == selectedGroup)
        }
    }
    private var subtitleGroups = emptyList<Pair<String, List<SubtitleData>>>()
    private var selectedGroup = 0
    private var browsingSubtitleGroup = false
    private val languageList = ListView(ctx).apply {
        choiceMode = AbsListView.CHOICE_MODE_NONE
        divider = null
        adapter = languageAdapter
        setOnItemClickListener { _, _, position, _ ->
            val item = languageAdapter.getItem(position) ?: return@setOnItemClickListener
            item.action?.let {
                it()
                return@setOnItemClickListener
            }
            selectedGroup = position
            languageAdapter.notifyDataSetChanged()
            if (position == 0) setSubtitle(null)
            else {
                browsingSubtitleGroup = true
                renderSubtitleOptions()
            }
        }
    }
    private class SubtitleOptionHolder(val row: LinearLayout) : RecyclerView.ViewHolder(row)
    private val subtitleOptionsAdapter: RecyclerView.Adapter<SubtitleOptionHolder> = object : RecyclerView.Adapter<SubtitleOptionHolder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            SubtitleOptionHolder(bindRow(null, parent, 0, "", false, false) as LinearLayout)

        override fun onBindViewHolder(holder: SubtitleOptionHolder, position: Int) {
            val value = rows[position]
            bindRow(holder.row, subtitleOptions, position,
                if (value.richText) value.label.html() else value.label,
                value.selected, false, value.refresh, value.refreshUrl)
            holder.row.setOnClickListener { value.action() }
            (holder.row.getChildAt(2) as ImageButton).apply {
                setOnClickListener { if (isEnabled) value.refresh?.invoke(this) }
                setOnLongClickListener {
                    if (isEnabled) value.retranslate?.invoke(this)
                    true
                }
                isClickable = value.refresh != null
                isLongClickable = value.retranslate != null
                Unit
            }
        }

        override fun onViewAttachedToWindow(holder: SubtitleOptionHolder) {
            super.onViewAttachedToWindow(holder)
            (holder.row.getChildAt(2) as ImageButton).let { button ->
                if (button.visibility == View.VISIBLE)
                    (button.tag as? String)?.let { url -> scheduleRefreshRebind(url) }
            }
        }

        override fun onViewRecycled(holder: SubtitleOptionHolder) {
            ElevateSubtitleHook.active()?.releasePanelRefreshButton(
                holder.row.getChildAt(2) as ImageButton)
            super.onViewRecycled(holder)
        }
    }
    // Keep subtitle actions on attached holders, independent of ListView's measurement scrap.
    private val subtitleOptions: RecyclerView = RecyclerView(ctx).apply {
        layoutManager = LinearLayoutManager(ctx)
        adapter = subtitleOptionsAdapter
        itemAnimator = null
    }
    private val subtitleContent = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(languageList, LinearLayout.LayoutParams(0, -1, .35f))
        addView(subtitleOptions, LinearLayout.LayoutParams(0, -1, .65f))
    }
    // All subtitle origins share the same language and option lists.
    private var anissiaPicker: ElevateAnissiaPicker? = null
    private var imports: ElevatePanelImports? = null
    private var importSerial = 0
    private fun cancelImports() {
        importSerial++
        imports?.close()
        imports = null
        anissiaPicker?.close()
        anissiaPicker = null
    }

    private fun importRows(rows: List<SubtitleData>): Boolean {
        val sub = rows.firstOrNull() ?: return false
        if (!fragment.isAdded || vm.state.instance != importInstance) return false
        val before = ElevateHostAccess.capturePlaybackIntent(fragment)
        ElevateSubtitleHook.active()?.rememberExplicit(fragment, vm, sub)
        val projected = ElevateSubtitleHook.tryImport(fragment, rows)

        val imported = projected || (!ElevateSubtitleHook.customRendererEnabled(fragment) && run {
            // Guard the host observer before the native fallback publishes its list.
            onManualSubtitle(importInstance, sub)
            runCatching {
                importNativeSubtitles(fragment, rows)
                ElevateHostAccess.restorePlaybackIntent(fragment, before)
            }.onFailure { android.util.Log.w("ElevatePanel", "Native subtitle import failed", it) }.isSuccess
        })
        if (!imported && ElevateSubtitleHook.customRendererEnabled(fragment))
            CommonActivity.showToast(fragment.activity, R.string.no_subtitles, android.widget.Toast.LENGTH_SHORT)
        browsingSubtitleGroup = false
        pendingSubtitleUrl = null
        if (tab == Tab.SUBTITLES && !inSync) renderSubtitles()
        return imported
    }

    private fun newImports() = ElevatePanelImports(fragment, vm, { SubtitleMediaResolver.resolve(vm,presentation,ctx) }) { importRows(it) }.also { imports = it }
    private var importInstance = -1

    private fun syncImportInstance() {
        if (importInstance == vm.state.instance) return
        importInstance = vm.state.instance
        cancelImports()
    }
    private fun importAction(label: Int, action: () -> Unit) = importAction(ctx.getString(label), action)
    private fun importAction(label: String, action: () -> Unit) = LanguageRow(label) {
        if (fragment.isAdded) {
            syncImportInstance()
            cancelImports()
            action()
        }
    }

    private fun bindImportRow(reuse: View?, label: CharSequence): View {
        val row = reuse as? LinearLayout ?: LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = AbsListView.LayoutParams(-1, -2)
            minimumHeight = dp(48)
            addView(TextView(ctx).apply {
                text = "+"
                styleRow(this, false)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), dp(48)))
            addView(TextView(ctx).apply {
                styleRow(this, false)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        (row.getChildAt(1) as TextView).text = label
        return row
    }
    private val fileImport = importAction(R.string.player_load_subtitles) {
        newImports().local()
    }
    @Suppress("DEPRECATION_ERROR")
    private fun withSubtitleMetadata(action: (LoadResponse?) -> Unit) {
        val state = vm.state.generatorState
        val offline = state?.meta as? ExtractorUri
        if (offline?.parentId == null) {
            action(state?.response)
            return
        }
        val instance = vm.state.instance
        val serial = importSerial
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val header = ctx.getKey<DownloadObjects.DownloadHeaderCached>(
                    DOWNLOAD_HEADER_CACHE, offline.parentId.toString()
                )
                val ids = header?.let {
                    ElevateSkipRepository.identityDownloaded(it, offline, 0L)
                }
                if (header == null || ids == null) null
                else MovieLoadResponse(
                    name = header.name, url = header.url, apiName = header.apiName,
                    type = offline.tvType ?: header.type, dataUrl = ""
                ).apply {
                    addImdbId(ids.imdb)
                    addTMDbId(ids.tmdb)
                    addMalId(ids.mal?.toIntOrNull())
                    addAniListId(ids.anilist?.toIntOrNull())
                }
            }
            if (fragment.isAdded && vm.state.instance == instance && serial == importSerial) action(result ?: state.response)
        }
    }
    private val onlineImport = importAction(R.string.player_load_subtitles_online) {
        searchOnline(first = false)
    }
    private val firstImport = importAction(R.string.player_load_one_subtitle_online) {
        searchOnline(first = true)
    }
    private fun searchOnline(first: Boolean) {
        val state = vm.state.generatorState
        val episode = state?.meta as? ResultEpisode
        val offline = state?.meta as? ExtractorUri
        val name = episode?.headerName ?: offline?.headerName ?: state?.response?.name
        if (!first || !name.isNullOrBlank()) {
            if (first) com.lagradost.cloudstream3.CommonActivity.showToast(fragment.activity, R.string.loading, android.widget.Toast.LENGTH_SHORT)
            withSubtitleMetadata { response ->
                val type = episode?.tvType ?: offline?.tvType ?: response?.type
                val query = SubtitleSearch(
                    query = name.orEmpty(),
                    lang = SubtitleLanguageNormalizer.preferredSubtitleLanguage(ctx).ifBlank { null },
                    imdbId = response?.getImdbId(),
                    tmdbId = response?.getTMDbId()?.toIntOrNull(),
                    malId = response?.getMalId()?.toIntOrNull(),
                    aniListId = response?.getAniListId()?.toIntOrNull(),
                    epNumber = if (type?.isMovieType() == true) null else episode?.episode ?: offline?.episode,
                    seasonNumber = if (type?.isMovieType() == true) null else episode?.season ?: offline?.season,
                    year = vm.currentSubtitleYear.value
                )
                if (first) newImports().first(query) else newImports().online(query)
            }
        }
    }
    private val anissiaImport = importAction(anissiaImportLabel(ctx)) {
        // The same presentation snapshot as the player title, not a provider-specific title.
        val instance = vm.state.instance
        withSubtitleMetadata { response ->
            val trace = AnissiaTrace().child("panel-$instance")
            val request = anissiaRequest(vm, presentation, response, ctx, trace)
                ?.copy(sourceNames = anissiaVideoSourceNames(fragment))
            if (request != null && fragment.isAdded && vm.state.instance == instance &&
                ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)) {
                anissiaPicker?.close()
                anissiaPicker = ElevateAnissiaPicker(fragment, request, trace,
                    { fragment.isAdded && vm.state.instance == instance }) { subtitle ->
                    importRows(listOf(subtitle))
                }.also { it.open() }
            }
        }
    }
    private var inSync = false
    private var offsetBeforeSync = 0L
    private var manualSyncEdit: ElevateSubtitleController.ManualEdit? = null

    private fun finishManualSync() {
        val edit = manualSyncEdit ?: return
        manualSyncEdit = null
        ElevateSubtitleHook.active()?.rememberManualEdit(fragment, edit)
    }

    fun onClosed() {
        if (inSync) finishManualSync()
    }
    private fun arrow(reverse: Boolean) = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_baseline_arrow_back_ios_24)
        imageTintList = ColorStateList.valueOf(textColor)
        if (reverse) rotationY = 180f
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
    }
    private val syncBack = arrow(false)
    private val syncForward = arrow(true)
    private val syncLabel = TextView(ctx).apply {
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        applyElevateNativeFont(bold = true)
    }
    private val syncButton = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER
        orientation = LinearLayout.HORIZONTAL
        minimumHeight = panelHeaderHeight
        addView(syncBack, LinearLayout.LayoutParams(dp(14), dp(14)))
        addView(syncLabel, LinearLayout.LayoutParams(-2, -1).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        addView(syncForward, LinearLayout.LayoutParams(dp(14), dp(14)))
        setOnClickListener {
            val close = closeSummary
            if (close != null) close() else if (inSync) showTabContents() else showSync()
        }
        enableTvFocus()
    }
    private val encodingButton = TextView(ctx).apply {
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        applyElevateNativeFont()
        gravity = Gravity.CENTER
        setPadding(dp(8), 0, dp(8), 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        minimumHeight = panelHeaderHeight
        setOnClickListener { showEncodingDialog() }
        enableTvFocus()
    }
    private val subtitleSettingsButton = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_outline_settings_24)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(6), dp(10), dp(6))
        foreground = androidx.appcompat.content.res.AppCompatResources.getDrawable(
            ctx, R.drawable.outline_drawable_forced
        )
        contentDescription = ctx.getString(R.string.subtitles_settings)
        setOnClickListener {
            if (fragment.isAdded) runCatching {
                // The native dialog implements a Compose Screen unavailable on the plugin compile classpath.
                // Instantiate it through DialogFragment without changing the native settings window.
                val dialog = Class.forName(
                    "com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragmentDialog2"
                ).getDeclaredConstructor().newInstance() as androidx.fragment.app.DialogFragment
                dialog.javaClass.getMethod(
                    "setSystemBarsAddPadding", Boolean::class.javaPrimitiveType
                ).invoke(dialog, true)
                dialog.show(fragment.parentFragmentManager, "SubtitleSettings")
            }.onFailure { android.util.Log.w("Elevate", "Subtitle settings failed", it) }
        }
        enableTvFocus()
    }
    private val subtitleTools = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(encodingButton, LinearLayout.LayoutParams(-2, panelHeaderHeight).apply {
            marginEnd = dp(4)
        })
        addView(subtitleSettingsButton, LinearLayout.LayoutParams(dp(44), panelHeaderHeight))
    }
    private val subtitleActions = FrameLayout(ctx).apply {
        visibility = View.GONE
        addView(syncButton, FrameLayout.LayoutParams(-2, panelHeaderHeight, Gravity.CENTER))
        addView(subtitleTools, FrameLayout.LayoutParams(
            -2, panelHeaderHeight, Gravity.END or Gravity.CENTER_VERTICAL
        ))
    }
    private fun updateSyncHeader(back: Boolean) {
        syncBack.visibility = if (back) View.VISIBLE else View.GONE
        syncForward.visibility = if (back) View.GONE else View.VISIBLE
        syncLabel.text = ctx.getString(if (back) R.string.pick_subtitle
            else R.string.subtitle_offset_title)
    }
    private val body = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(sourceActions, LinearLayout.LayoutParams(-1, panelHeaderHeight))
        addView(groupScroll, LinearLayout.LayoutParams(-1, dp(84)))
        addView(subtitleActions, LinearLayout.LayoutParams(-1, panelHeaderHeight))
        addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    private var tab = Tab.EPISODES
    private var explicitlySelectedTab = false
    private var filter: String? = null
    private var filterGroups: List<String>? = null
    private var filterConfiguration: Configuration? = null
    private var renderedFilterSelection: String? = null
    private val filterButtons = LinkedHashMap<String?, LinearLayout>()
    // Inflate the actual CloudStream subtitle_offset layout, preserving its TextViews,
    // buttons, cue adapter and localized resources. Only reflow its two containers
    // vertically to fit the narrow right-hand episode panel.
    private val nativeSync = LayoutInflater.from(ctx).inflate(
        R.layout.subtitle_offset, body, false
    ) as LinearLayout
    fun summaryActionStyle(): MaterialButton = nativeSync.findViewById(R.id.reset_btt)
    private val offsetInput = nativeSync.findViewById<android.widget.EditText>(R.id.subtitle_offset_input)
    private val offsetHint = nativeSync.findViewById<TextView>(R.id.subtitle_offset_sub_title)
    private val syncList = nativeSync.findViewById<RecyclerView>(R.id.subtitle_offset_recyclerview)
    private val noCues = nativeSync.findViewById<TextView>(R.id.no_subtitles_loaded_notice)
    private val noCuesLabel = noCues.text
    private val syncAdapter = SubtitleOffsetItemAdapter(0L) { cue ->
        val position = fragment.player.getPosition() ?: return@SubtitleOffsetItemAdapter
        val player = fragment.playerView?.player
        // Account for 1000 ms of reaction time at the current playback speed.
        val reactionMs = if (player?.isPlaying == true) (1_000L * player.playbackParameters.speed).toLong() else 0L
        val heardAt = (position - reactionMs).coerceAtLeast(0L)
        updateDisplayedOffset()
        offsetInput.setText((cue.startTimeMs - heardAt + displayedAuto).toString())
    }
    private var syncActiveCue = -1
    private var displayedAuto = 0L
    private var writingSyncOffset = false
    private fun autoOffset() = ElevateSubtitleHook.active()?.autoOffset(fragment) ?: 0L

    private fun updateDisplayedOffset(force: Boolean = false) {
        val auto = autoOffset()
        if (!force && displayedAuto == auto) return
        if (!force && offsetInput.text.toString().toLongOrNull() == null) return
        displayedAuto = auto
        val total = fragment.player.getSubtitleOffset() + auto
        if (offsetInput.text.toString() == total.toString()) return
        writingSyncOffset = true
        try { offsetInput.setText(total.toString()) } finally { writingSyncOffset = false }
    }

    private val syncProgressTick = object : Runnable {
        override fun run() {
            if (!inSync || !syncList.isShown || fragment.view !== root ||
                fragment.playerView?.player?.isPlaying != true) return
            updateSyncPosition()
            syncList.postDelayed(this, 500L)
        }
    }
    private fun updateSyncPosition() {
        if (!inSync) return
        updateDisplayedOffset()
        if (syncAdapter.itemCount == 0) return
        val time = (fragment.player.getPosition() ?: 0L) + fragment.player.getSubtitleOffset()
        syncAdapter.updateTime(time)
        val active = syncAdapter.getLatestActiveItem(time)
        if (active != syncActiveCue) {
            syncActiveCue = active
            syncList.scrollToPosition(active)
        }
    }
    private fun scheduleSyncPosition() {
        syncList.removeCallbacks(syncProgressTick)
        if (inSync && syncList.isShown && fragment.view === root &&
            fragment.playerView?.player?.isPlaying == true && syncAdapter.itemCount != 0) {
            syncList.postDelayed(syncProgressTick, 500L)
        }
    }
    private fun stopSyncPosition() {
        syncList.removeCallbacks(syncProgressTick)
        syncActiveCue = -1
    }
    private var syncCueRetryCount = 0
    private var syncCueRetryUrl: String? = null
    private var syncCueRetryPlayer: Player? = null
    private val syncCueRetry = Runnable { if (inSync) updateSyncCues() }
    private fun cancelSyncCueRetry() {
        syncList.removeCallbacks(syncCueRetry)
        syncCueRetryCount = 0
        syncCueRetryUrl = null
        syncCueRetryPlayer = null
    }
    private fun refreshNativeSubtitleOutput() {
        // The native subtitle-sync Apply action nudges the position by 1ms
        // to rebuild the text renderer's cues after changing the delay.
        fragment.player.seekTime(1L, PlayerEventSource.UI)
    }

    private val syncOffsetWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            val amount = s?.toString()?.toLongOrNull() ?: return
            val manual = amount - displayedAuto
            if (!writingSyncOffset && fragment.player.getSubtitleOffset() != manual) {
                ElevateSubtitleHook.active()?.noteManualEdit(fragment, manualSyncEdit)
                fragment.player.setSubtitleOffset(manual)
                ElevateSubtitleHook.active()?.refreshAppearance()
                refreshNativeSubtitleOutput()
            }
            val time = (fragment.player.getPosition() ?: 0L) + fragment.player.getSubtitleOffset()
            offsetHint.text = when {
                amount > 0 -> ctx.getString(R.string.subtitle_offset_extra_hint_before_format, amount)
                amount < 0 -> ctx.getString(R.string.subtitle_offset_extra_hint_later_format, -amount)
                else -> ctx.getString(R.string.subtitle_offset_extra_hint_none_format)
            }
            // The existing progress/seek callbacks already update the list
            // after a programmatic display change; do not scroll it twice.
            if (!writingSyncOffset) {
                syncAdapter.updateTime(time)
                syncList.scrollToPosition(syncAdapter.getLatestActiveItem(time))
            }
        }
        override fun afterTextChanged(s: Editable?) = Unit
    }

    private fun configureNativeSync() {
        // Native landscape nests the controls in a wrapper; portrait (including
        // a portrait PiP activity on a landscape tablet) has them at the root.
        // Resolve the same native containers from their stable child IDs.
        val cueContainer = syncList.parent as? ViewGroup
        val delay = offsetHint.parent as? LinearLayout
        val stepper = offsetInput.parent as? LinearLayout
        val actions = nativeSync.findViewById<View>(R.id.reset_btt)?.parent as? LinearLayout
        val controls = delay?.parent as? LinearLayout
        val canReflow = cueContainer != null && delay != null && stepper != null && actions != null &&
            cueContainer.parent === nativeSync && noCues.parent === cueContainer &&
            stepper.parent === delay && actions !== delay &&
            (controls === nativeSync && actions.parent === nativeSync ||
                controls?.parent === nativeSync && actions.parent === controls)
        if (canReflow && cueContainer != null && delay != null && actions != null && stepper != null) {
            // Detach only the three known containers from their actual parents.
            (cueContainer.parent as? ViewGroup)?.removeView(cueContainer)
            (delay.parent as? ViewGroup)?.removeView(delay)
            (actions.parent as? ViewGroup)?.removeView(actions)
            if (controls !== nativeSync && controls?.childCount == 0) nativeSync.removeView(controls)
            nativeSync.orientation = LinearLayout.VERTICAL
            // Controls wrap at the panel bottom; only the cue list grows.
            nativeSync.addView(cueContainer, LinearLayout.LayoutParams(-1, 0, 1f))
            nativeSync.addView(delay, LinearLayout.LayoutParams(-1, -2))
            nativeSync.addView(actions, LinearLayout.LayoutParams(-1, -2))
            syncList.setPadding(syncList.paddingLeft, 0, syncList.paddingRight, 0)

            // Drop only the duplicate native heading, not the delay hint.
            val title = ctx.getString(R.string.subtitle_offset_title)
            (0 until delay.childCount).map { delay.getChildAt(it) }
                .firstOrNull { it is TextView && it !== offsetHint && it.text.toString() == title }
                ?.let(delay::removeView)
            offsetHint.layoutParams = LinearLayout.LayoutParams(-1, -2)
            offsetHint.gravity = Gravity.CENTER
            offsetHint.includeFontPadding = false
            offsetHint.maxLines = 1
            offsetHint.ellipsize = android.text.TextUtils.TruncateAt.END
            stepper.layoutParams = LinearLayout.LayoutParams(-1, -2)
            for (i in 0 until stepper.childCount) {
                val child = stepper.getChildAt(i)
                val height = child.layoutParams.height
                child.layoutParams = LinearLayout.LayoutParams(0, height, if (child === offsetInput) 2f else 1f).apply {
                    gravity = Gravity.CENTER_VERTICAL
                }
            }
            offsetInput.includeFontPadding = false
            for (i in 0 until actions.childCount) {
                val button = actions.getChildAt(i) as? MaterialButton ?: continue
                button.insetTop = 0
                button.insetBottom = 0
                button.includeFontPadding = false
                button.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(4), 0, dp(4), 0)
                }
            }
            fun matchTabTextSize(view: View) {
                if (view is TextView) view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                if (view is ViewGroup && view !is RecyclerView) {
                    for (i in 0 until view.childCount) matchTabTextSize(view.getChildAt(i))
                }
            }
            matchTabTextSize(delay)
            matchTabTextSize(actions)
        }
        syncList.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                view.findViewById<TextView>(R.id.subtitle_text)
                    ?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            override fun onChildViewDetachedFromWindow(view: View) = Unit
        })
        offsetInput.addTextChangedListener(syncOffsetWatcher)
        syncList.adapter = syncAdapter
        (syncList.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        fun increment(id: Int, millis: Long) {
            nativeSync.findViewById<View>(id)?.setOnClickListener {
                updateDisplayedOffset()
                val current = offsetInput.text.toString().toLongOrNull()
                    ?: (fragment.player.getSubtitleOffset() + displayedAuto)
                offsetInput.setText((current + millis).toString())
            }
        }
        increment(R.id.subtitle_offset_subtract, -100L)
        increment(R.id.subtitle_offset_subtract_more, -1000L)
        increment(R.id.subtitle_offset_add, 100L)
        increment(R.id.subtitle_offset_add_more, 1000L)
        nativeSync.findViewById<View>(R.id.apply_btt)?.visibility = View.GONE
        // The native row is bottom|end for three buttons. Center the two remaining buttons.
        (nativeSync.findViewById<View>(R.id.reset_btt)?.parent as? LinearLayout)
            ?.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        nativeSync.findViewById<View>(R.id.reset_btt)?.setOnClickListener {
            val track = fragment.player.getCurrentPreferredSubtitle()?.url
            traceSubtitleSync("RESET", track, "panel=elevate beforeMs=${fragment.player.getSubtitleOffset()} autoMs=${autoOffset()}")
            ElevateSubtitleHook.active()?.noteManualEdit(fragment, manualSyncEdit)
            updateDisplayedOffset(force = true)
            offsetInput.setText(displayedAuto.toString())
            traceSubtitleSync("RESET_DONE", track, "afterMs=${fragment.player.getSubtitleOffset()} autoMs=${autoOffset()}")
        }
        nativeSync.findViewById<View>(R.id.cancel_btt)?.setOnClickListener {
            val edit = manualSyncEdit
            manualSyncEdit = null
            val before = if (edit == null) offsetBeforeSync
                else ElevateSubtitleHook.active()?.cancelManualEdit(fragment, edit)
            if (before != null && fragment.player.getSubtitleOffset() != before) {
                fragment.player.setSubtitleOffset(before)
                ElevateSubtitleHook.active()?.refreshAppearance()
                refreshNativeSubtitleOutput()
            }
            showTabContents()
        }
    }
    // Only subtitle cue events update the sync list; no polling.
    private var cuePlayer: Player? = null
    private val cueListener = java.lang.reflect.Proxy.newProxyInstance(
        Player.Listener::class.java.classLoader, arrayOf(Player.Listener::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "onCues" -> {
                if (inSync) root.post { updateSyncCues() }
                null
            }
            "onIsPlayingChanged", "onPositionDiscontinuity" -> {
                if (inSync) root.post {
                    if (inSync) {
                        updateSyncPosition()
                        scheduleSyncPosition()
                    }
                }
                null
            }
            "onTracksChanged" -> {
                if (inSync) root.post { if (inSync) updateSyncCues() }
                if (tab == Tab.SUBTITLES && !inSync)
                    root.post {
                        if (tab == Tab.SUBTITLES && !inSync) renderSubtitles()
                    }
                null
            }
            "equals" -> proxy === args?.getOrNull(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "ElevatePanelCueListener"
            else -> null
        }
    } as Player.Listener
    private fun observeCuePlayer(enabled: Boolean) {
        val next = if (enabled) fragment.playerView?.player else null
        if (next === cuePlayer) return
        val previous = cuePlayer
        previous?.removeListener(cueListener)
        cuePlayer = next
        next?.addListener(cueListener)
    }
    private val touches = ArrayList<View>()
    private var closeSummary: (() -> Unit)? = null
    private val summaryShowing get() = closeSummary != null
    private var summaryContent: View? = null
    private val summaryVisibility = LinkedHashMap<View, Int>()

    fun installSummaryContent(content: View, close: () -> Unit) {
        closeSummary = close
        summaryContent = content
        cancelSyncCueRetry()
        stopSyncPosition()
        observeCuePlayer(false)
        fun visibility(view: View?, value: Int) {
            if (view == null) return
            summaryVisibility[view] = view.visibility
            view.visibility = value
        }
        // Summary is an independent mode of the same overlay. Removing the
        // 48dp tab row gives that space to the existing weighted result area.
        visibility(tabs, View.GONE)
        visibility(body, View.VISIBLE)
        visibility(sourceActions, View.GONE)
        visibility(groupScroll, View.GONE)
        visibility(subtitleActions, View.VISIBLE)
        visibility(subtitleTools, View.GONE)
        visibility(list, View.GONE)
        visibility(subtitleContent, View.GONE)
        visibility(nativeSync, View.GONE)
        visibility(episodeTitle, View.GONE)
        visibility(episodeList, View.GONE)
        visibility(seasonSelector(), View.GONE)
        visibility(offlineEpisodeList, View.GONE)
        updateSyncHeader(true)
        syncLabel.text = elevateRecapLabel(ctx)
        body.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    fun removeSummaryContent() {
        summaryContent?.let(body::removeView)
        summaryContent = null
        summaryVisibility.forEach { (view, visibility) -> view.visibility = visibility }
        summaryVisibility.clear()
        closeSummary = null
        updateSyncHeader(inSync)
    }

    private val linksChanged = Observer<VideoLive<Set<VideoLink>>> { update ->
        if (tab == Tab.SOURCES) showTabContents()
    }
    private val subtitlesChanged = Observer<VideoLive<Set<SubtitleData>>> { update ->
        syncImportInstance()
        if (summaryShowing) return@Observer
        onSubtitleOptionsChanged()
        if (tab == Tab.SUBTITLES) {
            if (inSync) updateSyncCues()
            else showTabContents()
        }
    }

    init {
        configureNativeSync()
        list.adapter = adapter
        list.setOnItemClickListener { _, view, position, _ ->
            val row = rows.getOrNull(position)?.takeUnless { it.header } ?: return@setOnItemClickListener
            row.action()
        }
        for (entry in Tab.entries) {
            val button = TextView(ctx).apply {
                text = when (entry) {
                    Tab.SOURCES -> ctx.getString(R.string.video_source)
                    Tab.AUDIO -> ctx.getString(R.string.tracks)
                    Tab.SUBTITLES -> ctx.getString(R.string.pick_subtitle)
                    Tab.EPISODES -> ctx.getString(R.string.episodes)
                }
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(textColor)
                minimumHeight = dp(48)
                applyElevateNativeFont(bold = true)
                setOnClickListener { show(entry) }
                enableTvFocus()
                id = View.generateViewId()
            }
            buttons[entry] = button
            tabs.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f))
        }
    }

    private fun updateAvailableTabs() {
        buttons[Tab.SOURCES]?.visibility =
            if (vm.generator is DownloadFileGenerator) View.GONE else View.VISIBLE
        val tracks = fragment.player.getVideoTracks()
        val hasTracks = tracks.allAudioTracks.size > 1 || tracks.allVideoTracks.size > 1
        buttons[Tab.AUDIO]?.visibility = if (hasTracks) View.VISIBLE else View.GONE
        // Native subtitle file import must remain reachable even with no loaded tracks.
        buttons[Tab.SUBTITLES]?.visibility = View.VISIBLE
        buttons[Tab.EPISODES]?.visibility =
            if (fragment.isThereEpisodes() || downloadedEpisodes().isNotEmpty())
                View.VISIBLE else View.GONE

        // Four buttons fill the original 360dp bar. One to three keep the
        // original 90dp slot width and are centered together.
        val allVisible = buttons.values.count { it.visibility == View.VISIBLE } == 4
        buttons.values.forEach { button ->
            val params = button.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
            val width = if (allVisible) 0 else dp(90)
            val weight = if (allVisible) 1f else 0f
            if (params.width != width || params.weight != weight) {
                params.width = width
                params.weight = weight
                button.layoutParams = params
            }
        }
    }

    private fun fallbackFromHiddenTab() {
        if (buttons[tab]?.visibility != View.VISIBLE) {
            tab = buttons.entries.firstOrNull { it.value.visibility == View.VISIBLE }?.key
                ?: Tab.SUBTITLES
            if (overlay.isShown) showTabContents()
        }
    }

    fun onTracksChanged() {
        updateAvailableTabs()
        fallbackFromHiddenTab()
        if (tab == Tab.AUDIO && overlay.isShown) renderTracks()
    }

    private fun onSubtitleOptionsChanged() {
        updateAvailableTabs()
        fallbackFromHiddenTab()
    }

    private fun styleNativeSpeedup() {
        if (restoreNativeSpeedup != null) return
        val button = root.findViewById<MaterialButton>(R.id.player_speedup_button) ?: return
        val icon = button.icon
        val text = button.text
        val font = button.typeface
        val colors = button.textColors
        val radius = button.cornerRadius
        val gravity = button.gravity
        val insetTop = button.insetTop
        val insetBottom = button.insetBottom
        val start = button.paddingStart
        val top = button.paddingTop
        val end = button.paddingEnd
        val bottom = button.paddingBottom
        restoreNativeSpeedup = {
            button.icon = icon
            button.text = text
            button.typeface = font
            button.setTextColor(colors)
            button.cornerRadius = radius
            button.gravity = gravity
            button.insetTop = insetTop
            button.insetBottom = insetBottom
            button.setPaddingRelative(start, top, end, bottom)
        }
        button.icon = null
        button.text = "2X"
        button.applyElevateNativeFont(bold = true)
        button.iconTint?.let { button.setTextColor(it) }
        button.insetTop = 0
        button.insetBottom = 0
        button.setPaddingRelative(0, 0, 0, 0)
        button.cornerRadius = dp(23)
        button.gravity = Gravity.CENTER
    }

    private var restoreEpisodeHeader: (() -> Unit)? = null

    private fun compactEpisodeHeader() {
        val title = episodeTitle ?: return
        val params = title.layoutParams ?: return
        if (restoreEpisodeHeader != null) return
        val originalHeight = params.height
        val gravity = title.gravity
        val relative = title.isPaddingRelative
        val start = title.paddingStart
        val end = title.paddingEnd
        val left = title.paddingLeft
        val right = title.paddingRight
        val top = title.paddingTop
        val bottom = title.paddingBottom
        restoreEpisodeHeader = {
            title.layoutParams?.let { title.layoutParams = it.apply { height = originalHeight } }
            title.gravity = gravity
            if (relative) title.setPaddingRelative(start, top, end, bottom)
            else title.setPadding(left, top, right, bottom)
        }
        title.layoutParams = params.apply { this.height = panelHeaderHeight }
        title.gravity = (gravity and Gravity.VERTICAL_GRAVITY_MASK.inv()) or Gravity.CENTER_VERTICAL
        if (relative) title.setPaddingRelative(start, 0, end, 0)
        else title.setPadding(left, 0, right, 0)
    }

    fun attach() {
        compactEpisodeHeader()
        styleNativeSpeedup()
        updateAvailableTabs()
        nativeWidth = overlay.layoutParams.width
        // TV's native 400dp episode list must fit inside the padded overlay.
        val nativeListWidth = episodeList?.layoutParams?.width?.takeIf { it > 0 } ?: 0
        val width = maxOf(dp(360), nativeListWidth + overlay.paddingLeft + overlay.paddingRight)
        overlay.layoutParams = overlay.layoutParams.apply { this.width = width }
        overlay.addView(tabs, 0, LinearLayout.LayoutParams(-1, dp(48)))
        overlay.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(offlineEpisodeList, LinearLayout.LayoutParams(-1, 0, 1f))
        val observerOwner = fragment.viewLifecycleOwner.isolatedElevateOwner()
        vm.currentLinks.observe(observerOwner, linksChanged)
        vm.currentSubtitles.observe(observerOwner, subtitlesChanged)
        bindRefreshListener()
        intercept("player_sources_btt", Tab.SOURCES)
        intercept("player_tracks_btt", Tab.AUDIO)
        intercept("player_subtitle_offset_btt", Tab.SUBTITLES, true)
    }

    private fun bindRefreshListener() {
        ElevateSubtitleHook.active()?.setPanelListener { target, url ->
            if (target === fragment && tab == Tab.SUBTITLES && !summaryShowing) {
                if (inSync) {
                    // Native edits already update the field synchronously.
                    // A restored offset may change without a new auto-fit.
                    if (offsetInput.text.toString().toLongOrNull() != null) updateDisplayedOffset(force = true)
                    updateSyncCues()
                } else {
                    // Animate only the holder attached to the visible right column.
                    rebindVisibleRefreshButton(url)
                    if (!subtitleOptions.isAttachedToWindow) scheduleRefreshRebind(url)
                }
            }
        }
    }

    private fun intercept(name: String, destination: Tab, sync: Boolean = false) {
        val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
        val button = if (id == 0) null else root.findViewById<View>(id)
        button?.setOnTouchListener { view, event ->
            val handled = event.actionMasked == MotionEvent.ACTION_UP && view.isPressed &&
                event.x >= 0 && event.y >= 0 &&
                event.x < view.width && event.y < view.height && show(destination, sync)
            if (handled) view.isPressed = false
            handled
        }
        if (button != null) touches.add(button)
    }

    fun detach() {
        finishManualSync()
        restoreNativeSpeedup?.invoke()
        restoreNativeSpeedup = null
        ElevateJavaAllocationProfile.traceHook("ElevatePlayerPanel", "DETACH", fragment.activity, fragment)
        cancelSyncCueRetry()
        stopSyncPosition()
        vm.currentLinks.removeObserver(linksChanged)
        vm.currentSubtitles.removeObserver(subtitlesChanged)
        cancelImports()
        importInstance = -1
        pendingRefreshRebindUrl = null
        refreshRebindPosted = false
        ElevateSubtitleHook.active()?.setPanelListener(null)
        observeCuePlayer(false)
        touches.forEach { it.setOnTouchListener(null) }
        touches.clear()
        overlay.layoutParams = overlay.layoutParams.apply { width = nativeWidth }
        overlay.removeView(tabs)
        overlay.removeView(body)
        overlay.removeView(offlineEpisodeList)
        restoreEpisodeHeader?.invoke()
        restoreEpisodeHeader = null
        episodeTitle?.visibility = View.VISIBLE
        episodeList?.visibility = View.VISIBLE
        seasonSelector()?.visibility = View.VISIBLE
    }

    fun isEpisodeTab() = tab == Tab.EPISODES
    fun show(destination: Tab = tab, sync: Boolean = false): Boolean {
        if (summaryShowing) return false
        updateAvailableTabs()
        if (buttons[destination]?.visibility != View.VISIBLE) return false
        if (!overlay.isShown && !openNative()) return false
        if (destination != tab) {
            if (destination == Tab.SOURCES) chosenLink = null
            if (destination == Tab.AUDIO) {
                chosenVideo = null
            }
        }
        if (destination != tab && destination == Tab.SUBTITLES) browsingSubtitleGroup = false
        tab = destination
        explicitlySelectedTab = true
        if (sync) showSync() else showTabContents()
        return true
    }
    fun onOpened() {
        updateAvailableTabs()
        if (!explicitlySelectedTab && buttons[Tab.EPISODES]?.visibility == View.VISIBLE)
            tab = Tab.EPISODES
        else if (buttons[tab]?.visibility != View.VISIBLE)
            tab = buttons.entries.firstOrNull { it.value.visibility == View.VISIBLE }?.key
                ?: Tab.SUBTITLES
        showTabContents()
    }

    fun onMirrorChanged() {
        chosenLink = null
        if (tab == Tab.SOURCES && overlay.isShown && fragment.isAdded && fragment.view === root)
            renderSources()
    }

    private fun replaceRows(values: List<Row>) {
        rows.clear()
        rows.addAll(values)
        if (tab == Tab.SUBTITLES) subtitleOptionsAdapter.notifyDataSetChanged()
        else adapter.notifyDataSetChanged()
    }

    private fun panelContent(view: View) {
        if (body.getChildAt(body.childCount - 1) === view) return
        (list.parent as? ViewGroup)?.removeView(list)
        (subtitleContent.parent as? ViewGroup)?.removeView(subtitleContent)
        (nativeSync.parent as? ViewGroup)?.removeView(nativeSync)
        body.addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showTabContents() {
        if (summaryShowing) return
        if (inSync) finishManualSync()
        cancelSyncCueRetry()
        stopSyncPosition()
        inSync = false
        observeCuePlayer(tab == Tab.SUBTITLES)
        buttons.forEach { (key, button) -> button.alpha = if (key == tab) 1f else .55f }
        val episode = tab == Tab.EPISODES
        body.visibility = if (episode) View.GONE else View.VISIBLE
        val offlineEpisodeTab = episode && downloadedEpisodes().isNotEmpty()
        if (offlineEpisodeTab) renderOfflineEpisodes()
        offlineEpisodeList.visibility = if (offlineEpisodeTab) View.VISIBLE else View.GONE
        episodeList?.visibility = if (episode && !offlineEpisodeTab) View.VISIBLE else View.GONE
        episodeTitle?.visibility = if (episode && !offlineEpisodeTab &&
            seasonSelector() == null) View.VISIBLE else View.GONE
        seasonSelector()?.visibility = if (episode && !offlineEpisodeTab)
            View.VISIBLE else View.GONE
        sourceActions.visibility = if (tab == Tab.SOURCES) View.VISIBLE else View.GONE
        if (tab != Tab.SOURCES) groupScroll.visibility = View.GONE
        subtitleActions.visibility = if (tab == Tab.SUBTITLES) View.VISIBLE else View.GONE
        subtitleTools.visibility = View.VISIBLE
        updateSyncHeader(false)
        when (tab) {
            Tab.SOURCES -> { panelContent(list); renderSources() }
            Tab.AUDIO -> { panelContent(list); renderTracks() }
            Tab.SUBTITLES -> {
                bindRefreshListener()
                updateEncodingLabel()
                panelContent(subtitleContent)
                val providers = GeneratorPlayer.subsProvidersIsActive
                val state = vm.state.generatorState
                val query = (state?.meta as? ResultEpisode)?.headerName
                    ?: (state?.meta as? ExtractorUri)?.headerName ?: state?.response?.name
                visibleImports = listOfNotNull(
                    fileImport,
                    onlineImport.takeIf { providers },
                    anissiaImport.takeIf {
                        ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES) &&
                            anissiaRequest(vm, presentation, context = ctx) != null
                    },
                    firstImport.takeIf { providers && !query.isNullOrBlank() && !OnlineSubtitleResolver.enabled(ctx) }
                )
                renderSubtitles()
            }
            Tab.EPISODES -> Unit
        }
    }

    private fun qualityProfile(): Int {
        return runCatching { ElevateHostAccess.quality?.get(fragment) as? Int }
            .getOrNull() ?: QualityDataHelper.getProfiles().firstOrNull()?.id ?: 0
    }

    private fun showQualityProfiles() {
        val activity = fragment.activity ?: return
        val dialog = QualityProfileDialog(
            activity, R.style.DialogFullscreenPlayer,
            vm.state.links.mapNotNull { it.first?.let(::LinkSource) }, qualityProfile()
        ) { profile ->
            runCatching {
                checkNotNull(ElevateHostAccess.quality).setInt(fragment, profile.id)
            }.onFailure { android.util.Log.w("Elevate", "Quality profile selection failed", it) }
            sourceProfileButton.text = QualityDataHelper.getProfileName(qualityProfile()).asString(ctx)
        }
        dialog.setOnDismissListener {
            vm.state.clearSortedLinksCache()
            if (fragment.isAdded && fragment.view === root && tab == Tab.SOURCES) renderSources()
        }
        dialog.show()
    }

    private fun updateEncodingLabel() {
        val preferences = PreferenceManager.getDefaultSharedPreferences(ctx)
        val values = ctx.resources.getStringArray(R.array.subtitles_encoding_values)
        val names = ctx.resources.getStringArray(R.array.subtitles_encoding_list)
        val index = values.indexOf(preferences.getString(ctx.getString(R.string.subtitles_encoding_key), null))
        encodingButton.text = names.getOrNull(if (index < 0) 0 else index).orEmpty()
    }

    private fun showEncodingDialog() {
        val activity = fragment.activity ?: return
        val preferences = PreferenceManager.getDefaultSharedPreferences(ctx)
        val values = ctx.resources.getStringArray(R.array.subtitles_encoding_values)
        val names = ctx.resources.getStringArray(R.array.subtitles_encoding_list)
        val index = values.indexOf(preferences.getString(ctx.getString(R.string.subtitles_encoding_key), null))
        activity.showDialog(names.toList(), if (index < 0) 0 else index,
            ctx.getString(R.string.subtitles_encoding), true, {}) { selected ->
            val value = values.getOrNull(selected) ?: return@showDialog
            preferences.edit().putString(ctx.getString(R.string.subtitles_encoding_key), value).apply()
            updateForcedEncoding(ctx)
            updateEncodingLabel()
            if (ElevateSubtitleHook.active()?.encodingChanged(fragment) != true)
                fragment.player.seekTime(-1L, PlayerEventSource.UI)
        }
    }

    private fun currentLink(): VideoLink? = ElevateHostAccess.currentLink(fragment)

    private fun sourceGroup(link: VideoLink, api: String): String {
        // A StremioC MainAPI may be renamed to the selected addon.
        val providerClass = APIHolder.allProviders.firstOrNull { it.name == api }
            ?.javaClass?.name.orEmpty()
        val aggregate = when {
            ElevateHostAccess.isStremio(api, providerClass) || api.contains("StremioC", true) -> "StremioC"
            providerClass.contains("StreamPlayAnime", true) -> "StreamPlay-Anime"
            providerClass.contains("StreamPlay", true) || api.contains("StreamPlay", true) -> "StreamPlay"
            providerClass.contains("CineStream", true) || api.contains("CineStream", true) -> "CineStream"
            else -> return api.ifBlank { "Unknown" }
        }
        val extractor = link.first
        val label = Normalizer.normalize(extractor?.name.orEmpty(), Normalizer.Form.NFKC)
        val name = if (aggregate == "StremioC") extractor?.source.orEmpty() else
            label.substringBefore(" [").substringBefore("[").trim()
        val child = name.takeIf { it.isNotBlank() && it.length < 65 } ?: "Other"
        return aggregate + " · " + child
    }

    private fun renderSourceFilters(groups: List<String>) {
        val configuration = ctx.resources.configuration
        val rebuild = groups != filterGroups || configuration != filterConfiguration
        // Capture the focused key before a visibility change or removal can clear focus.
        val focused = if (rebuild && tvControls && overlay.isShown) {
            filterButtons.entries.firstOrNull { it.value.hasFocus() }
        } else null
        val focusedKey = focused?.key
        val restoreFocus = focused != null
        val rowCount = if (groups.size >= 6) 2 else 1
        val visibility = if (groups.size <= 1) View.GONE else View.VISIBLE
        if (groupScroll.visibility != visibility) groupScroll.visibility = visibility
        val height = dp(42 * rowCount)
        if (groupScroll.layoutParams.height != height) {
            groupScroll.layoutParams = groupScroll.layoutParams.apply { this.height = height }
        }
        if (!rebuild) {
            if (renderedFilterSelection != filter) {
                fun updateSelection(key: String?, selected: Boolean) {
                    val item = filterButtons[key] ?: return
                    (item.getChildAt(0) as TextView).setTextColor(
                        if (selected) ColorStateList.valueOf(Color.WHITE) else standardTextColor
                    )
                    item.alpha = if (selected) 1f else .65f
                }
                updateSelection(renderedFilterSelection, false)
                updateSelection(filter, true)
                renderedFilterSelection = filter
            }
            return
        }

        filters.removeAllViews()
        filterButtons.clear()
        if (groups.size > 1) {
            val filterRows = Array(rowCount) {
                LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }.also {
                    filters.addView(it, LinearLayout.LayoutParams(-2, dp(42)))
                }
            }
            val rowWidths = IntArray(rowCount)
            val widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(dp(42), View.MeasureSpec.EXACTLY)
            fun addFilter(value: String?) {
                val item = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView((LayoutInflater.from(ctx).inflate(
                        R.layout.sort_bottom_single_choice, this, false
                    ) as TextView).apply {
                        text = value?.substringAfter(" · ") ?: ctx.getString(R.string.all)
                        styleRow(this, value == filter)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        maxWidth = dp(164)
                    }, LinearLayout.LayoutParams(-2, -2))
                    minimumHeight = dp(36)
                    setPadding(dp(10), 0, dp(10), 0)
                    alpha = if (value == filter) 1f else .65f
                    setOnClickListener { filter = value; renderSources() }
                    enableTvFocus()
                }
                // Keep ALL first; assign subsequent buttons to the shorter row.
                val row = if (rowCount == 2 && rowWidths[1] < rowWidths[0]) 1 else 0
                if (rowCount == 2) {
                    item.measure(widthSpec, heightSpec)
                    rowWidths[row] += item.measuredWidth
                }
                filterRows[row].addView(item, LinearLayout.LayoutParams(-2, -1))
                filterButtons[value] = item
            }
            addFilter(null)
            groups.forEach(::addFilter)
        }
        filterGroups = groups
        filterConfiguration = Configuration(configuration)
        renderedFilterSelection = filter

        if (restoreFocus && tab == Tab.SOURCES && overlay.isShown) {
            val target = filterButtons[focusedKey] ?: filterButtons[null] ?: sourceProfileButton
            target.requestFocus()
        }
    }

    private fun renderSources() {
        if (summaryShowing) return
        sourceProfileButton.text = QualityDataHelper.getProfileName(qualityProfile()).asString(ctx)
        val source = vm.state.generatorState?.response?.apiName.orEmpty()
        val selected = currentLink() ?: chosenLink
        val entries = vm.state.sortLinks(qualityProfile())
            .filter { it.shouldUseLink || it.link == selected }.map { it.link }
        val keys = entries.map { sourceGroup(it, source) }
        val groups = keys.distinct()
        if (groups.size <= 1 || filter !in groups) filter = null
        renderSourceFilters(groups)
        replaceRows(entries.mapIndexedNotNull { index, link ->
            if (filter != null && keys[index] != filter) return@mapIndexedNotNull null
            val name = link.first?.name ?: link.second?.name ?: "Source"
            val title = "$name ${Qualities.getStringByInt(link.first?.quality)}"
            Row(title, {
                if (link != selected) runCatching {
                    val wasPlaying = fragment.playerView?.player?.playWhenReady == true
                    val loadLink = ElevateHostAccess.loadLink
                    if (link != currentLink()) EmbeddedSubtitleController.beforeSourceChange(fragment, link)
                    try {
                        loadLink.invoke(fragment, link, true)
                    } finally {
                        EmbeddedSubtitleController.afterSourceChange(fragment)
                    }
                    if (fragment.playerView?.player?.playWhenReady != wasPlaying) {
                        fragment.player.handleEvent(
                            if (wasPlaying) CSPlayerEvent.Play else CSPlayerEvent.Pause,
                            PlayerEventSource.UI
                        )
                    }
                    chosenLink = link
                    renderSources()
                }.onFailure { android.util.Log.w("Elevate", "Source switch failed", it) }
            }, selected = link == selected)
        })
    }

    private fun renderTracks() {
        val tracks = fragment.player.getVideoTracks()
        val snapshot = ElevateManualAudioTracks.capture(fragment.playerView?.player)
        val trackInstance = vm.state.instance
        val activeVideo = chosenVideo ?: tracks.currentVideoTrack
        val audio = snapshot?.rows.orEmpty()
        val video = tracks.allVideoTracks.sortedBy { it.height?.times(-1) }
        val items = ArrayList<Row>()
        if (snapshot != null && audio.size > 1) {
            items += Row(ctx.getString(R.string.audio_tracks), {}, header = true)
            audio.forEachIndexed { index, item ->
                val language = (
                    item.language?.trim()?.let { raw ->
                        fromTagToLanguageName(raw)
                            ?: fromTagToLanguageName(raw.replace('_', '-').substringBefore('-').lowercase())
                            ?: raw
                    } ?: item.label ?: "Audio"
                ).replaceFirstChar { it.uppercaseChar() }
                val count = item.channelCount
                val channels = when {
                    count <= 0 -> ""
                    count == 1 -> "Mono"
                    count == 2 -> "Stereo"
                    count == 6 -> "5.1"
                    count == 8 -> "7.1"
                    else -> "${count}ch"
                }
                val mime = item.sampleMimeType?.lowercase()?.trim().orEmpty()
                val codec = when {
                    mime.isBlank() -> ""
                    "eac3-joc" in mime -> "Dolby Atmos"
                    "truehd" in mime -> "TrueHD"
                    "eac3" in mime -> "E-AC3"
                    "ac-3" in mime || "ac3" in mime -> "AC3"
                    "aac" in mime || "mp4a" in mime -> "AAC"
                    "opus" in mime -> "Opus"
                    "vorbis" in mime -> "Vorbis"
                    "mp3" in mime -> "MP3"
                    "flac" in mime -> "FLAC"
                    "dts" in mime -> "DTS"
                    "pcm" in mime -> "PCM"
                    "alac" in mime -> "ALAC"
                    "amr" in mime -> "AMR"
                    "/" in mime -> mime.substringAfter('/').uppercase().takeIf { it.isNotBlank() } ?: ""
                    else -> ""
                }
                val label = listOfNotNull(
                    language.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercaseChar() },
                    channels.takeIf { it.isNotBlank() },
                    codec.takeIf { it.isNotBlank() }?.uppercase()
                ).joinToString(" • ")
                items += Row(label, {
                    val media = fragment.playerView?.player
                    try {
                        if (trackInstance == vm.state.instance)
                            ElevateManualAudioTracks.select(snapshot, media, item)
                    } catch (e: Exception) {
                        android.util.Log.w("ElevateAudioSelection", "Could not apply audio track", e)
                    }
                    renderTracks()
                }, selected = item.selected)
            }
        }
        if (video.size > 1) {
            items += Row(ctx.getString(R.string.video_tracks), {}, header = true)
            val selectedVideo = video.indexOf(activeVideo).takeIf { it != -1 }
                ?: video.indexOfFirst { it.id == activeVideo?.id }
            video.forEachIndexed { index, item ->
                val width = item.width ?: -1
                val height = item.height ?: -1
                val title = item.label ?: if (width > 0 && height > 0) "${width}x${height}"
                    else index.toString()
                items += Row(title, {
                    if (width > 0 && height > 0) {
                        Unit
                        fragment.player.setMaxVideoSize(width, height, item.id)
                        chosenVideo = item
                        renderTracks()
                    }
                }, selected = index == selectedVideo)
            }
        }
        replaceRows(items)
    }

    private fun setSubtitle(sub: SubtitleData?) {
        syncImportInstance()
        cancelImports()
        browsingSubtitleGroup = false
        SubtitleLanguageNormalizer.saveExplicitSubtitleLanguage(fragment, vm.state.instance, sub)
        if (ElevateSubtitleHook.active()?.isOverlaySelection(fragment) == true &&
            sub?.url == fragment.player.getCurrentPreferredSubtitle()?.url) {
            pendingSubtitleUrl = null
            if (tab == Tab.SUBTITLES && !inSync) renderSubtitles()
            return
        }
        val before = ElevateHostAccess.capturePlaybackIntent(fragment)

        ElevateSubtitleHook.active()?.rememberExplicit(fragment, vm, sub)
        onManualSubtitle(vm.state.instance, sub)
        pendingSubtitleUrl = sub?.url
        pendingSubtitleInstance = vm.state.instance
        runCatching {
            val requiresReload = ElevateSubtitleHook.needsReload(fragment, sub, "manual") == true

            if (requiresReload) {
                currentLink()?.let { link ->
                    ElevateHostAccess.loadLink.invoke(fragment, link, true)
                    ElevateHostAccess.restorePlaybackIntent(fragment, before)
                    // Native reload replaces Media3 Player; transfer our existing listener.
                    observeCuePlayer(tab == Tab.SUBTITLES)
                }
            }
        }.onFailure {
            pendingSubtitleUrl = null
            android.util.Log.w("ElevatePanelSelect", "Subtitle selection failed", it)
        }
        if (tab == Tab.SUBTITLES && !inSync) renderSubtitles()
    }

    private fun visibleSubtitleUrl(): String? =
        pendingSubtitleUrl?.takeIf { pendingSubtitleInstance == vm.state.instance }
            ?: fragment.player.getCurrentPreferredSubtitle()?.url

    private fun renderSubtitles() {
        syncImportInstance()
        val current = fragment.player.getCurrentPreferredSubtitle()
        val ranks = SubtitleLanguageNormalizer.activeStremioRanks(vm)
        val browsedGroup = if (browsingSubtitleGroup)
            subtitleGroups.getOrNull(selectedGroup - 1)?.first else null
        val tracks = SubtitleLanguageNormalizer.textTracks(fragment.playerView?.player?.currentTracks)
        subtitleGroups = SubtitleLanguageNormalizer.playerGroups(ctx, vm.state.subtitles, tracks, ranks)
        if (pendingSubtitleInstance != vm.state.instance || pendingSubtitleUrl == current?.url ||
            ElevateSubtitleHook.active()?.isOverlaySelection(fragment) == true) pendingSubtitleUrl = null
        if (browsingSubtitleGroup) {
            // A late search result may insert a group before the one being browsed.
            // Preserve its identity, not the previous numeric index.
            val index = subtitleGroups.indexOfFirst { it.first == browsedGroup }
            if (index >= 0) selectedGroup = index + 1
            else browsingSubtitleGroup = false
        }
        if (!browsingSubtitleGroup) {
            val chosen = visibleSubtitleUrl()
            selectedGroup = subtitleGroups.indexOfFirst { (_, subtitles) ->
                subtitles.any { it.url == chosen }
            }.let { if (it < 0) 0 else it + 1 }
        }
        languageAdapter.setNotifyOnChange(false)
        languageAdapter.clear()
        languageAdapter.add(LanguageRow(ctx.getString(R.string.no_subtitles).html()))
        subtitleGroups.forEach { (language, _) -> languageAdapter.add(LanguageRow(language.html())) }
        languageAdapter.addAll(visibleImports)
        languageAdapter.notifyDataSetChanged()
        renderSubtitleOptions()
    }

    private fun renderSubtitleOptions() {
        val current = visibleSubtitleUrl()
        val selected = subtitleGroups.getOrNull(selectedGroup - 1)
        val group = selected?.second.orEmpty()
        val ranks = SubtitleLanguageNormalizer.activeStremioRanks(vm)
        val tracks = SubtitleLanguageNormalizer.textTracks(fragment.playerView?.player?.currentTracks)
        replaceRows(group.mapIndexed { index, sub ->
            val number = index + 1 // Visual option index, not nameSuffix (native picker behavior).
            val label = if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
                val embedded = ctx.getString(R.string.subtitles_from_embedded)
                val original = sub.originalName.trim().takeIf {
                    it.isNotEmpty() && it != selected?.first &&
                        (it.contains(' ') || it.contains('(') || it.contains('-'))
                }
                val detail = listOfNotNull(original, sub.nameSuffix.takeIf { it.isNotBlank() })
                    .distinct().joinToString(" · ")
                "$number ($embedded" + if (detail.isNotEmpty()) " · $detail)" else ")"
            } else {
                val detail = SubtitleLanguageNormalizer.externalDetail(ctx, sub)
                "$number" + (detail?.takeIf { it.isNotBlank() }?.let { "($it)" } ?: "")
            }
            val selected = sub.url == current
            val refreshHook = ElevateSubtitleHook.active()
            val entry = if (refreshHook != null && ElevateSubtitleTranslation.canTranslate(ctx, sub, fragment.playerView?.player))
                ElevateSubtitleLoader.entryFor(sub) else null
            val refreshable = entry != null

            Row(label, { setSubtitle(sub) },
                if (refreshable) ({ button: ImageButton ->
                    val accepted = ElevateSubtitleHook.active()?.refreshSelected(retranslate = false, button = button, expectedUrl = sub.url)
                    if (accepted != true) {
                        ElevateSubtitleHook.active()?.syncPanelRefreshButton(sub.url, button)
                    }
                    Unit
                }) else null,
                if (refreshable) ({ button: ImageButton ->
                    val accepted = ElevateSubtitleHook.active()?.refreshSelected(retranslate = true, button = button, expectedUrl = sub.url)
                    if (accepted != true) {
                        ElevateSubtitleHook.active()?.syncPanelRefreshButton(sub.url, button)
                    }
                    Unit
                }) else null,
                richText = true, selected = selected, refreshUrl = sub.url)
        })
        // Both lists now start at the same top edge with identical 48dp rows.
    }

    private fun updateSyncCues() {
        if (!inSync) return
        updateDisplayedOffset()
        val refreshed = ElevateSubtitleHook.active()?.refreshedCues(fragment)
        val selected = fragment.player.getCurrentPreferredSubtitle()
        val activePlayer = fragment.playerView?.player
        if (syncCueRetryUrl != selected?.url || syncCueRetryPlayer !== activePlayer) {
            syncList.removeCallbacks(syncCueRetry)
            syncCueRetryCount = 0
            syncCueRetryUrl = selected?.url
            syncCueRetryPlayer = activePlayer
        }
        // CloudStream's decoder fills cue data asynchronously after selection.
        val nativeCues = if (refreshed == null) SubtitleSyncCueRepair.cuesForPlayer(fragment) else emptyList()
        val cues = (refreshed ?: SubtitleSyncCueRepair.displayCues(nativeCues, selected?.mimeType)).toList()
        syncList.removeCallbacks(syncCueRetry)
        if (refreshed == null && selected?.origin == SubtitleOrigin.URL &&
            nativeCues.size < 3 && syncCueRetryCount < 40) {
            syncCueRetryCount++
            syncList.postDelayed(syncCueRetry, 250L)
        }
        syncList.visibility = if (cues.isEmpty()) View.GONE else View.VISIBLE
        noCues.visibility = if (cues.isEmpty()) View.VISIBLE else View.GONE
        if (cues.isEmpty()) {
            val progress = selected?.url?.let { ElevateSubtitleHook.active()?.extractionLabel(it, "") }
            noCues.text = progress?.takeIf { it.isNotEmpty() } ?: noCuesLabel
        }
        val target = (fragment.player.getPosition() ?: 0L) + fragment.player.getSubtitleOffset()
        syncAdapter.submitList(cues) {
            if (inSync) {
                syncActiveCue = if (cues.isNotEmpty())
                    syncAdapter.getLatestActiveItem(target) else -1
                if (syncActiveCue >= 0) syncList.scrollToPosition(syncActiveCue)
                scheduleSyncPosition()
            }
        }
        syncAdapter.updateTime(target)
    }

    private fun showSync() {
        if (summaryShowing) return
        if (inSync) finishManualSync()
        cancelSyncCueRetry()
        stopSyncPosition()
        bindRefreshListener()
        tab = Tab.SUBTITLES
        inSync = true
        observeCuePlayer(true)
        buttons.forEach { (key, button) -> button.alpha = if (key == tab) 1f else .55f }
        body.visibility = View.VISIBLE
        episodeList?.visibility = View.GONE
        episodeTitle?.visibility = View.GONE
        seasonSelector()?.visibility = View.GONE
        groupScroll.visibility = View.GONE
        subtitleActions.visibility = View.VISIBLE
        subtitleTools.visibility = View.GONE
        updateSyncHeader(true)
        offsetBeforeSync = fragment.player.getSubtitleOffset()
        manualSyncEdit = ElevateSubtitleHook.active()?.beginManualEdit(fragment)
        ElevateSubtitleHook.active()?.prepareSync()
        panelContent(nativeSync)
        updateDisplayedOffset(force = true)
        updateSyncCues()
    }

}
