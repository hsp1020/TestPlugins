package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ExtractorSubtitleLink
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.*
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okio.buffer
import okio.source
import java.io.File
import java.io.RandomAccessFile
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/** Serve the same finished bytes to the native HEAD and subsequent range GET. */
internal object ElevateSubtitleDownloads {
    @Volatile private var context: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun handles(url: String) = ElevateSubtitleCacheHook.isLocal(url)

    /** Aliases are identities, not filenames. Both stock HTTP and explicit
     * downloads resolve the exact same existing cached file. */
    private suspend fun resolveAlias(ctx: Context, url: String): File {
        check(context != null && handles(url)) { "Subtitle download unavailable" }
        return ElevateSubtitleCacheHook.resolveAliasFile(ctx, url)
            ?.takeIf { it.isFile && it.length() > 0L } ?: throw IOException("Subtitle file unavailable")
    }

    data class Published(val url: String, val filename: String, val extension: String)

    class Snapshot internal constructor(private val file: File, val extension: String, private val mime: String) {
        fun publish(filename: String): Published =
            Published(Relay.publish(file, filename, mime), filename, extension)
        fun discard() = Relay.discard(file)
    }

    /** Resolve/download once at explicit download time, then snapshot the exact
     * bytes for native or external writers. Never infer a format from an alias,
     * release name, MIME header, or query string. */
    suspend fun prepare(ctx: Context, subtitle: SubtitleData): Snapshot = withContext(Dispatchers.IO) {
        val url = subtitle.getFixedUrl()
        val folder = File(ctx.cacheDir, "elevate-subtitle-relay").apply { mkdirs() }
        val file = Relay.begin(folder)
        var prepared = false
        try {
            val budget = SubtitleArchiveResolver.budget(folder)
            val reserve = SubtitleArchiveResolver.reserve(folder)
            val aliasFile = if (handles(url)) resolveAlias(ctx, url) else null
            val nameHint = aliasFile?.name ?: Uri.parse(url).lastPathSegment
            if (aliasFile != null) {
                aliasFile.inputStream().use { SubtitleArchiveResolver.copyInput(it, file, budget, reserve) }
            } else if (url.startsWith("file://", true) || url.startsWith("content://", true)) {
                val source = (if (url.startsWith("file://", true)) File(java.net.URI(url)).inputStream()
                    else ctx.contentResolver.openInputStream(Uri.parse(url)))
                    ?: throw IOException("Subtitle URI unavailable")
                source.use { SubtitleArchiveResolver.copyInput(it, file, budget, reserve) }
            } else {
                ElevateSubtitleLoader.readToFile(url, subtitle.headers, file, budget, reserve, null)
            }
            val format = SubtitleFormat.detect(file) ?: throw IOException("Unsupported subtitle format")
            val extension = format.extensionFor(nameHint)
            ensureActive()
            prepared = true
            Snapshot(file, extension, format.mimeType)
        } finally {
            if (!prepared) Relay.discard(file)
        }
    }

    // The host's downloadSubtitle helper hardcodes SRT/VTT. Reuse the real
    // host naming rules and writer, using the detected extension of the same payload.
    private fun namingMethod(name: String, vararg types: Class<*>) =
        DownloadFileManagement::class.java.declaredMethods.singleOrNull {
            it.name.substringBefore('$') == name && it.parameterTypes.contentEquals(types)
        }?.apply { isAccessible = true }

    private val localFileName by lazy { namingMethod("getFileName", Context::class.java,
        DownloadObjects.DownloadEpisodeMetadata::class.java) }
    private val localFolder by lazy { namingMethod("getFolder", TvType::class.java, String::class.java) }

    fun downloadSubtitle(ctx: Context, subtitle: SubtitleData,
                         meta: DownloadObjects.DownloadEpisodeMetadata): Boolean {
        val type = meta.type ?: return false
        val name = runCatching {
            localFileName?.invoke(DownloadFileManagement, ctx, meta) as? String
        }.getOrNull() ?: return false
        val folder = runCatching {
            localFolder?.invoke(DownloadFileManagement, type, meta.mainName) as? String
        }.getOrNull() ?: return false
        scope.launch {
            var payload: Published? = null
            try {
                val basename = "$name ${subtitle.name}"
                val snapshot = prepare(ctx, subtitle)
                val ready = try { snapshot.publish("$basename.${snapshot.extension}") }
                finally { snapshot.discard() }
                payload = ready
                ExternalDownloads.toast(ctx, ctx.getString(R.string.download_started))
                // The host moved its DownloadStatus type while retaining the suspend writer ABI.
                // Keep the result erased so resuming the coroutine never casts to either host version.
                val status: Any? = VideoDownloadManager.downloadThing(ctx.applicationContext,
                    ExtractorSubtitleLink(subtitle.name, ready.url, "", emptyMap()),
                    basename, folder, ready.extension, false, null,
                    createNotificationCallback = {}, minimumSize = 1L)
                if (status?.javaClass?.getMethod("getSuccess")?.invoke(status) != true)
                    throw IOException("Subtitle writer failed")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {

                ExternalDownloads.toast(ctx, "Cannot download subtitle")
            } catch (e: LinkageError) {

                ExternalDownloads.toast(ctx, "Cannot download subtitle")
            } finally { payload?.let { release(it.url) } }
        }
        return true
    }

    fun release(url: String) = Relay.release(url)

    private object Relay {
        private data class Payload(val file: File, val mimeType: String)
        private val files = mutableMapOf<String, Payload>()
        private val staged = mutableSetOf<File>()
        private var listener: ServerSocket? = null
        private val clients = java.util.concurrent.Semaphore(6)
        private val range = Regex("""bytes=(\d*)-(\d*)""", RegexOption.IGNORE_CASE)

        // A process death may leave a small orphan; sweep old snapshots only
        // when a new explicit request arrives, never on a polling loop.
        @Synchronized fun begin(folder: File): File {
            val active = files.values.map { it.file }.toSet() + staged
            val cutoff = System.currentTimeMillis() - 600_000L
            folder.listFiles()?.filter { it.name.startsWith("subtitle-") && it.name.endsWith(".tmp") &&
                it !in active && it.lastModified() < cutoff }?.forEach { it.delete() }
            return File.createTempFile("subtitle-", ".tmp", folder).also { staged += it }
        }

        @Synchronized fun discard(file: File) {
            if (staged.remove(file)) file.delete()
        }

        // Expiry starts only when a staged subtitle is actually handed off;
        // the oldest file in a large batch must not expire during preparation.
        @Synchronized fun publish(file: File, filename: String, mimeType: String): String {
            check(file in staged && file.isFile && file.length() > 0L)
            val server = listener ?: ServerSocket(0, 12, InetAddress.getByName("127.0.0.1")).also {
                listener = it
                scope.launch { accept(it) }
            }
            val token = java.util.UUID.randomUUID().toString()
            files[token] = Payload(file, mimeType)
            staged.remove(file)
            scope.launch {
                delay(600_000L)
                synchronized(this@Relay) {
                    remove(token)
                }
            }
            val name = java.net.URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
            return "http://127.0.0.1:${server.localPort}/$token/$name"
        }

        private fun remove(token: String) {
            files.remove(token)?.file?.delete()
            if (files.isEmpty()) closeListener()
        }

        @Synchronized fun release(url: String) {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return
            if (uri.host != "127.0.0.1" || uri.port != listener?.localPort) return
            remove(uri.rawPath.orEmpty().removePrefix("/").substringBefore('/'))
        }

        private fun closeListener() {
            files.values.forEach { it.file.delete() }
            files.clear()
            runCatching { listener?.close() }
            listener = null
        }

        @Synchronized fun close() {
            closeListener()
            staged.forEach { it.delete() }
            staged.clear()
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
                synchronized(this) { if (listener === server) closeListener() }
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
            fun reply(status: String, length: Long = 0, extra: String = "") {
                output.write(("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                    "Accept-Ranges: bytes\r\nContent-Length: $length\r\n$extra\r\n").toByteArray())
            }
            if (request.size != 3 || (request[0] != "HEAD" && request[0] != "GET"))
                return reply("405 Method Not Allowed")
            val token = request[1].removePrefix("/").substringBefore('/')
            val data = synchronized(this) { files[token] } ?: return reply("404 Not Found")
            val length = data.file.length()
            if (length <= 0L) return reply("404 Not Found")
            val part = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
            var first = 0L
            var last = length - 1L
            var extra = "Content-Type: ${data.mimeType}\r\n"
            if (part != null && request[0] == "GET") {
                fun invalid() = reply("416 Range Not Satisfiable", extra = "Content-Range: bytes */$length\r\n")
                val (from, to) = range.matchEntire(part)?.destructured ?: return invalid()
                if (from.isEmpty()) {
                    val suffix = to.toLongOrNull()?.takeIf { it > 0L } ?: return invalid()
                    first = (length - suffix).coerceAtLeast(0L)
                } else {
                    first = from.toLongOrNull() ?: return invalid()
                    if (to.isNotEmpty()) last = minOf(last, to.toLongOrNull() ?: return invalid())
                }
                if (first > last) return invalid()
                extra += "Content-Range: bytes $first-$last/$length\r\n"
            }
            // Open before committing the HTTP response so expiry cannot produce a
            // successful header with missing bytes. An open file survives unlink.
            if (request[0] == "HEAD") return reply("200 OK", length, extra)
            RandomAccessFile(data.file, "r").use { source ->
                reply(if (part != null) "206 Partial Content" else "200 OK", last - first + 1L, extra)
                source.seek(first)
                val buffer = ByteArray(8192)
                var remaining = last - first + 1L
                while (remaining > 0L) {
                    val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw IOException("Subtitle snapshot truncated")
                    output.write(buffer, 0, count)
                    remaining -= count
                }
            }
        }
    }

    private val guard = Interceptor { chain ->
        val request = chain.request()
        val url = request.url.toString()
        if (!handles(url)) return@Interceptor chain.proceed(request)
        val ctx = context ?: throw IOException("Local subtitles disabled")
        val file = try { runBlocking { resolveAlias(ctx, url) } }
        catch (e: Exception) { throw IOException("Local subtitle unavailable", e) }
        val mime = SubtitleFormat.detect(file)?.mimeType ?: "application/octet-stream"
        if (chain.call().isCanceled()) throw IOException("Cancelled")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Cache-Control", "no-store").header("Accept-Ranges", "none")
            .header("Content-Length", file.length().toString())
            .header("Content-Type", mime)
            .body(if (request.method == "HEAD") ByteArray(0).toResponseBody()
                else file.source().buffer().asResponseBody(mime.toMediaType(), file.length())).build()
    }

    fun start(ctx: Context) {
        context = ctx
        ElevateHttpCallHooks.set(this, null, guard)
    }

    fun stop() {
        context = null
        Relay.close()
        ElevateHttpCallHooks.set(this, null)
        if (app.baseClient.interceptors.any { it === guard })
            app.baseClient = app.baseClient.newBuilder().apply { interceptors().removeAll { it === guard } }.build()
        scope.coroutineContext.cancelChildren()
    }
}

