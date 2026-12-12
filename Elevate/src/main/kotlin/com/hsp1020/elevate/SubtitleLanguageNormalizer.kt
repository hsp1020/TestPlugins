package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Tracks
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.DownloadFileGenerator
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.Companion.toSubtitleMimeType
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement
import com.lagradost.safefile.SafeFile
import android.app.Dialog
import android.os.Bundle
import android.text.Spanned
import android.view.View
import android.view.ViewTreeObserver
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.HeaderViewListAdapter
import android.widget.ListView
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.utils.AppContextUtils.sortSubs
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.FullScreenPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.getAutoSelectLanguageTagIETF

/**
 * Localize plugin subtitle groups before the native picker builds its originalName groups.
 * Keep each URL, headers and language code; the native picker still owns selection/options.
 */
internal class SubtitleLanguageNormalizer(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var host: FragmentActivity? = null
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var removeObserver: (() -> Unit)? = null
    private var focusTree: ViewTreeObserver? = null
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
        fragment?.view?.post { inspectSingleOptionDialog() }
    }
    private var singleDialog: Dialog? = null
    private var singleGroups: ListView? = null
    private var singleOptions: ListView? = null
    private var singleOptionAdapter: ArrayAdapter<Spanned>? = null
    private var singleOptionItem: Spanned? = null
    private var originalColumns: Pair<LinearLayout.LayoutParams, LinearLayout.LayoutParams>? = null
    private var originalGroupClick: AdapterView.OnItemClickListener? = null
    private var singleGroupClick: AdapterView.OnItemClickListener? = null
    private var pendingDialogView: android.view.View? = null
    private val onDialogDetached = object : android.view.View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: android.view.View) = Unit
        override fun onViewDetachedFromWindow(view: android.view.View) {
            if (pendingDialogView !== view) return
            view.removeOnAttachStateChangeListener(this)
            pendingDialogView = null
            clearSingleOptionDialog()
            val f = fragment ?: return
            val vm = model ?: return
            f.view?.post {
                if (fragment === f && model === vm) normalize(vm)
            }
        }
    }
    private val dialogField = runCatching {
        FullScreenPlayer::class.java.getDeclaredField("selectSourceDialog")
            .apply { isAccessible = true }
    }.getOrNull()

    private fun clearSingleOption() {
        val adapter = singleOptionAdapter
        if (adapter?.count == 1 && adapter.getItem(0) === singleOptionItem) adapter.clear()
        singleOptionAdapter = null
        singleOptionItem = null
    }

    private fun clearSingleOptionDialog() {
        clearSingleOption()
        originalColumns?.let { (language, subtitles) ->
            singleGroups?.layoutParams = language
            singleOptions?.layoutParams = subtitles
        }
        originalColumns = null
        val list = singleGroups
        if (list?.onItemClickListener === singleGroupClick) {
            list?.onItemClickListener = originalGroupClick
        }
        singleDialog = null
        singleGroups = null
        singleOptions = null
        originalGroupClick = null
        singleGroupClick = null
    }

    internal data class SubtitleChoice(
        val subtitle: SubtitleData, val title: String, val originalIndex: Int
    )

    // Share original extractor descriptions through the existing URL metadata cache,
    // without modifying nameSuffix, which is part of the native track identity.
    companion object {
        private val manualChoices = java.util.WeakHashMap<GeneratorPlayer, Int>()
        internal fun markManualSubtitle(player: GeneratorPlayer, instance: Int) {
            synchronized(manualChoices) { manualChoices[player] = instance }
        }
        private fun manuallyChanged(player: GeneratorPlayer, instance: Int): Boolean =
            synchronized(manualChoices) { manualChoices[player] == instance }

        private val embeddedSdhLabel = Regex("""(?i)\b(?:SDH|CC|HOH|HI)\b|hearing[\s-]*impaired""")
        private val embeddedForcedLabel = Regex("""(?i)\bforced?\b|강제""")
        private val embeddedTrackPrefix = Regex("""^\d+:""")

        // Within a language: embedded (normal, forced, SDH), SubMaker in arrival
        // order, then the addon's own rank. Reserve enough space for any Int sequence.
        private const val SUBMAKER_BASE = 3L
        private const val ADDON_BASE = 1L shl 32
        internal fun subtitlePriority(
            sub: SubtitleData, tracks: Tracks?, stremioRanks: Map<*, *>?
        ): Long {
            if (sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO) {
                ElevateSubMaker.searchRank(sub.url)?.let { return SUBMAKER_BASE + it }
                return ADDON_BASE + ((stremioRanks?.get(sub.url) as? Number)?.toInt() ?: 40_000)
            }
            val format = tracks?.groups?.asSequence()
                ?.filter { it.type == C.TRACK_TYPE_TEXT }
                ?.flatMap { group -> (0 until group.length).asSequence().map(group::getTrackFormat) }
                ?.firstOrNull { it.id?.replace(embeddedTrackPrefix, "") == sub.url }
            val description = listOfNotNull(sub.nameSuffix, format?.label).joinToString(" ")
            val sdh = (format?.roleFlags?.and(
                C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND
            ) ?: 0) != 0 || embeddedSdhLabel.containsMatchIn(description)
            val forced = (format?.selectionFlags?.and(C.SELECTION_FLAG_FORCED) ?: 0) != 0 ||
                embeddedForcedLabel.containsMatchIn(description)
            return when {
                sdh -> 2L
                forced -> 1L
                else -> 0L
            }
        }

        /** Keep native indices for selection and preserve native order on ties. */
        internal fun subtitleOptionOrder(
            items: List<SubtitleData>, tracks: Tracks?, ranks: Map<*, *>?
        ): List<Int> {
            val priorities = LongArray(items.size) { subtitlePriority(items[it], tracks, ranks) }
            return items.indices.sortedBy { priorities[it] }
        }

        private fun matchesAppLanguage(sub: SubtitleData, appLanguage: String): Boolean {
            if (isTranslationAction(sub)) return false
            val code = sub.languageCode?.replace('_', '-')
            val tag = SubtitleHelper.fromCodeToLangTagIETF(code)
                ?: SubtitleHelper.fromCodeToLangTagIETF(code?.substringBefore('-'))
                ?: sub.getIETF_tag()
            return tag?.substringBefore('-').equals(appLanguage, true)
        }

        internal fun <T> appLanguageFirst(
            context: Context, groups: List<T>, subtitles: (T) -> List<SubtitleData>
        ): List<T> {
            val language = getCurrentLocale(context).substringBefore('-')
            val (matching, rest) = groups.partition { group ->
                subtitles(group).any { matchesAppLanguage(it, language) }
            }
            return if (matching.isEmpty()) groups else matching + rest
        }

        internal fun sortPopup(dialog: Dialog, vm: PlayerGeneratorViewModel, mediaTracks: Tracks?): Boolean {
            val list = dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return false
            if (list.getTag(R.id.sort_subtitles) is IntArray) return true
            val wrapper = list.adapter
            val adapter = (if (wrapper is HeaderViewListAdapter) wrapper.wrappedAdapter else wrapper)
                as? ArrayAdapter<*> ?: return false

            val grouped = sortSubs(vm.state.subtitles).groupBy { it.originalName }.values.toList()
            if (adapter.count != grouped.size + 1) return false
            val texts = (0 until adapter.count).map { adapter.getItem(it) as? Spanned ?: return false }
            // Prefer the native language code for embedded tracks; online labels may contain filenames.
            val langs = grouped.map { group ->
                val label = group.first().originalName.substringBefore(" · ").substringBefore(" — ").trim()
                group.firstOrNull { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }?.getIETF_tag()
                    ?: SubtitleHelper.fromLanguageToTagIETF(label)
                    ?: SubtitleHelper.fromLanguageToTagIETF(label, halfMatch = true)
                    ?: label
            }
            val starts = langs.withIndex().groupBy({ it.value }, { it.index })
                .mapValues { (_, positions) -> positions.first() }
            val activeRanks = activeStremioRanks(vm)
            val ranks = grouped.map { sameName ->
                sameName.minOf { sub ->
                    subtitlePriority(sub, mediaTracks, activeRanks)
                }
            }
            val nativeOrder = grouped.indices.sortedWith(
                compareBy<Int> { starts[langs[it]] ?: it }.thenBy { ranks[it] }.thenBy { it }
            )

            val order = appLanguageFirst(dialog.context, nativeOrder) { grouped[it] }
            if (order.indices.all { order[it] == it }) return true
            val originalClick = list.onItemClickListener ?: return false
            val previouslySelected = list.checkedItemPosition
            @Suppress("UNCHECKED_CAST")
            val editable = adapter as ArrayAdapter<Spanned>
            editable.clear()
            editable.addAll(listOf(texts.first()) + order.map { texts[it + 1] })
            list.setTag(R.id.sort_subtitles, order.toIntArray())
            list.onItemClickListener = AdapterView.OnItemClickListener { parent, view, position, id ->
                val originalPosition = if (position in 1..order.size) order[position - 1] + 1 else position
                originalClick.onItemClick(parent, view, originalPosition, id)
                list.setItemChecked(position, true)
            }
            val selected = if (previouslySelected in 1..order.size)
                order.indexOf(previouslySelected - 1) + 1 else previouslySelected
            if (selected >= 0) {
                list.setItemChecked(selected, true)
                list.setSelection(selected)
            }
            return true
        }

        private val numericEntity = Regex("&#(?:x([0-9a-fA-F]+)|([0-9]+));")

        internal fun displayName(raw: String): String {
            val input = raw.replace("&amp;#", "&#", ignoreCase = true)
            if (!input.contains("&#")) return raw
            return numericEntity.replace(input) { match ->
                val hex = match.groupValues[1]
                val cp = (if (hex.isNotEmpty()) hex.toIntOrNull(16)
                    else match.groupValues[2].toIntOrNull())
                if (cp == null || !Character.isValidCodePoint(cp) || cp in 0xD800..0xDFFF)
                    match.value else String(Character.toChars(cp))
            }
        }

        /** Use exactly the same display title for manual and automatic subtitle downloads. */
        internal fun subtitleChoices(context: Context, subs: List<SubtitleData>): List<SubtitleChoice> {
            val ranks = stremioRanks()
            val details = stremioDetailCache()
            val localize = ElevateFeaturePrefs.enabled(context, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)
            val appLanguage = getCurrentLocale(context).substringBefore('-')
            data class Row(val index: Int, val language: String, val suffix: String, val priority: Int, val rank: Long)

            val rows = subs.mapIndexedNotNull { index, sub ->
                if (!isSelectable(sub)) return@mapIndexedNotNull null
                val label = if (localize) localized(sub, ranks) else sub
                val rank = subtitlePriority(sub, null, ranks)
                val priority = when {
                    matchesAppLanguage(sub, appLanguage) -> 0
                    rank in SUBMAKER_BASE until ADDON_BASE -> 1
                    // StremioC encodes the provider family before the configured addon index.
                    rank in ADDON_BASE until ADDON_BASE + 10_000 -> 2
                    rank in ADDON_BASE + 10_000 until ADDON_BASE + 20_000 -> 3
                    rank in ADDON_BASE + 20_000 until ADDON_BASE + 30_000 -> 4
                    else -> 5
                }
                Row(index, displayName(label.originalName), label.nameSuffix, priority, rank)
            }
            // A language may span several priority groups. Keep its numbering continuous.
            val counts = java.util.TreeMap<String, Int>(String.CASE_INSENSITIVE_ORDER)
            return rows.sortedWith(compareBy<Row> { it.priority }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.language }
                .thenBy { it.rank }.thenBy { it.index }).map { row ->
                val sub = subs[row.index]
                val number = (counts[row.language] ?: 0) + 1
                counts[row.language] = number
                val detail = ElevateSubMaker.searchLabel(sub.url)
                    ?: details?.get(sub.url)?.takeIf { it.isNotBlank() }
                    ?: displayName(row.suffix).takeIf { it.isNotBlank() && it.toIntOrNull() == null }
                val title = "${row.language} $number" + (detail?.takeIf { it.isNotBlank() }?.let { "($it)" } ?: "")
                SubtitleChoice(sub, title, row.index)
            }
        }

        internal fun isTranslationAction(sub: SubtitleData) =
            sub.originalName.startsWith("Make ", true) || sub.originalName.startsWith("Translate ", true)

        /** StremioC's saved URL ranks are meaningful only for its playback. */
        internal fun activeStremioRanks(vm: PlayerGeneratorViewModel): Map<*, *>? {
            val api = vm.state.generatorState?.response?.apiName ?: return null
            val isStremio = api.equals("StremioC", true) || APIHolder.allProviders.any {
                it.name == api && it.javaClass.name == "com.hsp1020.StremioC"
            }
            return if (isStremio) stremioRanks() else null
        }

        internal fun isSelectableLabel(raw: String): Boolean {
            val language = raw.substringBefore(" · ").substringBefore(" — ")
                .substringBefore(" (").trim().replace(Regex("""\s+\d+$"""), "").trim()
            return language.isNotBlank() && !language.equals("Unknown", true) &&
                !language.equals("und", true)
        }
        internal fun isSelectable(sub: SubtitleData): Boolean = isSelectableLabel(sub.originalName)

        /** Shared with the integrated player panel; details are indexed by subtitle URL. */
        internal fun stremioDetailCache(): MutableMap<String, String>? = runCatching {
            val method = APIHolder::class.java.methods.firstOrNull { it.name == "getAllProviders" }
            val provider = (method?.invoke(APIHolder) as? Iterable<*>)?.firstOrNull {
                it?.javaClass?.name == "com.hsp1020.StremioC"
            } ?: return@runCatching null
            val field = provider.javaClass.getDeclaredField("subtitleDetailByUrl")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val cache = field.get(null) as? MutableMap<String, String>
            cache
        }.getOrNull()
    internal fun stremioRanks(): Map<*, *>? = runCatching {
        val method = APIHolder::class.java.methods.firstOrNull { it.name == "getAllProviders" }
        val providers = method?.invoke(APIHolder) as? Iterable<*>
        val provider = providers?.firstOrNull {
            it?.javaClass?.name == "com.hsp1020.StremioC"
        } ?: return@runCatching null
        val field = provider.javaClass.getDeclaredField("subtitleOrderByUrl")
            .apply { isAccessible = true }
        field.get(null) as? Map<*, *>
    }.getOrNull()

    internal fun localized(sub: SubtitleData, ranks: Map<*, *>?): SubtitleData {
        // Keep the player's original embedded track object (including its language code).
        // Media3 reports the same track again after reload; copied data is not equal to it.
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return sub
        // ms-ind is used for Indonesian next to a separate ms (Malay) track.
        // Do not treat unrecognized language tags as generic Malay.
        val code = if (sub.languageCode.equals("ms-ind", ignoreCase = true)) "id"
            else sub.languageCode
        if (sub.origin != SubtitleOrigin.URL) return sub

        // StremioC preserves subtitle detail metadata separately from the language group.
        // Rank ranges 1000/10000/20000 refer to registered StremioC/CineStream/StreamPlay addons.
        val rank = (ranks?.get(sub.url) as? Number)?.toInt()
        val integrationSubtitle = rank != null && rank >= 10_000

        val sourceName = sub.originalName.trim()
        val stremio = sourceName.endsWith(" (Stremio)", ignoreCase = true)
        val languageName = (if (stremio)
            sourceName.dropLast(" (Stremio)".length).trim() else sourceName)
            .substringBefore(" · ").substringBefore(" — ").trim()
        val exactLanguage = languageName.substringBefore(" (").trim()
        val tag = SubtitleHelper.fromCodeToLangTagIETF(exactLanguage)
            ?: SubtitleHelper.fromLanguageToTagIETF(exactLanguage)
            ?: (if (!sourceName.startsWith("Make ", ignoreCase = true) &&
                !sourceName.startsWith("Translate ", ignoreCase = true))
                SubtitleHelper.fromCodeToLangTagIETF(code)
                    ?: SubtitleHelper.fromLanguageToTagIETF(code) else null)
            ?: return sub
        val displayLanguage = SubtitleHelper.fromTagToLanguageName(tag) ?: return sub
        val displayed = displayLanguage + if (stremio && !integrationSubtitle) " (Stremio)" else ""
        if (displayed == sub.originalName && code == sub.languageCode) return sub

        // Native right-hand options keep the original track label when it held detail.
        val details = sourceName.substringAfter(" · ", "").ifBlank { sub.nameSuffix }
        return sub.copy(originalName = displayed, nameSuffix = details, languageCode = tag)
    }

    }

    private fun stremioSubtitleDetail(url: String): String? = stremioDetailCache()?.get(url)

    private fun inspectSingleOptionDialog() {
        val f = fragment ?: return
        val dialog = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
            ?.takeIf { it.isShowing } ?: return
        dialog.window?.decorView?.let { decor ->
            if (pendingDialogView !== decor) {
                pendingDialogView?.removeOnAttachStateChangeListener(onDialogDetached)
                pendingDialogView = decor
                decor.addOnAttachStateChangeListener(onDialogDetached)
            }
        }
        if (singleDialog === dialog) return
        val vm = model ?: return
        val list = dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return
        val options = dialog.findViewById<ListView>(R.id.sort_subtitles_options) ?: return
        if (options.adapter == null) return
        if (ElevateFeaturePrefs.enabled(application, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)) {
            sortPopup(dialog, vm, f.playerView?.player?.currentTracks)
        }
        val originalClick = list.onItemClickListener ?: return
        clearSingleOptionDialog()
        singleDialog = dialog
        singleGroups = list
        singleOptions = options
        originalGroupClick = originalClick
        val languageParams = list.layoutParams as? LinearLayout.LayoutParams
        val optionParams = options.layoutParams as? LinearLayout.LayoutParams
        if (languageParams != null && optionParams != null) {
            originalColumns = languageParams to optionParams
            list.layoutParams = LinearLayout.LayoutParams(languageParams).apply {
                width = 0
                weight = 3.5f
            }
            options.layoutParams = LinearLayout.LayoutParams(optionParams).apply {
                width = 0
                weight = 6.5f
            }
        }

        val click = AdapterView.OnItemClickListener { parent, view, position, id ->
            originalClick.onItemClick(parent, view, position, id)
            list.post { if (singleDialog === dialog && dialog.isShowing) updateSingleOption(vm) }
        }
        singleGroupClick = click
        list.onItemClickListener = click
        updateSingleOption(vm)
    }

    /** Change only picker text: preserve embedded and downloaded SubtitleData identities. */
    private fun localizeOfflineGroups(list: ListView, groups: List<List<SubtitleData>>) {
        if (!ElevateFeaturePrefs.enabled(application, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)) return
        @Suppress("UNCHECKED_CAST")
        val adapter = ((list.adapter as? HeaderViewListAdapter)?.wrappedAdapter
            ?: list.adapter) as? ArrayAdapter<Spanned> ?: return
        if (adapter.count != groups.size + 1) return // First row: No subtitles.
        val current = (0 until adapter.count).map { adapter.getItem(it) ?: return }
        val labels = groups.mapIndexed { index, group ->
            val subtitle = group.firstOrNull() ?: return@mapIndexed current[index + 1]
            if (group.none { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO ||
                        it.origin == SubtitleOrigin.DOWNLOADED_FILE }) {
                return@mapIndexed current[index + 1]
            }
            val name = subtitle.originalName.substringBefore(" · ").substringBefore(" — ")
                .substringBefore(" (").trim()
            val code = if (subtitle.languageCode.equals("ms-ind", ignoreCase = true))
                "id" else subtitle.languageCode
            val tag = SubtitleHelper.fromCodeToLangTagIETF(code)
                ?: SubtitleHelper.fromCodeToLangTagIETF(name)
                ?: SubtitleHelper.fromLanguageToTagIETF(name)
            val localized = tag?.let { SubtitleHelper.fromTagToLanguageName(it) }
                ?.takeIf { it.isNotBlank() } ?: return@mapIndexed current[index + 1]
            if (localized == subtitle.originalName ||
                current[index + 1].toString() == localized) current[index + 1]
            else localized.html()
        }
        if (labels.indices.all { labels[it] == current[it + 1] }) return
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.add(current[0])
        adapter.addAll(labels)
        adapter.notifyDataSetChanged()
    }

    private fun updateSingleOption(vm: PlayerGeneratorViewModel) {
        val dialog = singleDialog?.takeIf { it.isShowing } ?: return
        val list = singleGroups ?: return
        val options = singleOptions ?: return
        val groups = sortSubs(vm.state.subtitles).groupBy { it.originalName }.values.toList()
        val displayed = (list.adapter as? HeaderViewListAdapter)?.wrappedAdapter ?: list.adapter
        val order = (list.getTag(R.id.sort_subtitles) as? IntArray)
            ?.takeIf { it.size == groups.size && it.toSet().size == groups.size }
        localizeOfflineGroups(list, if (order == null) groups else order.map { groups[it] })
        val position = list.checkedItemPosition - 1
        val index = if (order != null && position in order.indices) order[position] else position
        val group = if (displayed?.count == groups.size + 1) {
            groups.getOrNull(index)
        } else null
        val item = group?.singleOrNull()

        if (item == null) {
            clearSingleOption()
            if (group != null) updateOptionLabels(dialog, group, options)
            return
        }
        @Suppress("UNCHECKED_CAST")
        val source = (options.getTag(R.id.sort_subtitles_options) as? ArrayAdapter<Spanned>)
            ?: (options.adapter as? ArrayAdapter<Spanned>) ?: return
        val detail = if (item.origin == SubtitleOrigin.URL)
            stremioSubtitleDetail(item.url)?.takeIf { it.isNotBlank() } else null
        val text = if (item.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
            embeddedOptionLabel(dialog, item, 1)
        } else {
            val label = item.nameSuffix.ifBlank { "1" }
            if (detail != null) "$label($detail)" else label
        }
        if (source.count != 1 || source.getItem(0) !== singleOptionItem ||
            singleOptionItem.toString() != text) {
            clearSingleOption()
            if (source.count != 0) return
            val entry = text.html()
            source.add(entry)
            singleOptionAdapter = source
            singleOptionItem = entry
        }
        options.visibility = View.VISIBLE
        options.setItemChecked(0, true)
        (list.adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
    }

    /**
     * The native picker owns subtitle selection. Number embedded options only in its
     * display adapter: changing SubtitleData.nameSuffix breaks the player's active-track
     * equality check and can trigger repeated player reloads.
     */
    private fun embeddedOptionLabel(dialog: Dialog, sub: SubtitleData, position: Int): String {
        val label = dialog.context.getString(R.string.subtitles_from_embedded)
        var detail = sub.nameSuffix
        val prefix = Regex("^\\d+ \\(" + Regex.escape(label) + "(?: · )?")
        while (true) {
            val match = prefix.find(detail) ?: break
            detail = detail.substring(match.value.length).removeSuffix(")")
        }
        return "$position ($label" + if (detail.isNotBlank()) " · $detail)" else ")"
    }

    private fun updateOptionLabels(
        dialog: Dialog, group: List<SubtitleData>, options: ListView
    ) {
        // StremioC decorates its reordered native option rows; avoid editing that adapter twice.
        if (model?.state?.generatorState?.response?.apiName
                ?.equals("StremioC", ignoreCase = true) == true) return
        val ordered = group.sortedBy { it.nameSuffix.toIntOrNull() ?: 0 }
        if (ordered.size < 2 || group.none { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }) return
        @Suppress("UNCHECKED_CAST")
        val source = (options.getTag(R.id.sort_subtitles_options) as? ArrayAdapter<Spanned>)
            ?: (options.adapter as? ArrayAdapter<Spanned>) ?: return
        if (source.count != ordered.size) return
        val labels = ArrayList<Spanned>(ordered.size)
        ordered.forEachIndexed { index, sub ->
            val existing = source.getItem(index) ?: return
            labels.add(when (sub.origin) {
                SubtitleOrigin.EMBEDDED_IN_VIDEO -> embeddedOptionLabel(dialog, sub, index + 1).html()
                // Preserve native online detail; StremioC decorates its own URL rows.
                SubtitleOrigin.URL -> existing
                else -> existing
            })
        }
        if (labels.indices.all { labels[it].toString() == source.getItem(it)?.toString() }) return
        source.setNotifyOnChange(false)
        source.clear()
        source.addAll(labels)
        source.notifyDataSetChanged()
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, f: Fragment, v: android.view.View, saved: Bundle?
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
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { f ->
                if (f.view != null) watch(f)
                if (f.isAdded) scan(f.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun watch(candidate: Fragment) {
        if (candidate !is GeneratorPlayer || !candidate.isAdded ||
            candidate.view == null || candidate === fragment) return
        detach()
        fragment = candidate
        val vm = ViewModelProvider(candidate)[PlayerGeneratorViewModel::class.java]
        model = vm
        val observer = Observer<VideoLive<Set<SubtitleData>>> { event ->
            if (event != null && event.instance == vm.state.instance &&
                fragment === candidate) {
                trackLateDownloadedSubtitles(vm, candidate, event.value, event.instance)
                normalize(vm)
            }
        }
        vm.currentSubtitles.observe(candidate.viewLifecycleOwner.isolatedElevateOwner(), observer)
        removeObserver = { vm.currentSubtitles.removeObserver(observer) }
        candidate.activity?.window?.decorView?.viewTreeObserver?.takeIf { it.isAlive }?.let {
            focusTree = it
            it.addOnWindowFocusChangeListener(focusListener)
        }
        normalize(vm)
    }

    private fun detach(candidate: Fragment? = null) {
        if (candidate != null && candidate !== fragment) return
        pendingDialogView?.removeOnAttachStateChangeListener(onDialogDetached)
        pendingDialogView = null
        clearSingleOptionDialog()
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        focusTree = null
        removeObserver?.invoke()
        removeObserver = null
        fragment = null
        model = null
        scannedOfflineKey = null
        trackedSubtitleInstance = -1
        trackedDownloadedUrls = emptySet()
    }

    private var trackedSubtitleInstance = -1
    private var trackedDownloadedUrls = emptySet<String>()
    private fun trackLateDownloadedSubtitles(
        vm: PlayerGeneratorViewModel, playerFragment: GeneratorPlayer,
        subtitles: Set<SubtitleData>, instance: Int
    ) {
        if (vm.generator !is DownloadFileGenerator) return
        if (trackedSubtitleInstance != instance) {
            trackedSubtitleInstance = instance
            trackedDownloadedUrls = emptySet()
        }
        val urls = subtitles.filter { it.origin == SubtitleOrigin.DOWNLOADED_FILE }
            .map { it.url }.toSet()
        val newlyAdded = urls - trackedDownloadedUrls
        trackedDownloadedUrls = urls
        if (newlyAdded.isNotEmpty()) playerFragment.view?.postDelayed({
            autoSelectNewKorean(vm, playerFragment, instance)
        }, 250L)
    }

    private var scannedOfflineKey: String? = null

    private fun autoSelectNewKorean(
        vm: PlayerGeneratorViewModel, playerFragment: GeneratorPlayer, instance: Int,
        attempts: Int = 4
    ) {
        if (fragment !== playerFragment || vm.state.instance != instance ||
            manuallyChanged(playerFragment, instance) ||
            playerFragment.player.getCurrentPreferredSubtitle() != null ||
            getAutoSelectLanguageTagIETF().substringBefore('-').lowercase() != "ko") return

        val available = vm.state.subtitles.filter { sub ->
            sub.origin == SubtitleOrigin.DOWNLOADED_FILE ||
                sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO
        }.filter { sub ->
            sub.languageCode.orEmpty().lowercase().let { it == "ko" || it.startsWith("ko-") } ||
                sub.originalName.startsWith("한국어") ||
                sub.originalName.startsWith("Korean", true)
        }
        val chosen = available.minWithOrNull(compareBy<SubtitleData> {
            subtitlePriority(it, playerFragment.playerView?.player?.currentTracks, null)
        }) ?: return
        if (playerFragment.playerView?.player == null) {
            if (attempts > 0) playerFragment.view?.postDelayed({
                autoSelectNewKorean(vm, playerFragment, instance, attempts - 1)
            }, 250L)
            return
        }
        val selected = runCatching {
            GeneratorPlayer::class.java.getDeclaredMethod(
                "setSubtitles", SubtitleData::class.java, Boolean::class.javaPrimitiveType!!
            ).apply { isAccessible = true }.invoke(playerFragment, chosen, false) as? Boolean
        }.getOrNull() ?: return
        if (selected) {
            val player = playerFragment.player
            player.saveData()
            player.reloadPlayer(playerFragment.requireContext())
            player.handleEvent(CSPlayerEvent.Play)
        } else if (attempts > 0 &&
            playerFragment.player.getCurrentPreferredSubtitle() == null) {
            playerFragment.view?.postDelayed({
                autoSelectNewKorean(vm, playerFragment, instance, attempts - 1)
            }, 250L)
        }
    }

    /** Discover external-download [CS-ID] subtitles for offline playback. */
    private fun scanExternalOfflineSubtitles(vm: PlayerGeneratorViewModel) {
        if (vm.generator !is DownloadFileGenerator) return
        val meta = vm.state.generatorState?.meta as? ExtractorUri ?: return
        val id = meta.id ?: return
        val display = meta.displayName ?: return
        if ("[CS-$id]" !in display) return
        val relative = meta.relativePath ?: return
        val titlePrefix = display.substringBefore("[CS-$id").trimEnd()
        val shortPrefix = "$titlePrefix [CS-$id] "
        val numberedSubtitle = Regex("""^(.+?)\s+(\d+)(?:\s*\(.*)?$""")
        val instance = vm.state.instance
        val key = "$instance:$id:$display"
        if (key == scannedOfflineKey) return
        scannedOfflineKey = key
        val playerFragment = fragment ?: return
        playerFragment.viewLifecycleOwner.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val basePath = meta.basePath
                val root = when {
                    basePath.isNullOrBlank() -> DownloadFileManagement.getDefaultDir(application)
                    basePath.startsWith("content://") ->
                        SafeFile.fromUri(application, Uri.parse(basePath))
                    else -> SafeFile.fromFilePath(application, basePath)
                }
                root?.gotoDirectory(relative, createMissingDirectories = false)
                    ?.listFiles().orEmpty().mapNotNull { file ->
                        val name = file.name() ?: return@mapNotNull null
                        if (!name.startsWith(shortPrefix) ||
                            listOf(".srt", ".vtt", ".ass", ".ttml").none { name.endsWith(it, true) })
                            return@mapNotNull null
                        val label = name.removePrefix(shortPrefix)
                            .substringBeforeLast('.').trim()
                        val match = numberedSubtitle.matchEntire(label)
                        val language = match?.groupValues?.get(1)?.trim() ?: label
                        if (!isSelectableLabel(language)) return@mapNotNull null
                        val suffix = match?.let { label.removePrefix(it.groupValues[1]).trim() }.orEmpty()
                        val uri = file.uri() ?: return@mapNotNull null
                        SubtitleData(language, suffix,
                            uri.toString(), SubtitleOrigin.DOWNLOADED_FILE, name.toSubtitleMimeType(),
                            emptyMap(), SubtitleHelper.fromLanguageToTagIETF(language))
                    }
            }
            if (found.isNotEmpty() && fragment === playerFragment && vm.state.instance == instance) {
                val existing = vm.state.subtitles.map { it.url }.toSet()
                val fresh = found.filter { it.url !in existing }
                if (fresh.isNotEmpty()) {
                    vm.modifyState {
                        if (this.instance != instance) this
                        else add(fresh.filter { sub -> subtitles.none { it.url == sub.url } })
                    }
                 }
            }
        }
    }

    private fun normalize(vm: PlayerGeneratorViewModel) {
        val f = fragment ?: return
        val dialog = runCatching { dialogField?.get(f) as? Dialog }.getOrNull()
        if (dialog?.isShowing == true) {
            inspectSingleOptionDialog()
            return
        }
        pendingDialogView?.removeOnAttachStateChangeListener(onDialogDetached)
        pendingDialogView = null
        val state = vm.state
        scanExternalOfflineSubtitles(vm)
        if (state.subtitles.isEmpty()) return
        val ranks = stremioRanks()
        val stremio = state.generatorState?.response?.apiName?.equals("StremioC", true) == true
        val details = if (stremio) stremioDetailCache() else null

        // modifyState is synchronized in CloudStream. Normalize the latest collection
        // inside the atomic update to avoid overwriting newly received subtitle URLs.
        vm.modifyState {
            if (instance != state.instance || subtitles.isEmpty()) return@modifyState this
            val before = subtitles
            val normalized = before.map { sub ->
                val localized = if (ElevateFeaturePrefs.enabled(application,
                        ElevateFeature.SUBTITLE_LANGUAGE_NAMES)) localized(sub, ranks) else sub
                if (details != null && sub.origin == SubtitleOrigin.URL &&
                    localized.originalName != sub.originalName) {
                    val original = sub.originalName.trim()
                    val language = SubtitleHelper.fromTagToEnglishLanguageName(sub.languageCode)
                    if (original.isNotBlank() && !original.equals(language, true)) {
                        synchronized(details) {
                            if (details[sub.url].isNullOrBlank()) details[sub.url] = original
                        }
                    }
                }
                localized
            }.filter { isSelectable(it) }.distinctBy {
                if (it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) it.origin to it.url else it
            }

            val changed = if (stremio) normalized else {
                // Preserve the existing Elevate-only and other-provider behavior.
                val replacements = HashMap<SubtitleData, SubtitleData>()
                normalized.groupBy { it.originalName }.values.forEach { group ->
                    val embeddedCount = group.count { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }
                    if (embeddedCount == 0 && group.none {
                            it.origin == SubtitleOrigin.URL && ranks?.containsKey(it.url) == true
                        }) return@forEach
                    val used = group.filter { it.origin == SubtitleOrigin.URL }
                        .mapNotNull { it.nameSuffix.toIntOrNull()?.takeIf { number -> number > 0 } }
                        .toMutableSet()
                    var nextNumber = embeddedCount + 1
                    group.filter {
                        it.origin == SubtitleOrigin.URL && it.nameSuffix.toIntOrNull() == null
                    }.sortedWith(compareBy<SubtitleData> {
                        subtitlePriority(it, null, ranks)
                    }.thenBy { it.url }).forEach { sub ->
                        while (nextNumber in used) nextNumber++
                        replacements[sub] = sub.copy(nameSuffix = nextNumber.toString())
                        used.add(nextNumber++)
                    }
                }
                normalized.map { replacements[it] ?: it }
            }

            if (changed.toSet() == before) this else set(changed)
        }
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
