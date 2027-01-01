package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.database.DataSetObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.home.ParentItemAdapter
import com.lagradost.cloudstream3.ui.search.ExpandableSearchList
import com.lagradost.cloudstream3.ui.search.SearchViewModel
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.USER_PINNED_PROVIDERS
import com.lagradost.cloudstream3.utils.AppContextUtils.filterSearchResultByFilmQuality
import org.json.JSONArray

internal class SearchProviderOrderHook(private val app: Application) :
    Application.ActivityLifecycleCallbacks {
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences("ElevateSearchOrder", Context.MODE_PRIVATE)
    private val order = mutableListOf<String>()
    private var started = false
    private var activity: FragmentActivity? = null
    private var search: SearchScreen? = null
    private var pinnedPrefs: SharedPreferences? = null
    private val pinListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == USER_PINNED_PROVIDERS) handler.post { syncSearchPins() }
    }
    private val pluginListener: (Boolean) -> Unit = {
        handler.post {
            if (started) {
                syncSearchPins()
                search?.refresh()
            }
        }
    }

    private fun sameProviderEndpoint(left: String, right: String): Boolean {
        if (left.isBlank() || right.isBlank()) return false
        fun normalized(value: String): String {
            val parts = value.trim().split('?', limit = 2)
            val base = parts[0].trimEnd('/').removeSuffix("/manifest.json").trimEnd('/')
            return base + (parts.getOrNull(1)?.let { "?" + it } ?: "")
        }
        return normalized(left) == normalized(right)
    }

    private fun relatedSearchProviders(home: MainAPI): List<MainAPI> {
        val source = home.sourcePlugin ?: return emptyList()
        if (home.mainUrl.isBlank()) return emptyList()
        return APIHolder.allProviders.filter {
            !it.hasMainPage && sameProviderEndpoint(it.mainUrl, home.mainUrl) && it.sourcePlugin == source
        }
    }

    private fun syncSearchPins() {
        if (!started) return
        val pinned = DataStoreHelper.pinnedProviders.toList()
        val homeByName = APIHolder.allProviders.filter { it.hasMainPage }.associateBy { it.name }
        val previouslyManaged =
            prefs.getStringSet("managed_search_pins", emptySet())?.toSet().orEmpty()
        val original = pinned.filterNot { it in previouslyManaged }
        val explicitNames = original.toHashSet()
        val newlyManaged = mutableSetOf<String>()
        val target = mutableListOf<String>()
        for (name in original) {
            homeByName[name]?.let { home ->
                for (child in relatedSearchProviders(home).asReversed()) {
                    if (child.name !in explicitNames && newlyManaged.add(child.name)) {
                        target.add(child.name)
                    }
                }
            }
            target.add(name)
        }
        if (prefs.contains("managed_search_pins") ||
            newlyManaged.isNotEmpty() || previouslyManaged.isNotEmpty()) {
            if (previouslyManaged != newlyManaged) {
                prefs.edit().putStringSet("managed_search_pins", newlyManaged).apply()
            } else if (!prefs.contains("managed_search_pins")) {
                prefs.edit().putStringSet("managed_search_pins", newlyManaged).apply()
            }
        }
        if (target != pinned) DataStoreHelper.pinnedProviders = target.toTypedArray()
    }


    init {
        runCatching {
            val saved = JSONArray(prefs.getString("providers", "[]") ?: "[]")
            repeat(saved.length()) { i ->
                val name = saved.optString(i)
                if (name.isNotBlank() && name !in order) order.add(name)
            }
        }
    }

    fun start() {
        handler.post {
            if (started) return@post
            started = true
            pinnedPrefs = app.getSharedPrefs().also {
                it.registerOnSharedPreferenceChangeListener(pinListener)
            }
            MainActivity.afterPluginsLoadedEvent += pluginListener
            app.registerActivityLifecycleCallbacks(this)
            syncSearchPins()
            (CommonActivity.activity as? MainActivity)?.let(::attachActivity)
        }
    }

    fun stop() {
        handler.post {
            if (!started) return@post
            started = false
            pinnedPrefs?.unregisterOnSharedPreferenceChangeListener(pinListener)
            pinnedPrefs = null
            MainActivity.afterPluginsLoadedEvent -= pluginListener
            app.unregisterActivityLifecycleCallbacks(this)
            detachActivity()
        }
    }

    private fun rank(name: String): Int {
        val activeOrder = if (order.isEmpty()) {
            APIHolder.allProviders.filter { it.hasMainPage }
                .map { it.name }.distinct().sortedBy { it.lowercase() }
        } else order
        val direct = activeOrder.indexOf(name)
        if (direct >= 0) return direct
        val child = APIHolder.allProviders.firstOrNull { it.name == name } ?: return Int.MAX_VALUE
        if (child.hasMainPage || child.mainUrl.isBlank() || child.sourcePlugin == null) {
            return Int.MAX_VALUE
        }
        return APIHolder.allProviders.asSequence()
            .filter {
                it.hasMainPage && sameProviderEndpoint(it.mainUrl, child.mainUrl) &&
                    it.sourcePlugin == child.sourcePlugin
            }
            .map { activeOrder.indexOf(it.name) }.filter { it >= 0 }
            .minOrNull() ?: Int.MAX_VALUE
    }

    /** Only real installed home providers participate in Compose reordering.
     * Keep native synthetic entries and the existing JSON/search policy untouched. */
    internal fun composeRank(name: String): Int? =
        if (APIHolder.allProviders.any { it.hasMainPage && it.name == name }) rank(name) else null

    internal fun saveComposeOrder(visible: List<String>) {
        if (!started || visible.distinct().size != visible.size ||
            visible.any { composeRank(it) == null }) return
        saveVisible(visible)
    }

    private fun saveVisible(visible: List<String>) {
        val all = (order + APIHolder.allProviders.filter { it.hasMainPage }
            .map { it.name }.sortedBy { it.lowercase() }).distinct().toMutableList()
        val names = visible.toSet()
        val positions = all.indices.filter { all[it] in names }
        if (positions.size != visible.size) return
        positions.forEachIndexed { index, pos -> all[pos] = visible[index] }
        order.clear()
        order.addAll(all)
        prefs.edit().putString("providers", JSONArray(order).toString()).apply()
        search?.refresh()
    }

    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, fragment: Fragment, view: View, saved: Bundle?
        ) {
            when (fragment.javaClass.name) {
                SEARCH_CLASS -> attachSearch(fragment, view)
            }
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            if (search?.fragment === fragment) {
                search?.close()
                search = null
            }
        }
    }

    private fun attachActivity(next: FragmentActivity) {
        if (!started || activity === next) return
        detachActivity()
        activity = next
        next.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
        next.supportFragmentManager.visitElevateViews { _, fragment, view ->
            when (fragment.javaClass.name) {
                SEARCH_CLASS -> attachSearch(fragment, view)
            }
        }
    }

    private fun detachActivity() {
        search?.close()
        search = null
        activity?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragments)
        activity = null
    }

    private fun attachSearch(fragment: Fragment, root: View) {
        if (search?.fragment === fragment && search?.root === root) return
        search?.close()
        search = SearchScreen(fragment, root).also { it.open() }
    }

    private inner class SearchScreen(val fragment: Fragment, val root: View) {
        private val recycler = root.findViewById<RecyclerView>(R.id.search_master_recycler)
        private var vm: SearchViewModel? = null
        private val tv = isLayout(TV)
        private var followTop = true
        private var manuallyFocused = false
        private var changingFocus = false
        private var updating = false
        private var autoProvider: String? = null
        private var lastQuery: String? = null
        private var snapshotRetryQueued = false
        private val focusTree = root.viewTreeObserver

        private fun retrySearchSnapshot() {
            if (snapshotRetryQueued) return
            snapshotRetryQueued = true
            handler.postDelayed({
                snapshotRetryQueued = false
                if (search === this && fragment.view === root) refresh()
            }, 50L)
        }

        private fun inside(view: View?, parent: View?): Boolean {
            var current = view
            while (current != null) {
                if (current === parent) return true
                current = current.parent as? View
            }
            return false
        }

        private val focusWatch = ViewTreeObserver.OnGlobalFocusChangeListener { old, next ->
            if (tv && !changingFocus && !updating && old != null &&
                (inside(old, recycler) || inside(next, recycler))) {
                manuallyFocused = true
            }
        }
        private val layoutWatch = ViewTreeObserver.OnGlobalLayoutListener { focusBestProvider() }

        private fun focusBestProvider() {
            val list = recycler ?: return
            if (!tv || manuallyFocused || updating || !list.isShown ||
                search !== this || fragment.view !== root) return
            val focused = root.findFocus()
            val searchBox = root.findViewById<View>(R.id.main_search)
            if (focused != null && !inside(focused, list) && !inside(focused, searchBox)) return
            val adapter = list.adapter as? ParentItemAdapter ?: return
            val index = adapter.immutableCurrentList.indexOfFirst { it.list.list.isNotEmpty() }
            if (index < 0) return
            val provider = adapter.getItem(index).list.name
            val holder = list.findViewHolderForAdapterPosition(index)
            if (holder == null) {
                if ((list.layoutManager as? LinearLayoutManager)
                    ?.findFirstVisibleItemPosition() != index) list.scrollToPosition(index)
                return
            }
            if (provider == autoProvider && inside(focused, holder.itemView)) return
            val row = holder.itemView.findViewById<RecyclerView>(R.id.home_child_recyclerview)
            val poster = row?.findViewHolderForAdapterPosition(0)?.itemView ?: return
            changingFocus = true
            try {
                if (poster.requestFocus()) autoProvider = provider
            } finally {
                changingFocus = false
            }
        }

        private val scroll = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(view: RecyclerView, state: Int) {
                if (state != RecyclerView.SCROLL_STATE_IDLE) {
                    followTop = false
                } else {
                    followTop = (view.layoutManager as? LinearLayoutManager)
                        ?.findFirstVisibleItemPosition() == 0
                }
            }
        }
        private val changes = Observer<Map<String, ExpandableSearchList>> { lists ->
            val stableEntries = try {
                lists.entries.map { (name, value) ->
                    name to ExpandableSearchList(value.list.toList(), value.currentPage, value.hasNext)
                }
            } catch (_: ConcurrentModificationException) {
                retrySearchSnapshot()
                return@Observer
            }
            val context = fragment.context ?: return@Observer
            val adapter = recycler?.adapter as? ParentItemAdapter ?: return@Observer
            val ranks = stableEntries.associate { (name, _) -> name to rank(name) }
            val providerIndices = mutableMapOf<String, Int>()
            APIHolder.allProviders.forEachIndexed { index, provider ->
                providerIndices.putIfAbsent(provider.name, index)
            }
            val rows = stableEntries.sortedWith(
                compareBy<Pair<String, ExpandableSearchList>> { ranks[it.first] ?: Int.MAX_VALUE }
                    .thenBy { providerIndices[it.first] ?: Int.MAX_VALUE }
                    .thenBy { it.first.lowercase() }
            ).map { (name, value) ->
                HomeViewModel.ExpandableHomepageList(
                    HomePageList(name, context.filterSearchResultByFilmQuality(value.list)),
                    value.currentPage,
                    value.hasNext
                )
            }
            val query = root.findViewById<SearchView>(R.id.main_search)?.query?.toString()
            if (stableEntries.isEmpty() || query != lastQuery) {
                followTop = true
                manuallyFocused = false
                autoProvider = null
            }
            lastQuery = query
            updating = true
            adapter.submitList(rows, Runnable {
                updating = false
                if (tv) {
                    focusBestProvider()
                } else if (followTop && search === this@SearchScreen &&
                    recycler?.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                    recycler.scrollToPosition(0)
                }
            })
        }

        fun open() {
            root.post {
                if (search !== this || fragment.view !== root) return@post
                runCatching {
                    val model = ViewModelProvider(fragment.requireActivity())[SearchViewModel::class.java]
                    vm = model
                    recycler?.addOnScrollListener(scroll)
                    if (tv && focusTree.isAlive) {
                        focusTree.addOnGlobalFocusChangeListener(focusWatch)
                        focusTree.addOnGlobalLayoutListener(layoutWatch)
                    }
                    model.currentSearch.observe(fragment.viewLifecycleOwner, changes)
                }
            }
        }

        fun refresh() {
            vm?.currentSearch?.value?.let(changes::onChanged)
        }

        fun close() {
            recycler?.removeOnScrollListener(scroll)
            if (tv && focusTree.isAlive) {
                focusTree.removeOnGlobalFocusChangeListener(focusWatch)
                focusTree.removeOnGlobalLayoutListener(layoutWatch)
            }
            vm?.currentSearch?.removeObserver(changes)
            vm = null
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity is MainActivity) attachActivity(activity)
    }
    override fun onActivityDestroyed(activity: Activity) {
        if (this.activity === activity) detachActivity()
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    private companion object {
        const val SEARCH_CLASS = "com.lagradost.cloudstream3.ui.search.SearchFragment"
    }
}
