
package com.hsp1020

import coil3.SingletonImageLoader
import coil3.request.SuccessResult
import coil3.util.CoilUtils
import com.lagradost.cloudstream3.ui.BaseAdapter as CloudBaseAdapter
import com.lagradost.cloudstream3.ui.AutofitRecyclerView
import com.lagradost.cloudstream3.ui.home.HomeChildItemAdapter
import java.util.IdentityHashMap
import okhttp3.OkHttpClient
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel

import androidx.appcompat.content.res.AppCompatResources
import android.util.TypedValue
import android.content.SharedPreferences
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.R
import org.json.JSONArray
import org.json.JSONObject
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.SubtitleHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.SyncWatchType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import kotlin.math.round
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.os.Build
import android.content.Context
import android.icu.util.ULocale
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import android.content.res.Resources
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import com.google.android.material.chip.Chip
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ImageSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import android.widget.ImageView
import android.graphics.Typeface
import androidx.core.content.res.ResourcesCompat
import android.widget.FrameLayout
import android.widget.Checkable
import androidx.media3.common.Player
import com.google.android.material.chip.ChipGroup
import androidx.core.content.ContextCompat
import androidx.appcompat.widget.AppCompatSpinner
import androidx.recyclerview.widget.RecyclerView
import androidx.navigation.NavOptions
import androidx.navigation.fragment.findNavController
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.ui.result.ActorAdaptor
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import kotlin.math.roundToInt
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.HeaderViewListAdapter
import android.widget.ListView
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.database.DataSetObserver
import android.view.MotionEvent
import java.util.WeakHashMap
import com.lagradost.cloudstream3.ui.player.FullScreenPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleCue
import com.lagradost.cloudstream3.ui.player.SubtitleOffsetItemAdapter
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.AppContextUtils.sortSubs
/** Reuse CloudStream's font family while preserving the view's original weight and size. */
internal fun TextView.applyStremioCNativeFont(
    bold: Boolean = typeface?.isBold == true,
    header: Boolean = false
) {
    val originalSize = textSize
    val original = typeface
    if (header) setTextAppearance(R.style.WatchHeaderText)
    val family = ResourcesCompat.getFont(context, R.font.google_sans)
    if (family != null) {
        typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(family, if (bold) 700 else original?.weight ?: 400, original?.isItalic == true)
        } else {
            val style = original?.style ?: Typeface.NORMAL
            Typeface.create(family, if (bold) style or Typeface.BOLD else style)
        }
    }
    if (header) setTextSize(TypedValue.COMPLEX_UNIT_PX, originalSize)
}

internal fun themedPressedForeground(view: View): Drawable? {
    val out = TypedValue()
    return if (view.context.theme.resolveAttribute(
            android.R.attr.selectableItemBackgroundBorderless, out, true
        ) && out.resourceId != 0)
        AppCompatResources.getDrawable(view.context, out.resourceId)?.mutate()
    else null
}

internal fun tvOutlinedForeground(view: View, pressed: Drawable? = themedPressedForeground(view)): Drawable? {
    if (!isLayout(TV)) return pressed
    val outline = AppCompatResources.getDrawable(view.context, R.drawable.outline_drawable)?.mutate()
    return when {
        pressed != null && outline != null ->
            android.graphics.drawable.LayerDrawable(arrayOf(pressed, outline))
        else -> outline ?: pressed
    }
}

internal fun applyEpisodeChipFeedback(chip: Chip) {
    chip.rippleColor = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
    chip.foreground = tvOutlinedForeground(chip)
    chip.stateListAnimator = null
    chip.tag = chip.context.getString(R.string.tv_no_focus_tag)
}

private val QUALITY_REGEX = Regex("(\\d{3,4}[pP])")
private val TT_REGEX = Regex("^tt\\d+$")

fun String.fixSourceUrl(): String = this.replace("/manifest.json", "").replace("stremio://", "https://")

fun getQuality(qualities: List<String?>): Int {
    val qualityStr = qualities.firstNotNullOfOrNull { it?.let { str -> QUALITY_REGEX.find(str)?.groupValues?.getOrNull(1) } }
    return getQualityFromName(qualityStr)
}

fun normalizeId(id: String?): String {
    val clean = id?.trim() ?: ""
    return when {
        TT_REGEX.matches(clean) -> clean
        clean.isNotEmpty() && clean.all { it.isDigit() } -> "tmdb:$clean"
        else -> clean
    }
}

internal fun prefsToJson(prefs: SharedPreferences, filterBlock: ((String) -> Boolean)? = null): JSONObject {
    val json = JSONObject()
    prefs.all.forEach { (key, value) ->
        if (value != null && (filterBlock == null || filterBlock(key))) {
            if (value is Set<*>) {
                val arr = JSONArray()
                value.forEach { item -> if (item != null) arr.put(item) }
                json.put(key, arr)
            } else {
                json.put(key, value)
            }
        }
    }
    return json
}

internal fun jsonToPrefs(json: JSONObject, editor: SharedPreferences.Editor) {
    val keys = json.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        when (val value = json.get(key)) {
            is Boolean -> editor.putBoolean(key, value)
            is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Double -> editor.putFloat(key, value.toFloat())
            is JSONArray -> {
                val set = mutableSetOf<String>()
                for (i in 0 until value.length()) {
                    val item = value.optString(i)
                    if (item != null) set.add(item)
                }
                editor.putStringSet(key, set)
            }
        }
    }
}

internal class RatingPlotImageHook(
    context: Context,
    private val resources: Resources,
    private val openCatalog: (CatalogShortcutTarget, CatalogHomeSnapshot?) -> Unit
) : Application.ActivityLifecycleCallbacks {
    private val app = context.applicationContext as Application
    private val prefs = app.getSharedPreferences("StremioC", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var host: FragmentActivity? = null
    private val watchers = mutableMapOf<Fragment, Watcher>()
    private val collectionHome = StremioCollectionHome(prefs, openCatalog)
    private val ratioScreens = mutableMapOf<Fragment, StremioThumbnailRatios>()
    private val ratioPopups = mutableMapOf<RecyclerView, StremioThumbnailRatios>()
    private var ratioFocusTree: ViewTreeObserver? = null
    private val ratioFocus = ViewTreeObserver.OnWindowFocusChangeListener {
        main.post { discoverRatioPopups() }
    }
    private fun discoverRatioPopups() {
        if (host == null) return
        val windows = if (Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews()
        else runCatching {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val manager = type.getMethod("getInstance").invoke(null)
            @Suppress("UNCHECKED_CAST")
            type.getDeclaredField("mViews").apply { isAccessible = true }.get(manager) as List<View>
        }.getOrDefault(emptyList())
        val active = windows.mapNotNull { it.findViewById<RecyclerView>(R.id.home_expanded_recycler) }
            .filter { it.isAttachedToWindow }.toSet()
        ratioPopups.keys.toList().filter { it !in active }.forEach { ratioPopups.remove(it)?.close() }
        active.forEach { list ->
            if (list !in ratioPopups) ratioPopups[list] =
                StremioThumbnailRatios(list.resources.displayMetrics.density).also { it.watch(list) }
        }
    }
    private fun clearRatioScreens() {
        ratioFocusTree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(ratioFocus)
        ratioFocusTree = null
        ratioScreens.values.forEach { it.close() }
        ratioScreens.clear()
        ratioPopups.values.forEach { it.close() }
        ratioPopups.clear()
    }
    private val homeEntries = CatalogHomeEntryHook(openCatalog, ::bindHomePreview,
        collectionHome::onNativeRowAttached, collectionHome::onNativeRowDetached) { master ->
        val selected = host?.let { ViewModelProvider(it)[HomeViewModel::class.java].apiName.value }
        collectionHome.sync(host, master, selected?.let { APIHolder.getApiFromNameNull(it) as? StremioC })
    }
    private var homeRoot: View? = null
    private var removeHomeProviderObserver: (() -> Unit)? = null

    private fun syncHomeHooks() {
        val activity = host
        val selected = activity?.let { ViewModelProvider(it)[HomeViewModel::class.java].apiName.value }
        if (selected != null && APIHolder.allProviders.any {
                it is StremioC && it.hasMainPage && it.name == selected
            }) {
            homeRoot?.let { root ->
                homeEntries.attach(root)
                collectionHome.sync(activity, root.findViewById(R.id.home_master_recycler),
                    APIHolder.getApiFromNameNull(selected) as? StremioC)
            }
        } else {
            homeEntries.detach()
        }
    }

    private fun scopeHomeSearch(fragment: QuickSearchFragment) {
        val args = fragment.arguments ?: return
        val requested = args.getStringArray(QuickSearchFragment.PROVIDER_KEY) ?: return
        if (requested.size != 1) return

        val home = APIHolder.allProviders.filterIsInstance<StremioC>()
            .firstOrNull { it.hasMainPage && it.name == requested[0] && it.addonId != null }
            ?: return
        val currentHome = host?.let { ViewModelProvider(it)[HomeViewModel::class.java].apiName.value }
        if (currentHome != home.name) return

        val catalogs = APIHolder.allProviders.filterIsInstance<StremioC>()
            .filter { !it.hasMainPage && it.addonId == home.addonId &&
                it.sourcePlugin == home.sourcePlugin }
            .map { it.name }.distinct()
        if (catalogs.isNotEmpty()) {
            args.putStringArray(QuickSearchFragment.PROVIDER_KEY, catalogs.toTypedArray())
        }
    }
    private var homePreviewText: TextView? = null
    private data class HeroTextStyle(
        val color: ColorStateList, val radius: Float, val dx: Float, val dy: Float, val shadow: Int
    )
    private val tvHeroStyles = mutableMapOf<TextView, HeroTextStyle>()
    private fun styleTvHero(preview: TextView?) {
        if (preview == null) {
            tvHeroStyles.forEach { (text, original) ->
                text.setTextColor(original.color)
                text.setShadowLayer(original.radius, original.dx, original.dy, original.shadow)
            }
            tvHeroStyles.clear()
            return
        }
        val panel = preview.parent as? ViewGroup ?: return
        tvHeroStyles.keys.removeAll { it.parent == null }
        fun apply(text: TextView?, color: Int) {
            if (text == null) return
            if (text.currentTextColor == color && text.shadowRadius == 4f &&
                text.shadowDx == 0f && text.shadowDy == 2f &&
                text.shadowColor == 0xB0000000.toInt()) return
            tvHeroStyles.putIfAbsent(text, HeroTextStyle(
                text.textColors, text.shadowRadius, text.shadowDx, text.shadowDy, text.shadowColor
            ))
            if (text.currentTextColor != color) text.setTextColor(color)
            text.setShadowLayer(4f, 0f, 2f, 0xB0000000.toInt())
        }
        val context = preview.context
        val white = ContextCompat.getColor(context, R.color.white)
        val normal = ContextCompat.getColor(context, R.color.textColor)
        val muted = ContextCompat.getColor(context, R.color.gray_200)
        apply(panel.findViewById(R.id.home_preview_text), normal)
        apply(panel.findViewById(R.id.home_preview_score), white)
        apply(panel.findViewById(R.id.home_preview_year), muted)
        apply(panel.findViewById(R.id.home_preview_duration), muted)
        apply(panel.findViewById(R.id.home_preview_description), normal)
        apply(panel.findViewById(R.id.home_preview_cast), ContextCompat.getColor(context, R.color.gray_400))
        panel.findViewById<ViewGroup>(R.id.home_preview_tags)?.let { tags ->
            for (i in 0 until tags.childCount) apply(tags.getChildAt(i) as? TextView, normal)
        }
    }
    private fun bindHomePreview(view: TextView?) {
        val next = view.takeIf { isLayout(TV or EMULATOR) }
        if (homePreviewText !== next) styleTvHero(null)
        styleTvHero(next)
        homePreviewText = next
    }

    private val fragmentCallback = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentPreCreated(fm: FragmentManager, f: Fragment, savedInstanceState: Bundle?) {
            if (f is QuickSearchFragment) {
                f.arguments?.getString(QuickSearchFragment.AUTOSEARCH_KEY)?.let { query ->
                    android.util.Log.i("StremioQuickSearchTrace", "phase=QUICK_SEARCH_RECEIVED query=$query")
                }
                scopeHomeSearch(f)
            }
        }

        override fun onFragmentViewCreated(
            fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?
        ) {
            runCatching {
                if (f.javaClass.name == "com.lagradost.cloudstream3.ui.home.HomeFragment") {
                    homeRoot = v
                    syncHomeHooks()
                }
                attach(f, v)
            }
        }

        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (f.javaClass.name == "com.lagradost.cloudstream3.ui.home.HomeFragment")
                syncHomeHooks()
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (f.javaClass.name == "com.lagradost.cloudstream3.ui.home.HomeFragment") {
                homeRoot = null
                homeEntries.detach()
            }
            ratioScreens.remove(f)?.close()
            watchers.remove(f)?.detach()
        }
    }

    fun start() {
        app.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? MainActivity)?.let(::use)
    }

    fun stop() {
        removeHomeProviderObserver?.invoke()
        removeHomeProviderObserver = null
        homeRoot = null
        homeEntries.detach()
        collectionHome.close()
        clearRatioScreens()
        app.unregisterActivityLifecycleCallbacks(this)
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallback)
        watchers.values.toList().forEach { it.detach() }
        watchers.clear()
        host = null
    }

    private fun use(activity: FragmentActivity) {
        if (host === activity) return
        removeHomeProviderObserver?.invoke()
        removeHomeProviderObserver = null
        homeRoot = null
        homeEntries.detach()
        collectionHome.close()
        clearRatioScreens()
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallback)
        watchers.values.toList().forEach { it.detach() }
        watchers.clear()
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallback, true)
        ratioFocusTree = activity.window.decorView.viewTreeObserver.also {
            if (it.isAlive) it.addOnWindowFocusChangeListener(ratioFocus)
        }
        main.post { discoverRatioPopups() }
        val homeModel = ViewModelProvider(activity)[HomeViewModel::class.java]
        val homeObserver = Observer<String?> { syncHomeHooks() }
        homeModel.apiName.observe(activity, homeObserver)
        val pageObserver = Observer<Resource<Map<String, HomeViewModel.ExpandableHomepageList>>> { page ->
            if (page is Resource.Loading) collectionHome.refresh()
            else if (page is Resource.Success) syncHomeHooks()
        }
        homeModel.page.observe(activity, pageObserver)
        removeHomeProviderObserver = {
            homeModel.apiName.removeObserver(homeObserver)
            homeModel.page.removeObserver(pageObserver)
        }
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { f ->
                f.view?.let {
                    if (f.javaClass.name == "com.lagradost.cloudstream3.ui.home.HomeFragment") {
                        homeRoot = it
                        syncHomeHooks()
                    }
                    attach(f, it)
                    }
                if (f.isAdded) scan(f.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun attach(f: Fragment, root: View) {
        if (f.javaClass.name in setOf(
                "com.lagradost.cloudstream3.ui.home.HomeFragment",
                "com.lagradost.cloudstream3.ui.search.SearchFragment",
                "com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment"
            ) && f !in ratioScreens) {
            ratioScreens[f] = StremioThumbnailRatios(root.resources.displayMetrics.density).also { it.attach(root) }
        }
        if (watchers.containsKey(f)) return
        if (f.javaClass.name !in setOf(
                "com.lagradost.cloudstream3.ui.result.ResultTrailerPlayer",
                "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone",
                "com.lagradost.cloudstream3.ui.result.ResultFragmentTv"
            )) return
        val apiName = f.arguments?.getString("apiName")
        val isNative = apiName == "StremioC" || APIHolder.allProviders.any {
            it is StremioC && it.name.equals(apiName, ignoreCase = true)
        }
        if (!isNative && root.findViewById<ChipGroup>(R.id.result_tag) == null) return
        val resId = root.resources.getIdentifier("result_description", "id", root.context.packageName)
        val view = resId.takeIf { it != 0 }?.let { root.findViewById<TextView>(it) }
        if (isNative && view == null) return
        watchers[f] = Watcher(view ?: TextView(root.context), root,
            f.arguments?.getString("url"), f, isNative).also {
            it.start()
        }
    }

    private inner class Watcher(
        private val view: TextView, private val root: View,
        private val detailUrl: String?, private val fragment: Fragment,
        private val isNative: Boolean
    ) : TextWatcher {
        private val genreGroup = root.findViewById<ChipGroup>(R.id.result_tag)
        private val boundGenreChips = mutableMapOf<View, CatalogShortcutTarget>()
        private var currentPageUrl: String? = detailUrl

        private fun refreshGenres(page: ResultData) {
            currentPageUrl = page.url
            bindGenreClicks()
        }

        private fun bindGenreClicks() {
            val group = genreGroup ?: return
            val targets = currentPageUrl?.let { StremioC.genreCatalogsByUrl[it] }.orEmpty()
            val children = (0 until group.childCount).map(group::getChildAt)
            boundGenreChips.keys.retainAll(children)
            children.forEach { chip ->
                val name = (chip as? TextView)?.text?.toString()
                val target = targets[name]
                if (boundGenreChips[chip] == target) return@forEach
                if (target == null) {
                    if (boundGenreChips.remove(chip) != null) {
                        chip.setOnClickListener(null)
                        chip.setOnTouchListener(null)
                        chip.isClickable = false
                        chip.isFocusable = false
                    }
                } else {
                    (chip as? Chip)?.let(::applyEpisodeChipFeedback)
                    chip.setOnClickListener { openCatalog(target, null) }
                    chip.isFocusable = true
                    boundGenreChips[chip] = target
                }
            }
        }

        private val detailLayout = ViewTreeObserver.OnGlobalLayoutListener {
            if (fragment.isAdded) bindGenreClicks()
        }
        fun start() {
            val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
            fun applyRecommendation(update: StremioC.Companion.RecommendationUpdate) {
                val page = (model.page.value as? Resource.Success<ResultData>)?.value
                if (page?.url != update.url) {
                    return
                }
                @Suppress("UNCHECKED_CAST")
                val target = model.recommendations as? androidx.lifecycle.MutableLiveData<List<SearchResponse>>
                if (target == null) {
                    return
                }
                target.value = update.cards
            }
            model.page.observe(fragment.viewLifecycleOwner) { value ->
                val page = (value as? Resource.Success<ResultData>)?.value ?: return@observe
                if (isNative) StremioC.latestRecommendationFor(page.url)?.let(::applyRecommendation)
                if (isNative) {
                    val type = page.url.substringAfter("/meta/", "").substringBefore('/')
                    if (type.isNotBlank() && type != "movie" && type != "series") root.post {
                        if (fragment.isAdded && fragment.view === root) {
                            val shown = root.findViewById<TextView>(R.id.result_title)?.text?.toString()
                            android.util.Log.i("StremioQuickSearchTrace",
                                "phase=DETAIL_RENDER type=$type key=${page.url.hashCode()}" +
                                    " argumentName=${fragment.arguments?.getString("name")}" +
                                    " pageTitle=${page.title} displayedTitle=$shown")
                        }
                    }
                }
                refreshGenres(page)
            }
            if (isNative) {
                StremioC.recommendationUpdates.observe(fragment.viewLifecycleOwner) { update ->
                    update?.let(::applyRecommendation)
                }
                view.addTextChangedListener(this)
            }
            if (genreGroup != null)
                root.viewTreeObserver.addOnGlobalLayoutListener(detailLayout)
            detailLayout.onGlobalLayout()
        }
        fun detach() {
            if (isNative) view.removeTextChangedListener(this)
            if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnGlobalLayoutListener(detailLayout)
            boundGenreChips.keys.forEach { chip ->
                chip.setOnClickListener(null)
                chip.setOnTouchListener(null)
                chip.isClickable = false
                chip.isFocusable = false
            }
            boundGenreChips.clear()
        }
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = Unit

    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) runCatching { use(activity) }
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) {
        removeHomeProviderObserver?.invoke()
        removeHomeProviderObserver = null
        homeRoot = null
        homeEntries.detach()
        collectionHome.close()
        clearRatioScreens()
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragmentCallback)
        watchers.values.toList().forEach { it.detach() }
        watchers.clear(); host = null
    } }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/** Apply the existing image concurrency policy without replacing the native Coil loader. */
internal object NativeCoilDispatcher {
    @Synchronized
    fun configure(context: Context) {
        try {
            val loader = SingletonImageLoader.get(context.applicationContext)
            val clients = ArrayList<OkHttpClient>()
            for ((factory, _) in loader.components.fetcherFactories) {
                if (!factory.javaClass.name.contains("NetworkFetcher")) continue
                try {
                    val lazyField = factory.javaClass.getDeclaredField("networkClientLazy")
                        .apply { isAccessible = true }
                    val networkClient = (lazyField.get(factory) as Lazy<*>).value ?: continue
                    val clientField = networkClient.javaClass.getDeclaredField("callFactory")
                        .apply { isAccessible = true }
                    val client = clientField.get(networkClient) as? OkHttpClient ?: continue
                    if (clients.any { it === client }) continue
                    clients.add(client)
                    client.dispatcher.maxRequests = 64
                    client.dispatcher.maxRequestsPerHost = 32
                } catch (_: Throwable) {
                    // Fail open when a different Coil fetcher implementation is installed.
                }
            }
        } catch (_: Throwable) {
            // Never block plugin startup if the native image loader is unavailable.
        }
    }
}


/** StremioC-only metadata assembly; the presentation layer reads standard LoadResponse metadata. */
internal data class TrailerChoice(
    val youtubeId: String,
    val title: String,
    val type: String,
    val language: String? = null
)
internal data class StremioTrailerCandidate(
    val key: String?,
    val title: String?,
    val type: String?,
    val language: String?,
    val region: String?,
    val publishedAt: String?
)
internal fun parseTrailerYoutubeId(raw: String?): String? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    fun valid(id: String) = id.length == 11 && id.all {
        (it.isLetterOrDigit() && it.code < 128) || it == '_' || it == '-'
    }
    if (valid(value)) return value
    return runCatching {
        val uri = android.net.Uri.parse(value)
        val host = uri.host?.lowercase() ?: return@runCatching null
        val segments = uri.pathSegments
        val candidate = when {
            host == "youtu.be" || host.endsWith(".youtu.be") -> segments.firstOrNull()
            host == "youtube.com" || host.endsWith(".youtube.com") ||
                host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com") ->
                uri.getQueryParameter("v") ?: segments.takeIf {
                    it.firstOrNull() in listOf("embed", "shorts", "live", "v")
                }?.getOrNull(1)
            else -> null
        }
        candidate?.takeIf(::valid)
    }.getOrNull()
}
internal object StremioTmdb {
    val apiKey: String by lazy {
        runCatching {
            Class.forName(
                "com.lagradost.cloudstream3.ui.search.SearchSuggestionApi",
                false, CloudStreamApp::class.java.classLoader
            ).getDeclaredField("TMDB_API_KEY").apply { isAccessible = true }
                .get(null) as? String
        }.getOrNull().orEmpty()
    }
    private val isoLanguages = Locale.getISOLanguages().toSet()
    fun language(): String {
        val context = CloudStreamApp.context ?: return "en-US"
        val saved = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(context.getString(R.string.locale_key), null)
        val locale = Locale.forLanguageTag(
            (saved?.takeIf { it.isNotBlank() } ?: getCurrentLocale(context)).replace('_', '-')
        )
        val language = locale.language.takeIf { it in isoLanguages } ?: return "en-US"
        val region = locale.country.ifBlank {
            // CloudStream distinguishes pt (Portugal) from pt-BR (Brazil).
            if (language == "pt") "PT"
            else ULocale.addLikelySubtags(ULocale.forLocale(locale)).country
        }
        return if (region.length == 2) "${language}-${region}" else language
    }
}

internal fun tmdbTrailerLanguages(): List<String> {
    val configured = StremioTmdb.language()
    return listOf(configured, configured.substringBefore('-'), "en")
        .distinctBy { it.lowercase() }
}
internal fun collectStremioTrailers(
    tmdb: List<StremioTrailerCandidate>,
    fallback: List<TrailerChoice> = emptyList()
): List<TrailerChoice> {
    val languages = tmdbTrailerLanguages()
    val ranked = tmdb.mapNotNull { item ->
        if (item.type != "Trailer" && item.type != "Teaser") return@mapNotNull null
        val id = parseTrailerYoutubeId(item.key) ?: return@mapNotNull null
        val rank = languages.indexOfFirst { locale ->
            item.language.equals(locale.substringBefore('-'), true) &&
                (!locale.contains('-') || item.region.equals(locale.substringAfter('-'), true))
        }
        if (rank < 0) null else Triple(rank, item, id)
    }
    val best = ranked.minOfOrNull { it.first }
    val selected = ranked.asSequence().filter { it.first == best }
        .sortedWith(compareBy({ if (it.second.type == "Trailer") 0 else 1 },
            { it.second.publishedAt ?: "9999-12-31" }))
        .map { (_, item, id) ->
            TrailerChoice(id, item.title?.takeIf { it.isNotBlank() } ?: (item.type ?: "Trailer"),
                item.type ?: "Trailer", item.language)
        }.toList()
    return selected.ifEmpty { fallback }.distinctBy { it.youtubeId }.take(30)
}
internal fun serializeStremioTrailers(items: List<TrailerChoice>): String =
    JSONArray().apply {
        items.forEach { item ->
            put(JSONObject().apply {
                put("url", "https://www.youtube.com/watch?v=${item.youtubeId}")
                put("title", item.title)
                put("type", item.type)
                item.language?.let { put("language", it) }
            })
        }
    }.toString()

/** TMDB's language selection is StremioC-specific; Elevate only consumes the result flag. */
internal fun stremioLogoNeedsTitle(
    logo: String?, tmdbLogo: String?, tmdbFallback: Boolean
): Boolean = !logo.isNullOrBlank() && (tmdbLogo.isNullOrBlank() || tmdbFallback)

/** The same two native poster shapes for media and collection folders. */
internal fun stremioPosterLandscape(width: Int, height: Int): Boolean? =
    if (width > 8 && height > 8) width.toFloat() / height > 1.15f else null

internal fun stremioGridPosterHeight(width: Int, landscape: Boolean): Int =
    (width / (if (landscape) 1.8f else 0.68f)).roundToInt().coerceAtLeast(1)

internal fun stremioPosterSize(landscape: Boolean, density: Float, gridWidth: Int? = null): Pair<Int, Int> {
    fun dp(value: Int) = (value * density + 0.5f).toInt()
    val width = gridWidth?.minus(dp(4))?.takeIf { it > 0 }
    if (width != null) return width to stremioGridPosterHeight(width, landscape)
    val min = HomeChildItemAdapter.minPosterSize.takeIf { it > 0 } ?: dp(114)
    val max = HomeChildItemAdapter.maxPosterSize.takeIf { it > 0 } ?: dp(180)
    return if (landscape) max to min else min to max
}

/** Change layout parameters only when necessary. Binding/detaching during a layout
 * already has a measure pass; force measurement locally instead of requesting another pass. */
internal fun resizeStremioCard(view: View, width: Int = view.layoutParams.width,
                               height: Int = view.layoutParams.height, duringLayout: Boolean = false) {
    val params = view.layoutParams
    if (params.width == width && params.height == height) return
    params.width = width
    params.height = height
    if (duringLayout) {
        view.forceLayout()
        var parent = view.parent as? View
        while (parent != null && parent !is RecyclerView) {
            parent.forceLayout()
            parent = parent.parent as? View
        }
    } else view.layoutParams = params
}

/** Only StremioC results; uses the already completed Coil request. */
internal class StremioThumbnailRatios(private val density: Float) {
    private val watchers = IdentityHashMap<RecyclerView, Watcher>()

    fun attach(root: View) {
        listOf(R.id.home_master_recycler, R.id.search_master_recycler,
            R.id.quick_search_master_recycler).forEach { id ->
            root.findViewById<RecyclerView>(id)?.let { watch(it, true) }
        }
        listOf(R.id.search_autofit_results, R.id.quick_search_autofit_results,
            R.id.home_expanded_recycler).forEach { id ->
            root.findViewById<RecyclerView>(id)?.let { watch(it) }
        }
    }

    fun watch(list: RecyclerView, parent: Boolean = false,
              onPosterShape: ((SearchResponse, Boolean) -> Unit)? = null) {
        if (!watchers.containsKey(list)) {
            Watcher(list, parent, onPosterShape).also { watchers[list] = it; it.open() }
        }
    }

    fun close() {
        val closing = watchers.values.toList().asReversed()
        watchers.clear()
        closing.forEach { it.close() }
    }

    private data class CardState(
        val card: View, val image: ImageView, val title: TextView,
        val originalWidth: Int, val originalHeight: Int,
        val originalImageHeight: Int, val originalTitleWidth: Int,
        var identity: String = "", var posterUrl: String = "", var applied: Boolean = false
    )
    private inner class Watcher(private val list: RecyclerView, private val parent: Boolean,
                                private val onPosterShape: ((SearchResponse, Boolean) -> Unit)?) {
        private val states = IdentityHashMap<View, CardState>()
        private val pending = IdentityHashMap<View, CardState>()
        private var preDrawTree: ViewTreeObserver? = null
        private val imageReady = ViewTreeObserver.OnPreDrawListener {
            val ready = ArrayList<View>()
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                val (view, state) = iterator.next()
                if (states[view] !== state || view.parent !== list) {
                    iterator.remove()
                    continue
                }
                val result = CoilUtils.result(state.image)
                if (result != null && result.request.data.toString() == state.posterUrl) {
                    iterator.remove()
                    ready.add(view)
                }
            }
            if (pending.isEmpty()) clearPreDraw()
            ready.forEach(::apply)
            true
        }
        private fun clearPreDraw() {
            preDrawTree?.takeIf { it.isAlive }?.removeOnPreDrawListener(imageReady)
            preDrawTree = null
        }
        private var observed: RecyclerView.Adapter<*>? = null
        private var posted = false
        private var closed = false
        private val changes = object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() = schedule()
            override fun onItemRangeChanged(start: Int, count: Int) = schedule()
            override fun onItemRangeInserted(start: Int, count: Int) = schedule()
            override fun onItemRangeRemoved(start: Int, count: Int) = schedule()
            override fun onItemRangeMoved(from: Int, to: Int, count: Int) = schedule()
        }
        private val children = object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                if (list.isComputingLayout) schedule() else apply(view)
            }
            override fun onChildViewDetachedFromWindow(view: View) {
                if (parent) {
                    view.findViewById<RecyclerView>(R.id.home_child_recyclerview)?.let {
                        watchers.remove(it)?.close()
                    }
                } else restore(view)
            }
        }
        fun open() {
            list.addOnChildAttachStateChangeListener(children)
            sync()
            scan()
            schedule()
        }
        fun close() {
            if (closed) return
            closed = true
            posted = false
            list.removeOnChildAttachStateChangeListener(children)
            observed?.unregisterAdapterDataObserver(changes)
            observed = null
            pending.clear()
            clearPreDraw()
            states.keys.toList().forEach(::restore)
            if (parent) {
                for (i in 0 until list.childCount) {
                    list.getChildAt(i).findViewById<RecyclerView>(R.id.home_child_recyclerview)
                        ?.let { watchers.remove(it)?.close() }
                }
            }
        }
        private fun sync() {
            if (closed || observed === list.adapter) return
            observed?.unregisterAdapterDataObserver(changes)
            observed = list.adapter
            observed?.registerAdapterDataObserver(changes)
        }
        private fun schedule() {
            if (posted) return
            posted = true
            list.post {
                if (!posted || watchers[list] !== this) return@post
                posted = false
                scan()
            }
        }
        private fun scan() {
            sync()
            for (i in 0 until list.childCount) apply(list.getChildAt(i))
        }
        private fun apply(view: View) {
            if (closed) return
            if (list.isComputingLayout) { schedule(); return }
            if (parent) {
                view.findViewById<RecyclerView>(R.id.home_child_recyclerview)
                    ?.let { watch(it, false) }
                return
            }
            val adapter = list.adapter as? CloudBaseAdapter<*, *> ?: return
            val position = list.getChildAdapterPosition(view)
            val item = if (position == RecyclerView.NO_POSITION) null
                else adapter.getItemOrNull(position) as? SearchResponse
            if (item == null || item.posterUrl.isNullOrBlank() ||
                (item.apiName != "StremioC" && APIHolder.getApiFromNameNull(item.apiName) !is StremioC)) {
                restore(view); return
            }
            val state = states[view] ?: run {
                val card = view.findViewById<View>(R.id.background_card) ?: return
                val image = view.findViewById<ImageView>(R.id.imageView) ?: return
                val title = view.findViewById<TextView>(R.id.imageText) ?: return
                CardState(card, image, title, card.layoutParams.width,
                    card.layoutParams.height, image.layoutParams.height,
                    title.layoutParams.width).also { states[view] = it }
            }
            val posterUrl = item.posterUrl ?: return restore(view)
            val identity = item.apiName + "|" + item.url + "|" + posterUrl
            if (state.identity != identity) {
                disarm(view)
                restoreSize(state)
                state.identity = identity
                state.posterUrl = posterUrl
            }
            val result = CoilUtils.result(state.image)
            if (result == null || result.request.data.toString() != posterUrl) {
                restoreSize(state)
                pending[view] = state
                if (preDrawTree == null) {
                    list.viewTreeObserver.takeIf { it.isAlive }?.let {
                        preDrawTree = it
                        it.addOnPreDrawListener(imageReady)
                    }
                }
                return
            }
            disarm(view)
            val loaded = result as? SuccessResult ?: run { restoreSize(state); return }
            val w = loaded.image.width
            val h = loaded.image.height
            val landscape = stremioPosterLandscape(w, h) ?: return
            onPosterShape?.invoke(item, landscape)
            val gridWidth = (list as? AutofitRecyclerView)?.itemWidth
            if (gridWidth != null && gridWidth <= dp(4)) return
            val (width, height) = stremioPosterSize(landscape, density, gridWidth)
            if (state.applied && state.card.layoutParams.width == width &&
                (if (list is AutofitRecyclerView) state.image.layoutParams.height
                 else state.card.layoutParams.height) == height) return
            if (list is AutofitRecyclerView) {
                resizeStremioCard(state.card, width = width)
                resizeStremioCard(state.image, height = height)
            } else {
                resizeStremioCard(state.card, width, height)
                if (state.title.parent !== state.card)
                    resizeStremioCard(state.title, width = width)
            }
            state.applied = true
        }
        private fun disarm(view: View) {
            pending.remove(view)
            if (pending.isEmpty()) clearPreDraw()
        }
        private fun restoreSize(state: CardState) {
            if (!state.applied) return
            val computing = list.isComputingLayout
            resizeStremioCard(state.card, state.originalWidth, state.originalHeight, computing)
            resizeStremioCard(state.image, height = state.originalImageHeight, duringLayout = computing)
            resizeStremioCard(state.title, width = state.originalTitleWidth, duringLayout = computing)
            state.applied = false
        }
        private fun restore(view: View) {
            disarm(view)
            states.remove(view)?.let(::restoreSize)
        }
    }
    private fun dp(value: Int): Int =
        (value * density + 0.5f).toInt()
}
