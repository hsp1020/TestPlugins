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
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import okhttp3.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    fun caller(skip: String = ""): String = Thread.currentThread().stackTrace.firstOrNull {
        val n = it.className
        n.startsWith("com.hsp1020.") && !n.contains("MetadataDiagnostics") &&
            !n.contains("MetaTrace") && !n.contains("ElevateHttpCallHooks") &&
            (skip.isEmpty() || !n.contains(skip))
    }?.let { "${it.className.substringAfterLast('.')}:${it.methodName}" } ?: "external"

    inline suspend fun <T> permit(gate: Semaphore, name: String, key: String, block: () -> T): T {
        val id = next()
        val queued = now()
        val available = gate.availablePermits
        log("QUEUE", "id=$id gate=$name key=$key event=WAIT available=$available")
        var entered = false
        try {
        return gate.withPermit {
            entered = true
            val acquired = now()
            log("QUEUE", "id=$id gate=$name key=$key event=ACQUIRED waitMs=${acquired - queued} available=${gate.availablePermits}")
            try { block() } finally {
                log("QUEUE", "id=$id gate=$name key=$key event=RELEASE holdMs=${now() - acquired}")
            }
        }
        } finally {
            if (!entered) log("QUEUE", "id=$id gate=$name key=$key event=WAIT_ABORTED waitMs=${now() - queued}")
        }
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
                (n.startsWith("com.hsp1020.") && !n.contains("MetadataDiagnostics") &&
                    !n.contains("ElevateHttpCallHooks") && !n.contains("MetaTrace")) ||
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
                    path.endsWith("/external_ids") -> "external_ids"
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
                // Detailed request data is restricted to the public PMDB ratings endpoint.
                NetworkTiming("host=${url.host} route=$route key=${url.toString().hashCode()} source=$source httpMethod=${call.request().method}",
                    url.host == "api.publicmetadb.com" && path == "/api/collections/ratings/records")
            }
        }
    }
    private class NetworkTiming(private val identity: String, private val pmdb: Boolean) : EventListener() {
        private fun pmdbEndpoint(url: HttpUrl) = url.host == "api.publicmetadb.com" &&
            url.encodedPath == "/api/collections/ratings/records"

        private fun pmdbUrl(url: HttpUrl): String {
            val allowed = setOf("page", "perPage", "skipTotal", "fields", "filter", "sort")
            return if (pmdbEndpoint(url) && url.username.isEmpty() && url.password.isEmpty() &&
                url.queryParameterNames.all { it in allowed }) url.toString()
            else "<redacted>"
        }
        private fun pmdbHeader(request: Request, name: String) =
            request.header(name)?.take(240) ?: "-"
        private fun pmdbHeader(response: Response, name: String) =
            response.header(name)?.take(240) ?: "-"
        private val id = MetaTrace.next()
        private var started = MetaTrace.now()
        private fun event(stage: String, extra: String = "") =
            MetaTrace.log("HTTP", "id=$id $identity event=$stage ms=${MetaTrace.now() - started} $extra")
        override fun callStart(call: Call) { started = MetaTrace.now(); event("START") }
        override fun dnsStart(call: Call, domainName: String) = event("DNS_START")
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            event("DNS_END", "addresses=${inetAddressList.size}")
            if (pmdb && domainName == "api.publicmetadb.com")
                MetaTrace.log("PMDB_DNS", "http=$id host=$domainName addresses=${inetAddressList.map { it.hostAddress }}")
        }
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = event("CONNECT_START")
        override fun secureConnectStart(call: Call) = event("TLS_START")
        override fun secureConnectEnd(call: Call, handshake: Handshake?) = event("TLS_END")
        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) =
            event("CONNECT_END", "protocol=$protocol")
        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) =
            event("CONNECT_FAIL", "error=${ioe.javaClass.simpleName}")
        override fun connectionAcquired(call: Call, connection: Connection) {
            event("CONNECTION_ACQUIRED")
            if (pmdb) {
                val route = connection.route()
                MetaTrace.log("PMDB_CONNECTION", "http=$id peer=${route.socketAddress.address?.hostAddress} port=${route.socketAddress.port} proxy=${route.proxy.type()} protocol=${connection.protocol()}")
            }
        }
        override fun requestHeadersStart(call: Call) = event("REQUEST_HEADERS")
        override fun requestHeadersEnd(call: Call, request: Request) {
            if (pmdb && pmdbEndpoint(request.url)) {
                MetaTrace.log("PMDB_REQUEST", "http=$id url=${pmdbUrl(request.url)} ua=${pmdbHeader(request, "User-Agent")} origin=${pmdbHeader(request, "Origin")} auth=${request.header("Authorization") != null} cookie=${request.header("Cookie") != null} proxyAuth=${request.header("Proxy-Authorization") != null} referer=${request.header("Referer") != null} cacheControl=${pmdbHeader(request, "Cache-Control")} encoding=${pmdbHeader(request, "Accept-Encoding")} etagPresent=${request.header("If-None-Match") != null}")
            }
        }
        override fun requestBodyEnd(call: Call, byteCount: Long) = event("REQUEST_BODY_END", "bytes=$byteCount")
        override fun responseHeadersStart(call: Call) = event("RESPONSE_HEADERS_START")
        override fun responseHeadersEnd(call: Call, response: Response) {
            event("RESPONSE_HEADERS_END", "code=${response.code} cache=${response.cacheResponse != null}")
            if (pmdb && pmdbEndpoint(response.request.url)) {
                MetaTrace.log("PMDB_RESPONSE", "http=$id code=${response.code} url=${pmdbUrl(response.request.url)} ray=${pmdbHeader(response, "CF-Ray")} cfCache=${pmdbHeader(response, "CF-Cache-Status")} age=${pmdbHeader(response, "Age")} vary=${pmdbHeader(response, "Vary")} date=${pmdbHeader(response, "Date")} cacheControl=${pmdbHeader(response, "Cache-Control")} encoding=${pmdbHeader(response, "Content-Encoding")} server=${pmdbHeader(response, "Server")} etagPresent=${response.header("ETag") != null}")
            }
        }
        override fun responseBodyStart(call: Call) = event("BODY_START")
        override fun responseBodyEnd(call: Call, byteCount: Long) = event("BODY_END", "bytes=$byteCount")
        override fun callEnd(call: Call) = event("END")
        override fun callFailed(call: Call, ioe: IOException) = event("FAIL", "error=${ioe.javaClass.simpleName} cancelled=${call.isCanceled()}")
    }
    private val seen = java.util.WeakHashMap<Fragment, View>()
    private val detachObservers = mutableMapOf<Fragment, () -> Unit>()
    private val callbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentCreated(fm: FragmentManager, f: Fragment, savedInstanceState: Bundle?) {
            if (detail(f)) MetaTrace.log("CORE_DETAIL", "screen=${System.identityHashCode(f)} event=CREATED")
        }
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) {
            observeSafely(f, v)
        }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            f.view?.let { v -> observeSafely(f, v) }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            detachObservers.remove(f)?.invoke()
            if (seen.remove(f) != null) MetaTrace.log("CORE_DETAIL", "screen=${System.identityHashCode(f)} event=DESTROY")
            detailActive = seen.isNotEmpty()
        }
    }
    private fun detail(f: Fragment): Boolean = f is ResultFragmentPhone || f is ResultFragmentTv
    private fun observeSafely(f: Fragment, v: View) {
        runCatching { observe(f, v) }.onFailure {
            MetaTrace.log("CORE_OBSERVER", "screen=${System.identityHashCode(f)} fragment=${f.javaClass.simpleName} error=${it.javaClass.simpleName} at=${it.stackTrace.firstOrNull()}")
            runCatching { detachObservers.remove(f)?.invoke() }
            seen.remove(f)
            detailActive = seen.isNotEmpty()
        }
    }
    private fun observe(f: Fragment, v: View) {
        if (!detail(f) || seen[f] === v) return
        val owner = f.viewLifecycleOwner.isolatedElevateOwner()
        val screen = System.identityHashCode(f)
        val started = MetaTrace.now()
        val model = ViewModelProvider(f)[ResultViewModel2::class.java]
        seen[f] = v
        detailActive = true
        var syncModel: SyncViewModel? = null
        detachObservers[f] = {
            model.page.removeObservers(owner)
            model.episodes.removeObservers(owner)
            model.recommendations.removeObservers(owner)
            model.trailers.removeObservers(owner)
            model.seasonSelections.removeObservers(owner)
            model.selectedSeasonIndex.removeObservers(owner)
            syncModel?.metadata?.removeObservers(owner)
            syncModel?.userData?.removeObservers(owner)
            syncModel?.synced?.removeObservers(owner)
        }
        var key = 0
        fun mark(stage: String, value: String, eventKey: Int = key) {
            if (running && seen[f] === v) MetaTrace.log("CORE_$stage", "screen=$screen key=$eventKey ms=${MetaTrace.now() - started} $value")
        }
        mark("DETAIL", "event=VIEW_CREATED")
        model.page.observe(owner) { value ->
            if (value is Resource.Success) key = value.value.url.hashCode()
            val actors = if (value is Resource.Success) value.value.actors?.size ?: 0 else 0
            val event = MetaTrace.next()
            val eventKey = key
            mark("PAGE", "event=VALUE update=$event state=${value?.javaClass?.simpleName} provider=${model.currentRepo?.api?.name} actors=$actors")
            if (value is Resource.Success) {
                v.post { if (f.view === v) mark("PAGE", "event=UI_POST update=$event", eventKey) }
                v.doOnPreDraw { if (f.view === v) mark("PAGE", "event=PRE_DRAW update=$event", eventKey) }
            }
        }
        model.episodes.observe(owner) { value ->
            val count = if (value is Resource.Success) value.value.size else 0
            val event = MetaTrace.next()
            val eventKey = key
            mark("EPISODES", "event=VALUE update=$event state=${value?.javaClass?.simpleName} count=$count")
            if (value is Resource.Success) {
                v.post { if (f.view === v) mark("EPISODES", "event=UI_POST update=$event count=$count", eventKey) }
                v.doOnPreDraw { if (f.view === v) mark("EPISODES", "event=PRE_DRAW update=$event count=$count", eventKey) }
            }
        }
        model.recommendations.observe(owner) { value -> mark("RECOMMENDATIONS", "count=${value?.size ?: 0}") }
        model.trailers.observe(owner) { value -> mark("TRAILERS", "count=${value?.size ?: 0}") }
        model.seasonSelections.observe(owner) { value -> mark("SEASONS", "count=${value?.size ?: 0}") }
        model.selectedSeasonIndex.observe(owner) { value -> mark("SEASON_SELECTED", "index=$value") }
        if (f is ResultFragmentPhone) {
            val sync = ViewModelProvider(f)[SyncViewModel::class.java]
            syncModel = sync
            sync.metadata.observe(owner) { mark("SYNC_METADATA", "state=${it?.javaClass?.simpleName}") }
            sync.userData.observe(owner) { mark("SYNC_USER", "state=${it?.javaClass?.simpleName}") }
            sync.synced.observe(owner) { mark("SYNC_PROVIDERS", "count=${it?.size ?: 0}") }
        }
    }
    private fun attach(activity: FragmentActivity) {
        if (host === activity) return
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        detachObservers.values.forEach { it() }
        detachObservers.clear()
        seen.clear()
        detailActive = false
        host = activity
        MetaTrace.log("CORE_HOST", "event=ATTACH activity=${activity.javaClass.simpleName}")
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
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
        (CommonActivity.activity as? FragmentActivity)?.let(::attach)
        MetaTrace.log("DIAGNOSTICS", "event=START")
    }
    fun stop() {
        running = false
        detailActive = false
        application.unregisterActivityLifecycleCallbacks(this)
        host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
        host = null
        detachObservers.values.forEach { it() }
        detachObservers.clear()
        seen.clear()
        val client = app.baseClient
        if (client.eventListenerFactory === factory) prior?.let {
            app.baseClient = client.newBuilder().eventListenerFactory(it).build()
        }
        MetaTrace.log("DIAGNOSTICS", "event=STOP")
    }
    override fun onActivityResumed(activity: Activity) { if (activity is FragmentActivity) attach(activity) }
    override fun onActivityDestroyed(activity: Activity) {
        if (host === activity) {
            host?.supportFragmentManager?.unregisterFragmentLifecycleCallbacks(callbacks)
            host = null
            detachObservers.values.forEach { it() }
            detachObservers.clear()
            seen.clear()
            detailActive = false
        }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
}
