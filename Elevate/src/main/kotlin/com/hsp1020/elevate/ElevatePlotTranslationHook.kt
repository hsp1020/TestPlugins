package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import android.text.Editable
import android.text.TextWatcher
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.DownloadedPlayerActivity
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import kotlinx.coroutines.CancellationException
import android.widget.TextView
import java.util.WeakHashMap
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.LinearLayoutManager
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import org.json.JSONObject
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.result.EpisodeAdapter
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.AppContextUtils.shouldShowPlayerMetadata
import com.lagradost.cloudstream3.utils.setTextHtml
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** UI-only translations: never publish modified page/episode LiveData or rebuild the playback index. */
internal class ElevatePlotTranslationHook(
    private val application: Application,
    val engine: TranslationEngine,
    private val swappedPlot: (LoadResponse) -> String?,
    private val ready: (Fragment, Boolean) -> Boolean
) : Application.ActivityLifecycleCallbacks {
    private val translator = ElevateTranslation(application, engine)
    private val translates = engine != TranslationEngine.None
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screens = mutableMapOf<Fragment, Screen>()
    private val players = mutableMapOf<GeneratorPlayer, PlayerScreen>()
    private val hosts = mutableSetOf<FragmentActivity>()

    private data class PlotKey(val url: String, val locale: String, val text: String)
    private data class CompletedPlot(val key: PlotKey, val api: String, val text: String)
    private var completedPlot: CompletedPlot? = null
    private data class WorkReference(val url: String, val api: String, val context: TranslationContext)
    private var lastWorkReference: WorkReference? = null

    private fun workReference(title: String?, sync: Map<String, String>?,
        data: String?, previous: List<String> = emptyList()): TranslationContext? {
        if (!translator.usesContext) return null
        val names = translationContextNames(title, sync?.get("metadata_swap_original_title"),
            sync?.get("metadata_swap_english_title"))
        // Only use existing episode/movie payload aliases belonging to this work.
        val payload = data?.takeIf { it.trimStart().startsWith("{") }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val payloadTitle = payload?.optString("title")
        val aliases = translationContextNames(payloadTitle, payload?.optString("originalTitle"),
            payload?.optString("englishTitle"))
        val compatible = aliases.any { alias -> (names + previous).any { it.equals(alias, true) } }
        val titles = translationContextNames(*(names + previous +
            if (compatible) aliases else emptyList()).toTypedArray())
        return titles.takeIf { it.isNotEmpty() }?.let { TranslationContext(workTitles = it) }
    }
    private data class EpisodeKey(val id: Int, val data: String, val name: String?, val description: String?)
    private data class RangeKey(val url: String, val locale: String,
        val episodes: Set<EpisodeKey>)

    private fun formattedTitle(source: String, translated: String): String {
        val value = translated.html().toString().trim()
        return if (value == source.trim() || value.isBlank()) source else "$value ($source)"
    }

    private data class PaintedText(val original: CharSequence, val shown: CharSequence)

    /** Only presentation views are changed; the native adapter and generator remain untouched. */
    private inner class PlayerScreen(val fragment: GeneratorPlayer, val root: View) {
        private val model = ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java]
        private val lifecycle = fragment.viewLifecycleOwner.lifecycle
        private val title = root.findViewById<TextView>(R.id.player_video_title)
        private val overview = root.findViewById<TextView>(R.id.player_movie_overview)
        private val metadataScrim = root.findViewById<View>(R.id.player_metadata_scrim)
        private var lastOverviewShown = false
        private var forcedOverview = false
        private val overlay = root.findViewById<View>(R.id.player_episode_overlay)
        private val list = root.findViewById<RecyclerView>(R.id.player_episode_list)
        private val nativeTitleMethod by lazy {
            runCatching { GeneratorPlayer::class.java.getDeclaredMethod("getPlayerVideoTitle")
                .apply { isAccessible = true } }.getOrNull()
        }
        private val limitField by lazy {
            runCatching { GeneratorPlayer::class.java.getDeclaredField("limitTitle")
                .apply { isAccessible = true } }.getOrNull()
        }
        private val painted = WeakHashMap<TextView, PaintedText>()
        // Small screen-local memo (including untranslated/failed text); durable cache is shared.
        private val results = LinkedHashMap<TranslationInput, String?>(128, 0.75f, true)
        private var target: String? = null
        private var job: Job? = null
        private var active = false
        private var scheduled = false
        private var applying = false
        private var generation = 0L
        private val render = Runnable { scheduled = false; update() }
        private var lastRows: List<ResultEpisode>? = null
        private var lastFirst = RecyclerView.NO_POSITION
        private var lastLast = RecyclerView.NO_POSITION
        private val visibleRect = android.graphics.Rect()
        private fun overviewShown() = metadataScrim?.isShown == true &&
            !isLayout(PHONE) && root.context.shouldShowPlayerMetadata()

        private val layout = ViewTreeObserver.OnGlobalLayoutListener {
            val shown = overviewShown()
            if (shown != lastOverviewShown) {
                lastOverviewShown = shown
                if (shown) schedule()
            }
            val recycler = list
            if (!translates || overlay?.isShown != true || recycler?.isShown != true) {
                lastRows = null
                lastFirst = RecyclerView.NO_POSITION
                lastLast = RecyclerView.NO_POSITION
            } else if (recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                val rows = (recycler.adapter as? EpisodeAdapter)?.immutableCurrentList
                val manager = recycler.layoutManager as? LinearLayoutManager
                val first = manager?.findFirstVisibleItemPosition()
                    ?: recycler.getChildAt(0)?.let(recycler::getChildAdapterPosition)
                    ?: RecyclerView.NO_POSITION
                val last = manager?.findLastVisibleItemPosition()
                    ?: recycler.getChildAt(recycler.childCount - 1)?.let(recycler::getChildAdapterPosition)
                    ?: RecyclerView.NO_POSITION
                // Do not rescan rows on unrelated player layouts (e.g. progress text).
                val rebound = painted.any { (view, text) ->
                    view !== title && view !== overview && view.isShown &&
                        view.getLocalVisibleRect(visibleRect) &&
                        view.text.toString() == text.original.toString()
                }
                if (rows !== lastRows || first != lastFirst || last != lastLast || rebound) {
                    lastRows = rows
                    lastFirst = first
                    lastLast = last
                    schedule()
                }
            }
        }
        private val scroll = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) schedule()
            }
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE) schedule()
            }
        }
        private val textWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!applying) schedule()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        }

        fun start() {
            if (active) return
            active = true
            root.viewTreeObserver.addOnGlobalLayoutListener(layout)
            if (translates) {
                list?.addOnScrollListener(scroll)
                title?.addTextChangedListener(textWatcher)
            }
            overview?.addTextChangedListener(textWatcher)
            schedule()
        }

        fun schedule() {
            if (!active || scheduled) return
            scheduled = true
            root.post(render)
        }

        private fun original(view: TextView): CharSequence {
            val previous = painted[view]
            if (previous != null && view.text.toString() == previous.shown.toString())
                return previous.original
            if (previous != null) painted.remove(view)
            return view.text
        }

        private fun paint(view: TextView, source: CharSequence, value: CharSequence) {
            if (original(view).toString() != source.toString() ||
                view.text.toString() == value.toString()) return
            if (value.toString() == source.toString()) painted.remove(view)
            else painted[view] = PaintedText(original(view), value)
            applying = true
            try { view.text = value } finally { applying = false }
        }

        private fun reset() {
            generation++
            job?.cancel()
            job = null
            results.clear()
            applying = true
            try {
                painted.forEach { (view, text) ->
                    if (view.text.toString() == text.shown.toString()) view.text = text.original
                }
                painted.clear()
                restoreOverviewVisibility()
            } finally { applying = false }
        }

        private fun restoreOverviewVisibility() {
            if (!forcedOverview) return
            if (model.state.generatorState?.response?.plot.isNullOrBlank())
                overview?.visibility = View.GONE
            forcedOverview = false
        }

        fun pause() {
            if (!active) return
            active = false
            root.removeCallbacks(render)
            scheduled = false
            root.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layout)
            list?.removeOnScrollListener(scroll)
            lastRows = null
            lastFirst = RecyclerView.NO_POSITION
            lastLast = RecyclerView.NO_POSITION
            lastOverviewShown = false
            title?.removeTextChangedListener(textWatcher)
            overview?.removeTextChangedListener(textWatcher)
            reset()
        }

        private fun update() {
            if (!active || !fragment.isAdded || fragment.view !== root ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            val locale = translator.targetLanguage()
            if (target != locale) {
                reset()
                target = locale
            }
            val state = model.state.generatorState ?: return
            val needed = linkedSetOf<TranslationInput>()
            fun translation(source: String, type: TranslationType): String? {
                if (!translates || locale == null || source.isBlank()) return null
                val input = TranslationInput(source, type)
                if (!results.containsKey(input)) needed.add(input)
                return results[input]
            }
            fun description(view: TextView?, source: String?) {
                if (view == null || view.visibility != View.VISIBLE || source.isNullOrBlank()) return
                val raw = source.html()
                if (original(view).toString() != raw.toString()) return
                translation(source, TranslationType.EPISODE_PLOT)?.let { paint(view, raw, it.html()) }
            }

            val name = when (val meta = state.meta) {
                is ResultEpisode -> meta.name
                is ExtractorUri -> meta.name
                else -> null
            }
            val titleView = title
            if (translates && titleView != null && titleView.visibility == View.VISIBLE && !name.isNullOrBlank()) {
                val raw = original(titleView).toString()
                val suffix = " - $name"
                val full = runCatching { nativeTitleMethod?.invoke(fragment) as? String }.getOrNull()
                    ?: raw
                val limit = runCatching { limitField?.getInt(fragment) }.getOrNull() ?: 0
                fun limited(value: String): String = if (limit > 0 && value.length - limit > 3)
                    value.substring(0, limit - 1) + "..." else value
                if (full.endsWith(suffix) && raw == limited(full)) {
                    translation(name, TranslationType.EPISODE_TITLE)?.let { value ->
                        paint(titleView, raw, limited(full.removeSuffix(suffix) + " - " +
                            formattedTitle(name, value)))
                    }
                }
            }
            // The native view may contain a different provider's original synopsis.
            // Validate that binding separately from the selected translation source.
            val response = state.response
            val overviewView = overview
            if (response != null && overviewView != null && overviewShown()) {
                val native = response.plot?.takeIf(String::isNotBlank)
                val source = swappedPlot(response) ?: native
                if (source == null) {
                    restoreOverviewVisibility()
                } else {
                    val raw = native?.html() ?: original(overviewView)
                    if (original(overviewView).toString() == raw.toString() &&
                        (native == null || overviewView.visibility == View.VISIBLE)) {
                        val done = if (translates) completedPlot?.takeIf {
                            it.key.url == response.url && it.api == response.apiName &&
                                it.key.locale == locale && it.key.text == source
                        }?.text else null
                        val value = done ?: translation(source, TranslationType.MAIN_PLOT) ?: source
                        paint(overviewView, raw, value.html())
                        if (native == null && overviewView.visibility != View.VISIBLE) {
                            forcedOverview = true
                            overviewView.visibility = View.VISIBLE
                        }
                    }
                    if (native != null) forcedOverview = false
                }
            }

            // Never enumerate the complete generator or adapter list.
            val recycler = list
            if (translates && overlay?.isShown == true && recycler?.isShown == true &&
                recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                val rows = (recycler.adapter as? EpisodeAdapter)?.immutableCurrentList.orEmpty()
                for (i in 0 until recycler.childCount) {
                    val child = recycler.getChildAt(i)
                    if (!child.getLocalVisibleRect(visibleRect)) continue
                    val row = rows.getOrNull(recycler.getChildAdapterPosition(child)) ?: continue
                    val rowName = row.name
                    val view = child.findViewById<TextView>(R.id.episode_text)
                    if (view != null && !rowName.isNullOrBlank()) {
                        val raw = "${row.episode}. $rowName"
                        if (original(view).toString() == raw)
                            translation(rowName, TranslationType.EPISODE_TITLE)?.let { paint(view, raw,
                                "${row.episode}. ${formattedTitle(rowName, it)}") }
                    }
                    description(child.findViewById<TextView>(R.id.episode_descript), row.description)
                }
            }
            if (locale == null || needed.isEmpty() || job?.isActive == true) return
            val epoch = generation
            val previous = lastWorkReference?.takeIf {
                response != null && it.url == response.url && it.api == response.apiName
            }?.context?.workTitles.orEmpty()
            val reference = workReference(response?.name, response?.syncData,
                (state.meta as? ResultEpisode)?.data ?: (response as? MovieLoadResponse)?.dataUrl, previous)
            job = scope.launch {
                val translated = try {
                    translator.translateTyped(needed, locale, reference)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { emptyMap() }
                if (!active || generation != epoch) return@launch
                for (source in needed) results[source] = translated[source]
                while (results.size > 128) results.remove(results.keys.first())
                job = null
                // Resolve the current visible views again, never hold recycled row references.
                schedule()
            }
        }
    }

    private inner class Screen(val fragment: Fragment, val root: View) {
        private val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        private val owner = fragment.viewLifecycleOwner.isolatedElevateOwner()
        private val plot = root.findViewById<TextView>(R.id.result_description)
        private val episodeList = root.findViewById<RecyclerView>(R.id.result_episodes)
        private fun adapter() = episodeList?.adapter as? EpisodeAdapter
        private val episodeTitleViews = WeakHashMap<TextView, Pair<String, String>>()
        private val episodePlotViews = WeakHashMap<TextView, PaintedText>()
        private var rangeTitles: Map<Int, Pair<String, String>> = emptyMap()
        // Diagnostic only: observe visible row text through the existing pre-draw callback.
        private val auditVisible = WeakHashMap<View, String>()
        private fun auditVisibleRows() {
            val list = episodeList ?: return
            val items = episodes() ?: return
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                val row = items.getOrNull(list.getChildAdapterPosition(child)) ?: continue
                val title = child.findViewById<TextView>(R.id.episode_text)?.text?.toString()
                val stamp = "${row.id}:${title?.hashCode()}:${row.description?.hashCode()}"
                if (auditVisible.put(child, stamp) != stamp)
                    EpisodeMetaAudit.log("VISIBLE_TITLE", "page=${page()?.url?.hashCode()} row=${row.id} title=${EpisodeMetaAudit.text(title)} modelPlot=${EpisodeMetaAudit.text(row.description)}")
            }
        }
        private val titleRender = android.view.ViewTreeObserver.OnPreDrawListener {
            val plotChanged = applyCachedPlot()
            val episodeChanged = applyEpisodePresentation()
            auditVisibleRows()
            !plotChanged && !episodeChanged
        }
        private var workKey: PlotKey? = null
        private var rangeKey: RangeKey? = null
        private var workResult: Map<String, String> = emptyMap()
        private var rangeResult: Map<TranslationInput, String> = emptyMap()
        private var resolvedTexts: Set<TranslationInput> = emptySet()
        private var workDone = false
        private var paused = false
        private var workJob: Job? = null
        private var rangeJob: Job? = null
        private var translatedPage: ResultData? = null
        private var translatedAdapter: EpisodeAdapter? = null
        private var episodeVersion = 0L
        private var appliedVersion = -1L
        private var active = true
        private var scheduled = false
        private val render = Runnable { scheduled = false; update() }
        private val pageObserver = Observer<Resource<ResultData>?> { schedule() }
        private val episodeObserver = Observer<Resource<List<ResultEpisode>>?> {
            episodeVersion++
            schedule()
        }

        fun start() {
            root.viewTreeObserver.addOnPreDrawListener(titleRender)
            model.page.observe(owner, pageObserver)
            model.episodes.observe(owner, episodeObserver)
            schedule()
        }

        fun schedule() {
            if (!active || paused || scheduled) return
            scheduled = true
            root.post(render)
        }

        fun resume() {
            paused = false
            schedule()
        }

        private fun page() = (model.page.value as? Resource.Success<ResultData>)?.value
        private fun episodes() = (model.episodes.value as? Resource.Success<List<ResultEpisode>>)?.value

        private fun referenceFor(page: ResultData, rows: List<ResultEpisode>?): TranslationContext? {
            if (!translator.usesContext) return null
            val api = page.apiName.asString(root.context)
            val previous = lastWorkReference?.takeIf { it.url == page.url && it.api == api }
                ?.context?.workTitles.orEmpty()
            return workReference(page.title, page.syncData, rows?.firstOrNull()?.data, previous)?.also {
                lastWorkReference = WorkReference(page.url, api, it)
            }
        }
        private fun episodeTexts(items: List<ResultEpisode>) = items.flatMap { row ->
            listOfNotNull(row.name?.let { TranslationInput(it, TranslationType.EPISODE_TITLE) },
                row.description?.let { TranslationInput(it, TranslationType.EPISODE_PLOT) })
        }

        // Reuse the existing pre-draw pass only while an observed update is pending.
        private fun applyCachedPlot(): Boolean {
            if (!active || paused || !scheduled || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return false
            val key = workKey ?: return false
            val text = workResult[key.text] ?: return false
            val page = page() ?: return false
            if (page.url != key.url || page.plotText.asString(root.context).orEmpty() != key.text ||
                translator.targetLanguage() != key.locale ||
                !fragment.isAdded || fragment.view !== root) return false
            return applyPlot(page, text)
        }

        private fun applyPlot(page: ResultData, text: String): Boolean {
            val view = plot ?: return false
            if (translatedPage !== page || view.text.toString() != text.html().toString()) {
                view.setTextHtml(txt(text))
                translatedPage = page
                if (fragment is ResultFragmentTv && !isLayout(EMULATOR)) {
                    // Match the native TV description dialog, using the translated body.
                    view.setOnClickListener {
                        if (page() === page)
                            AlertDialog.Builder(view.context, R.style.AlertDialogCustom)
                                .setMessage(view.text)
                                .setTitle(page.plotHeaderText.asString(view.context)).show()
                    }
                }
                return true
            }
            return false
        }

        private fun restorePlot() {
            val previous = translatedPage ?: return
            translatedPage = null
            if (page() !== previous) return
            val view = plot ?: return
            view.setTextHtml(previous.plotText)
            if (fragment is ResultFragmentTv && !isLayout(EMULATOR)) {
                view.setOnClickListener {
                    AlertDialog.Builder(view.context, R.style.AlertDialogCustom)
                        .setMessage(previous.plotText.asString(view.context).html())
                        .setTitle(previous.plotHeaderText.asString(view.context)).show()
                }
            }
        }

        // Correct an already translated row before a native adapter rebind is drawn.
        // Check both the current source and the bound episode; never paint another row's text.
        private fun applyEpisodePresentation(): Boolean {
            if (!active || paused || rangeResult.isEmpty() ||
                !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return false
            val key = rangeKey ?: return false
            if (page()?.url != key.url) return false
            val list = episodeList ?: return false
            val items = episodes() ?: return false
            val bound = adapter()?.immutableCurrentList ?: return false
            var changed = false
            for (i in 0 until list.childCount) {
                val child = list.getChildAt(i)
                val position = list.getChildAdapterPosition(child)
                val row = items.getOrNull(position) ?: continue
                val current = bound.getOrNull(position) ?: continue
                if (current.id != row.id || current.data != row.data ||
                    EpisodeKey(row.id, row.data, row.name, row.description) !in key.episodes) continue
                val view = child.findViewById<TextView>(R.id.episode_text)
                val names = rangeTitles[row.id]
                if (view != null && names != null && current.name == row.name &&
                    view.text.toString() == names.first) {
                    episodeTitleViews[view] = names
                    view.text = names.second
                    changed = true
                    EpisodeMetaAudit.log("UI_TITLE", "page=${key.url.hashCode()} row=${row.id} before=${EpisodeMetaAudit.text(names.first)} after=${EpisodeMetaAudit.text(view.text.toString())}")
                }
                val source = row.description ?: continue
                val translated = rangeResult[TranslationInput(source, TranslationType.EPISODE_PLOT)] ?: continue
                if (current.description != source) continue
                val description = child.findViewById<TextView>(R.id.episode_descript) ?: continue
                val text = description.text.toString()
                val raw = source.html()
                if (text != raw.toString()) continue
                val shown = translated.html()
                if (text == shown.toString()) continue
                episodePlotViews[description] = PaintedText(raw, shown)
                description.text = shown
                changed = true
            }
            return changed
        }

        private fun restoreEpisodeTitles() {
            episodeTitleViews.forEach { (view, names) ->
                if (view.text.toString() == names.second) view.text = names.first
            }
            episodeTitleViews.clear()
            rangeTitles = emptyMap()
            episodePlotViews.forEach { (view, text) ->
                if (view.text.toString() == text.shown.toString()) view.text = text.original
            }
            episodePlotViews.clear()
        }

        private fun applyRange(items: List<ResultEpisode>) {
            if (rangeResult.isEmpty() || appliedVersion == episodeVersion) return
            val adapter = adapter() ?: return
            rangeTitles = items.mapNotNull { row ->
                val name = row.name ?: return@mapNotNull null
                val translated = rangeResult[TranslationInput(name, TranslationType.EPISODE_TITLE)] ?: return@mapNotNull null
                val shown = formattedTitle(name, translated)
                if (shown == name) null else row.id to ("${row.episode}. $name" to "${row.episode}. $shown")
            }.toMap()
            val updated = items.map { row ->
                val description = row.description?.let { rangeResult[TranslationInput(it, TranslationType.EPISODE_PLOT)] }
                if (description == null || description == row.description) row else row.copy(description = description)
            }
            if (updated != items) {
                adapter.submitList(updated)
                updated.forEach { EpisodeMetaAudit.log("TRANSLATED_ADAPTER", "page=${page()?.url?.hashCode()} ${EpisodeMetaAudit.row(it)}") }
                translatedAdapter = adapter
            }
            appliedVersion = episodeVersion
            applyEpisodePresentation()
        }

        private fun restoreRange() {
            val previous = translatedAdapter ?: return
            translatedAdapter = null
            if (adapter() === previous) episodes()?.let { previous.submitList(it) }
        }

        private fun clearWork() {
            workJob?.cancel()
            workJob = null
            workKey = null
            workResult = emptyMap()
            workDone = false
            restorePlot()
        }

        private fun clearRange() {
            rangeJob?.cancel()
            rangeJob = null
            rangeKey = null
            rangeResult = emptyMap()
            resolvedTexts = emptySet()
            appliedVersion = -1
            restoreEpisodeTitles()
            restoreRange()
        }

        private fun update() {
            if (!active || paused || !fragment.isAdded || fragment.view !== root ||
                !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            val target = translator.targetLanguage()
            if (target == null) {
                clearWork()
                clearRange()
                return
            }
            val page = page() ?: return
            if (workKey?.let { it.url != page.url || it.locale != target } == true) clearWork()
            if (rangeKey?.let { it.url != page.url || it.locale != target } == true) clearRange()
            if (!ready(fragment, false)) return
            val key = PlotKey(page.url, target, page.plotText.asString(root.context).orEmpty())
            if (workKey != key) {
                clearWork()
                workKey = key
            }
            if (!workDone && workJob?.isActive != true) {
                val reference = referenceFor(page, episodes())
                workJob = scope.launch {
                    val translated = translator.translateMany(listOf(key.text), key.locale, TranslationType.MAIN_PLOT, reference)
                    if (workKey == key && active) {
                        workResult = translated
                        workDone = true
                        translated[key.text]?.let {
                            completedPlot = CompletedPlot(key, page.apiName.asString(root.context), it)
                        }
                        schedule()
                    }
                }
            }
            workResult[key.text]?.let { applyPlot(page, it) }

            // This LiveData is CloudStream's current range, not its complete episode index.
            val items = episodes()
            if (items == null || !ready(fragment, true)) {
                EpisodeMetaAudit.log("TRANSLATION_WAIT", "page=${page.url.hashCode()} count=${items?.size} ready=false_or_empty")
                return
            }
            if (items.isEmpty()) {
                clearRange()
                return
            }
            val selected = RangeKey(page.url, target,
                items.mapTo(HashSet()) { EpisodeKey(it.id, it.data, it.name, it.description) })
            if (rangeKey != selected) {
                rangeJob?.cancel()
                rangeJob = null
                val texts = episodeTexts(items).toSet()
                rangeResult = rangeResult.filterKeys { it in texts }
                resolvedTexts = resolvedTexts.intersect(texts)
                rangeKey = selected
                appliedVersion = -1
            }
            if (rangeJob?.isActive != true) {
                val texts = episodeTexts(items)
                    .filter { it.text.isNotBlank() && it !in resolvedTexts }.distinct()
                if (texts.isNotEmpty()) {
                    items.forEach { EpisodeMetaAudit.log("TRANSLATION_RANGE_IN", "page=${page.url.hashCode()} target=$target ${EpisodeMetaAudit.row(it)}") }
                    val reference = referenceFor(page, items)
                    rangeJob = scope.launch {
                        val results = translator.translateTyped(texts, target, reference)
                        EpisodeMetaAudit.log("TRANSLATION_RANGE_DONE", "page=${page.url.hashCode()} target=$target input=${texts.size} results=${results.size} active=$active current=${rangeKey == selected}")
                        if (rangeKey == selected && active) {
                            rangeResult = rangeResult + results
                            resolvedTexts = resolvedTexts + texts
                            appliedVersion = -1
                            schedule()
                        }
                    }
                }
            }
            applyRange(items)
        }

        fun pause() {
            paused = true
            root.removeCallbacks(render)
            scheduled = false
            workJob?.cancel()
            workJob = null
            rangeJob?.cancel()
            rangeJob = null
        }

        fun stop() {
            active = false
            pause()
            root.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(titleRender)
            model.page.removeObserver(pageObserver)
            model.episodes.removeObserver(episodeObserver)
            clearWork()
            clearRange()
        }
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, fragment: Fragment,
            view: View, savedInstanceState: Bundle?) {
            if (fragment is GeneratorPlayer) {
                if (!players.containsKey(fragment)) players[fragment] = PlayerScreen(fragment, view)
                if (fragment.viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    players[fragment]?.start()
                return
            }
            if (!translates || (fragment !is ResultFragmentPhone && fragment !is ResultFragmentTv)) return
            if (!screens.containsKey(fragment)) screens[fragment] = Screen(fragment, view).also { it.start() }
        }
        override fun onFragmentStarted(fm: FragmentManager, fragment: Fragment) {
            screens[fragment]?.resume()
            (fragment as? GeneratorPlayer)?.let { players[it]?.start() }
        }
        override fun onFragmentStopped(fm: FragmentManager, fragment: Fragment) {
            screens[fragment]?.pause()
            (fragment as? GeneratorPlayer)?.let { players[it]?.pause() }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            screens.remove(fragment)?.stop()
            (fragment as? GeneratorPlayer)?.let { players.remove(it)?.pause() }
        }
    }

    fun refresh(fragment: Fragment) {
        screens[fragment]?.schedule()
        refreshPlayers()
    }

    fun refreshPlayers() { players.values.forEach { it.schedule() } }

    private fun attach(activity: FragmentActivity) {
        if (activity !is MainActivity && activity !is DownloadedPlayerActivity) return
        if (!hosts.add(activity)) return
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
        fun scan(manager: FragmentManager) {
            manager.fragments.forEach { fragment ->
                fragment.view?.let { callbacks.onFragmentViewCreated(manager, fragment, it, null) }
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun detach() {
        hosts.forEach { it.supportFragmentManager.unregisterFragmentLifecycleCallbacks(callbacks) }
        hosts.clear()
        screens.values.toList().forEach { it.stop() }
        screens.clear()
        players.values.toList().forEach { it.pause() }
        players.clear()
        completedPlot = null
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let(::attach)
    }

    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        detach()
        scope.cancel()
        translator.stop()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) { (activity as? FragmentActivity)?.let(::attach) }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) {
        if (activity !is FragmentActivity || !hosts.remove(activity)) return
        activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(callbacks)
        screens.keys.filter { it.activity === activity || it.activity == null }.forEach { screens.remove(it)?.stop() }
        players.keys.filter { it.activity === activity || it.activity == null }.forEach { players.remove(it)?.pause() }
    }
}
