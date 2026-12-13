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
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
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
        (context != null && subtitleRequestUrl(url).contains("/translate/") && ElevateSubMaker.isMakeUrl(url))

    // Only the selected track can share a progressive response. Never put it
    // into the completed-file cache used by the download manager.
    private class Playback(val url: String, @Volatile var response: Deferred<ElevateSubMaker.TranslationBody>) {
        val requestUrl = subtitleRequestUrl(url).toHttpUrlOrNull()
        val started = SystemClock.elapsedRealtime()
    }
    @Volatile private var playback: Playback? = null

    fun selectPlayback(url: String?) {
        val old = playback
        if (old?.url == url && old?.response?.isCancelled != true) return
        playback = null
        old?.response?.cancel()
        if (old != null || url != null) SubtitleSwitchDiagnostics.log("PLAYBACK_TRANSLATION_SELECTION",
            "old=${SubtitleSwitchDiagnostics.key(old?.url)} new=${SubtitleSwitchDiagnostics.key(url)}")
        if (url == null || context == null || !subtitleRequestUrl(url).contains("/translate/") || !ElevateSubMaker.isMakeUrl(url)) return
        SubtitleSwitchDiagnostics.log("PLAYBACK_TRANSLATION_START", "id=${SubtitleSwitchDiagnostics.key(url)}")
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
                SubtitleSwitchDiagnostics.log("PLAYBACK_TRANSLATION_JOIN", "id=${SubtitleSwitchDiagnostics.key(original)} initial=$initial")
                return response.await()
            }
        }
        SubtitleSwitchDiagnostics.log("PLAYBACK_TRANSLATION_REFRESH", "id=${SubtitleSwitchDiagnostics.key(original)} request=${SubtitleSwitchDiagnostics.key(url)}")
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
        check(context != null && handles(url)) { "Subtitle download unavailable" }
        if (ElevateSubMakerHook.isEmbedded(url)) return withContext(Dispatchers.IO) {
            val track = ElevateSubMakerHook.localTrack(ctx, url)
            SubtitleSwitchDiagnostics.log("DL_BYTES", "alias=${SubtitleSwitchDiagnostics.key(url)} resolved=${track != null} ${SubtitleSwitchDiagnostics.dlRow(track)}")
            if (track == null) throw IOException("Embedded subtitle expired")
            java.io.File(java.net.URI(track.url)).readBytes().also {
                SubtitleSwitchDiagnostics.log("DL_BYTES_READY", "alias=${SubtitleSwitchDiagnostics.key(url)} bytes=${it.size}")
                SubtitleSwitchDiagnostics.trPayload("DOWNLOAD_ORIGINAL", SubtitleSwitchDiagnostics.key(url), it,
                    "local=${SubtitleSwitchDiagnostics.key(track.url)}")
            }
        }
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

    // ADM and 1DM run in another process. Give them only an expiring, random
    // loopback URL for the completed bytes, never the addon token or headers.
    suspend fun externalUrl(ctx: Context, url: String, filename: String): String {
        val data = bytes(ctx, url)
        SubtitleSwitchDiagnostics.trPayload("DELIVERY_EXTERNAL", SubtitleSwitchDiagnostics.key(url), data)
        return Relay.publish(data, filename)
    }

    private object Relay {
        private val files = mutableMapOf<String, ByteArray>()
        private var listener: ServerSocket? = null
        private val clients = java.util.concurrent.Semaphore(6)
        private val range = Regex("""bytes=(\d*)-(\d*)""", RegexOption.IGNORE_CASE)

        @Synchronized fun publish(data: ByteArray, filename: String): String {
            check(context != null && data.isNotEmpty())
            check(files.values.sumOf { it.size } + data.size <= 32 * 1024 * 1024)
            val server = listener ?: ServerSocket(0, 12, InetAddress.getByName("127.0.0.1")).also {
                listener = it
                scope.launch { accept(it) }
            }
            val token = java.util.UUID.randomUUID().toString()
            files[token] = data
            scope.launch {
                delay(600_000L)
                synchronized(this@Relay) {
                    files.remove(token)
                    if (files.isEmpty()) close()
                }
            }
            val name = java.net.URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
            return "http://127.0.0.1:${server.localPort}/$token/$name"
        }

        @Synchronized fun close() {
            files.clear()
            runCatching { listener?.close() }
            listener = null
        }

        private fun accept(server: ServerSocket) {
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    if (!clients.tryAcquire()) {
                        socket.close()
                        continue
                    }
                    scope.launch {
                        val timeout = launch { delay(15_000L); socket.close() }
                        try {
                            socket.use { serve(it) }
                        } catch (_: IOException) {
                            // A probe or range request may be aborted by the downloader.
                        } finally {
                            timeout.cancel()
                        }
                    }.invokeOnCompletion {
                        runCatching { socket.close() }
                        clients.release()
                    }
                }
            } catch (_: IOException) {
                synchronized(this) { if (listener === server) close() }
            }
        }

        private fun serve(socket: Socket) {
            socket.soTimeout = 5000
            val input = socket.getInputStream().buffered()
            val headers = StringBuilder()
            while (headers.length < 16384) {
                val byte = input.read()
                if (byte < 0) return
                headers.append(byte.toChar())
                if (byte == 10 && headers.endsWith("\r\n\r\n")) break
            }
            if (!headers.endsWith("\r\n\r\n")) return
            val lines = headers.lines()
            val request = lines.first().split(' ')
            val output = socket.getOutputStream()
            fun reply(status: String, length: Int = 0, extra: String = "") {
                output.write(("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\nContent-Length: $length\r\n$extra\r\n").toByteArray())
            }
            if (request.size != 3 || (request[0] != "HEAD" && request[0] != "GET"))
                return reply("405 Method Not Allowed")
            val token = request[1].removePrefix("/").substringBefore('/')
            val data = synchronized(this) { files[token] } ?: return reply("404 Not Found")
            val part = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
            var first = 0
            var last = data.lastIndex
            var extra = "Content-Type: application/octet-stream\r\n"
            if (part != null && request[0] == "GET") {
                fun invalid() = reply("416 Range Not Satisfiable", extra = "Content-Range: bytes */${data.size}\r\n")
                val (from, to) = range.matchEntire(part)?.destructured ?: return invalid()
                if (from.isEmpty()) {
                    first = (data.size - (to.toIntOrNull() ?: return invalid())).coerceAtLeast(0)
                } else {
                    first = from.toIntOrNull() ?: return invalid()
                    if (to.isNotEmpty()) last = minOf(last.toLong(), to.toLongOrNull() ?: return invalid()).toInt()
                }
                if (first > last) return invalid()
                extra += "Content-Range: bytes $first-$last/${data.size}\r\n"
                reply("206 Partial Content", last - first + 1, extra)
            } else reply("200 OK", data.size, extra)
            if (request[0] == "GET") output.write(data, first, last - first + 1)
        }
    }

    private val guard = Interceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        val local = ElevateSubMakerHook.isLocal(url)
        if (local || request.url.encodedPath.contains("/translate/"))
            SubtitleSwitchDiagnostics.log("TRANSLATION_HTTP_INTERCEPT", "id=${SubtitleSwitchDiagnostics.key(url)} method=${request.method} local=$local internal=${request.tag(ElevateSubMaker::class.java) != null}")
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
        if (request.method == "GET") SubtitleSwitchDiagnostics.trPayload("DELIVERY_HTTP",
            SubtitleSwitchDiagnostics.key(url), data, "local=$local")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Cache-Control", "no-store").header("Accept-Ranges", "none")
            .header("Content-Length", data.size.toString())
            .header("Content-Type", ElevateSubMaker.subtitleMime(data))
            .body((if (request.method == "HEAD") ByteArray(0) else data).toResponseBody()).build()
    }

    fun start(ctx: Context) {
        context = ctx
        ElevateHttpCallHooks.set(this, ::record, guard)
    }

    fun stop() {
        selectPlayback(null)
        context = null
        Relay.close()
        ElevateHttpCallHooks.set(this, null)
        if (app.baseClient.interceptors.any { it === guard })
            app.baseClient = app.baseClient.newBuilder().apply { interceptors().removeAll { it === guard } }.build()
        scope.coroutineContext.cancelChildren()
        ready.evictAll()
        downloads.clear()
    }
}
