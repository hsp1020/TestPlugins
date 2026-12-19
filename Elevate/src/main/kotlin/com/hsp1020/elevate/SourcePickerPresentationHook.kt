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
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.LOADTYPE_CHROMECAST
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.AppContextUtils.isUsingMobileData
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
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
internal class SourcePickerPresentationHook(private val app: Application) :
    Application.ActivityLifecycleCallbacks {
    private var host: FragmentActivity? = null
    private data class Binding(
        val model: ResultViewModel2,
        val popup: Observer<SelectPopup?>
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
        fragment: Fragment, model: ResultViewModel2, popup: SelectPopup.SelectText
    ): SelectPopup? {
        val ctx = fragment.context ?: return null
        val title = popup.getTitle(ctx)
        val panel = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.PLAYER_PANEL)
        val localize = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.SUBTITLE_LANGUAGE_NAMES)
        return when (title) {
            ctx.getString(R.string.episode_action_download_subtitle) -> {
                val external = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.EXTERNAL_DOWNLOADS) &&
                    ExternalDownloads.selected(ctx) != null
                if (!external && !panel && !localize) return null
                val captured = capturedResult(popup.callback)?.subs
                val subs = captured?.takeIf { rows -> rows.size == popup.options.size &&
                    rows.indices.all { rows[it].name == popup.options[it].asString(ctx) } }
                val episode = capturedEpisode(popup.callback)
                    ?: (model.movie.value as? Resource.Success)?.value?.second
                    ?: (model.episodes.value as? Resource.Success)?.value?.singleOrNull()
                val diag = SubtitleDiagnostics
                val popupId = System.identityHashCode(popup)
                diag.log("DL_POPUP_INPUT", "popup=$popupId episode=${episode?.let { it.apiName to it.id }} external=$external localize=$localize options=${popup.options.size} captured=${captured?.size} callback=${popup.callback.javaClass.name}")
                popup.options.forEachIndexed { i, option ->
                    diag.log("DL_POPUP_RAW", "popup=$popupId index=$i title=[${diag.dlText(option.asString(ctx))}] ${diag.dlRow(subs?.getOrNull(i))}")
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
                    val fileChoices = if (external || panel)
                        SubtitleLanguageNormalizer.subtitleChoices(ctx, subs, includeUnclassified = true)
                    else emptyList()
                    val options = if (panel) fileChoices.map { txt(it.title) to it.originalIndex }
                    else subs.mapIndexed { index, sub ->
                        val label = if (localize) SubtitleLanguageNormalizer.localized(sub).name else null
                        (label?.let { txt(it) } ?: popup.options[index]) to index
                    }
                    diag.log("DL_POPUP_ROUTE", "popup=$popupId route=COMMON_CHOICES external=$external episodeKnown=${episode != null} count=${options.size}")
                    SelectPopup.SelectArray(
                        popup.text, options
                    ) { originalIndex ->
                        diag.log("DL_POPUP_SELECT", "popup=$popupId originalIndex=$originalIndex ${diag.dlRow(originalIndex?.let { subs.getOrNull(it) })}")
                        if (!external || episode == null || originalIndex == null) {
                            popup.callback(originalIndex)
                        } else {
                            val subtitle = subs.getOrNull(originalIndex)
                            val label = fileChoices.firstOrNull { it.originalIndex == originalIndex }?.title
                            val target = if (ElevateFeaturePrefs.enabled(ctx, ElevateFeature.EXTERNAL_DOWNLOADS))
                                ExternalDownloads.selected(ctx) else null
                            if (subtitle == null || label == null || target == null) {
                                popup.callback(originalIndex)
                            } else {
                                val title = (model.page.value as? Resource.Success)?.value?.title
                                    ?: episode.headerName
                                if (!ExternalDownloads.handoffManualSubtitle(
                                        ctx, target, episode, title, subtitle, label
                                    )) ExternalDownloads.toast(ctx, "Cannot open external downloader")
                                popup.callback(null)
                            }
                        }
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
        val observer = Observer<SelectPopup?> { popup ->
            if (popup !is SelectPopup.SelectText || popup === replacement) return@Observer
            val ctx = fragment.context
            val subtitle = ctx != null && popup.getTitle(ctx) == ctx.getString(R.string.episode_action_download_subtitle)
            val revised = runCatching { updatedPopup(fragment, model, popup) }
                .onFailure { if (subtitle) SubtitleDiagnostics.log("DL_POPUP_ERROR",
                    "popup=${System.identityHashCode(popup)} type=${it.javaClass.simpleName}") }.getOrNull()
            val mutable = model.selectPopup as? MutableLiveData<SelectPopup?>
            if (subtitle && ctx != null) {
                val diag = SubtitleDiagnostics
                val popupId = System.identityHashCode(popup)
                val array = revised as? SelectPopup.SelectArray
                val applied = array != null && mutable != null
                val finalRows = if (applied && array != null) array.options else popup.options.mapIndexed { i, label -> label to i }
                diag.log("DL_POPUP_FINAL", "popup=$popupId applied=$applied count=${finalRows.size}")
                finalRows.forEachIndexed { i, (label, original) ->
                    diag.log("DL_POPUP_FINAL_ROW", "popup=$popupId position=$i originalIndex=$original title=[${diag.dlText(label.asString(ctx))}]")
                }
            }
            if (revised == null || mutable == null) return@Observer
            replacement = revised
            mutable.value = revised
        }
        observers[fragment] = Binding(model, observer)
        model.selectPopup.observeForever(observer)
    }

    private fun release(fragment: Fragment) {
        observers.remove(fragment)?.let { binding ->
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
        app.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? FragmentActivity)?.let(::use)
    }

    fun stop() {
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
