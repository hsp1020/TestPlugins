package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.mvvm.Resource
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import com.lagradost.cloudstream3.ui.player.DownloadFileGenerator
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement
import com.lagradost.safefile.SafeFile
import android.app.Dialog
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.text.Spanned
import android.view.View
import android.view.ViewTreeObserver
import android.view.LayoutInflater
import com.lagradost.cloudstream3.LoadResponse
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
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.getAutoSelectLanguageTagIETF
import com.lagradost.cloudstream3.ui.subtitles.SUBTITLE_AUTO_SELECT_KEY
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import java.text.Collator
import java.util.Locale

/** Use metadata of the selected source only; never inspect its playback URL. */
internal fun anissiaVideoSourceNames(player: GeneratorPlayer): List<String> {
    val link = ElevateHostAccess.currentLink(player) ?: return emptyList()
    val extractor = link.first
    return listOfNotNull(extractor?.let(ExternalDownloads::stremioFilename),
        extractor?.name ?: link.second?.name).filter(String::isNotBlank).distinct()
}

/**
 * Localize plugin subtitle groups before the native picker builds its originalName groups.
 * Keep each URL, headers and language code; the native picker still owns selection/options.
 */
internal class SubtitleLanguageNormalizer(private val application: Application,
    private val presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation? = { null }) :
    Application.ActivityLifecycleCallbacks {
    private var host: FragmentActivity? = null
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var removeObserver: (() -> Unit)? = null
    private val lateSelectionCallbacks = ElevatePlayerCallbacks()
    private var focusTree: ViewTreeObserver? = null
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener {
        fragment?.view?.post { inspectSingleOptionDialog() }
    }
    private var anissiaFooter: TextView? = null
    private var anissiaList: ListView? = null
    private var anissiaPicker: ElevateAnissiaPicker? = null
    private var onlineNativeImports: ElevatePanelImports? = null
    private var onlineNativeList: ListView? = null
    private var onlineNativeLayout: View.OnLayoutChangeListener? = null
    private fun removeOnlineNativeFooter() {
        onlineNativeLayout?.let { onlineNativeList?.removeOnLayoutChangeListener(it) }
        onlineNativeLayout=null;onlineNativeList=null
    }

    private fun attachOnlineNativeFooter(dialog: Dialog,f: GeneratorPlayer,vm: PlayerGeneratorViewModel) {
        if(!commonSelectionEnabled()) {
            removeOnlineNativeFooter();return
        }
        val list=dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return
        if(onlineNativeList===list)return
        removeOnlineNativeFooter()
        onlineNativeList=list
        fun bind() {
            if(!dialog.isShowing || fragment!==f) return
            for (label in listOf(R.string.player_load_subtitles, R.string.player_load_subtitles_online,
                R.string.player_load_one_subtitle_online)) {
                val matches=ArrayList<View>()
                list.findViewsWithText(matches,dialog.context.getString(label),View.FIND_VIEWS_WITH_TEXT)
                val adapter = list.adapter as? HeaderViewListAdapter
                if (adapter != null) {
                    val start = adapter.headersCount + adapter.wrappedAdapter.count
                    for (position in start until adapter.count) {
                        runCatching { adapter.getView(position, null, list) }.getOrNull()?.let { row ->
                            if (row !in matches) matches.add(row)
                        }
                    }
                }
                matches.filterIsInstance<TextView>().filter { it.text.toString()==dialog.context.getString(label) }.forEach { row ->
                    val first = label == R.string.player_load_one_subtitle_online
                    val local = label == R.string.player_load_subtitles
                    if(first && OnlineSubtitleResolver.enabled(application)) {
                        if(!list.removeFooterView(row)) row.visibility=View.GONE
                        return@forEach
                    }
                    row.setOnClickListener {
                        val media=if(local) null else SubtitleMediaResolver.resolve(vm,presentation,application)
                        if(!local && media==null) return@setOnClickListener
                        val instance=vm.state.instance
                        dialog.dismiss()
                        onlineNativeImports?.close()
                        val imports=ElevatePanelImports(f,vm,{ SubtitleMediaResolver.resolve(vm,presentation,application) }) { rows ->
                            if(fragment===f && vm.state.instance==instance && rows.isNotEmpty()) {
                                if (!ElevateSubtitleHook.tryImport(f, rows))
                                    CommonActivity.showToast(f.activity, R.string.no_subtitles, android.widget.Toast.LENGTH_SHORT)
                            }
                        }
                        onlineNativeImports=imports
                        if(local) imports.local() else media?.let {
                            val query=it.query(preferredSubtitleLanguage(application).ifBlank { null },vm.currentSubtitleYear.value)
                            if(first) imports.first(query) else imports.online(query)
                        }
                    }
                }
            }
        }
        val listener=View.OnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> bind() }
        onlineNativeLayout=listener;list.addOnLayoutChangeListener(listener);list.post { bind() }
    }


    private fun removeAnissiaFooter() {
        anissiaFooter?.let { anissiaList?.removeFooterView(it) }
        anissiaFooter = null
        anissiaList = null
    }

    private fun attachAnissiaFooter(dialog: Dialog, f: GeneratorPlayer, vm: PlayerGeneratorViewModel) {
        val list = dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return
        val enabled = ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES)
        if (!enabled || anissiaRequest(vm, presentation, context = application) == null) { removeAnissiaFooter(); return }
        if (anissiaList === list && anissiaFooter != null) return
        removeAnissiaFooter()
        val row = LayoutInflater.from(dialog.context).inflate(R.layout.sort_bottom_footer_add_choice, null) as TextView
        row.text = anissiaImportLabel(dialog.context)
        row.setOnClickListener {
            val trace = AnissiaTrace().child("footer-${vm.state.instance}")
            val request = anissiaRequest(vm, presentation, context = application, trace = trace)
                ?.copy(sourceNames = anissiaVideoSourceNames(f)) ?: return@setOnClickListener
            val instance = vm.state.instance
            if (!ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES)) return@setOnClickListener
            anissiaPicker?.close()
            anissiaPicker = ElevateAnissiaPicker(f, request, trace,
                { fragment === f && vm.state.instance == instance }) { subtitle ->
                ElevateSubtitleHook.tryImport(f, listOf(subtitle))
            }.also { it.open() }
        }
        list.addFooterView(row, null, false)
        anissiaList = list
        anissiaFooter = row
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
    private var selectionBeforeDialog: SubtitleData? = null
    private var dialogInstance = -1
    private val onDialogDetached = object : android.view.View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: android.view.View) = Unit
        override fun onViewDetachedFromWindow(view: android.view.View) {
            if (pendingDialogView !== view) return
            view.removeOnAttachStateChangeListener(this)
            pendingDialogView = null
            removeAnissiaFooter()
            removeOnlineNativeFooter()
            clearSingleOptionDialog()
            val f = fragment ?: return
            val vm = model ?: return
            val before = selectionBeforeDialog
            val instance = dialogInstance
            selectionBeforeDialog = null
            f.view?.post {
                if (fragment !== f || model !== vm || instance != vm.state.instance) return@post
                val selected = ElevateHostAccess.selected?.get(f) as? SubtitleData
                if (before != selected) markManualSubtitle(f, instance, selected)
                normalize(vm)
            }
        }
    }
    private val dialogField get() = ElevateHostAccess.sourceDialog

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
        // Main thread only. A choice with no subtitle means an explicit "Off".
        internal class ManualChoice(val instance: Int, val subtitle: SubtitleData?, var saved: String?) {
            // A projected auto-selection must suppress host reloads without blocking a better late match.
            var automatic = false
        }
        private val manualChoices = java.util.WeakHashMap<GeneratorPlayer, ManualChoice>()

        // The host observes currentSubtitles independently. After initial playback it must
        // not select the same late URL again while the panel is ranking/projecting it.
        private val lateGuard = java.util.WeakHashMap<GeneratorPlayer, Pair<Int, String?>>()

        // One read-only compatibility path for legacy JSON and Compose literal settings.
        internal fun savedSubtitleLanguage(context: Context?): String? {
            val value = runCatching {
                context?.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                    ?.getString(SUBTITLE_AUTO_SELECT_KEY, null)
            }.getOrNull()?.trim()?.removeSurrounding("\"") ?: return null
            return when {
                value.isEmpty() || value.equals("None",true) || value.equals("und",true) ||
                    value == context?.getString(R.string.none) -> ""
                value.matches(Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) -> value
                else -> null
            }
        }

        internal fun preferredSubtitleLanguage(context: Context? = CloudStreamApp.context): String =
            savedSubtitleLanguage(context) ?: getAutoSelectLanguageTagIETF()

        // Mirror only the preference write from GeneratorPlayer.setSubtitles(sub, true).
        // The existing selection hook owns the runtime field and renderer; calling
        // the stock method with true here would break its temporary manual guard.
        // Imports and translations use the host's userInitiated=false semantics.
        internal fun saveExplicitSubtitleLanguage(player: GeneratorPlayer, instance: Int, subtitle: SubtitleData?) {
            runCatching {
                val ctx = player.context ?: return
                val language = if (subtitle == null) "" else subtitle.getIETF_tag() ?: return
                val prefs = ctx.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                val canonical = org.json.JSONObject.quote(language)
                // Even a tap on the already selected row is explicit. Repair a
                // non-JSON value only on that user action, never on startup.
                if (prefs.getString(SUBTITLE_AUTO_SELECT_KEY, null) != canonical) {
                    setKey(SUBTITLE_AUTO_SELECT_KEY, language)
                    // The native API catches write errors. Do not change the
                    // guarded snapshot if the requested preference was not saved.
                    if (prefs.getString(SUBTITLE_AUTO_SELECT_KEY, null) != canonical) return
                }
                // Update the value restored after the guard, not the guarded
                // native runtime field; the current renderer remains unchanged.
                manualChoice(player, instance)?.saved = language
                if (lateGuard[player]?.first == instance)
                    lateGuard[player] = instance to language
            }.onFailure { android.util.Log.w("ElevateSubtitleMemory", "Subtitle language preference write failed", it) }
        }

        private fun syncNativeSubtitleLanguage(player: GeneratorPlayer, instance: Int) {
            if (ElevateSubtitleHook.ownsSelection()) guardLateSelection(player, instance)
            else releaseLateGuard(player)
        }

        // Lifetime ownership, independent of link discovery, subtitle origin,
        // remembered selection and per-episode manual/automatic state.
        private fun guardLateSelection(player: GeneratorPlayer, instance: Int) {
            if (!ElevateSubtitleHook.ownsSelection()) return
            val field = ElevateHostAccess.autoLanguage ?: return
            runCatching {
                val current = field.get(player) as? String
                val previous = lateGuard[player]
                if (previous == null) lateGuard[player] = instance to current
                else if (previous.first != instance) lateGuard[player] = instance to previous.second
                if (current != "") field.set(player, "")
            }.onFailure { android.util.Log.w("ElevateSubReload", "Native subtitle ownership unavailable", it) }
        }

        private fun releaseLateGuard(player: GeneratorPlayer) {
            val saved = lateGuard.remove(player) ?: return
            val field = ElevateHostAccess.autoLanguage ?: return
            runCatching {
                if (field.get(player) == "") field.set(player, savedSubtitleLanguage(player.context) ?: saved.second)
            }
        }

        internal fun markManualSubtitle(player: GeneratorPlayer, instance: Int, subtitle: SubtitleData?) {
            restoreAutomatic(player, instance)
            val previous = manualChoices[player]
            if (previous != null && previous.instance == instance && previous.subtitle?.url == subtitle?.url &&
                subtitle != null && ElevateSubtitleHook.active()?.isOverlaySelection(player) == true) return
            val language = savedSubtitleLanguage(player.context) ?: lateGuard[player]?.second
                ?: previous?.saved ?: runCatching { ElevateHostAccess.autoLanguage?.get(player) as? String }.getOrNull()
            manualChoices[player] = ManualChoice(instance, subtitle, language)
            guardLateSelection(player, instance)
            ElevateSubtitleHook.active()?.onSelection(player, instance, subtitle)
        }

        // Reset logical manual selection only; never release the lifetime guard.
        internal fun restoreAutomatic(player: GeneratorPlayer, instance: Int? = null) {
            val choice = manualChoices[player]
            if (choice != null && choice.instance != instance) manualChoices.remove(player)
            if (!ElevateSubtitleHook.ownsSelection()) releaseLateGuard(player)
        }

        internal fun manualChoice(player: GeneratorPlayer, instance: Int?) =
            manualChoices[player]?.takeIf { it.instance == instance }

        private fun manuallyChanged(player: GeneratorPlayer, instance: Int): Boolean =
            manualChoice(player, instance)?.automatic == false

        private val embeddedSdhLabel = Regex("""(?i)\b(?:SDH|CC|HOH|HI)\b|hearing[\s-]*impaired""")
        private val embeddedForcedLabel = Regex("""(?i)\bforced?\b|강제""")
        private val embeddedTrackPrefix = Regex("""^\d+:""")

        private const val LOCAL_IMPORT_PRIORITY = 3L
        private const val ANISSIA_PRIORITY = 4L
        internal const val ONLINE_PRIORITY = 5L
        private const val ADDON_BASE = 1L shl 32
        internal const val SYNTHETIC_TEXT_TRACK_PREFIX = "cs3:"

        internal fun realTextTrackId(id: String?): String? =
            id?.replace(embeddedTrackPrefix, "")?.takeIf { it.isNotBlank() }

        internal fun textTracks(tracks: Tracks?): Map<String, Pair<Tracks.Group, Int>> {
            if (tracks == null) return emptyMap()
            val index = LinkedHashMap<String, Pair<Tracks.Group, Int>>()
            var groupIndex = 0
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_TEXT) continue
                // Match CS3IPlayer: count every text group, even unsupported ones.
                val textGroupIndex = groupIndex++
                val supported = group.isSupported
                for (i in 0 until group.length) {
                    val id = realTextTrackId(group.getTrackFormat(i).id)
                        ?: if (supported) "$SYNTHETIC_TEXT_TRACK_PREFIX$textGroupIndex:$i" else continue
                    // Real container IDs remain usable by AutoSync even when playback
                    // cannot render the track. A supported host track wins collisions.
                    val previous = index[id]
                    if (previous == null || (supported && !previous.first.isSupported))
                        index[id] = group to i
                }
            }
            return index
        }

        // A positional host ID can be reused after the HLS track list changes.
        // Embedded SubtitleData preserves the native label, language and MIME.
        internal fun matchesEmbeddedFormat(sub: SubtitleData, format: Format): Boolean =
            realTextTrackId(format.id) != null ||
                (sub.languageCode == format.language && sub.nameSuffix == format.label.orEmpty() &&
                    sub.mimeType == (format.sampleMimeType ?: MimeTypes.APPLICATION_SUBRIP))

        internal fun embeddedFlags(format: androidx.media3.common.Format?, description: String): Pair<Boolean, Boolean> {
            val sdh = (format?.roleFlags?.and(
                C.ROLE_FLAG_CAPTION or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND
            ) ?: 0) != 0 || embeddedSdhLabel.containsMatchIn(description)
            val forced = (format?.selectionFlags?.and(C.SELECTION_FLAG_FORCED) ?: 0) != 0 ||
                embeddedForcedLabel.containsMatchIn(description)
            return sdh to forced
        }

        internal fun subtitlePriority(
            sub: SubtitleData, stremioRanks: Map<*, *>?,
            tracks: Map<String, Pair<Tracks.Group, Int>> = emptyMap()
        ): Long {
            if (ElevateSubtitleCacheHook.isLocalPack(sub.url) ||
                CloudStreamApp.context?.let { localImportDetail(it, sub) } != null) return LOCAL_IMPORT_PRIORITY
            if (CloudStreamApp.context?.let { isAnissiaDownloadedSubtitle(it, sub) } == true ||
                ElevateSubtitleCacheHook.isAnissia(sub.url)) return ANISSIA_PRIORITY
            CloudStreamApp.context?.let { ctx ->
                if (OnlineSubtitleResolver.enabled(ctx))
                    ElevateSubtitleCacheHook.onlineInfo(ctx,sub.url)?.let { return it.rank }
            }
            if (sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO) {
                return ADDON_BASE + ((stremioRanks?.get(sub.url) as? Number)?.toInt() ?: Int.MAX_VALUE)
            }
            val format = tracks[sub.url]?.let { (group, index) -> group.getTrackFormat(index) }
            val description = listOfNotNull(sub.nameSuffix, format?.label).joinToString(" ")
            val (sdh, forced) = embeddedFlags(format, description)
            return when {
                sdh -> 2L
                forced -> 1L
                else -> 0L
            }
        }

        // Match native label sorting and numeric options on ties; URL is the final
        // stable tie breaker when providers return otherwise identical rows.
        private val subtitleTieOrder = compareBy<SubtitleData> { it.nameSuffix.toIntOrNull() ?: 0 }
            .thenBy { it.originalName }.thenBy { it.nameSuffix }.thenBy { it.url }

        internal fun subtitleOptionOrder(
            items: List<SubtitleData>, index: Map<String, Pair<Tracks.Group, Int>>, ranks: Map<*, *>?
        ): List<Int> {
            val priorities = LongArray(items.size) { subtitlePriority(items[it], ranks, index) }
            return items.indices.sortedWith(compareBy<Int> { priorities[it] }
                .thenComparator { a, b -> subtitleTieOrder.compare(items[a], items[b]) })
        }

        private val trackLanguageWord = Regex("""[\p{L}\p{M}]+""")
        private val languageAliases by lazy {
            SubtitleHelper.languages.flatMap { language ->
                (listOf(language.languageName) + language.nativeName.split(',')).map {
                    it.trim().lowercase() to language.IETF_tag
                }
            }
        }

        private fun knownSubtitleTag(value: String?): String? {
            var code = value?.trim()?.replace('_', '-').orEmpty()
            while (code.isNotEmpty()) {
                SubtitleHelper.fromCodeToLangTagIETF(code)?.let { return it }
                code = code.substringBeforeLast('-', "")
            }
            return null
        }

        private fun trackLanguageTag(title: String): String? {
            SubtitleHelper.fromCodeToLangTagIETF(title)?.let { return it }
            SubtitleHelper.fromLanguageToTagIETF(title)?.let { return it }
            val first = trackLanguageWord.find(title) ?: return null
            val prefix = title.substring(first.range.first)
                .takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }
            knownSubtitleTag(prefix)?.let { return it }
            val word = first.value.lowercase()
            SubtitleHelper.fromLanguageToTagIETF(word)?.let { return it }
            fun uniqueMatch(exact: Boolean): String? = languageAliases.asSequence()
                .filter { (alias, _) -> if (exact) alias == word else alias.startsWith(word) }
                .map { it.second }.distinct().take(2).toList().singleOrNull()
            val exact = languageAliases.any { it.first == word }
            return if (exact) uniqueMatch(true) else if (word.length >= 3) uniqueMatch(false) else null
        }

        // Some containers expose a macrolanguage followed by an ISO 639-3
        // language. Never interpret a region, script or arbitrary suffix as a language.
        private val compoundCode = Regex("""[a-zA-Z]{2,3}[-_][a-zA-Z]{3}""")
        private val iso3 by lazy {
            SubtitleHelper.languages.filter { it.ISO_639_3.isNotBlank() }
                .associate { it.ISO_639_3.lowercase() to it.IETF_tag }
        }

        private fun codeOf(sub: SubtitleData): String? {
            val code = sub.languageCode ?: return null
            if (!compoundCode.matches(code)) return code
            return SubtitleHelper.fromCodeToLangTagIETF(code) ?: iso3[code.takeLast(3).lowercase()] ?: code
        }

        private fun codeLanguageTag(value: String?): String? {
            val code = value?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != "und" } ?: return null
            return knownSubtitleTag(code) ?: if (Build.VERSION.SDK_INT >= 24 &&
                code.length == 3 && code.all { it in 'a'..'z' }) {
                SubtitleHelper.fromCodeToLangTagIETF(android.icu.util.ULocale.createCanonical(code).language)
            } else null
        }

        /** Shared provider code/name conversion: exact code and full language name first. */
        internal fun normalizeLanguageCode(value: String?): String? {
            val raw = value?.trim()?.takeIf { it.isNotBlank() } ?: return null
            return codeLanguageTag(raw) ?: SubtitleHelper.fromLanguageToTagIETF(raw)
                ?: SubtitleHelper.fromLanguageToTagIETF(raw.replace('_',' '))
                ?: trackLanguageTag(raw.replace('_',' '))
        }

        internal fun languageTag(sub: SubtitleData): String? {
            val code = codeOf(sub)
            return codeLanguageTag(code) ?: SubtitleHelper.fromLanguageToTagIETF(code)
                ?: trackLanguageTag(sub.originalName) ?: sub.getIETF_tag()
        }

        private fun baseLanguage(value: String) = value.replace('_', '-').substringBefore('-')
        private fun appLanguage(context: Context) = baseLanguage(getCurrentLocale(context))

        internal fun matchesPreference(sub: SubtitleData, preferred: String,
                                       downloadNameFallback: Boolean = false): Boolean {
            if (preferred.isBlank() || preferred.equals("und", true)) return false
            val tag = languageTag(sub)?.takeUnless { it.isBlank() || it.equals("und", true) }
            if (tag != null) return tag.equals(preferred, true) ||
                ('-' !in preferred && baseLanguage(tag).equals(preferred, true))
            // Retain the legacy download fallback only for unclassified labels.
            // A known language must not be overridden by an incidental name substring.
            return downloadNameFallback && sub.originalName.contains(
                SubtitleHelper.fromTagToEnglishLanguageName(preferred) ?: preferred, true)
        }

        // A temporary Media3 default must not block a late preferred subtitle.
        private fun currentSelection(f: GeneratorPlayer, preferred: String) =
            f.player.getCurrentPreferredSubtitle()?.takeIf { matchesPreference(it, preferred) }

        internal fun supportedEmbedded(
            sub: SubtitleData, tracks: Map<String, Pair<Tracks.Group, Int>>
        ): Boolean {
            if (sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO) return false
            val (group, index) = tracks[sub.url] ?: return false
            return group.isTrackSupported(index) && matchesEmbeddedFormat(sub, group.getTrackFormat(index))
        }

        internal fun automaticSubtitle(
            candidates: Sequence<SubtitleData>, preferred: String, ranks: Map<*, *>?,
            tracks: Map<String, Pair<Tracks.Group, Int>>
        ): SubtitleData? {
            val eligible = candidates.filter { sub ->
                matchesPreference(sub, preferred) &&
                    !(CloudStreamApp.context?.let { ctx -> ElevateSubtitleCacheHook.onlineInfo(ctx,sub.url)?.ai } ?: false)
            }.toList()
            return subtitleOptionOrder(eligible, tracks, ranks).firstOrNull()?.let(eligible::get)
        }

        // Build only unambiguous variants advertised by CloudStream. A country
        // on its own is not a general-purpose language detector.
        private val variants by lazy {
            val names = mutableMapOf<String, String?>()
            fun register(name: String, tag: String) {
                if (name.isBlank()) return
                val key = name.lowercase()
                names[key] = if (key in names && names[key] != tag) null else tag
            }
            for (lang in SubtitleHelper.languages) {
                for (tag in listOf(lang.IETF_tag, lang.openSubtitles).distinct()) {
                    if ('-' !in tag || !baseLanguage(tag).equals(baseLanguage(lang.IETF_tag), true)) continue
                    val locale = Locale.forLanguageTag(tag)
                    if (locale.country.isNotEmpty()) {
                        val regional = if ('-' in lang.IETF_tag) lang.IETF_tag else tag
                        register(locale.getDisplayCountry(Locale.ENGLISH), regional)
                    }
                    if (tag == lang.IETF_tag && (locale.script.isNotEmpty() || locale.country.length == 3)) {
                        register(lang.languageName.substringAfter("(", "").substringBefore(")"), tag)
                    }
                }
            }
            names
        }

        private fun variant(raw: String): String? {
            val label = raw.substringBefore(" · ").substringBefore(" — ")
                .substringBefore('|').trim().lowercase()
            variants[label]?.let { return it }
            if ('(' !in label && " - " !in label) return null
            val prefix = label.substringBefore('(').substringBefore(" - ").trim()
            val base = SubtitleHelper.fromLanguageToTagIETF(prefix) ?: return null
            val part = if (" - " in label) label.substringAfter(" - ").substringBefore('(').trim()
                else label.substringAfter('(').substringBefore(')').trim()
            // Only accept adjective forms when the parent language also matches.
            return variants[part]?.takeIf { baseLanguage(it) == base } ?: variants.entries.singleOrNull { (name, tag) ->
                tag != null && baseLanguage(tag) == base && name.length >= 5 &&
                    part.startsWith(name) && part.length - name.length in 1..3 &&
                    part.substring(name.length).all { it.isLetter() }
            }?.value
        }

        private data class LabelKey(val locale: String, val code: String?, val name: String, val suffix: String)
        private data class LanguageLabel(
            val name: String, val tag: String?, val variant: Boolean = false
        )
        private val labels = LruCache<LabelKey, LanguageLabel>(512)

        // Presentation hints never replace a track ID, a saved preference or an
        // automatic language match. Cache misses too, without retaining URLs or players.
        private fun resolveLabel(key: LabelKey, sub: SubtitleData): LanguageLabel {
            val raw = displayName(key.name)
            val code = key.code?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: raw.trim().lowercase()
            val base = codeLanguageTag(code)
            val hint = variant(raw) ?: key.suffix.takeIf { it.isNotBlank() }?.let(::variant)
            val tag = when {
                base != null && '-' in base -> base
                // A full region label outranks the host's partial language-name guess.
                hint != null && (base == null || baseLanguage(hint) == base ||
                    SubtitleHelper.fromLanguageToTagIETF(raw, true) == base) -> hint
                else -> base ?: languageTag(sub)
            } ?: return LanguageLabel(raw, null)
            val name = if ('-' in tag && SubtitleHelper.fromCodeToLangTagIETF(tag) != tag)
                Locale.forLanguageTag(tag).getDisplayName(Locale.forLanguageTag(key.locale))
            else SubtitleHelper.fromTagToLanguageName(tag, key.locale)
            return LanguageLabel(name ?: raw, tag, variant = hint != null)
        }

        private class PickerLanguages(context: Context) {
            val enabled = ElevateFeaturePrefs.enabled(context, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)
            private val locale = getCurrentLocale(context).replace('_', '-')
            private val app = baseLanguage(locale)

            fun label(sub: SubtitleData): LanguageLabel {
                if (!enabled) return LanguageLabel(displayName(sub.originalName), languageTag(sub))
                val key = LabelKey(locale, codeOf(sub), sub.originalName,
                    if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) sub.nameSuffix else "")
                return labels.get(key) ?: resolveLabel(key, sub).also { labels.put(key, it) }
            }

            fun order(rows: List<LanguageLabel>, ranks: List<Long>? = null): List<Int> {
                fun tier(row: LanguageLabel) = when {
                    row.tag != null && baseLanguage(row.tag).equals(app, true) -> 0
                    !enabled -> 1
                    row.tag != null -> 2
                    else -> 3
                }
                if (!enabled && ranks != null) {
                    // Keep the native popup's language clusters and source order when names are off.
                    val keys = rows.map { it.tag ?: it.name }
                    val starts = HashMap<String, Int>()
                    keys.forEachIndexed { i, key -> starts.getOrPut(key) { i } }
                    return rows.indices.sortedWith(compareBy<Int> { tier(rows[it]) }
                        .thenBy { starts[keys[it]] }.thenBy { ranks[it] })
                }
                val collator = if (enabled) Collator.getInstance(Locale.forLanguageTag(locale)) else null
                return rows.indices.sortedWith { a, b ->
                    val first = rows[a]
                    val second = rows[b]
                    val level = tier(first).compareTo(tier(second))
                    if (level != 0 || collator == null) level
                    else {
                        val byName = collator.compare(first.name, second.name)
                        if (byName != 0 || ranks == null) byName else ranks[a].compareTo(ranks[b])
                    }
                }
            }
        }

        internal fun playerGroups(
            context: Context, subs: Set<SubtitleData>, tracks: Map<String, Pair<Tracks.Group, Int>>,
            ranks: Map<*, *>?
        ): List<Pair<String, List<SubtitleData>>> {
            val picker = PickerLanguages(context)
            val groups = sortSubs(subs).filter { selectableInPlayer(it, picker.enabled) }
                .groupBy { picker.label(it).name }.values.toList()
            val rows = groups.map { picker.label(it.first()) }
            return picker.order(rows).map { index ->
                val label = rows[index]
                val group = groups[index]
                val items = nativeOptions(group)
                label.name to subtitleOptionOrder(items, tracks, ranks).map { items[it] }
            }
        }

        private fun selectableInPlayer(sub: SubtitleData, enabled: Boolean) =
            if (enabled) sub.originalName.isNotBlank() else isSelectable(sub)

        internal class PopupGroups(val groups: List<List<SubtitleData>>, val order: IntArray)

        internal fun popupGroups(list: ListView, items: Set<SubtitleData>): PopupGroups {
            (list.getTag(R.id.sort_subtitles) as? PopupGroups)?.let { return it }
            val groups = sortSubs(items).groupBy { it.originalName }.values.toList()
            return PopupGroups(groups, IntArray(groups.size) { it })
        }

        internal fun nativeOptions(group: List<SubtitleData>) =
            group.sortedBy { it.nameSuffix.toIntOrNull() ?: 0 }

        internal fun sortPopup(dialog: Dialog, vm: PlayerGeneratorViewModel, mediaTracks: Tracks?, reorder: Boolean = true): Boolean {
            val list = dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return false
            if (list.getTag(R.id.sort_subtitles) is PopupGroups) return true
            val wrapper = list.adapter
            val adapter = (if (wrapper is HeaderViewListAdapter) wrapper.wrappedAdapter else wrapper)
                as? ArrayAdapter<*> ?: return false

            val grouped = popupGroups(list, vm.state.subtitles).groups
            if (adapter.count != grouped.size + 1) return false
            val texts = (0 until adapter.count).map { adapter.getItem(it) as? Spanned ?: return false }
            val picker = PickerLanguages(dialog.context)
            // A native group has one fixed callback index. Keep a shared base label
            // when its tracks have distinct regions instead of naming it after one.
            val rows = grouped.map { group ->
                val first = picker.label(group.first())
                if (group.size == 1 || first.tag == null || !picker.enabled ||
                    group.all { picker.label(it).name == first.name }) first
                else picker.label(group.first().copy(nameSuffix = ""))
            }
            val activeRanks = activeStremioRanks(vm)
            val trackIndex = textTracks(mediaTracks)
            val ranks = grouped.map { group -> group.minOf { subtitlePriority(it, activeRanks, trackIndex) } }
            val order = if (reorder) picker.order(rows, ranks) else rows.indices.toList()
            val titles = order.map { index ->
                val old = texts[index + 1]
                if (!picker.enabled || rows[index].name == old.toString()) old else rows[index].name.html()
            }
            if (order.indices.all { order[it] == it && titles[it] === texts[it + 1] }) {
                list.setTag(R.id.sort_subtitles, PopupGroups(grouped, order.toIntArray()))
                return true
            }
            val originalClick = list.onItemClickListener ?: return false
            val previouslySelected = list.checkedItemPosition
            @Suppress("UNCHECKED_CAST")
            val editable = adapter as ArrayAdapter<Spanned>
            editable.clear()
            editable.addAll(listOf(texts.first()) + titles)
            list.setTag(R.id.sort_subtitles, PopupGroups(grouped, order.toIntArray()))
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
        internal fun subtitleChoices(
            context: Context, subs: List<SubtitleData>, includeUnclassified: Boolean = false
        ): List<SubtitleChoice> {
            val ranks = stremioRanks()
            val picker = PickerLanguages(context)
            val unclassified = mutableListOf<SubtitleChoice>()
            val indices = subs.indices.filter { index ->
                val sub = subs[index]
                if (isSelectable(sub)) true else {
                    if (includeUnclassified) {
                        unclassified.add(SubtitleChoice(sub, displayName(sub.name), index))
                        Unit
                    } else Unit
                    false
                }
            }
            // Flatten the very same language groups and per-language source ordering
            // as the player. Keep the original native indices for download callbacks.
            val native = sortSubs(indices.map { subs[it] }.toSet())
            val order = native.withIndex().associate { (i, sub) -> sub to i }
            val groups = indices.sortedBy { order[subs[it]] ?: Int.MAX_VALUE }
                .groupBy { picker.label(subs[it]).name }.values.toList()
            val labels = groups.map { picker.label(subs[it.first()]) }
            val choices = buildList {
                for (groupIndex in picker.order(labels)) {
                    val language = labels[groupIndex].name
                    val group = groups[groupIndex].sortedBy { subs[it].nameSuffix.toIntOrNull() ?: 0 }
                    val rows = group.map { subs[it] }
                    // The download URL for an extracted track represents the native
                    // embedded source. Rank its logical source without changing the
                    // real player track/alias selection priorities.
                    val rankRows = rows.map { sub ->
                        if (ElevateSubtitleCacheHook.isEmbedded(sub.url))
                            sub.copy(origin = SubtitleOrigin.EMBEDDED_IN_VIDEO) else sub
                    }
                    for ((number, index) in subtitleOptionOrder(rankRows, emptyMap(), ranks).withIndex()) {
                        val originalIndex = group[index]
                        val sub = subs[originalIndex]
                        val rank = subtitlePriority(rankRows[index], ranks)

                        val detail = externalDetail(context, sub)
                        val title = if (localImportDetail(context, sub) != null && detail == language)
                            "${number + 1}($detail)"
                        else "$language ${number + 1}" +
                            (detail?.takeIf { it.isNotBlank() }?.let { "(${displayName(it)})" } ?: "")
                        add(SubtitleChoice(sub, title, originalIndex))
                    }
                }
            }
            return if (unclassified.isEmpty()) choices else choices + unclassified
        }

        /** StremioC's saved URL ranks are meaningful only for its playback. */
        internal fun activeStremioRanks(vm: PlayerGeneratorViewModel): Map<*, *>? {
            val api = vm.state.generatorState?.response?.apiName ?: return null
            return if (ElevateHostAccess.isStremio(api)) stremioRanks() else null
        }

        internal fun isSelectableLabel(raw: String): Boolean {
            val language = raw.substringBefore(" · ").substringBefore(" — ")
                .substringBefore(" (").trim().replace(Regex("""\s+\d+$"""), "").trim()
            return language.isNotBlank() && !language.equals("Unknown", true) &&
                !language.equals("und", true)
        }
        internal fun isSelectable(sub: SubtitleData): Boolean = isSelectableLabel(sub.originalName)

        // Keep original descriptions when localization or native numbering replaces the label.
        // The bounded cache is shared by playback and download presentation.
        private val externalDetails = LruCache<String, String>(1024)
        private val numberedDownloadedDetail = Regex("""^\d+\s*\((.*)\)$""")
        private val numberedSubtitleLabel = Regex("""^(.+?)\s+(\d+)(?:\s*\(.*)?$""")
        private val cloudStreamDownloadMarker = Regex("""\[CS--?\d+\]\s*""")

        // The downloaded filename and local import use the same numbered label.
        // A release description after the number is never a language hint.
        private fun downloadedLabelParts(label: String): Pair<String, String> {
            val match = numberedSubtitleLabel.matchEntire(label)
            val language = match?.groupValues?.get(1)?.trim() ?: label
            val suffix = match?.let { label.removePrefix(it.groupValues[1]).trim() }.orEmpty()
            return language to suffix
        }

        /** Classify only a filename's language label; never guess from the release/title. */
        internal fun localImportLanguage(sub: SubtitleData): SubtitleData {
            val filename = sub.originalName
            val stem = filename.substringBeforeLast('.', filename).trim()
            val marker = cloudStreamDownloadMarker.find(stem)
            val label = if (marker == null) stem else stem.substring(marker.range.last + 1).trim()
            val (language, suffix) = downloadedLabelParts(label)
            fun exactTag(name: String): String? {
                if (name.isBlank()) return null
                return SubtitleHelper.fromCodeToLangTagIETF(name.replace('_', '-'))
                    ?: SubtitleHelper.fromLanguageToTagIETF(name)
                    ?: languageAliases.asSequence().filter { (alias, _) ->
                        alias.equals(name, true) || alias.substringBefore(" (").trim().equals(name, true)
                    }
                        .map { it.second }.distinct().take(2).toList().singleOrNull()
                    ?: SubtitleHelper.languages.asSequence().filter {
                        SubtitleHelper.fromTagToLanguageName(it.IETF_tag).equals(name, true)
                    }.map { it.IETF_tag }.distinct().take(2).toList().singleOrNull()
                    ?: name.takeIf { '(' in it || " - " in it }?.let(::variant)
            }
            // A named region/script before the number remains part of the label.
            // Unnumbered descriptions may follow a known language in parentheses.
            val tag = exactTag(language) ?: if (suffix.isEmpty())
                exactTag(language.substringBefore('(').trim()) else null
            if (tag.isNullOrBlank() || tag.equals("und", true)) return sub
            val displayed = SubtitleHelper.fromTagToLanguageName(tag) ?: language
            return sub.copy(originalName = displayed, nameSuffix = filename, languageCode = tag)
        }

        private val descriptionStart = Regex("""\s+(?=\(|\[)|\s+[—–-]\s+|\s+\|\s+""")

        private fun localImportDetail(context: Context, sub: SubtitleData): String? {
            ElevateSubtitleCacheHook.localPackLabel(context, sub.url)?.let { return displayName(it) }
            // A local import can still play without a verified episode ID.
            // Its temporary cache URI is not the filename the user selected.
            if (sub.origin == SubtitleOrigin.DOWNLOADED_FILE && sub.url.startsWith("file://")) {
                val path = Uri.parse(sub.url).path?.let { java.io.File(it) }
                if (path != null && path.parentFile == java.io.File(context.cacheDir, LocalSubtitleImport.CACHE_DIRECTORY) &&
                    LocalSubtitleImport.payloadExtension(path.name) != null) {
                    return displayName(sub.nameSuffix.takeIf { it.isNotBlank() } ?: sub.originalName)
                }
            }
            return null
        }

        internal fun externalDetail(context: Context, sub: SubtitleData): String? {
            localImportDetail(context, sub)?.let { return it }
            val cachedProvider = ElevateSubtitleCacheHook.onlineInfo(context, sub.url)?.detail()
                ?: stremioDetailCache()?.get(sub.url)?.takeIf { it.isNotBlank() }
            val raw = displayName(sub.originalName).trim()
            val explicit = raw.substringAfter(" · ", "").takeIf { it.isNotBlank() }
            val split = descriptionStart.find(raw)
            val parsed = split?.let { match ->
                val prefix = raw.substring(0, match.range.first).trim()
                val prefixTag = codeLanguageTag(prefix) ?: SubtitleHelper.fromLanguageToTagIETF(prefix)
                val tag = languageTag(sub)
                if (prefixTag == null || tag == null ||
                    !baseLanguage(prefixTag).equals(baseLanguage(tag), true)) null
                else {
                    val tail = raw.substring(match.range.last + 1).trim()
                    // Region-only names already have their own language group.
                    if (variant(raw) != null && Regex("""^\([^()]*\)$""").matches(tail)) null
                    else tail.removePrefix("(").let { text ->
                        if (Regex("""^\([^()]*\)$""").matches(tail)) text.dropLast(1) else tail
                    }.takeIf { it.isNotBlank() }
                }
            }
            val direct = cachedProvider ?: explicit ?: parsed
            if (direct != null) externalDetails.put(sub.url, direct)
            val suffix = displayName(sub.nameSuffix).trim()
            val fallback = if (sub.origin == SubtitleOrigin.DOWNLOADED_FILE)
                numberedDownloadedDetail.matchEntire(suffix)?.groupValues?.get(1)
                    ?: suffix.takeIf { it.isNotBlank() && it.toIntOrNull() == null }
            else suffix.takeIf { it.isNotBlank() && it.toIntOrNull() == null }
            return direct ?: externalDetails.get(sub.url)
                ?: fallback?.also { externalDetails.put(sub.url, it) }
        }

        /** Shared with the integrated player panel; details are indexed by subtitle URL. */
        @Suppress("UNCHECKED_CAST")
        internal fun stremioDetailCache(): MutableMap<String, String>? =
            ElevateHostAccess.stremioMap("subtitleDetailByUrl") as? MutableMap<String, String>

        internal fun stremioRanks() = ElevateHostAccess.stremioMap("subtitleOrderByUrl")

    internal fun localized(sub: SubtitleData): SubtitleData {
        // Keep the player's original embedded track object (including its language code).
        // Media3 reports the same track again after reload; copied data is not equal to it.
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return sub
        val code = codeOf(sub)
        if (sub.origin != SubtitleOrigin.URL) return sub

        val sourceName = sub.originalName.trim()
        val tag = languageTag(sub) ?: return sub
        val displayed = SubtitleHelper.fromTagToLanguageName(tag) ?: return sub
        if (displayed == sub.originalName && code == sub.languageCode) return sub

        // Native right-hand options keep the original track label when it held detail.
        // The shared cache retains the original label without changing the native index.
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
                selectionBeforeDialog = ElevateHostAccess.selected?.get(f) as? SubtitleData
                dialogInstance = model?.state?.instance ?: -1
                decor.addOnAttachStateChangeListener(onDialogDetached)
            }
        }
        val vm = model ?: return
        attachAnissiaFooter(dialog, f, vm)
        attachOnlineNativeFooter(dialog,f,vm)
        if (singleDialog === dialog) return
        val list = dialog.findViewById<ListView>(R.id.sort_subtitles) ?: return
        val options = dialog.findViewById<ListView>(R.id.sort_subtitles_options) ?: return
        if (options.adapter == null) return
        val panel = ElevateFeaturePrefs.enabled(application, ElevateFeature.PLAYER_PANEL)
        if (panel || OnlineSubtitleResolver.enabled(application) ||
            ElevateFeaturePrefs.enabled(application, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)) {
            sortPopup(dialog, vm, f.playerView?.player?.currentTracks, panel)
        }
        if (!panel) return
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

    private fun updateSingleOption(vm: PlayerGeneratorViewModel) {
        val dialog = singleDialog?.takeIf { it.isShowing } ?: return
        val list = singleGroups ?: return
        val options = singleOptions ?: return
        val popup = popupGroups(list, vm.state.subtitles)
        val groups = popup.groups
        val displayed = (list.adapter as? HeaderViewListAdapter)?.wrappedAdapter ?: list.adapter
        val order = popup.order
        val position = list.checkedItemPosition - 1
        val index = order.getOrNull(position) ?: position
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
        val localDetail = localImportDetail(dialog.context, item)
        val detail = localDetail ?: if (item.origin == SubtitleOrigin.URL)
            stremioSubtitleDetail(item.url)?.takeIf { it.isNotBlank() } else null
        val text = if (item.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
            embeddedOptionLabel(dialog, item, 1)
        } else {
            val label = if (localDetail != null) "1" else item.nameSuffix.ifBlank { "1" }
            if (detail != null) "$label($detail)" else label
        }
        if (source.count != 1 || source.getItem(0) !== singleOptionItem ||
            singleOptionItem.toString() != text) {
            clearSingleOption()
            if (source.count != 0) return
            val entry = (if (localDetail != null) android.text.TextUtils.htmlEncode(text) else text).html()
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
        if (ElevateHostAccess.isStremio(model?.state?.generatorState?.response?.apiName)) return
        val ordered = nativeOptions(group)
        if (ordered.size < 2 || group.none { it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO ||
                ElevateSubtitleCacheHook.isLocalPack(it.url) }) return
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
                SubtitleOrigin.URL -> if (ElevateSubtitleCacheHook.isLocalPack(sub.url))
                    externalDetail(dialog.context, sub)?.let {
                        "${index + 1}(${android.text.TextUtils.htmlEncode(it)})".html()
                    } ?: existing
                    else existing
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

        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (f is GeneratorPlayer && f === fragment) model?.let {
                syncNativeSubtitleLanguage(f,it.state.instance)
                syncOnlineSubtitles()
                onlineReadyEvents?.trySend(Unit)
                scheduleOnlineSelection(it, f)
            } else watch(f)
        }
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
        activity.supportFragmentManager.visitElevatePlayers { player, _ -> watch(player) }
    }

    private fun watch(candidate: Fragment) {
        if (candidate !is GeneratorPlayer || !candidate.isAdded ||
            candidate.view == null || candidate === fragment) return
        detach()
        fragment = candidate
        val vm = ViewModelProvider(candidate)[PlayerGeneratorViewModel::class.java]
        model = vm
        syncNativeSubtitleLanguage(candidate,vm.state.instance)
        // The host has already chosen the initial native subtitle when it
        // publishes PlayerUpdatedEvent. Guard subsequent LiveData registration
        // before the new ExoPlayer can report tracks or begin preparation.
        var readyMedia: androidx.media3.common.Player? = null
        fun guardAttachedPlayer() {
            if (fragment !== candidate || model !== vm ||
                !commonSelectionEnabled()) return
            restoreAutomatic(candidate, vm.state.instance)
            guardLateSelection(candidate, vm.state.instance)
            scheduleOnlineSelection(vm, candidate)
        }
        ElevatePlayerCallbacks.hostOf(candidate)?.let { playerHost ->
            runCatching { lateSelectionCallbacks.bind(playerHost) { delegate, method, args ->
                val result = ElevatePlayerCallbacks.forward(delegate, method, args)
                if ((method.name == "playerUpdated" || method.name == "playerStatusChanged") &&
                    fragment === candidate && model === vm) onlineReadyEvents?.trySend(Unit)
                if (method.name == "playerUpdated") {
                    val attached = args?.getOrNull(0)
                    if (attached == null) readyMedia = null
                    if (attached is androidx.media3.common.Player && attached === candidate.playerView?.player)
                        runCatching { guardAttachedPlayer() }
                } else if (method.name == "onTracksInfoChanged") {
                    if (fragment === candidate && model === vm && commonSelectionEnabled() &&
                        onlineSelection?.isActive != true)
                        runCatching { scheduleOnlineSelection(vm, candidate) }
                } else if (method.name == "playerStatusChanged") {
                    val media = candidate.playerView?.player
                    if (fragment === candidate && model === vm && commonSelectionEnabled() &&
                        media != null && media !== readyMedia && media.playbackState == androidx.media3.common.Player.STATE_READY) {
                        readyMedia = media
                        runCatching { scheduleOnlineSelection(vm, candidate) }
                    }
                }
                result
            } }
        }
        guardAttachedPlayer()
        val observer = Observer<VideoLive<Set<SubtitleData>>> { event ->
            if (event != null && event.instance == vm.state.instance &&
                fragment === candidate) {
                restoreAutomatic(candidate, event.instance)
                syncNativeSubtitleLanguage(candidate,event.instance)
                normalize(vm)
                onlineReadyEvents?.trySend(Unit)
            }
        }
        val owner = candidate.viewLifecycleOwner.isolatedElevateOwner()
        val loaded = Observer<VideoLive<Resource<Unit>>> { event ->
            if (event != null && event.instance == vm.state.instance && fragment === candidate) {
                restoreAutomatic(candidate, event.instance)
                syncNativeSubtitleLanguage(candidate,event.instance)
                syncAnissia()
                syncOnlineSubtitles()
                onlineReadyEvents?.trySend(Unit)
                if (event.value is Resource.Success) {
                    restoreOfflineLocalPack(vm, candidate)
                    scheduleOnlineSelection(vm, candidate)
                }
            }
        }
        vm.currentSubtitles.observe(owner, observer)
        vm.loadingLinks.observe(owner, loaded)
        removeObserver = {
            vm.currentSubtitles.removeObserver(observer)
            vm.loadingLinks.removeObserver(loaded)
        }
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
        removeAnissiaFooter()
        removeOnlineNativeFooter()
        onlineNativeImports?.close()
        onlineNativeImports=null
        anissiaPicker?.close()
        anissiaPicker = null
        clearSingleOptionDialog()
        focusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        focusTree = null
        selectionBeforeDialog = null
        onlineSelection?.cancel()
        onlineSelection = null
        cancelAnissia()
        onlineLookup?.cancel()
        onlineLookup = null
        onlineReadyEvents?.close()
        onlineReadyEvents = null
        onlineInstance = null
        localPackRestore?.cancel()
        localPackRestore = null
        localPackInstance = null
        removeObserver?.invoke()
        removeObserver = null
        lateSelectionCallbacks.detach()
        fragment?.let { restoreAutomatic(it); releaseLateGuard(it) }
        fragment = null
        model = null
        scannedOfflineKey = null
    }

    private var autoTrace: AnissiaTrace? = null
    private var anissiaInstance: Int? = null
    private var anissiaJob: Job? = null
    private var anissiaTitleUpdates: Channel<Unit>? = null

    fun onAnissiaTitlesChanged() {
        anissiaTitleUpdates?.trySend(Unit)
        syncOnlineSubtitles()
    }

    private fun cancelAnissia() {
        anissiaJob?.cancel()
        anissiaJob = null
        anissiaTitleUpdates = null
        autoTrace = null
        anissiaInstance = null
    }

    private fun commonSelectionEnabled(): Boolean = ElevateSubtitleHook.active()?.noReloadEnabled() == true

    fun syncPanel(enabled: Boolean) {
        if (!commonSelectionEnabled()) fragment?.let { releaseLateGuard(it) }
        else fragment?.let { f -> model?.let { vm ->
            guardLateSelection(f, vm.state.instance)
            scheduleOnlineSelection(vm, f)
        } }
        if (!enabled) {
            localPackRestore?.cancel()
            localPackRestore = null
            localPackInstance = null
        } else {
            val vm = model ?: return
            val f = fragment ?: return
            restoreOfflineLocalPack(vm, f)
        }
    }

    // Offline generators do not enter RepoLinkGenerator's shared cache wrapper.
    // Restore their already-bound local packs from the same index, using the
    // existing loading observer, with no additional listeners or polling.
    private var localPackRestore: Job? = null
    private var localPackInstance: Pair<Int, Pair<String, Int>>? = null
    private fun restoreOfflineLocalPack(vm: PlayerGeneratorViewModel, f: GeneratorPlayer) {
        if (vm.generator !is DownloadFileGenerator || vm.state.loading !is Resource.Success ||
            !ElevateSubtitleCacheHook.localPackEnabled(application)) return
        val key = ElevateSubtitleCacheHook.mediaKey(application, vm) ?: return
        val instance = vm.state.instance
        if (localPackInstance == (instance to key)) return
        localPackRestore?.cancel()
        localPackInstance = instance to key
        localPackRestore = f.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val rows = withContext(Dispatchers.IO) { ElevateSubtitleCacheHook.registeredLocalPack(application, key) }
                if (fragment !== f || model !== vm || vm.state.instance != instance ||
                    !ElevateSubtitleCacheHook.localPackEnabled(application) || rows.isEmpty()) return@launch
                vm.modifyState {
                    if (this.instance != instance) this
                    else add(rows.filter { row -> subtitles.none { it.url == row.url } })
                }
                scheduleOnlineSelection(vm, f)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Unit
            }
        }
    }

    fun syncAnissia() {
        val vm = model ?: return
        val f = fragment ?: return
        val instance = vm.state.instance
        if (!ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES)) {
            cancelAnissia()
            return
        }
        if (anissiaInstance == instance) {
            if (vm.state.loading is Resource.Success) {
                autoTrace?.child("links-ready")?.let { trace ->
                    trace.event("AUTO_SKIP", "reason=already_started instance=$instance")
                    anissiaRequest(vm, presentation, context = application, trace = trace)
                }
            }
            return
        }
        cancelAnissia()
        if (vm.state.generatorState?.meta == null) return
        val online = subtitleNetworkAvailable(application)
        val episodeId = vm.state.generatorState?.id
        val titleUpdates = Channel<Unit>(Channel.CONFLATED)
        anissiaTitleUpdates = titleUpdates
        anissiaInstance = instance
        anissiaJob = f.viewLifecycleOwner.lifecycleScope.launch {
            val trace = AnissiaTrace().child("auto-$instance")
            autoTrace = trace
            trace.event("AUTO_TRIGGER", "loading=${vm.state.loading.javaClass.simpleName} instance=$instance")
            try {
                val mediaKey = ElevateSubtitleCacheHook.mediaKey(application, vm)
                fun current() = fragment === f && model === vm && vm.state.instance == instance &&
                    vm.state.generatorState?.id == episodeId &&
                    ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES)
                suspend fun awaitUpdatedRequest(request: ElevateAnissiaSearch.Request): ElevateAnissiaSearch.Request? =
                    withContext(Dispatchers.Main.immediate) {
                        val originalTitles = (listOf(request.title) + request.preferredTitles)
                            .map(AnissiaTitle::norm).filter(String::isNotBlank).toSet()
                        fun refreshed(): ElevateAnissiaSearch.Request? {
                            if (!current()) throw CancellationException("Anissia playback changed")
                            return anissiaRequest(vm, presentation, context = application)?.takeIf { next ->
                                next.episode == request.episode && next.season == request.season &&
                                    (listOf(next.title) + next.preferredTitles)
                                        .map(AnissiaTitle::norm).any { it.isNotBlank() && it !in originalTitles }
                            }
                        }
                        refreshed() ?: withTimeoutOrNull(1_500L) {
                            var next: ElevateAnissiaSearch.Request? = null
                            while (next == null) {
                                titleUpdates.receive()
                                next = refreshed()
                            }
                            next
                        }
                    }
                val searched = loadAutomaticAnissia(application, {
                    if (!current()) throw CancellationException("Anissia playback changed")
                    anissiaRequest(vm, presentation, context = application, trace = trace)
                        ?.copy(sourceNames = anissiaVideoSourceNames(f))
                }, online, trace, ::awaitUpdatedRequest,
                    currentSourceNames = {
                        withContext(Dispatchers.Main.immediate) {
                            if (!current()) throw CancellationException("Anissia playback changed")
                            anissiaVideoSourceNames(f)
                        }
                    }, mediaKey = mediaKey) { tracks ->
                    withContext(Dispatchers.Main.immediate) {
                        if (!current())
                            throw CancellationException("Anissia playback changed")
                        tracks.forEach { AnissiaTrace.bind(it.url, trace) }
                        var added = 0
                        vm.modifyState {
                            if (this.instance != instance) return@modifyState this
                            val fresh = tracks.filter { sub -> subtitles.none { it.url == sub.url } }
                            added = fresh.size
                            if (fresh.isEmpty()) this else add(fresh)
                        }
                        trace.event("AUTO_REGISTER", "added=$added candidates=${tracks.size}")
                    }
                }
                // Missing metadata should permit the existing loading event to retry
                // discovery. Restored rows stay in the same player state.
                if (!searched && current()) anissiaInstance = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { trace.failure("AUTO_FAILED", e) }
        }
    }

    private var onlineLookup: Job? = null
    // The existing player/status and loading callbacks signal readiness only.
    // No subtitle polling or new event subscription while video links load.
    private var onlineReadyEvents: Channel<Unit>? = null
    private var failedOnlineInstance = -1
    private val failedOnline = hashSetOf<String>()
    private var onlineInstance: Pair<Int,String>? = null

    fun syncOnlineSubtitles() {
        val vm=model ?: return
        val f=fragment ?: return
        val language=preferredSubtitleLanguage(application).trim().replace('_','-')
        if (!OnlineSubtitleResolver.enabled(application)) {
            onlineLookup?.cancel(); onlineLookup=null; onlineInstance=null
            onlineReadyEvents?.close(); onlineReadyEvents=null
            ElevateSubtitleCacheHook.pruneOnline(application,false)
            if (!commonSelectionEnabled()) releaseLateGuard(f)
            vm.modifyState {
                val kept=subtitles.filterNot { ElevateSubtitleCacheHook.isOnline(it.url) }
                if (kept.size==subtitles.size) this else set(kept)
            }
            return
        }
        val instance=vm.state.instance
        if (failedOnlineInstance!=instance) { failedOnlineInstance=instance;failedOnline.clear() }
        val key=ElevateSubtitleCacheHook.mediaKey(application,vm) ?: return
        val media=SubtitleMediaResolver.resolve(vm,presentation,application) ?: return
        if (!media.movie && media.episode==null) return
        val signature=language+"|"+key+"|"+media.english+"|"+media.ids.imdb+"|"+media.ids.tmdb
        if (onlineInstance==(instance to signature)) return
        onlineLookup?.cancel()
        onlineReadyEvents?.close()
        val readyEvents = Channel<Unit>(Channel.CONFLATED)
        onlineReadyEvents = readyEvents
        onlineInstance=instance to signature
        onlineLookup=f.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val availableNetwork=subtitleNetworkAvailable(application)
                val year=vm.state.generatorState?.response?.year
                val preferredEnabled = language.isNotBlank() && !language.equals("und",true)
                val restored=withContext(Dispatchers.IO) { ElevateSubtitleCacheHook.registeredOnline(application,key,media.packScope(year))
                    .filter { row -> availableNetwork ||
                        ElevateSubtitleCacheHook.onlineInfo(application,row.url)?.let { OnlineSubtitleResolver.cached(application,it) }==true } }
                fun current() = fragment===f && model===vm && vm.state.instance==instance &&
                    OnlineSubtitleResolver.enabled(application) && ElevateSubtitleCacheHook.mediaKey(application,vm)==key &&
                    preferredSubtitleLanguage(application).trim().replace('_','-')==language
                fun publish(rows: List<SubtitleData>) {
                    if(!current() || rows.isEmpty()) return
                    // The shared scorer owns late selection (including explicit Off and AI exclusions).
                    vm.modifyState {
                        if(this.instance!=instance) this else {
                            val fresh=rows.filter { row -> subtitles.none { it.url==row.url } }
                            if(fresh.isEmpty()) this else add(fresh)
                        }
                    }
                    scheduleOnlineSelection(vm,f)
                }
                val found=async(Dispatchers.IO) {
                    if (preferredEnabled && availableNetwork)
                        OnlineSubtitleResolver.search(media.resolvedQuery(language,year))
                    else emptyList()
                }
                // A remembered video can already be playing while other links
                // are still being discovered. Publish online rows as soon as
                // the current player's initial native selection has completed;
                // wait only on existing lifecycle/state events, not full links.
                suspend fun awaitReady(): Boolean {
                    while (current()) {
                        if (f.playerView?.player?.playbackState == androidx.media3.common.Player.STATE_READY)
                            return true
                        if (vm.state.loading is Resource.Failure) return false
                        readyEvents.receive()
                    }
                    return false
                }
                if (!awaitReady()) { found.cancel(); return@launch }
                publish(restored)
                val searched=found.await()
                // A same-episode source switch can replace the ready player
                // while the search is running. Recheck before publishing.
                if (searched.isNotEmpty() && awaitReady())
                    publish(OnlineSubtitleResolver.register(application,key,searched))
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { Unit }
            finally {
                if (onlineReadyEvents === readyEvents) onlineReadyEvents = null
                readyEvents.close()
            }
        }
    }

    private var onlineSelection: Job? = null

    // Native selection can run before the full set arrives and keeps the first
    // language match. Upgrade automatic choices by the shared visible order, never manual imports.
    private fun scheduleOnlineSelection(vm: PlayerGeneratorViewModel, f: GeneratorPlayer) {
        ElevateSubtitleHook.active()?.considerRemembered(f, vm)
        onlineSelection?.cancel()
        val panel = ElevateFeaturePrefs.enabled(application, ElevateFeature.PLAYER_PANEL)
        val anissia = ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES) &&
            vm.state.subtitles.any { isAnissiaDownloadedSubtitle(application, it) }
        val online = OnlineSubtitleResolver.enabled(application) && vm.state.subtitles.any { ElevateSubtitleCacheHook.isOnline(it.url) }
        val localPack = panel && vm.state.subtitles.any { ElevateSubtitleCacheHook.isLocalPack(it.url) }
        val common = commonSelectionEnabled()
        if (!common) return
        val instance = vm.state.instance
        onlineSelection = f.viewLifecycleOwner.lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val trace = autoTrace?.takeIf { anissia && anissiaInstance == instance }
            fun skip(reason: String) { trace?.event("AUTO_SELECT_SKIP", "reason=$reason") }
            // Existing player/track/list events retry when READY; do not poll.
            run {
                if (fragment !== f || model !== vm || vm.state.instance != instance ||
                    manuallyChanged(f, instance) ||
                    !commonSelectionEnabled() || panel != ElevateFeaturePrefs.enabled(application, ElevateFeature.PLAYER_PANEL) ||
                    (anissia && !ElevateFeaturePrefs.enabled(application, ElevateFeature.ANISSIA_SUBTITLES))) return@launch skip("session_or_manual_override")
                val media = f.playerView?.player
                if (media == null || media.currentTracks.groups.isEmpty() ||
                    media.playbackState != androidx.media3.common.Player.STATE_READY) {
                    return@launch skip("not_ready")
                }
                if (!f.isResumed || (dialogField?.get(f) as? Dialog)?.isShowing == true ||
                    (ElevateHostAccess.subtitleDialog?.get(f) as? Dialog)?.isShowing == true) return@launch skip("dialog_or_paused")
                val preferred = preferredSubtitleLanguage(application).trim().replace('_', '-')
                if (preferred.isBlank() || preferred.equals("und", true)) return@launch skip("language_disabled")
                guardLateSelection(f, instance)
                val current = f.player.getCurrentPreferredSubtitle()
                val matchingCurrent = current?.takeIf { matchesPreference(it,preferred) }
                trace?.event("AUTO_EVALUATE", "preferred=${AnissiaTrace.titleKey(preferred)} current=${SubtitleDiagnostics.key(current?.url)} origin=${current?.origin} panel=$panel")
                // Existing native or projected choices still participate in common priority ranking.
                val ranks = activeStremioRanks(vm)
                val tracks = textTracks(media.currentTracks)
                val candidates = vm.state.subtitles.asSequence().filter { sub ->
                    if (ElevateSubtitleCacheHook.isOnline(sub.url)) online && sub.url !in failedOnline
                    else if (ElevateSubtitleCacheHook.isLocalPack(sub.url)) localPack
                    else if (isAnissiaDownloadedSubtitle(application, sub)) anissia
                    else sub.origin == SubtitleOrigin.URL || supportedEmbedded(sub, tracks) ||
                        sub.origin == SubtitleOrigin.DOWNLOADED_FILE
                }
                val best = automaticSubtitle(candidates, preferred, ranks, tracks)
                val rankMessage = "language=$preferred winner=${SubtitleDiagnostics.key(best?.url)} priority=${best?.let { subtitlePriority(it, ranks, tracks) }} currentPriority=${current?.let { subtitlePriority(it, ranks, tracks) }}"
                trace?.event("AUTO_RANK", rankMessage)
                if (online) Unit
                if (best == null) return@launch skip("no_matching_track")
                // Keep automatic selections consistent with the visible order even on ties.
                val currentRow = matchingCurrent?.let { active ->
                    vm.state.subtitles.firstOrNull { it.url == active.url } ?: active
                }
                if (currentRow != null && (currentRow.url == best.url ||
                        subtitleOptionOrder(listOf(currentRow, best), tracks, ranks).firstOrNull() == 0))
                    return@launch skip("existing_priority")
                // EmbeddedSubtitleController owns the actual Media3 override.
                val fromAnissia = isAnissiaDownloadedSubtitle(application, best)
                val fromOnline = ElevateSubtitleCacheHook.isOnline(best.url)
                if (best.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) return@launch skip("managed_elsewhere")
                if (fromOnline && !OnlineSubtitleResolver.enabled(application)) return@launch skip("disabled")
                val ctx = f.context ?: return@launch skip("no_context")
                if (fromOnline) {
                    val item=ElevateSubtitleCacheHook.onlineInfo(application,best.url)
                    try {
                        if(item==null) error("Missing subtitle metadata")
                        withContext(Dispatchers.IO) { OnlineSubtitleResolver.resolve(application,item) }
                    } catch(e: CancellationException) { throw e }
                    catch(e: Exception) {
                        failedOnline.add(best.url)
                        if (OnlineSubtitleResolver.isEpisodeMismatch(e) &&
                            fragment === f && model === vm && vm.state.instance == instance)
                            ElevateSubtitleCacheHook.removeOnline(application,vm,best.url)

                        scheduleOnlineSelection(vm,f)
                        return@launch
                    }
                    if(fragment!==f || model!==vm || vm.state.instance!=instance ||
                        preferredSubtitleLanguage(application)!=preferred ||
                        manuallyChanged(f,instance) || f.player.getCurrentPreferredSubtitle()?.url!=current?.url)
                        return@launch skip("selection_changed")
                }
                runCatching {
                    val prior = manualChoice(f, instance)?.takeIf { it.automatic }
                    if (fromAnissia) {
                        if (f.player.getCurrentPreferredSubtitle()?.url != current?.url) return@launch skip("preferred_changed")
                        val language = preferredSubtitleLanguage(application)
                        val selectedTrack = ElevateHostAccess.selected?.get(f) as? SubtitleData
                        if (language.isNullOrBlank() || !matchesPreference(best, language) ||
                            (selectedTrack != null && selectedTrack.url != current?.url)) return@launch skip("language_or_selection_changed")
                    }
                    if (prior != null) {
                        restoreAutomatic(f)
                        ElevateSubtitleHook.active()?.onSelection(f, instance, best)
                    }
                    val result = ElevateSubtitleHook.selectOwnedSubtitle(f, best, "auto")
                    manualChoice(f, instance)?.takeIf { it.subtitle?.url == best.url }?.automatic = true
                    if (fromAnissia) AnissiaTrace.track(best.url)?.event("AUTO_SELECT", "instance=$instance selected=${result.accepted}")
                }.onFailure {
                    if (fromAnissia) AnissiaTrace.track(best.url)?.failure("AUTO_SELECT_FAILED", it)
                }
                return@launch
            }
        }
        onlineSelection?.start()
    }

    private var scannedOfflineKey: String? = null

    /** Supplement the host's offline discovery with supported missing formats. */
    private fun scanOfflineSubtitles(vm: PlayerGeneratorViewModel) {
        if (vm.generator !is DownloadFileGenerator) return
        val sami = ElevateSami.enabled
        val external = ElevateFeaturePrefs.enabled(application, ElevateFeature.EXTERNAL_DOWNLOADS)
        val panel = ElevateFeaturePrefs.enabled(application, ElevateFeature.PLAYER_PANEL)
        val meta = vm.state.generatorState?.meta as? ExtractorUri ?: return
        val display = meta.displayName ?: return
        val relative = meta.relativePath ?: return
        val id = meta.id
        val shortPrefix = if (id != null && "[CS-$id]" in display)
            display.substringBefore("[CS-$id").trimEnd() + " [CS-$id] " else null
        if (!sami && !panel && (!external || shortPrefix == null)) return
        val stem = display.substringBeforeLast('.').trim()
        if (stem.isEmpty()) return
        val instance = vm.state.instance
        val key = "$instance:$id:$display:$sami:$external:$panel"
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
                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        val samiFormat = ext == "smi" || ext == "sami"
                        val isSami = sami && samiFormat
                        // Native discovery already handles SRT/VTT/ASS/TTML.
                        // SSA and XML are supported by its MIME mapper but omitted
                        // from its filename allowlist, so reuse this one scan.
                        val missingNativeFormat = panel && ext in setOf("ssa", "xml")
                        val base = name.substringBeforeLast('.')
                        val prefix = when {
                            (isSami || missingNativeFormat) && (base.equals(stem, true) || base.startsWith("$stem ", true) ||
                                base.startsWith("$stem.", true)) -> stem
                            shortPrefix != null && name.startsWith(shortPrefix) && (isSami ||
                                (external && !samiFormat && SubtitleArchiveResolver.supportsSubtitleExtension(ext))) ->
                                shortPrefix
                            else -> return@mapNotNull null
                        }
                        val label = base.drop(prefix.length).trimStart(' ', '.').trimEnd()
                            .ifBlank { if (isSami) "SAMI" else if (missingNativeFormat) application.getString(R.string.default_subtitles) else "" }
                        val (language, suffix) = downloadedLabelParts(label)
                        if (!isSelectableLabel(language)) return@mapNotNull null
                        val uri = file.uri() ?: return@mapNotNull null
                        SubtitleData(language, suffix,
                            uri.toString(), SubtitleOrigin.DOWNLOADED_FILE, SubtitleFormat.playbackMimeForName(name),
                            emptyMap(), trackLanguageTag(language))
                    }
            }
            if (found.isNotEmpty() && fragment === playerFragment && vm.state.instance == instance &&
                sami == ElevateSami.enabled &&
                external == ElevateFeaturePrefs.enabled(application, ElevateFeature.EXTERNAL_DOWNLOADS) &&
                panel == ElevateFeaturePrefs.enabled(application, ElevateFeature.PLAYER_PANEL)) {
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
        syncOnlineSubtitles()
        scheduleOnlineSelection(vm, f)
        scanOfflineSubtitles(vm)
        val panel = ElevateFeaturePrefs.enabled(application, ElevateFeature.PLAYER_PANEL)
        val localize = ElevateFeaturePrefs.enabled(application, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)
        if ((!panel && !localize) || state.subtitles.isEmpty()) return
        val ranks = stremioRanks()
        val stremio = ElevateHostAccess.isStremio(state.generatorState?.response?.apiName)
        val details = if (stremio) stremioDetailCache() else null

        // modifyState is synchronized in CloudStream. Normalize the latest collection
        // inside the atomic update to avoid overwriting newly received subtitle URLs.
        val picker = PickerLanguages(application)
        val syntheticTracks = if (panel && state.subtitles.any {
                it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO && it.url.startsWith(SYNTHETIC_TEXT_TRACK_PREFIX)
            }) textTracks(f.playerView?.player?.currentTracks) else emptyMap()
        vm.modifyState {
            if (instance != state.instance || subtitles.isEmpty()) return@modifyState this
            val before = subtitles
            val normalized = before.map { sub ->
                if (sub.origin == SubtitleOrigin.URL) externalDetail(application, sub)
                // Do not collapse region hints to the base language before grouping.
                val localized = if (picker.enabled && sub.origin == SubtitleOrigin.URL) {
                    val label = picker.label(sub)
                    if (label.variant || label.tag == null) sub else localized(sub)
                } else sub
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
            }.let { items ->
                if (!panel) items else items.filter { sub ->
                    if (!selectableInPlayer(sub, picker.enabled)) false
                    else if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO &&
                        sub.url.startsWith(SYNTHETIC_TEXT_TRACK_PREFIX)) {
                        // Drop a stale row only when its current positional track is known.
                        syntheticTracks[sub.url]?.let { (group, index) ->
                            matchesEmbeddedFormat(sub, group.getTrackFormat(index))
                        } ?: true
                    } else true
                }.distinctBy {
                    if (it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) it.origin to it.url else it
                }
            }

            val changed = if (!panel || stremio) normalized else {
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
                        subtitlePriority(it, ranks)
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
