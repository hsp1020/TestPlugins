package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.downloadSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.LOADTYPE_CHROMECAST
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.AppContextUtils.isUsingMobileData
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.LinkProgress
import com.lagradost.cloudstream3.ui.result.EpisodeClickEvent
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SelectPopup
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.getTitle
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.txt

/** Present native source and subtitle pickers without changing selection objects. */
internal class SourcePickerPresentationHook(private val app: Application,
    private val presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation? = { null }
) :
    Application.ActivityLifecycleCallbacks {
    companion object {
        @Volatile private var active: SourcePickerPresentationHook? = null

        suspend fun anissiaForDownload(episode: ResultEpisode): ElevateAnissiaSearch.Request? =
            withContext(Dispatchers.Main.immediate) { active?.requestFor(episode) }

        suspend fun responseForDownload(episode: ResultEpisode): LoadResponse? =
            withContext(Dispatchers.Main.immediate) { active?.loadedResponse(episode) }

        suspend fun mediaForDownload(episode: ResultEpisode): Pair<SubtitleMediaResolver.Media,Int?>? =
            withContext(Dispatchers.Main.immediate) {
                val hook=active ?: return@withContext null
                val response=hook.loadedResponse(episode)
                SubtitleMediaResolver.resolve(episode,null,response,response?.let(hook.presentation),hook.app)
                    ?.let { it to response?.year }
            }
    }

    private var host: FragmentActivity? = null
    private data class Binding(
        val model: ResultViewModel2,
        val popup: Observer<SelectPopup?>,
        val cancel: () -> Unit
    )
    private val observers = HashMap<Fragment, Binding>()
    private fun capturedResult(callback: Any, depth: Int = 7): LinkLoadingResult? {
        if (callback is LinkLoadingResult) return callback
        if (depth == 0 || callback !is Function<*>) return null
        for (field in callback.javaClass.declaredFields) {
            val value = runCatching {
                field.isAccessible = true
                field.get(callback)
            }.getOrNull() ?: continue
            if (value is LinkLoadingResult) return value
            if (value is Function<*>) capturedResult(value, depth - 1)?.let { return it }
        }
        return null
    }

    private fun capturedEpisode(callback: Any, depth: Int = 8): ResultEpisode? {
        if (callback is ResultEpisode) return callback
        if (callback is EpisodeClickEvent) return callback.data
        if (depth == 0 || callback !is Function<*>) return null
        for (field in callback.javaClass.declaredFields) {
            val value = runCatching {
                field.isAccessible = true
                field.get(callback)
            }.getOrNull() ?: continue
            if (value is ResultEpisode) return value
            if (value is EpisodeClickEvent) return value.data
            if (value is Function<*>) capturedEpisode(value, depth - 1)?.let { return it }
        }
        return null
    }

    private fun responseFor(model: ResultViewModel2): LoadResponse? =
        runCatching { ElevateHostAccess.response?.get(model) as? LoadResponse }.getOrNull()

    private fun owns(model: ResultViewModel2, episode: ResultEpisode): Boolean {
        fun matches(row: ResultEpisode) = row.id == episode.id && row.apiName == episode.apiName
        if ((model.movie.value as? Resource.Success)?.value?.second?.let(::matches) == true) return true
        if ((model.episodes.value as? Resource.Success)?.value.orEmpty().any(::matches)) return true
        val seasons = runCatching { ElevateHostAccess.episodes?.get(model) as? Map<*, *> }.getOrNull()
        return seasons?.values?.any { rows ->
            (rows as? Iterable<*>)?.filterIsInstance<ResultEpisode>()?.any(::matches) == true
        } == true
    }

    private fun loadedResponse(episode: ResultEpisode, model: ResultViewModel2? = null): LoadResponse? {
        val owner = model ?: observers.values.map { it.model }.distinct().firstOrNull { owns(it, episode) }
        return owner?.takeIf { owns(it, episode) }?.let(::responseFor)
    }

    private fun requestFor(episode: ResultEpisode, model: ResultViewModel2? = null): ElevateAnissiaSearch.Request? {
        if (!ElevateSubtitleCacheHook.anissiaEnabled(app)) return null
        val response = loadedResponse(episode, model)
        return anissiaRequest(episode, null, response, response?.let(presentation), app)
    }

    private fun downloadAddedNative(ctx: android.content.Context, model: ResultViewModel2,
        episode: ResultEpisode, subtitle: SubtitleData): Boolean = runCatching {
        val response = responseFor(model)?.takeIf { owns(model, episode) } ?: return false
        // Use the host's real download metadata and downloader, including its filename rules.
        val method = ResultViewModel2::class.java.getDeclaredMethod("getMeta",
            ResultEpisode::class.java, String::class.java, String::class.java, String::class.java,
            Boolean::class.javaPrimitiveType!!, TvType::class.java).apply { isAccessible = true }
        val meta = method.invoke(model, episode, response.name, response.apiName,
            response.posterUrl, response.type.isMovieType(), response.type) as DownloadObjects.DownloadEpisodeMetadata
        if (ElevateSubtitleCacheHook.isCachedOriginal(subtitle.url)) {
            if (!ElevateSubtitleDownloads.downloadCachedOriginal(ctx, subtitle, meta)) return false
        } else downloadSubtitle(ctx, subtitle, meta)
        ExternalDownloads.toast(ctx, ctx.getString(R.string.download_started))
        true
    }.onFailure { android.util.Log.w("ElevateAnissia", "Native subtitle download failed", it) }.getOrDefault(false)

    private fun labelOf(link: ExtractorLink): String =
        link.name + " " + Qualities.getStringByInt(link.quality)

    private fun scoreOrder(profileId: Int, links: List<ExtractorLink>): List<Int> {
        val scores = links.map { QualityDataHelper.getLinkPriority(profileId, it) }
        return links.indices.sortedWith(compareByDescending<Int> { scores[it] }.thenBy { it })
    }

    /** A skipped popup may be a strict subset of the cached links. Never guess on score conflicts. */
    private fun cachedOrders(
        model: ResultViewModel2, options: List<String>, profileId: Int, sourceTypes: Set<ExtractorLinkType>
    ): List<Int>? {
        val episodeKeys = HashSet<Pair<String, Int>>()
        val episodes = model.episodes.value
        if (episodes is Resource.Success) episodes.value.forEach {
            episodeKeys.add(it.apiName to it.id)
        }
        val movie = model.movie.value
        if (movie is Resource.Success) movie.value.second.let {
            episodeKeys.add(it.apiName to it.id)
        }

        val snapshots = synchronized(RepoLinkGenerator.cache) {
            RepoLinkGenerator.cache.mapNotNull { (key, cached) ->
                if (episodeKeys.isNotEmpty() && key !in episodeKeys) return@mapNotNull null
                key to synchronized(cached) {
                    sortUrls(cached.linkCache.filterTo(LinkedHashSet<ExtractorLink>()) {
                        it.type in sourceTypes
                    })
                }
            }
        }
        val required = options.groupingBy { it }.eachCount()
        val candidates = snapshots.mapNotNull { (key, links) ->
            val grouped = links.groupBy(::labelOf)
            val missing = required.entries.firstOrNull {
                grouped[it.key].orEmpty().size < it.value
            }
            if (missing != null) {
                return@mapNotNull null
            }
            val conflict = required.keys.firstOrNull { label ->
                grouped[label].orEmpty().map {
                    QualityDataHelper.getLinkPriority(profileId, it)
                }.distinct().size > 1
            }
            if (conflict != null) {
                return@mapNotNull null
            }
            key to options.map { grouped.getValue(it).first() }
        }
        val orders = candidates.map { (key, links) ->
            scoreOrder(profileId, links)
        }.distinct()
        return orders.singleOrNull()
    }

    private fun updatedPopup(
        fragment: Fragment, model: ResultViewModel2, popup: SelectPopup.SelectText,
        supplemental: List<SubtitleData> = emptyList()
    ): SelectPopup? {
        val ctx = fragment.context ?: return null
        val title = popup.getTitle(ctx)
        val panel = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.PLAYER_PANEL)
        val localize = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)
        return when (title) {
            ctx.getString(R.string.episode_action_download_subtitle) -> {
                val external = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.EXTERNAL_DOWNLOADS) &&
                    ExternalDownloads.selected(ctx) != null
                val anissia = ElevateSubtitleCacheHook.anissiaEnabled(ctx)
                val online = OnlineSubtitleResolver.enabled(ctx)
                if (!external && !panel && !localize && !anissia && !online) return null
                val captured = capturedResult(popup.callback)?.subs
                val baseSubs = captured?.takeIf { rows -> rows.size == popup.options.size &&
                    rows.indices.all { rows[it].name == popup.options[it].asString(ctx) } }
                val episode = capturedEpisode(popup.callback)
                    ?: (model.movie.value as? Resource.Success)?.value?.second
                    ?: (model.episodes.value as? Resource.Success)?.value?.singleOrNull()
                val supplements = if (episode != null)
                    (ElevateSubtitleCacheHook.registeredAnissia(ctx,episode.apiName to episode.id) +
                     ElevateSubtitleCacheHook.registeredOnline(ctx,episode.apiName to episode.id) +
                     ElevateSubtitleCacheHook.registeredLocalPack(ctx,episode.apiName to episode.id) + supplemental)
                        .distinctBy { it.url }
                else emptyList()
                val subs = baseSubs?.let { rows -> rows + supplements.filter { extra -> rows.none { it.url == extra.url } } }
                val diag = SubtitleDiagnostics
                val popupId = System.identityHashCode(popup)
                diag.log("DL_POPUP_INPUT", "popup=$popupId episode=${episode?.let { it.apiName to it.id }} external=$external localize=$localize options=${popup.options.size} captured=${captured?.size} callback=${popup.callback.javaClass.name}")
                popup.options.forEachIndexed { i, option ->
                    diag.log("DL_POPUP_RAW", "popup=$popupId index=$i title=[${diag.dlText(option.asString(ctx))}] ${diag.dlRow(baseSubs?.getOrNull(i))}")
                }
                if (subs == null) captured?.forEachIndexed { i, row ->
                    diag.log("DL_POPUP_CAPTURED", "popup=$popupId index=$i ${diag.dlRow(row)}")
                }
                episode?.let { ep ->
                    val key = ep.apiName to ep.id
                    val cache = synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache[key] }
                    if (cache != null) synchronized(cache) {
                        diag.log("DL_POPUP_CACHE", "popup=$popupId episode=$key saturated=${cache.saturated} rows=${cache.subtitleCache.size}")
                        cache.subtitleCache.forEachIndexed { i, row ->
                            if (ElevateSubtitleCacheHook.isLocal(row.url))
                                diag.log("DL_POPUP_CACHE_ROW", "popup=$popupId index=$i ${diag.dlRow(row)}")
                        }
                    } else diag.log("DL_POPUP_CACHE", "popup=$popupId episode=$key missing=true")
                }
                if (subs == null) {
                    diag.log("DL_POPUP_ROUTE", "popup=$popupId route=NATIVE_LABELS external=$external aligned=false episodeKnown=${episode != null}")
                    if (!panel && !localize) return null
                    val options = popup.options.mapIndexed { index, label ->
                        val raw = label.asString(ctx)
                        val fixed = SubtitleLanguageNormalizer.displayName(raw)
                        (if (raw == fixed) label else txt(fixed)) to index
                    }
                    if (options.indices.all { options[it].first == popup.options[it] }) null
                    else SelectPopup.SelectArray(popup.text, options, popup.callback)
                } else {
                    val valid = subs.indices.filter { index ->
                        val row = subs[index]
                        if (ElevateSubtitleCacheHook.isOnline(row.url)) online
                        else if (ElevateSubtitleCacheHook.isAnissia(row.url) || ElevateSubtitleCacheHook.isLocalPack(row.url))
                            ElevateSubtitleCacheHook.localTrack(ctx, row.url) != null
                        else true
                    }
                    val fileChoices = if (external || panel || anissia || online)
                        SubtitleLanguageNormalizer.subtitleChoices(ctx, valid.map { subs[it] }, includeUnclassified = true)
                            .map { it.copy(originalIndex = valid[it.originalIndex]) }
                    else emptyList()
                    val options = if (panel || anissia || online) fileChoices.map { txt(it.title) to it.originalIndex }
                    else valid.map { index ->
                        val sub = subs[index]
                        val label = if (localize) SubtitleLanguageNormalizer.localized(sub).name else null
                        (label?.let { txt(it) } ?: popup.options[index]) to index
                    }
                    diag.log("DL_POPUP_ROUTE", "popup=$popupId route=COMMON_CHOICES external=$external episodeKnown=${episode != null} count=${options.size}")
                    SelectPopup.SelectArray(
                        popup.text, options
                    ) { originalIndex ->
                        diag.log("DL_POPUP_SELECT", "popup=$popupId originalIndex=$originalIndex ${diag.dlRow(originalIndex?.let { subs.getOrNull(it) })}")
                        val subtitle = originalIndex?.let(subs::getOrNull)
                        val label = fileChoices.firstOrNull { it.originalIndex == originalIndex }?.title
                        val target = if (external && ElevateFeaturePrefs.enabled(ctx, ElevateFeature.EXTERNAL_DOWNLOADS))
                            ExternalDownloads.selected(ctx) else null
                        if (subtitle != null && label != null && episode != null && target != null) {
                            val title = (model.page.value as? Resource.Success)?.value?.title ?: episode.headerName
                            if (!ExternalDownloads.handoffManualSubtitle(ctx, target, episode, title, subtitle, label))
                                ExternalDownloads.toast(ctx, "Cannot open external downloader")
                            popup.callback(null)
                        } else if (originalIndex != null && (originalIndex >= (baseSubs?.size ?: 0) ||
                                subtitle?.let { ElevateSubtitleCacheHook.isCachedOriginal(it.url) } == true)) {
                            // Supplemental rows need our callback; local originals also
                            // need their real extension instead of the host SRT/VTT guess.
                            if (episode == null || subtitle == null || !downloadAddedNative(ctx, model, episode, subtitle))
                                ExternalDownloads.toast(ctx, "Cannot download subtitle")
                            popup.callback(null)
                        } else popup.callback(originalIndex)
                    }
                }
            }
            else -> {
                if (!ElevateFeaturePrefs.enabled(ctx, ElevateFeature.SOURCE_ORDERING)) return null
                val download = title == ctx.getString(R.string.episode_action_download_mirror)
                val casting = title == ctx.getString(R.string.episode_action_chromecast_mirror)
                val sourceTypes = when {
                    download -> LOADTYPE_INAPP_DOWNLOAD
                    casting -> LOADTYPE_CHROMECAST
                    else -> VideoClickActionHolder.allVideoClickActions.filter {
                        it.oneSource && it.isPlayer && it.name.asString(ctx) == title
                    }.singleOrNull()?.sourceTypes ?: return null
                }
                val type = if (download) QualityDataHelper.QualityProfileType.Download
                    else if (ctx.isUsingMobileData()) QualityDataHelper.QualityProfileType.Data
                    else QualityDataHelper.QualityProfileType.WiFi
                val profiles = QualityDataHelper.getProfiles()
                val profile = profiles.firstOrNull { type in it.types }
                    ?: (if (download) null else profiles.firstOrNull()) ?: return null
                val labels = popup.options.map { it.asString(ctx) }
                val captured = capturedResult(popup.callback)?.links
                val direct = captured?.takeIf { links ->
                    val mismatch = links.indices.firstOrNull {
                        it >= labels.size || labels[it] != labelOf(links[it])
                    }
                    val valid = links.size == labels.size && mismatch == null
                    valid
                }
                val order = if (direct != null) {
                    scoreOrder(profile.id, direct)
                } else {
                    cachedOrders(model, labels, profile.id, sourceTypes)
                } ?: run {
                    return null
                }
                if (order.indices.all { order[it] == it }) {
                    return null
                }
                // SelectArray.transformResult maps visual rows to these original indices.
                SelectPopup.SelectArray(
                    popup.text, order.map { popup.options[it] to it }, popup.callback
                )
            }
        }
    }

    private fun watch(fragment: Fragment) {
        if (fragment !is ResultFragmentPhone && fragment !is ResultFragmentTv) return
        if (observers.containsKey(fragment)) {
            return
        }
        val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        var replacement: SelectPopup? = null
        var pending: Job? = null
        var deferredPopup: SelectPopup.SelectText? = null
        val mutable = model.selectPopup as? MutableLiveData<SelectPopup?>
        val loading = model.loadedLinks as? MutableLiveData<LinkProgress?>
        val nativeJobField = ElevateHostAccess.resultLoadJob

        fun finish(popup: SelectPopup.SelectText, extra: List<SubtitleData> = emptyList(), deferred: Boolean = false) {
            val revised = runCatching { updatedPopup(fragment, model, popup, extra) }
                .onFailure { SubtitleDiagnostics.log("DL_POPUP_ERROR",
                    "popup=${System.identityHashCode(popup)} type=${it.javaClass.simpleName}") }.getOrNull()
            val ctx = fragment.context
            if (ctx != null && popup.getTitle(ctx) == ctx.getString(R.string.episode_action_download_subtitle)) {
                val array = revised as? SelectPopup.SelectArray
                val finalRows = array?.options ?: popup.options.mapIndexed { i, label -> label to i }
                SubtitleDiagnostics.log("DL_POPUP_FINAL",
                    "popup=${System.identityHashCode(popup)} applied=${array != null} count=${finalRows.size}")
                finalRows.forEachIndexed { i, (label, original) ->
                    SubtitleDiagnostics.log("DL_POPUP_FINAL_ROW",
                        "popup=${System.identityHashCode(popup)} position=$i originalIndex=$original title=[${SubtitleDiagnostics.dlText(label.asString(ctx))}]")
                }
            }
            if (revised != null && mutable != null) {
                replacement = revised
                mutable.value = revised
            } else if (deferred && mutable != null && mutable.value == null) {
                // The shared search deferred this original picker, but could not augment it.
                replacement = popup
                mutable.value = popup
            }
        }

        val observer = Observer<SelectPopup?> { popup ->
            if (popup === replacement || popup !is SelectPopup.SelectText) return@Observer
            pending?.cancel()
            deferredPopup = null
            val ctx = fragment.context
            if (ctx != null && mutable != null && (ElevateSubtitleCacheHook.anissiaEnabled(ctx) ||
                    OnlineSubtitleResolver.enabled(ctx)) &&
                popup.getTitle(ctx) == ctx.getString(R.string.episode_action_download_subtitle)) {
                val episode = capturedEpisode(popup.callback)
                    ?: (model.movie.value as? Resource.Success)?.value?.second
                    ?: (model.episodes.value as? Resource.Success)?.value?.singleOrNull()
                val captured = capturedResult(popup.callback)?.subs
                if (episode != null && captured != null && captured.size == popup.options.size) {
                    val key = episode.apiName to episode.id
                    val existing = ElevateSubtitleCacheHook.registeredAnissia(ctx, key)
                    val already = captured.any {
                        ElevateSubtitleCacheHook.isAnissia(it.url) && ElevateSubtitleCacheHook.localTrack(ctx, it.url) != null
                    }
                    val request = if (!already && existing.isEmpty() && !AnissiaDownloadLookup.recentlyCompleted(key))
                        requestFor(episode, model) else null
                    val response = loadedResponse(episode,model)
                    val onlineMedia = if (OnlineSubtitleResolver.enabled(ctx))
                        SubtitleMediaResolver.resolve(episode,null,response,response?.let(presentation),ctx) else null
                    val onlineLangs = OnlineSubtitleResolver.downloadLanguages(manual=true)
                    val packScope = onlineMedia?.packScope(response?.year)
                    val needOnline = onlineMedia!=null && (onlineMedia.movie || onlineMedia.episode!=null) &&
                        (onlineLangs.isNotEmpty() || packScope!=null)
                    if (((request != null && (request.movie || request.episode != null)) || needOnline) &&
                        loading!=null && nativeJobField!=null) {
                        // Cache saturation skips the provider wrapper. Run the same lookup
                        // under the host's existing loading job, so Skip/CANCEL keep their
                        // native semantics instead of leaving an invisible deferred popup.
                        deferredPopup = popup
                        mutable.value = null
                        val progress = LinkProgress(capturedResult(popup.callback)?.links?.size ?: 0,captured.size)
                        pending = fragment.lifecycleScope.launch(Dispatchers.Main, start=CoroutineStart.LAZY) {
                            // Let the host's previous loading-dialog dismissal finish first.
                            yield()
                            val self=coroutineContext[Job] ?: return@launch
                            val bound=runCatching { nativeJobField.set(model,self); true }.getOrDefault(false)
                            if(!bound) {
                                deferredPopup=null
                                finish(popup,deferred=true)
                                return@launch
                            }
                            suspend fun showProgress(): Unit = withContext(Dispatchers.Main.immediate) {
                                if(deferredPopup===popup && loading.value!==progress &&
                                    runCatching { nativeJobField.get(model)===self }.getOrDefault(false)) {
                                    loading.value=progress
                                    SubtitleDiagnostics.log("DL_POPUP_WAIT","popup=${System.identityHashCode(popup)} links=${progress.linksLoaded} rows=${captured.size}")
                                }
                            }
                            try {
                                val extra = try {
                                    kotlinx.coroutines.supervisorScope {
                                        val native = async(Dispatchers.IO) {
                                            if (needOnline && onlineMedia!=null)
                                                OnlineSubtitleResolver.loadForDownload(ctx,key,onlineMedia,response?.year,onlineLangs,onWait=::showProgress)
                                            else emptyList()
                                        }
                                        val anime = if (request != null) {
                                            showProgress()
                                            AnissiaDownloadLookup.load(ctx,key,request,
                                                AnissiaTrace().child("download-popup-${episode.id}"),updated={ requestFor(episode,model)
                                                    ?.takeIf { it.title!=request.title || it.preferredTitles!=request.preferredTitles } })
                                        } else emptyList()
                                        anime+native.await()
                                    }
                                } catch (e: CancellationException) {
                                    // Native Skip cancels children only; dismiss/back cancels
                                    // the parent. The persistent index retains completed rows.
                                    if (!isActive) throw e
                                    SubtitleDiagnostics.log("DL_POPUP_SKIP","popup=${System.identityHashCode(popup)}")
                                    emptyList()
                                } catch (e: Exception) {
                                    android.util.Log.w("ElevateAnissia", "Download subtitle search failed", e)
                                    emptyList()
                                }
                                if (deferredPopup === popup && fragment.isAdded &&
                                    fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                                    mutable.value == null && owns(model, episode)) {
                                    deferredPopup = null
                                    runCatching { if (nativeJobField.get(model) === self) nativeJobField.set(model,null) }
                                    if(loading.value===progress)loading.value=null
                                    finish(popup, extra, deferred = true)
                                }
                            } finally {
                                if (deferredPopup===popup) deferredPopup=null
                                runCatching { if (nativeJobField.get(model) === self) nativeJobField.set(model,null) }
                                if(loading.value===progress)loading.value=null
                            }
                        }
                        pending?.start()
                        return@Observer
                    }
                }
            }
            finish(popup)
        }
        observers[fragment] = Binding(model, observer) {
            deferredPopup = null
            pending?.cancel()
        }
        model.selectPopup.observeForever(observer)
    }

    private fun release(fragment: Fragment) {
        observers.remove(fragment)?.let { binding ->
            binding.cancel()
            binding.model.selectPopup.removeObserver(binding.popup)
        }
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(fm: FragmentManager, f: Fragment, saved: Bundle?) = watch(f)
        override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) = release(f)
    }

    private fun use(activity: FragmentActivity) {
        if (host === activity) return
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        observers.keys.toList().forEach(::release)
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { fragment ->
                if (fragment.isAdded) watch(fragment)
                if (fragment.isAdded) scan(fragment.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    fun start() {
        active = this
        app.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let(::use)
    }

    fun stop() {
        if (active === this) active = null
        app.unregisterActivityLifecycleCallbacks(this)
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        observers.keys.toList().forEach(::release)
        host = null
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) {
            use(activity)
        }
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) {
            host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
            observers.keys.toList().forEach(::release)
            host = null
        }
    }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
