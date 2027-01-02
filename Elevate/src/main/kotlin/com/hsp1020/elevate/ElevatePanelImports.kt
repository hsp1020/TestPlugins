package com.hsp1020.elevate

import android.app.Dialog
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleEntity
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleSearch
import com.lagradost.cloudstream3.syncproviders.SubtitleRepo
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showDialog
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showMultiDialog
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.SubtitleHelper.languages
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import kotlinx.coroutines.*
import java.io.File
import kotlin.coroutines.resume

/** A native-styled extra action in the existing subtitle picker footer. */
internal fun subtitlePickerAction(context: Context, root: View, label: String): MaterialButton {
    val footer = root.findViewById<LinearLayout>(R.id.apply_btt_holder)
    val apply = root.findViewById<MaterialButton>(R.id.apply_btt)
    val template = LayoutInflater.from(context).inflate(R.layout.dialog_online_subtitles, null, false)
    val action = template.findViewById<MaterialButton>(R.id.apply_btt)
    val params = LinearLayout.LayoutParams(apply.layoutParams as LinearLayout.LayoutParams)
    (action.parent as ViewGroup).removeView(action)
    action.id = View.generateViewId()
    action.text = label
    footer.addView(action, 0, params)
    return action
}

/** Host pickers call addAndSelectSubtitles internally. Take ownership before that reload. */
internal class ElevatePanelImports(
    private val player: GeneratorPlayer,
    private val vm: PlayerGeneratorViewModel,
    private val media: () -> SubtitleMediaResolver.Media? = { null },
    private val deliver: (List<SubtitleData>) -> Unit
) {
    private val instance = vm.state.instance
    private val ctx = player.requireContext()
    private val scope = player.viewLifecycleOwner.lifecycleScope
    private var picker: ActivityResultLauncher<Array<String>>? = null
    private var dialog: Dialog? = null
    private var job: Job? = null
    private var closed = false
    private val enhanced = mutableMapOf<SubtitleEntity,OnlineSubtitleResolver.Candidate>()

    private suspend fun searchEnhanced(query: SubtitleSearch, initial: SubtitleSearch): List<OnlineSubtitleResolver.Candidate> {
        val current = media()
        val request = if(current!=null && query.query==initial.query)
            current.resolvedQuery(query.lang,query.year)
        else OnlineSubtitleResolver.Query(query.copy(imdbId=null,tmdbId=null,malId=null,aniListId=null),
            scope=current?.packScope(vm.state.generatorState?.response?.year))
        return OnlineSubtitleResolver.search(request)
    }

    private fun active() = !closed && player.isAdded && player.view != null && vm.state.instance == instance
    private fun empty() {
        if (active()) CommonActivity.showToast(player.activity, R.string.no_subtitles, Toast.LENGTH_SHORT)
    }

    fun close() {
        closed = true
        job?.cancel()
        picker?.unregister()
        picker = null
        dialog?.dismiss()
        dialog = null
    }

    private fun subtitleDialog(): Pair<Dialog, View> {
        val d = Dialog(ctx, R.style.DialogFullscreenPlayer)
        val root = LayoutInflater.from(d.context).inflate(R.layout.dialog_online_subtitles, null, false)
        d.setContentView(root)
        fixSystemBarsPadding(root)
        return d to root
    }

    private data class LocalChoice(val entry: SubtitleArchiveResolver.ArchiveEntry?, val all: Boolean)

    private suspend fun chooseLocal(
        entries: List<SubtitleArchiveResolver.ArchiveEntry>
    ): LocalChoice? {
        if (entries.size <= 1) return entries.firstOrNull()?.let { LocalChoice(it, false) }
        var choice: Dialog? = null
        try {
            return suspendCancellableCoroutine { continuation ->
                val (d, root) = subtitleDialog()
                choice = d
                dialog = d
                // The stock search header contains the search box, year and language filter.
                (root.findViewById<SearchView>(R.id.subtitles_search).parent?.parent as? View)?.visibility = View.GONE
                val list = root.findViewById<ListView>(R.id.subtitle_adapter)
                val apply = root.findViewById<View>(R.id.apply_btt)
                list.choiceMode = AbsListView.CHOICE_MODE_SINGLE
                list.adapter = ArrayAdapter(d.context, R.layout.sort_bottom_single_choice,
                    android.R.id.text1, entries.map { it.path })
                apply.isEnabled = false
                list.setOnItemClickListener { _, _, _, _ -> apply.isEnabled = true }
                apply.setOnClickListener {
                    val selected = entries.getOrNull(list.checkedItemPosition) ?: return@setOnClickListener
                    if (active() && continuation.isActive) continuation.resume(LocalChoice(selected, false))
                    d.dismiss()
                }
                subtitlePickerAction(d.context, root, "Apply All").setOnClickListener {
                    if (active() && continuation.isActive)
                        continuation.resume(LocalChoice(entries.getOrNull(list.checkedItemPosition), true))
                    d.dismiss()
                }
                root.findViewById<View>(R.id.cancel_btt).setOnClickListener { d.dismiss() }
                d.setOnDismissListener {
                    if (dialog === d) dialog = null
                    if (continuation.isActive) continuation.resume(null)
                }
                d.show()
            }
        } finally {
            choice?.dismiss()
            if (dialog === choice) dialog = null
        }
    }

    private fun localTargets(): Triple<LocalSubtitleImport.Target, List<LocalSubtitleImport.Target>, Boolean>? {
        val state = vm.state.generatorState ?: return null
        val key = ElevateSubtitleCacheHook.mediaKey(ctx, vm) ?: return null
        return when (val current = state.meta) {
            is ResultEpisode -> {
                val target = LocalSubtitleImport.Target(key, current.episode)
                val rows = state.allMeta.orEmpty().filterIsInstance<ResultEpisode>().filter {
                    it.apiName == current.apiName && it.parentId == current.parentId &&
                        it.season == current.season && it.seasonIndex == current.seasonIndex
                }.map { LocalSubtitleImport.Target(it.apiName to it.id, it.episode) }
                Triple(target, rows + target, current.tvType.isMovieType())
            }
            is ExtractorUri -> {
                val parent = current.parentId ?: return null
                val target = LocalSubtitleImport.Target(key, current.episode ?: 0)
                val rows = state.allMeta.orEmpty().filterIsInstance<ExtractorUri>().mapNotNull {
                    if (it.parentId != parent || it.season != current.season) return@mapNotNull null
                    val id = it.id ?: return@mapNotNull null
                    val episode = it.episode ?: return@mapNotNull null
                    LocalSubtitleImport.Target(key.first to id, episode)
                }
                Triple(target, rows + target, current.tvType?.isMovieType() == true)
            }
            else -> null
        }
    }

    private fun localImportedTrack(entry: SubtitleArchiveResolver.ArchiveEntry, file: File) =
        SubtitleLanguageNormalizer.localImportLanguage(
            SubtitleData(entry.name, "", Uri.fromFile(file).toString(), SubtitleOrigin.DOWNLOADED_FILE,
                SubtitleFormat.playbackMimeForName(file.name), emptyMap(), null))

    private fun registerLocalImportedTrack(key: Pair<String, Int>, entry: SubtitleArchiveResolver.ArchiveEntry,
                                          track: SubtitleData): SubtitleData? =
        ElevateSubtitleCacheHook.bindLocalPack(ctx, key, entry.path, track)

    private suspend fun applyLocalPack(entries: List<SubtitleArchiveResolver.ArchiveEntry>,
                                       selected: SubtitleArchiveResolver.ArchiveEntry?,
                                       folder: File, protected: Set<String>) {
        val (current, targets, movie) = localTargets() ?: run {
            if (active()) CommonActivity.showToast(player.activity,
                LocalSubtitleImport.summary(0, 0, entries.map { LocalSubtitleImport.Skipped(it, "episode identity unavailable") }),
                Toast.LENGTH_LONG)
            return
        }
        val resolved = media()
        val nativeSeason = when (val row = vm.state.generatorState?.meta) {
            is ResultEpisode -> row.season
            is ExtractorUri -> row.season
            else -> null
        }
        val season = nativeSeason ?: resolved?.season ?: resolved?.sourceSeason
            ?: resolved?.packScope(vm.state.generatorState?.response?.year)?.season
        val plan = LocalSubtitleImport.plan(entries, targets, current, season, movie)
        val bindings = plan.bindings
        if (bindings.isEmpty()) {
            if (active()) CommonActivity.showToast(player.activity,
                LocalSubtitleImport.summary(0, 0, plan.skipped), Toast.LENGTH_LONG)
            return
        }
        val sourceNames = anissiaVideoSourceNames(player)
        val prepared = withContext(Dispatchers.IO) {
            bindings.map { binding ->
                ensureActive()
                binding to LocalSubtitleImport.keep(binding.entry, folder)
            }.also { files -> LocalSubtitleImport.prune(folder, protected + files.map { it.second.name }) }
        }
        if (!active()) return
        val registered = withContext(Dispatchers.IO) {
            prepared.mapNotNull { (binding, file) ->
                registerLocalImportedTrack(binding.target.key, binding.entry, localImportedTrack(binding.entry, file))
                    ?.let { binding to it }
            }
        }
        if (!active()) return
        val here = registered.filter { it.first.target.key == current.key }
        if (here.isNotEmpty()) {
            val chosen = here.indexOfFirst { it.first.entry == selected }.takeIf { it >= 0 }
                ?: SubtitleVariantResolver.preferredIndex(here.map { it.first.entry.name }, sourceNames)
            val rows = (listOf(here[chosen].second) + here.map { it.second }).distinctBy { it.url }
            deliver(rows)
        }
        val episodes = registered.map { it.first.target.key }.distinct().size
        val successful = registered.map { it.first }.toSet()
        val skipped = plan.skipped + bindings.filterNot { it in successful }.map {
            LocalSubtitleImport.Skipped(it.entry, "cache registration failed")
        }
        CommonActivity.showToast(player.activity,
            LocalSubtitleImport.summary(registered.size, episodes, skipped), Toast.LENGTH_LONG)
    }

    fun local() {
        val registry = player.requireActivity().activityResultRegistry
        picker = registry.register("elevate-sub-${java.util.UUID.randomUUID()}", ActivityResultContracts.OpenDocument()) { uri ->
            picker?.unregister()
            picker = null
            if (uri == null || !active()) return@register
            job = scope.launch {
                val folder = File(ctx.cacheDir, LocalSubtitleImport.CACHE_DIRECTORY)
                var staging: File? = null
                try {
                    val result = withContext(Dispatchers.IO) {
                        folder.mkdirs()
                        check(folder.isDirectory)
                        val work = File.createTempFile("import-", ".tmp", folder)
                        staging = work
                        check(work.delete() && work.mkdir())
                        val resolver = ctx.contentResolver
                        val display = runCatching {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            }
                        }.getOrNull() ?: uri.lastPathSegment ?: uri.toString()
                        val mime = runCatching { resolver.getType(uri) }.getOrNull()
                        resolver.openInputStream(uri)?.let {
                            LocalSubtitleImport.prepare(it, display, mime, work)
                        }
                    }
                    if (!active()) return@launch
                    val entries = result?.entries ?: run { empty(); return@launch }
                    val selection = chooseLocal(entries) ?: return@launch
                    if (!active()) return@launch
                    val protected = vm.state.subtitles.mapNotNull { row ->
                        val local = if (ElevateSubtitleCacheHook.isLocalPack(row.url))
                            ElevateSubtitleCacheHook.localTrack(ctx, row.url)?.url else row.url
                        local?.takeIf { it.startsWith("file://") }?.let { Uri.parse(it).lastPathSegment }
                    }.toSet()
                    if (selection.all) {
                        applyLocalPack(entries, selection.entry, folder, protected)
                        return@launch
                    }
                    val entry = selection.entry ?: return@launch
                    // A standalone file, a one-entry archive and an explicitly
                    // selected archive entry all take the identical current-episode path.
                    val key = ElevateSubtitleCacheHook.mediaKey(ctx, vm)
                    val (track, registered) = withContext(Dispatchers.IO) {
                        val file = LocalSubtitleImport.keep(entry, folder)
                        LocalSubtitleImport.prune(folder, protected + file.name)
                        val raw = localImportedTrack(entry, file)
                        val cached = key?.let { registerLocalImportedTrack(it, entry, raw) }
                        (cached ?: raw) to (cached != null)
                    }
                    if (active()) {
                        deliver(listOf(track))
                        if (!registered && active()) CommonActivity.showToast(player.activity,
                            "Applied · episode cache unavailable", Toast.LENGTH_SHORT)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SubtitleArchiveResolver.RejectedArchive) {

                    if (active()) CommonActivity.showToast(player.activity, e.notice, Toast.LENGTH_SHORT)
                } catch (e: SubtitleArchiveResolver.SizeLimit) {

                    if (active()) CommonActivity.showToast(player.activity, "Insufficient storage or memory for subtitle", Toast.LENGTH_SHORT)
                } catch (e: Exception) {

                    empty()
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { staging?.deleteRecursively() }
                }
            }
        }
        try {
            // Document providers frequently assign ASS/SMI/archives generic or
            // vendor-specific MIME types. Filter by actual content after selection.
            picker?.launch(arrayOf("*/*"))
        } catch (e: android.content.ActivityNotFoundException) {
            empty()
            close()
        }
    }

    private suspend fun resolve(provider: SubtitleRepo, entry: SubtitleEntity): List<SubtitleData> =
        withContext(Dispatchers.IO) {
            val item = enhanced[entry]
            if(item!=null && OnlineSubtitleResolver.enabled(ctx)) {
                val key=ElevateSubtitleCacheHook.mediaKey(ctx,vm) ?: return@withContext emptyList()
                try {
                    OnlineSubtitleResolver.resolve(ctx,item)
                    return@withContext OnlineSubtitleResolver.register(ctx,key,listOf(item))
                } catch(e: CancellationException) { throw e }
                catch(e: Exception) { Unit;return@withContext emptyList() }
            }
            val resource = provider.resource(entry).getOrNull() ?: return@withContext emptyList()
            resource.getSubtitles().map {
                SubtitleData(it.name ?: player.getName(entry, true), "", it.url, it.origin,
                    SubtitleFormat.playbackMimeForName(Uri.parse(it.url).lastPathSegment.orEmpty()), entry.headers, entry.lang)
            }
        }

    fun first(query: SubtitleSearch) {
        job = scope.launch {
            var selected = false
            if(OnlineSubtitleResolver.enabled(ctx)) {
                val candidates = searchEnhanced(query,query).filterNot { it.ai }.sortedBy { it.rank }
                for (item in candidates) {
                    if(!active()) return@launch
                    val entry=item.entity()
                    enhanced[entry]=item
                    val provider=GeneratorPlayer.subsProviders.firstOrNull { it.idPrefix==item.provider } ?: continue
                    val rows=resolve(provider,entry)
                    if(active() && rows.isNotEmpty()) { deliver(rows);return@launch }
                }
            }
            // Provider requests race on IO. Only the main thread can claim a result.
            coroutineScope {
                GeneratorPlayer.subsProviders.toList().filterNot {
                    OnlineSubtitleResolver.enabled(ctx) && OnlineSubtitleResolver.supported(it)
                }.forEach { provider ->
                    launch {
                        val entries = withContext(Dispatchers.IO) { provider.search(query).getOrNull().orEmpty() }
                        for (entry in entries) {
                            if (selected || !active()) break
                            val rows = resolve(provider, entry)
                            if (selected || !active()) break
                            if (rows.isEmpty() || vm.state.subtitles.containsAll(rows)) continue
                            selected = true
                            deliver(rows)
                            break
                        }
                    }
                }
            }
            if (!selected) empty()
        }
    }

    fun online(initial: SubtitleSearch) {
        val providers = GeneratorPlayer.subsProviders.toList()
        val (d, root) = subtitleDialog()
        dialog = d
        val list = root.findViewById<ListView>(R.id.subtitle_adapter)
        val search = root.findViewById<SearchView>(R.id.subtitles_search)
        val progress = root.findViewById<View>(R.id.search_loading_bar)
        val apply = root.findViewById<View>(R.id.apply_btt)
        val year = root.findViewById<TextView>(R.id.year_btt)
        val searchPrefs = ctx.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
        val languageKey = "ONLINE_SUBTITLE_SEARCH_LANGUAGES"
        val multiLanguage = OnlineSubtitleResolver.enabled(ctx)
        var selectedLanguages = (if (multiLanguage) searchPrefs.getString(languageKey, null)
            ?.split(',')?.filter(String::isNotBlank)?.distinct() else null)
            ?: listOfNotNull(initial.lang?.takeIf(String::isNotBlank))
        var selectedYear = initial.year
        val adapter = object : ArrayAdapter<SubtitleEntity>(d.context, R.layout.sort_bottom_single_choice_double_text) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = convertView ?: LayoutInflater.from(context).inflate(R.layout.sort_bottom_single_choice_double_text, parent, false)
                val item = getItem(position) ?: return v
                v.findViewById<TextView>(R.id.main_text).text = player.getName(item, false)
                val suffix = if (providers.size > 1) " · ${item.source}" else ""
                v.findViewById<TextView>(R.id.secondary_text).text = (fromTagToLanguageName(item.lang) ?: item.lang) + suffix
                v.findViewById<ImageView>(R.id.drawable_end)?.let { view ->
                    if (OnlineSubtitleResolver.enabled(ctx)) OnlineSubtitleIcons.bind(view,item.isHearingImpaired,
                        enhanced[item]?.ai==true,v.findViewById<TextView>(R.id.main_text)?.currentTextColor ?: android.graphics.Color.WHITE)
                    else view.setImageResource(if(item.isHearingImpaired) R.drawable.ic_baseline_hearing_24 else 0)
                }
                return v
            }
        }
        list.choiceMode = AbsListView.CHOICE_MODE_SINGLE
        list.adapter = adapter
        fun busy(value: Boolean) {
            progress.visibility = if (value) View.VISIBLE else View.GONE
            apply.isEnabled = !value
        }
        fun submit(text: String) {
            if (!active() || !d.isShowing) return
            job?.cancel()
            list.clearChoices()
            adapter.clear()
            busy(true)
            val queries = selectedLanguages.map { initial.copy(query = text, lang = it, year = selectedYear) }
                .ifEmpty { listOf(initial.copy(query = text, lang = null, year = selectedYear)) }
            job = scope.launch {
                val useEnhanced = OnlineSubtitleResolver.enabled(ctx)
                val candidates = mutableMapOf<SubtitleEntity, OnlineSubtitleResolver.Candidate>()
                val results = mutableListOf<SubtitleEntity>()
                // Keep the existing per-language provider concurrency/cache; do not fan out
                // all selected languages and providers at once.
                for (query in queries) {
                    val search = if (useEnhanced) async(Dispatchers.IO) { searchEnhanced(query, initial) } else null
                    val groups = providers.filterNot { useEnhanced && OnlineSubtitleResolver.supported(it) }.map { repo ->
                        async(Dispatchers.IO) { repo.search(query).getOrNull().orEmpty() }
                    }.awaitAll()
                    val found = search?.await().orEmpty()
                    ensureActive()
                    results += if (useEnhanced) found.map { c ->
                        c.entity().also { candidates[it] = c }
                    } + groups.flatten() else (0 until (groups.maxOfOrNull { it.size } ?: 0))
                        .flatMap { i -> groups.mapNotNull { it.getOrNull(i) } }
                }
                if (!active() || !d.isShowing) return@launch
                enhanced.clear()
                enhanced.putAll(candidates)
                val combined = if (queries.size > 1) results.distinct() else results
                val rows = if (useEnhanced) combined.sortedBy { enhanced[it]?.rank ?: (1L shl 33) } else combined
                adapter.addAll(rows)
                busy(false)
                if (rows.isEmpty()) empty()
            }
        }
        search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean { query?.let(::submit); return true }
            override fun onQueryTextChange(text: String?) = true
        })
        val none = ctx.getString(R.string.none)
        year.text = initial.year?.toString() ?: none
        year.setOnClickListener {
            val years = (java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) downTo 1900).toList()
            player.activity?.showDialog(listOf(none) + years.map { it.toString() },
                (selectedYear?.let { years.indexOf(it) } ?: -1) + 1, ctx.getString(R.string.year), true, {}) { i ->
                if (active() && d.isShowing) {
                    val value = years.getOrNull(i - 1)
                    selectedYear = value
                    vm.setSubtitleYear(value)
                    year.text = value?.toString() ?: none
                    submit(search.query.toString())
                }
            }
        }
        root.findViewById<View>(R.id.search_filter).setOnClickListener {
            val options = languages.map { it.IETF_tag to it.nameNextToFlagEmoji() }.sortedBy { it.second.substringAfter('\u00a0') }
            fun applyLanguages(indices: List<Int>) {
                if (!active() || !d.isShowing) return
                selectedLanguages = indices.mapNotNull { options.getOrNull(it)?.first }.distinct()
                if (multiLanguage)
                    searchPrefs.edit().putString(languageKey, selectedLanguages.joinToString(",")).apply()
                submit(search.query.toString())
            }
            if (multiLanguage) {
                player.activity?.showMultiDialog(options.map { it.second },
                    options.indices.filter { options[it].first in selectedLanguages },
                    ctx.getString(R.string.subs_subtitle_languages), {}, ::applyLanguages)
            } else {
                player.activity?.showDialog(options.map { it.second },
                    options.indexOfFirst { it.first == selectedLanguages.firstOrNull() },
                    ctx.getString(R.string.subs_subtitle_languages), true, {}) { i -> applyLanguages(listOf(i)) }
            }
        }
        root.findViewById<View>(R.id.cancel_btt).setOnClickListener { d.dismiss() }
        apply.setOnClickListener {
            val index = list.checkedItemPosition
            if (index !in 0 until adapter.count) { d.dismiss(); return@setOnClickListener }
            val entry = adapter.getItem(index) ?: return@setOnClickListener
            val provider = providers.firstOrNull { it.idPrefix == entry.idPrefix } ?: return@setOnClickListener
            busy(true)
            job = scope.launch {
                val rows = resolve(provider, entry)
                if (!active() || !d.isShowing) return@launch
                busy(false)
                if (rows.isEmpty()) empty() else {
                    d.dismiss()
                    deliver(rows)
                }
            }
        }
        d.setOnDismissListener { job?.cancel(); dialog = null }
        d.show()
        search.setQuery(initial.query, false)
        submit(initial.query)
    }
}
