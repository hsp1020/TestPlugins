package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.result.EpisodeAdapter
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.setTextHtml
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** UI-only translations: never publish modified page/episode LiveData or rebuild the playback index. */
internal class ElevatePlotTranslationHook(
    private val application: Application,
    private val ready: (Fragment, Boolean) -> Boolean
) : Application.ActivityLifecycleCallbacks {
    private val translator = ElevatePlotTranslation(application)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screens = mutableMapOf<Fragment, Screen>()
    private var host: FragmentActivity? = null

    private data class PlotKey(val url: String, val locale: String, val text: String)
    private data class RangeKey(val url: String, val locale: String,
        val episodes: Set<Triple<Int, String, String?>>)

    private inner class Screen(val fragment: Fragment, val root: View) {
        private val model = ViewModelProvider(fragment)[ResultViewModel2::class.java]
        private val owner = fragment.viewLifecycleOwner.isolatedElevateOwner()
        private val plot = root.findViewById<TextView>(R.id.result_description)
        private fun adapter() = root.findViewById<RecyclerView>(R.id.result_episodes)
            ?.adapter as? EpisodeAdapter
        private var workKey: PlotKey? = null
        private var rangeKey: RangeKey? = null
        private var workResult: String? = null
        private var rangeResult: Map<String, String> = emptyMap()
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
            model.page.observe(owner, pageObserver)
            model.episodes.observe(owner, episodeObserver)
            schedule()
        }

        fun schedule() {
            if (!active || scheduled) return
            scheduled = true
            root.post(render)
        }

        private fun page() = (model.page.value as? Resource.Success<ResultData>)?.value
        private fun episodes() = (model.episodes.value as? Resource.Success<List<ResultEpisode>>)?.value

        private fun applyPlot(page: ResultData, text: String) {
            val view = plot ?: return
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
            }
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

        private fun applyRange(items: List<ResultEpisode>) {
            if (rangeResult.isEmpty() || appliedVersion == episodeVersion) return
            val adapter = adapter() ?: return
            val updated = items.map { row ->
                val description = row.description?.let { rangeResult[it] }
                if (description == null) row else row.copy(description = description)
            }
            if (updated != items) {
                adapter.submitList(updated)
                translatedAdapter = adapter
                appliedVersion = episodeVersion
            }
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
            workResult = null
            restorePlot()
        }

        private fun clearRange() {
            rangeJob?.cancel()
            rangeJob = null
            rangeKey = null
            rangeResult = emptyMap()
            appliedVersion = -1
            restoreRange()
        }

        private fun update() {
            if (!active || !fragment.isAdded || fragment.view !== root ||
                !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            val page = page()
            val target = translator.targetLanguage()
            if (page == null || target == null || !ready(fragment, false)) {
                clearWork()
                clearRange()
                return
            }
            val key = PlotKey(page.url, target, page.plotText.asString(root.context).orEmpty())
            if (workKey != key) {
                clearWork()
                workKey = key
                workJob = scope.launch {
                    val translated = translator.translate(key.text, key.locale)
                    if (workKey == key && active) {
                        workResult = translated
                        schedule()
                    }
                }
            }
            workResult?.let { applyPlot(page, it) }

            // This LiveData is CloudStream's current range, not its complete episode index.
            val items = episodes()
            if (items.isNullOrEmpty() || !ready(fragment, true)) {
                clearRange()
                return
            }
            val selected = RangeKey(page.url, target,
                items.mapTo(HashSet()) { Triple(it.id, it.data, it.description) })
            if (rangeKey != selected) {
                clearRange()
                rangeKey = selected
                val texts = items.mapNotNull { it.description?.takeIf(String::isNotBlank) }.distinct()
                rangeJob = scope.launch {
                    val results = texts.map { text ->
                        async { translator.translate(text, target)?.let { text to it } }
                    }.awaitAll().filterNotNull().toMap()
                    if (rangeKey == selected && active) {
                        rangeResult = results
                        appliedVersion = -1
                        schedule()
                    }
                }
            }
            applyRange(items)
        }

        fun pause() {
            clearWork()
            clearRange()
        }

        fun stop() {
            active = false
            root.removeCallbacks(render)
            model.page.removeObserver(pageObserver)
            model.episodes.removeObserver(episodeObserver)
            pause()
        }
    }

    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, fragment: Fragment,
            view: View, savedInstanceState: Bundle?) {
            if (fragment !is ResultFragmentPhone && fragment !is ResultFragmentTv) return
            if (!screens.containsKey(fragment)) screens[fragment] = Screen(fragment, view).also { it.start() }
        }
        override fun onFragmentStarted(fm: FragmentManager, fragment: Fragment) {
            screens[fragment]?.schedule()
        }
        override fun onFragmentStopped(fm: FragmentManager, fragment: Fragment) {
            screens[fragment]?.pause()
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, fragment: Fragment) {
            screens.remove(fragment)?.stop()
        }
    }

    fun refresh(fragment: Fragment) { screens[fragment]?.schedule() }

    private fun attach(activity: FragmentActivity) {
        if (host === activity) return
        detach()
        host = activity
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
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        host = null
        screens.values.toList().forEach { it.stop() }
        screens.clear()
    }

    fun start() {
        application.registerActivityLifecycleCallbacks(this)
        (CommonActivity.activity as? MainActivity)?.let(::attach)
    }

    fun stop() {
        application.unregisterActivityLifecycleCallbacks(this)
        detach()
        scope.cancel()
        translator.stop()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) { (activity as? MainActivity)?.let(::attach) }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) { if (activity === host) detach() }
}
