package com.hsp1020

import okhttp3.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

// Temporary diagnostics for clients that may predate the Elevate hook.
internal object MetaTrace {
    private val sequence = java.util.concurrent.atomic.AtomicLong()
    fun now() = android.os.SystemClock.elapsedRealtime()
    fun next() = sequence.incrementAndGet()
    fun log(stage: String, fields: String = "") {
        android.util.Log.i("MetaTrace", "component=StremioC t=${now()} stage=$stage $fields")
    }
    fun caller(): String = Thread.currentThread().stackTrace.firstOrNull {
        val n = it.className
        n.startsWith("com.hsp1020.") && !n.contains("MetadataDiagnostics") &&
            !n.contains("MetaTrace") && !n.contains("ElevateHttpCallHooks")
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
private class MetaNetworkTiming(private val identity: String) : EventListener() {
    private val id = MetaTrace.next()
    private var started = MetaTrace.now()
    private var lastPhase = "START"
    private var phaseStart = started
    private fun event(stage: String, extra: String = "") {
        val now = MetaTrace.now()
        val phase = if (stage == "FAIL") " last=$lastPhase phaseMs=${now - phaseStart}" else ""
        lastPhase = stage
        phaseStart = now
        MetaTrace.log("HTTP", "id=$id $identity event=$stage ms=${now - started}$phase $extra")
    }
    override fun callStart(call: Call) { started = MetaTrace.now(); event("START") }
    override fun dnsStart(call: Call, domainName: String) = event("DNS_START")
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = event("DNS_END")
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = event("CONNECT_START")
    override fun secureConnectStart(call: Call) = event("TLS_START")
    override fun secureConnectEnd(call: Call, handshake: Handshake?) = event("TLS_END")
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) = event("CONNECT_END", "protocol=$protocol")
    override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) = event("CONNECT_FAIL", "error=${ioe.javaClass.simpleName}")
    override fun connectionAcquired(call: Call, connection: Connection) = event("CONNECTION_ACQUIRED")
    override fun requestHeadersStart(call: Call) = event("REQUEST_HEADERS")
    override fun responseHeadersStart(call: Call) = event("RESPONSE_HEADERS_START")
    override fun responseHeadersEnd(call: Call, response: Response) = event("RESPONSE_HEADERS_END", "code=${response.code} cache=${response.cacheResponse != null}")
    override fun responseBodyStart(call: Call) = event("BODY_START")
    override fun responseBodyEnd(call: Call, byteCount: Long) = event("BODY_END", "bytes=$byteCount")
    override fun callEnd(call: Call) = event("END")
    override fun callFailed(call: Call, ioe: IOException) = event("FAIL", "error=${ioe.javaClass.simpleName} cancelled=${call.isCanceled()}")
}
internal fun OkHttpClient.Builder.stremioMetaTiming(prior: EventListener.Factory, source: String) = apply {
    eventListenerFactory { call ->
        val previous = prior.create(call)
        val url = call.request().url
        val path = url.encodedPath
        val route = when {
            path.contains("/meta/") -> "meta"
            path.endsWith("/manifest.json") -> "manifest"
            path.contains("/season/") -> "season"
            path.contains("/recommendations") -> "recommendations"
            path.contains("/collection/") -> "collection"
            path.contains("/credits") -> "credits"
            path.contains("/images") -> "images"
            path.contains("/videos") -> "videos"
            path.contains("/find/") -> "find"
            url.host.contains("themoviedb") || url.host.contains("simkl") || url.host.contains("kitsu") ||
                url.host.contains("anilist") || url.host.contains("myanimelist") -> "other"
            source == "anime" -> "anime"
            else -> null
        }
        if (previous !== EventListener.NONE || route == null) previous
        else MetaNetworkTiming("host=${url.host} route=$route key=${url.toString().hashCode()} source=$source caller=${MetaTrace.caller()}")
    }
}
