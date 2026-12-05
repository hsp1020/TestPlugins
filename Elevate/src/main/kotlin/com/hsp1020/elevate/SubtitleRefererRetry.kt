package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Request
import okhttp3.Response
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

// Log origins and stable URL fingerprints, never signed query strings or credentials.
internal fun subtitleTraceUrl(value: String?): String {
    if (value.isNullOrBlank()) return "-"
    val url = value.toHttpUrlOrNull() ?: return "invalid"
    return "${url.scheme}://${url.host}:${url.port}/#${url.toString().hashCode().toUInt().toString(16)}"
}

internal class SubtitleRefererRetry(private val application: Application) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active = false
    @Volatile private var subtitleReferers: Map<String, List<String>> = emptyMap()

    @Volatile private var retryClient: OkHttpClient? = null
    @Volatile private var retryBaseClient: OkHttpClient? = null
    private val retryClientLock = Any()
    private val retryDispatcher = Dispatcher().apply {
        maxRequests = 8
        maxRequestsPerHost = 8
    }

    private val retryInterceptor = Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val candidates = subtitleReferers[request.url.toString()]
        val initialReferer = request.header("Referer")
        val referers = if (active && response.code == 403 &&
            initialReferer.isNullOrBlank()
        ) candidates.orEmpty() else emptyList()
        val trace = active && (candidates != null || response.code == 403)
        if (trace) Log.i("ElevateSubtitleReferer",
            "phase=INITIAL url=${subtitleTraceUrl(request.url.toString())}" +
                " finalUrl=${subtitleTraceUrl(response.request.url.toString())}" +
                " code=${response.code} registered=${candidates != null}" +
                " initialReferer=${subtitleTraceUrl(initialReferer)}" +
                " sentReferer=${subtitleTraceUrl(response.request.header("Referer"))}" +
                " candidates=${candidates.orEmpty().map(::subtitleTraceUrl)} retries=${referers.size}")
        val resolved = when (referers.size) {
            0 -> response
            1 -> {
                response.close()
                val referer = referers[0]
                Log.i("ElevateSubtitleReferer", "phase=RETRY_START mode=single" +
                    " url=${subtitleTraceUrl(request.url.toString())} referer=${subtitleTraceUrl(referer)}")
                try {
                    chain.proceed(request.newBuilder().header("Referer", referer).build()).also {
                        Log.i("ElevateSubtitleReferer", "phase=RETRY_RESULT mode=single" +
                            " url=${subtitleTraceUrl(request.url.toString())} code=${it.code}" +
                            " sentReferer=${subtitleTraceUrl(it.request.header("Referer"))}")
                    }
                } catch (e: IOException) {
                    Log.i("ElevateSubtitleReferer", "phase=RETRY_ERROR mode=single" +
                        " url=${subtitleTraceUrl(request.url.toString())} error=${e.javaClass.simpleName}")
                    throw e
                }
            }
            else -> retryInParallel(chain, request, response, referers)
        }
        if (trace) Log.i("ElevateSubtitleReferer", "phase=FINAL" +
            " url=${subtitleTraceUrl(request.url.toString())} code=${resolved.code}" +
            " retried=${referers.isNotEmpty()}")
        resolved
    }

    private fun reusableRetryClient(): OkHttpClient {
        val base = app.baseClient
        val cached = retryClient
        if (cached != null && retryBaseClient === base) return cached
        return synchronized(retryClientLock) {
            retryClient?.takeIf { retryBaseClient === base } ?: base.newBuilder()
                .dispatcher(retryDispatcher).build().also {
                    retryBaseClient = base
                    retryClient = it
                }
        }
    }

    private fun retryInParallel(
        chain: Interceptor.Chain,
        request: Request,
        original: Response,
        referers: List<String>
    ): Response {
        val client = reusableRetryClient()
        val finished = LinkedBlockingQueue<Pair<Call, Response?>>()
        val lock = Any()
        val calls = ArrayList<Call>()
        var accepting = true
        var nextIndex = 0
        var inFlight = 0
        var chosenCall: Call? = null
        var chosenResponse: Response? = null

        fun launchNext() {
            val referer = referers[nextIndex++]
            Log.i("ElevateSubtitleReferer", "phase=RETRY_START mode=parallel" +
                " url=${subtitleTraceUrl(request.url.toString())} referer=${subtitleTraceUrl(referer)}")
            val call = client.newCall(request.newBuilder().header("Referer", referer).build())
            calls.add(call)
            inFlight++
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.i("ElevateSubtitleReferer", "phase=RETRY_ERROR mode=parallel" +
                        " url=${subtitleTraceUrl(request.url.toString())}" +
                        " referer=${subtitleTraceUrl(referer)} error=${e.javaClass.simpleName}")
                    synchronized(lock) {
                        if (accepting) finished.offer(call to null)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    Log.i("ElevateSubtitleReferer", "phase=RETRY_RESULT mode=parallel" +
                        " url=${subtitleTraceUrl(request.url.toString())} code=${response.code}" +
                        " sentReferer=${subtitleTraceUrl(response.request.header("Referer"))}")
                    synchronized(lock) {
                        if (accepting) finished.offer(call to response)
                        else response.close()
                    }
                }
            })
        }

        try {
            repeat(minOf(4, referers.size)) { launchNext() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (inFlight > 0 && !chain.call().isCanceled()) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val completed = finished.poll(
                    minOf(remaining, TimeUnit.MILLISECONDS.toNanos(200)),
                    TimeUnit.NANOSECONDS
                ) ?: continue
                inFlight--
                val candidate = completed.second
                if (candidate != null && candidate.isSuccessful) {
                    chosenCall = completed.first
                    chosenResponse = candidate
                    break
                }
                candidate?.close()
                if (nextIndex < referers.size) launchNext()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            synchronized(lock) {
                accepting = false
                while (true) {
                    val leftover = finished.poll() ?: break
                    leftover.second?.close()
                }
            }
            calls.forEach { call -> if (call !== chosenCall) call.cancel() }
        }

        return chosenResponse?.also { original.close() } ?: original
    }

    private var host: FragmentActivity? = null
    private var fragment: GeneratorPlayer? = null
    private var model: PlayerGeneratorViewModel? = null
    private var removeObserver: (() -> Unit)? = null
    private var lastInstance = -1
    private var refreshPending = false
    private var generation = 0L
    private var worker: ExecutorService? = null
    private var pendingJob: Future<*>? = null
    private fun traceRefresh(phase: String, details: String = "") {
        val state = model?.state
        Log.i("ElevateSubtitleReferer", "phase=$phase active=$active generation=$generation" +
            " fragment=${fragment?.let { System.identityHashCode(it) }}" +
            " model=${model?.let { System.identityHashCode(it) }}" +
            " lifecycle=${fragment?.viewLifecycleOwnerLiveData?.value?.lifecycle?.currentState}" +
            " instance=${state?.instance} links=${state?.links?.size} subtitles=${state?.subtitles?.size}" +
            " pending=$refreshPending $details")
    }

    private val refreshRunnable = Runnable {
        refreshPending = false
        traceRefresh("MAP_RUN")
        val state = model?.state ?: run {
            traceRefresh("MAP_ABORT", "reason=no_model")
            return@Runnable
        }
        ensureInterceptor()
        val token = generation
        val links = state.links.toList()
        val subtitles = state.subtitles.toList()
        val executor = worker ?: run {
            traceRefresh("MAP_ABORT", "reason=no_worker")
            return@Runnable
        }
        traceRefresh("MAP_SUBMIT", "token=$token shutdown=${executor.isShutdown}")
        pendingJob = try {
            executor.submit {
                val context = "token=$token instance=${state.instance} links=${links.size} subtitles=${subtitles.size}"
                Log.i("ElevateSubtitleReferer", "phase=MAP_BUILD_START $context")
                try {
                    val referers = buildReferers(links, subtitles)
                    if (Thread.currentThread().isInterrupted) {
                        Log.i("ElevateSubtitleReferer", "phase=MAP_BUILD_CANCELLED $context")
                    } else {
                        Log.i("ElevateSubtitleReferer", "phase=MAP_BUILD_END $context registered=${referers.size}")
                        val posted = main.post {
                            if (active && generation == token) {
                                subtitleReferers = referers
                                Log.i("ElevateSubtitleReferer", "phase=MAP_PUBLISHED $context registered=${referers.size}")
                            } else {
                                traceRefresh("MAP_DISCARDED", "token=$token reason=inactive_or_stale")
                            }
                        }
                        if (!posted) Log.w("ElevateSubtitleReferer", "phase=MAP_POST_REJECTED $context")
                    }
                } catch (error: Throwable) {
                    // Future.submit normally hides exceptions until Future.get().
                    Log.e("ElevateSubtitleReferer", "phase=MAP_BUILD_ERROR $context" +
                        " type=${error.javaClass.name} stack=${error.stackTrace.take(10).joinToString(" <- ")}")
                    throw error
                }
            }
        } catch (error: RuntimeException) {
            Log.e("ElevateSubtitleReferer", "phase=MAP_SUBMIT_ERROR token=$token" +
                " type=${error.javaClass.name} stack=${error.stackTrace.take(10).joinToString(" <- ")}")
            throw error
        }
    }

    private val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?
        ) = watch(f)

        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = watch(f)
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) = detach(f)
    }

    fun start() {
        main.post {
            if (active) return@post
            active = true
            Log.i("ElevateSubtitleReferer", "phase=ENABLE")
            worker = Executors.newSingleThreadExecutor()
            application.registerActivityLifecycleCallbacks(this)
            PipLibraryNavigation.currentPlayerHost()?.let(::use)
        }
    }

    fun stop() {
        main.post {
            if (!active) return@post
            active = false
            Log.i("ElevateSubtitleReferer", "phase=DISABLE")
            detach()
            retryDispatcher.cancelAll()
            synchronized(retryClientLock) {
                retryClient = null
                retryBaseClient = null
            }
            worker?.shutdownNow()
            worker = null
            host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragments)
            host = null
            application.unregisterActivityLifecycleCallbacks(this)
            val client = app.baseClient
            if (client.interceptors.any { it === retryInterceptor }) {
                app.baseClient = client.newBuilder().apply {
                    interceptors().removeAll { it === retryInterceptor }
                }.build()
            }
        }
    }

    private fun ensureInterceptor() {
        if (!active) return
        val client = app.baseClient
        if (client.interceptors.none { it === retryInterceptor }) {
            app.baseClient = client.newBuilder().addInterceptor(retryInterceptor).build()
            Log.i("ElevateSubtitleReferer", "phase=INTERCEPTOR_INSTALLED" +
                " client=${System.identityHashCode(app.baseClient)}")
        }
    }

    private fun use(activity: FragmentActivity) {
        if (!active) return
        ensureInterceptor()
        if (host === activity) return
        detach()
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragments)
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, true)
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { f ->
                if (f.view != null) watch(f)
                if (f.isAdded) scan(f.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }

    private fun watch(f: Fragment) {
        if (f !is GeneratorPlayer) return
        if (!f.isAdded || f.view == null) {
            traceRefresh("WATCH_SKIPPED", "target=${System.identityHashCode(f)} added=${f.isAdded} hasView=${f.view != null}")
            return
        }
        if (fragment !== f) {
            detach()
            fragment = f
            model = ViewModelProvider(f)[PlayerGeneratorViewModel::class.java]
            traceRefresh("OBSERVE_ATTACH")
            val subtitlesObserver = Observer<VideoLive<Set<SubtitleData>>> { event ->
                traceRefresh("OBSERVE_SUBTITLES", "eventInstance=${event?.instance} eventCount=${event?.value?.size}")
                refresh("subtitles")
            }
            val linksObserver = Observer<VideoLive<Set<VideoLink>>> { event ->
                traceRefresh("OBSERVE_LINKS", "eventInstance=${event?.instance} eventCount=${event?.value?.size}")
                refresh("links")
            }
            val loadingObserver = Observer<VideoLive<Resource<Unit>>> { event ->
                traceRefresh("OBSERVE_LOADING", "eventInstance=${event?.instance} status=${event?.value?.javaClass?.simpleName}")
                refresh("loading")
            }
            // Native removeObservers(viewLifecycleOwner) must not remove Elevate observers.
            val nativeOwner = f.viewLifecycleOwner
            val elevateOwner = object : LifecycleOwner {
                override val lifecycle = nativeOwner.lifecycle
            }
            model?.currentSubtitles?.observe(elevateOwner, subtitlesObserver)
            model?.currentLinks?.observe(elevateOwner, linksObserver)
            model?.loadingLinks?.observe(elevateOwner, loadingObserver)
            traceRefresh("OBSERVE_ATTACHED", "linksActive=${model?.currentLinks?.hasActiveObservers()}" +
                " subtitlesActive=${model?.currentSubtitles?.hasActiveObservers()}" +
                " loadingActive=${model?.loadingLinks?.hasActiveObservers()}")
            removeObserver = {
                traceRefresh("OBSERVE_REMOVE")
                model?.currentSubtitles?.removeObserver(subtitlesObserver)
                model?.currentLinks?.removeObserver(linksObserver)
                model?.loadingLinks?.removeObserver(loadingObserver)
            }
        }
        refresh("watch")
    }

    private fun refresh(source: String) {
        traceRefresh("MAP_REQUEST", "source=$source")
        if (!active) return
        val instance = model?.state?.instance ?: return
        if (lastInstance != instance) {
            traceRefresh("MAP_RESET", "previousInstance=$lastInstance")
            lastInstance = instance
            subtitleReferers = emptyMap()
        }
        if (refreshPending) {
            traceRefresh("MAP_COALESCED", "source=$source")
            return
        }
        refreshPending = true
        generation++
        val cancelled = pendingJob?.cancel(true)
        val posted = main.postDelayed(refreshRunnable, 100L)
        traceRefresh("MAP_SCHEDULED", "source=$source previousCancelled=$cancelled posted=$posted")
    }

    private fun buildReferers(
        links: List<VideoLink>,
        subtitles: List<SubtitleData>
    ): Map<String, List<String>> {
        val byHost = HashMap<String, MutableSet<String>>()
        val byDomain = HashMap<String, MutableSet<String>>()
        links.forEach { (video, _) ->
            if (Thread.currentThread().isInterrupted) return emptyMap()
            video ?: return@forEach
            val candidate = video.headers.entries.firstOrNull {
                it.key.equals("Referer", ignoreCase = true) && it.value.isNotBlank()
            }?.value?.trim() ?: video.referer.trim()
            val videoReferer = candidate.toHttpUrlOrNull()
            Log.i("ElevateSubtitleReferer", "phase=VIDEO url=${subtitleTraceUrl(video.url)}" +
                " referer=${subtitleTraceUrl(candidate)} valid=${videoReferer != null}")
            if (videoReferer == null) return@forEach
            val referer = videoReferer.toString()
            listOfNotNull(videoReferer, video.url.toHttpUrlOrNull()).forEach { source ->
                byHost.getOrPut(source.host) { LinkedHashSet() }.add(referer)
                source.topPrivateDomain()?.let { domain ->
                    byDomain.getOrPut(domain) { LinkedHashSet() }.add(referer)
                }
            }
        }
        val result = HashMap<String, List<String>>()
        subtitles.forEach { subtitle ->
            if (Thread.currentThread().isInterrupted) return emptyMap()
            if (subtitle.origin != SubtitleOrigin.URL) return@forEach
            val existing = subtitle.headers.entries.firstOrNull {
                it.key.equals("Referer", ignoreCase = true) && it.value.isNotBlank()
            }?.value
            if (existing != null) {
                Log.i("ElevateSubtitleReferer", "phase=MAP_SKIP name=${subtitle.name}" +
                    " url=${subtitleTraceUrl(subtitle.getFixedUrl())}" +
                    " reason=existing_referer referer=${subtitleTraceUrl(existing)}")
                return@forEach
            }
            val url = subtitle.getFixedUrl().toHttpUrlOrNull() ?: return@forEach
            val matches = LinkedHashSet<String>()
            byHost[url.host]?.let(matches::addAll)
            url.topPrivateDomain()?.let { byDomain[it]?.let(matches::addAll) }
            Log.i("ElevateSubtitleReferer", "phase=MAP_CANDIDATES name=${subtitle.name}" +
                " url=${subtitleTraceUrl(url.toString())}" +
                " hostMatch=${byHost[url.host].orEmpty().size}" +
                " domainMatch=${url.topPrivateDomain()?.let { byDomain[it]?.size } ?: 0}" +
                " referers=${matches.map(::subtitleTraceUrl)}")
            if (matches.isNotEmpty()) result[url.toString()] = matches.toList()
        }
        return result
    }

    private fun detach(f: Fragment? = null) {
        if (f != null && f !== fragment) return
        traceRefresh("OBSERVE_DETACH", "target=${f?.let { System.identityHashCode(it) }}")
        ElevateJavaAllocationProfile.traceHook("SubtitleReferer", "DETACH", host, fragment)
        main.removeCallbacks(refreshRunnable)
        refreshPending = false
        generation++
        pendingJob?.cancel(true)
        pendingJob = null
        removeObserver?.invoke()
        removeObserver = null
        fragment = null
        model = null
        lastInstance = -1
        subtitleReferers = emptyMap()
    }

    override fun onActivityResumed(activity: Activity) {
        PipLibraryNavigation.playerHost(activity)?.let(::use)
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) {
            ElevateJavaAllocationProfile.traceHook("SubtitleReferer", "ACTIVITY_DESTROY", activity)
            detach()
            host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(fragments)
            host = null
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
