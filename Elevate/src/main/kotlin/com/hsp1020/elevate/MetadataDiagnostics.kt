package com.hsp1020.elevate

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import okhttp3.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

// Temporary diagnostics; all timestamps use the same monotonic clock.
internal object MetaTrace {
    private val sequence = java.util.concurrent.atomic.AtomicLong()
    fun now() = android.os.SystemClock.elapsedRealtime()
    fun next() = sequence.incrementAndGet()
    fun log(stage: String, fields: String = "") {
        android.util.Log.i("MetaTrace", "component=Elevate t=${now()} stage=$stage $fields")
    }
    inline fun <T> timed(stage: String, key: String, block: () -> T): T {
        val id = next()
        val start = now()
        log(stage, "id=$id key=$key event=START")
        var outcome = "OK"
        try {
            return block().also { if (it == null) outcome = "EMPTY" }
        } catch (e: Throwable) {
            outcome = e.javaClass.simpleName
            throw e
        } finally {
            log(stage, "id=$id key=$key event=END ms=${now() - start} outcome=$outcome")
        }
    }
}

internal class MetadataDiagnostics(private val application: Application) :
    Application.ActivityLifecycleCallbacks {
    private var host: FragmentActivity? = null
    @Volatile private var running = false
    @Volatile private var detailActive = false
    private var prior: EventListener.Factory? = null
    private val factory = EventListener.Factory { call ->
        val previous = prior?.create(call) ?: EventListener.NONE
        val url = call.request().url
        val path = url.encodedPath
        val known = url.host.contains("themoviedb") || url.host.contains("anilist") ||
            url.host.contains("kitsu") || url.host.contains("simkl") ||
            url.host.contains("myanimelist") || url.host.contains("publicmetadb") ||
            path.contains("/meta/") || path.endsWith("/manifest.json") || path.contains("/catalog/")
        val media = path.contains("/stream/") || path.contains("/subtitles/") ||
            path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".ts")
        if (!running || previous !== EventListener.NONE || media || (!known && !detailActive)) previous
        else {
            val caller = Thread.currentThread().stackTrace.firstOrNull {
                val n = it.className
                (n.startsWith("com.hsp1020.") && !n.contains("MetadataDiagnostics")) ||
                    n.contains("ResultViewModel") || n.contains("APIRepository") ||
                    n.contains("SyncViewModel") || n.contains(".syncproviders.") ||
                    n.startsWith("com.phisher98.") || n.startsWith("com.megix.") ||
                    n.startsWith("com.ultimaevo.")
            }
            if (!known && caller == null && !detailActive) previous else {
                val source = caller?.let { "${it.className.substringAfterLast('.').take(100)}:${it.methodName}" } ?: "unknown"
                val route = when {
                    path.contains("/meta/") -> "meta"
                    path.endsWith("/manifest.json") -> "manifest"
                    path.contains("/catalog/") -> "catalog"
                    path.contains("/season/") -> "season"
                    path.contains("/recommendations") -> "recommendations"
                    path.contains("/collection/") -> "collection"
                    path.contains("/credits") -> "credits"
                    path.contains("/person/") -> "person"
                    path.contains("/images") -> "images"
                    path.contains("/videos") -> "videos"
                    path.contains("/find/") -> "find"
                    path.contains("/sync/") -> "sync"
                    else -> "other"
                }
                // Never emit full URLs, query parameters, headers or response data.
                NetworkTiming("host=${url.host} route=$route key=${url.toString().hashCode()} source=$source httpMethod=${call.request().method}")
            }
        }
    }
    private class NetworkTiming(private val identity: String) : EventListener() {
        private val id = MetaTrace.next()
        private var started = MetaTrace.now()
        private fun event(stage: String, extra: String = "") =
            MetaTrace.log("HTTP", "id=$id $identity event=$stage ms=${MetaTrace.now() - started} $extra")
        override fun callStart(call: Call) { started = MetaTrace.now(); event("START") }
        override fun dnsStart(call: Call, domainName: String) = event("DNS_START")
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) =
            event("DNS_END", "addresses=${inetAddressList.size}")
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = event("CONNECT_START")
        override fun secureConnectStart(call: Call) = event("TLS_START")
        override fun secureConnectEnd(call: Call, handshake: Handshake?) = event("TLS_END")
        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) =
            event("CONNECT_END", "protocol=$protocol")
        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) =
            event("CONNECT_FAIL", "error=${ioe.javaClass.simpleName}")
        override fun connectionAcquired(call: Call, connection: Connection) = event("CONNECTION_ACQUIRED")
        override fun requestHeadersStart(call: Call) = event("REQUEST_HEADERS")
        override fun requestBodyEnd(call: Call, byteCount: Long) = event("REQUEST_BODY_END", "bytes=$byteCount")
        override fun responseHeadersStart(call: Call) = event("RESPONSE_HEADERS_START")
        override fun responseHeadersEnd(call: Call, response: Response) = event("RESPONSE_HEADERS_END", "code=${response.code} cache=${response.cacheResponse != null}")
        override fun responseBodyStart(call: Call) = event("BODY_START")
        override fun responseBodyEnd(call: Call, byteCount: Long) = event("BODY_END", "bytes=$byteCount")
        override fun callEnd(call: Call) = event("END")
        override fun callFailed(call: Call, ioe: IOException) = event("FAIL", "error=${ioe.javaClass.simpleName} cancelled=${call.isCanceled()}")
    }
    private val responseField = runCatching {
        ResultViewModel2::class.java.getDeclaredField("currentResponse").apply { isAccessible = true }
    }.getOrNull()
    private val seen = java.util.WeakHashMap<Fragment, View>()
    private fun runtimeEvent(event: String, fields: String = "") {
        android.util.Log.i("ElevateRuntimeAudit", "t=${MetaTrace.now()} event=$event $fields")
    }
    private fun observeSafely(f: Fragment, v: View) {
        runCatching { observe(f, v) }.onFailure {
            runtimeEvent("OBSERVER_ERROR", "screen=${System.identityHashCode(f)} type=${it.javaClass.simpleName}")
            MetaTrace.log("CORE_OBSERVER", "error=${it.javaClass.simpleName}")
        }
    }
    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(fm: FragmentManager, f: Fragment, savedInstanceState: Bundle?) {
            if (detail(f)) MetaTrace.log("CORE_DETAIL", "screen=${System.identityHashCode(f)} event=CREATED")
        }
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) {
            observeSafely(f, v)
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (seen.remove(f) != null) MetaTrace.log("CORE_DETAIL", "screen=${System.identityHashCode(f)} event=DESTROY")
            detailActive = seen.isNotEmpty()
        }
    }
    private fun detail(f: Fragment): Boolean = f is ResultFragmentPhone || f is ResultFragmentTv
    private fun observe(f: Fragment, v: View) {
        if (!detail(f) || seen[f] === v) return
        val owner = f.viewLifecycleOwner.isolatedElevateOwner()
        seen[f] = v
        detailActive = true
        val screen = System.identityHashCode(f)
        val started = MetaTrace.now()
        val model = ViewModelProvider(f)[ResultViewModel2::class.java]
        var key = 0
        fun mark(stage: String, value: String) {
            if (running) MetaTrace.log("CORE_$stage", "screen=$screen key=$key ms=${MetaTrace.now() - started} $value")
        }
        val sync = if (f is ResultFragmentPhone) ViewModelProvider(f)[SyncViewModel::class.java] else null
        val durationView = v.findViewById<android.widget.TextView>(R.id.result_meta_duration)
        fun runtime(event: String) {
            if (!running || f.view !== v) return
            runCatching {
                val page = (model.page.value as? Resource.Success<ResultData>)?.value
                val response = runCatching { responseField?.get(model) as? LoadResponse }.getOrNull()
                val meta = (sync?.metadata?.value as? Resource.Success)?.value
                val providers = meta?.let { m ->
                    sync?.getSyncs()?.filterValues { it == m.id }?.keys?.joinToString(",")
                }.orEmpty().ifBlank { "unknown" }
                val pageText = runCatching { page?.durationText?.asString(v.context) }.getOrNull()
                android.util.Log.i("ElevateRuntimeAudit",
                    "t=${MetaTrace.now()} screen=$screen key=${page?.url?.hashCode() ?: key} event=$event" +
                    " provider=${model.currentRepo?.api?.name} swap=${page?.syncData?.get("metadata_swap_source") ?: "native"}" +
                    " responseId=${response?.let { System.identityHashCode(it) }}" +
                    " responseKey=${response?.url?.hashCode()} responseDuration=${response?.duration}" +
                    " pageId=${page?.let { System.identityHashCode(it) }} pageDuration=${pageText ?: "null"}" +
                    " syncState=${sync?.metadata?.value?.javaClass?.simpleName} syncCandidates=$providers" +
                    " syncDuration=${meta?.duration} viewDuration=${durationView?.text}" +
                    " viewVisibility=${durationView?.visibility} fieldAvailable=${responseField != null}")
            }.onFailure {
                runtimeEvent("SNAPSHOT_ERROR", "screen=$screen phase=$event type=${it.javaClass.simpleName}")
            }
        }
        fun runtimeAfter(event: String) {
            v.post { runtime("${event}_UI_POST") }
            v.doOnPreDraw { runtime("${event}_PRE_DRAW") }
        }
        mark("DETAIL", "event=VIEW_CREATED")
        runtime("VIEW_CREATED")
        model.page.observe(owner) { value ->
            if (value is Resource.Success) key = value.value.url.hashCode()
            val actors = if (value is Resource.Success) value.value.actors?.size ?: 0 else 0
            mark("PAGE", "state=${value?.javaClass?.simpleName} provider=${model.currentRepo?.api?.name} actors=$actors")
            runtime("PAGE_${value?.javaClass?.simpleName}")
            if (value is Resource.Success) {
                runtimeAfter("PAGE")
                v.post { if (f.view === v) mark("PAGE", "event=UI_POST") }
                v.doOnPreDraw { if (f.view === v) mark("PAGE", "event=PRE_DRAW") }
            }
        }
        model.episodes.observe(owner) { value ->
            val count = if (value is Resource.Success) value.value.size else 0
            mark("EPISODES", "state=${value?.javaClass?.simpleName} count=$count")
            if (value is Resource.Success) {
                v.post { if (f.view === v) mark("EPISODES", "event=UI_POST count=$count") }
                v.doOnPreDraw { if (f.view === v) mark("EPISODES", "event=PRE_DRAW count=$count") }
            }
        }
        model.recommendations.observe(owner) { value -> mark("RECOMMENDATIONS", "count=${value?.size ?: 0}") }
        model.trailers.observe(owner) { value -> mark("TRAILERS", "count=${value?.size ?: 0}") }
        model.seasonSelections.observe(owner) { value -> mark("SEASONS", "count=${value?.size ?: 0}") }
        model.selectedSeasonIndex.observe(owner) { value -> mark("SEASON_SELECTED", "index=$value") }
        if (sync != null) {
            sync.metadata.observe(owner) {
                mark("SYNC_METADATA", "state=${it?.javaClass?.simpleName}")
                runtime("SYNC_${it?.javaClass?.simpleName}")
                runtimeAfter("SYNC")
            }
            sync.userData.observe(owner) { mark("SYNC_USER", "state=${it?.javaClass?.simpleName}") }
            sync.synced.observe(owner) { mark("SYNC_PROVIDERS", "count=${it?.size ?: 0}") }
        }
        runtimeEvent("OBSERVER_ATTACHED", "screen=$screen fragment=${f.javaClass.simpleName}" +
            " sync=${sync != null} durationView=${durationView != null} fieldAvailable=${responseField != null}")
    }
    private fun attach(activity: FragmentActivity) {
        if (host === activity) return
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        host = activity
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
        runtimeEvent("HOST_ATTACHED", "host=${activity.javaClass.simpleName}")
        fun scan(fm: FragmentManager) {
            fm.fragments.forEach { f ->
                f.view?.let { v -> observeSafely(f, v) }
                if (f.isAdded) scan(f.childFragmentManager)
            }
        }
        scan(activity.supportFragmentManager)
    }
    fun start() {
        running = true
        val client = app.baseClient
        prior = client.eventListenerFactory
        app.baseClient = client.newBuilder().eventListenerFactory(factory).build()
        application.registerActivityLifecycleCallbacks(this)
        val current: FragmentActivity? = CommonActivity.activity as? MainActivity
        runtimeEvent("START", "currentHost=${current != null} fieldAvailable=${responseField != null}")
        current?.takeUnless { it.isDestroyed || it.isFinishing }?.let(::attach)
        MetaTrace.log("DIAGNOSTICS", "event=START")
    }
    fun stop() {
        running = false
        detailActive = false
        application.unregisterActivityLifecycleCallbacks(this)
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        host = null
        seen.clear()
        val client = app.baseClient
        if (client.eventListenerFactory === factory) prior?.let {
            app.baseClient = client.newBuilder().eventListenerFactory(it).build()
        }
        MetaTrace.log("DIAGNOSTICS", "event=STOP")
    }
    override fun onActivityResumed(activity: Activity) { if (running && activity is MainActivity) attach(activity) }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) {
            host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
            host = null
            detailActive = false
        }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) {
        if (running && activity is MainActivity) attach(activity)
    }
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
