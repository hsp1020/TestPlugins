package com.anilife

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal object AnilifeProxyExtractor {
    private const val TRACE = "AnilifePlaybackTrace"
    private val manifestPattern = Regex("""https?://[^\s]+\.m3u8(?:\?[^\s]*)?$""", RegexOption.IGNORE_CASE)
    private val subtitlePattern = Regex("""https?://[^\s]+\.(?:vtt|srt)(?:\?[^\s]*)?$""", RegexOption.IGNORE_CASE)
    private val embedPattern = Regex(
        """^https?://(?:[a-z0-9-]+\.)*poorcdn\.com/v/e/[^/?#]+/c\.html(?:[?#].*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val uriAttribute = Regex("""\bURI="([^"]+)"""")
    private val lock = Any()
    private var server: PlaylistServer? = null

    suspend fun extract(
        episodeUrl: String, mainUrl: String, userAgent: String, headers: Map<String, String>,
        isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val start = android.os.SystemClock.elapsedRealtime()
        fun trace(stage: String, detail: String = "") {
            android.util.Log.i(TRACE, "attempt=$start stage=$stage ms=${android.os.SystemClock.elapsedRealtime() - start} $detail")
        }
        trace("START", "casting=$isCasting")
        val embedSeen = AtomicBoolean(false)
        return try {
            trace("WEBVIEW_START", "timeoutMs=18000")
            val (match, subtitleRequests) = WebViewResolver(
                manifestPattern,
                additionalUrls = listOf(subtitlePattern, embedPattern),
                userAgent = userAgent, useOkhttp = false, timeout = 18000L
            ).resolveUsingWebView(episodeUrl, headers = headers, requestCallBack = { request ->
                if (embedPattern.matches(request.url.toString()) && embedSeen.compareAndSet(false, true)) {
                    trace("EMBED_REQUEST")
                }
                false
            })
            val subtitles = subtitleRequests.filter {
                it.url.encodedPath.endsWith(".vtt", true) || it.url.encodedPath.endsWith(".srt", true)
            }.distinctBy { it.url.toString() }
            trace("WEBVIEW_END", "embedRequest=${embedSeen.get()} hlsRequest=${match != null} subtitles=${subtitles.size}")
            subtitles.forEach { request ->
                subtitleCallback(newSubtitleFile("Korean", request.url.toString()) {
                    this.headers = request.headers.toMap()
                })
            }
            if (match == null) return false

            val original = match.url.toString()
            val referer = "$mainUrl/"
            val playbackHeaders = match.headers.toMap() + ("Referer" to referer)
            val local = try {
                if (isCasting) null else standardPlaylist(original, playbackHeaders)?.let { playlist ->
                    synchronized(lock) {
                        val active = server?.takeIf { it.running } ?: PlaylistServer.open()?.also { server = it }
                        active?.publish(playlist)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
            trace(if (local != null) "PROXY_READY" else "DIRECT_HLS")
            callback(newExtractorLink("Anilife", "Anilife", local ?: original, ExtractorLinkType.M3U8) {
                this.referer = referer
                this.headers = playbackHeaders
            })
            trace("LINK_EMITTED")
            true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            trace("LINK_ERROR", "type=${e.javaClass.simpleName}")
            false
        }
    }

    // Only static, unencrypted media playlists are eligible. Master, live, and
    // encrypted playlists retain the original native playback path.
    private suspend fun standardPlaylist(url: String, headers: Map<String, String>): String? {
        return try {
            val response = app.get(url, headers = headers, timeout = 5L)
            if (!response.isSuccessful) return null
            val text = response.text
            if (text.length > 512 * 1024) return null
            normalizePlaylist(text, response.url)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    internal fun normalizePlaylist(text: String, base: String): String? {
        val lines = text.trimStart('\uFEFF').lines().map { it.trim() }
        if (lines.firstOrNull() != "#EXTM3U" || "#EXT-X-ENDLIST" !in lines ||
            lines.none { it.startsWith("#EXTINF:") } ||
            lines.any {
                it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:") ||
                    it.startsWith("#EXT-X-STREAM-INF:") || it.startsWith("#EXT-X-DEFINE:")
            }) return null
        val baseUri = try { URI(base) } catch (_: Exception) { return null }
        fun absolute(value: String): String {
            val uri = baseUri.resolve(value)
            require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
            require(uri.host != null)
            return uri.toString()
        }
        return try {
            lines.joinToString("\n", postfix = "\n") { line ->
                when {
                    line.isBlank() -> line
                    !line.startsWith("#") -> absolute(line)
                    else -> uriAttribute.replace(line) { match ->
                        "URI=\"${absolute(match.groupValues[1])}\""
                    }
                }
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun stop() = synchronized(lock) {
        server?.close()
        server = null
    }

    private class PlaylistServer(private val socket: ServerSocket) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val playlists = LinkedHashMap<String, ByteArray>()
        val running get() = !socket.isClosed

        init {
            scope.launch {
                try {
                    while (running) {
                        val client = socket.accept()
                        launch { serve(client) }
                    }
                } catch (_: java.io.IOException) {
                    close()
                }
            }
        }

        fun publish(playlist: String): String? = synchronized(playlists) {
            if (!running) return@synchronized null
            val id = UUID.randomUUID().toString()
            playlists[id] = playlist.toByteArray(Charsets.UTF_8)
            while (playlists.size > 16) playlists.remove(playlists.keys.first())
            "http://127.0.0.1:${socket.localPort}/$id/playlist.m3u8"
        }

        fun close() {
            try { socket.close() } catch (_: java.io.IOException) {}
            scope.cancel()
            synchronized(playlists) { playlists.clear() }
        }

        private fun serve(client: Socket) {
            client.use {
                try {
                    it.soTimeout = 2000
                    val reader = it.getInputStream().bufferedReader()
                    val request = reader.readLine()?.split(' ') ?: return
                    if (request.size != 3 || request[0] !in listOf("GET", "HEAD")) return
                    var finished = false
                    for (i in 0 until 64) {
                        if (reader.readLine().isNullOrEmpty()) {
                            finished = true
                            break
                        }
                    }
                    if (!finished) return
                    val path = request[1].split('/')
                    val body = if (path.size == 3 && path[2] == "playlist.m3u8") {
                        synchronized(playlists) { playlists[path[1]] }
                    } else null
                    val status = if (body != null) "200 OK" else "404 Not Found"
                    val out = it.getOutputStream()
                    out.write(("HTTP/1.1 $status\r\nContent-Type: application/vnd.apple.mpegurl\r\n" +
                        "Cache-Control: no-store\r\nContent-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII))
                    if (request[0] == "GET" && body != null) out.write(body)
                    out.flush()
                } catch (_: java.io.IOException) {}
            }
        }

        companion object {
            fun open(): PlaylistServer? = try {
                PlaylistServer(ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")))
            } catch (_: java.io.IOException) {
                null
            }
        }
    }
}
