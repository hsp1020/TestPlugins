package com.hsp1020.elevate

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap

/** Serve the same finished bytes to the native HEAD and subsequent range GET. */
internal object ElevateSubMakerDownloads {
    @Volatile private var context: Context? = null
    private val downloads = Collections.synchronizedMap(WeakHashMap<Call, Boolean>())
    private val pending = mutableMapOf<String, Deferred<ByteArray>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = object : LruCache<String, Pair<Long, ByteArray>>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Pair<Long, ByteArray>) = value.second.size
    }

    fun handles(url: String) = ElevateSubMakerHook.isLocal(url) ||
        (context != null && url.contains("/translate/") && ElevateSubMaker.isMakeUrl(url))

    // Only the selected track can share a progressive response. Never put it
    // into the completed-file cache used by the download manager.
    private class Playback(val url: String, @Volatile var response: Deferred<ElevateSubMaker.TranslationBody>) {
        val requestUrl = url.toHttpUrlOrNull()
        val started = SystemClock.elapsedRealtime()
    }
    @Volatile private var playback: Playback? = null

    fun selectPlayback(url: String?) {
        val old = playback
        if (old?.url == url && old?.response?.isCancelled != true) return
        playback = null
        old?.response?.cancel()
        if (url == null || context == null || !url.contains("/translate/") || !ElevateSubMaker.isMakeUrl(url)) return
        val first = scope.async(start = CoroutineStart.LAZY) { ElevateSubMaker.fetchTranslation(url) }
        playback = Playback(url, first)
        first.start()
    }

    suspend fun refreshPlayback(original: String, url: String, initial: Boolean): ElevateSubMaker.TranslationBody {
        val active = playback?.takeIf { it.url == original }
        if (active != null) {
            val response = active.response
            if (!response.isCancelled && (!response.isCompleted ||
                    (initial && SystemClock.elapsedRealtime() - active.started < ElevateSubMaker.TRANSLATE_INTERVAL))) {
                return response.await()
            }
        }
        return ElevateSubMaker.fetchTranslation(url).also { active?.response = CompletableDeferred(it) }
    }

    private fun record(call: Call) {
        val req = call.request()
        if (req.method != "GET" && req.method != "HEAD") return
        val url = req.url
        if (!url.encodedPath.contains("/translate/") || !handles(url.toString())) return
        // NiceHttp creates the call on the caller thread, before dispatching it to OkHttp.
        val manager = VideoDownloadManager::class.java.name
        if (Thread.currentThread().stackTrace.any {
                it.className == manager || it.className.startsWith(manager + "$")
            }) downloads[call] = true
    }

    suspend fun bytes(ctx: Context, url: String): ByteArray {
        check(context != null && handles(url)) { "SubMaker disabled" }
        if (ElevateSubMakerHook.isLocal(url)) check(ElevateSubMaker.translationEnabled(ctx))
        val task = synchronized(pending) {
            ready.get(url)?.takeIf { SystemClock.elapsedRealtime() - it.first < 60_000L }?.let { return it.second }
            pending.getOrPut(url) {
                scope.async(start = CoroutineStart.LAZY) {
                    val sub = if (ElevateSubMakerHook.isLocal(url))
                        ElevateSubMakerHook.localTrack(ctx, url) ?: throw IOException("Translation expired")
                    else SubtitleData("", "", url, SubtitleOrigin.URL, "application/x-subrip", emptyMap(), null)
                    ElevateSubMaker.completedBytes(ctx, sub).also {
                        ready.put(url, SystemClock.elapsedRealtime() to it)
                    }
                }
            }
        }
        try { return task.await() }
        finally { synchronized(pending) { if (pending[url] === task) pending.remove(url) } }
    }

    private val guard = Interceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        val local = ElevateSubMakerHook.isLocal(url)
        val data = if (local || downloads.remove(chain.call()) == true) {
            val ctx = context ?: throw IOException("SubMaker disabled")
            try { runBlocking { bytes(ctx, url) } }
            catch (e: Exception) { throw IOException("SubMaker translation unavailable", e) }
        } else {
            val active = playback
            if (active == null || request.method != "GET" || request.url != active.requestUrl ||
                request.tag(ElevateSubMaker::class.java) != null) return@Interceptor chain.proceed(request)
            // Media3 can arrive before the first response. Join it without
            // blocking cancellation of an abandoned player load.
            try {
                runBlocking {
                    while (!active.response.isCompleted) {
                        if (chain.call().isCanceled()) throw IOException("Cancelled")
                        withTimeoutOrNull(250L) { active.response.join() }
                    }
                    active.response.await().bytes
                }
            } catch (e: Exception) {
                if (chain.call().isCanceled() || playback !== active) throw IOException("Cancelled", e)
                return@Interceptor chain.proceed(request)
            }
        }
        if (chain.call().isCanceled()) throw IOException("Cancelled")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Cache-Control", "no-store").header("Accept-Ranges", "none")
            .header("Content-Length", data.size.toString())
            .body((if (request.method == "HEAD") ByteArray(0) else data).toResponseBody()).build()
    }

    fun start(ctx: Context) {
        context = ctx
        ElevateHttpCallHooks.set(this, ::record, guard)
    }

    fun stop() {
        selectPlayback(null)
        context = null
        ElevateHttpCallHooks.set(this, null)
        if (app.baseClient.interceptors.any { it === guard })
            app.baseClient = app.baseClient.newBuilder().apply { interceptors().removeAll { it === guard } }.build()
        scope.coroutineContext.cancelChildren()
        ready.evictAll()
        downloads.clear()
    }
}
