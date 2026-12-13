package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** Main-thread ownership. A track number is only meaningful within one video source. */
internal class EmbeddedTextSession(private val onProgress: (String) -> Unit = {}) {
    companion object {
        private const val CACHE_MAX = 4 * 1024 * 1024
        private const val CACHE_TTL = 24 * 60 * 60 * 1000L
        private val diskLock = Any()

        // Include request identity and the complete native index, not just track number
        // or title. The hashed key contains no plaintext URL or credentials.
        private fun cacheKey(request: Request, track: Int, native: MatroskaText.TrackIndex): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                digest.update(bytes)
            }
            add("mkv-srt-v1")
            add(request.url.toString())
            val names = request.headers.names().sorted()
            add(names.size.toString())
            for (name in names) {
                add(name)
                val values = request.headers.values(name)
                add(values.size.toString())
                values.forEach(::add)
            }
            add(track.toString())
            add(native.codec)
            add(native.scale.toString())
            add(native.points.size.toString())
            for (point in native.points) {
                add("${point.time}:${point.cluster}:${point.relative}")
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }

        private fun readStored(ctx: Context, key: String): ByteArray? = synchronized(diskLock) {
            runCatching {
                val file = File(ctx.cacheDir, "elevate-mkv-srt/$key.srt")
                if (file.length() !in 1L..CACHE_MAX.toLong() ||
                    System.currentTimeMillis() - file.lastModified() !in 0L..CACHE_TTL) return@runCatching null
                file.readBytes().takeIf { it.isNotEmpty() && it.size <= CACHE_MAX }
            }.getOrNull()
        }

        private fun store(ctx: Context, key: String, bytes: ByteArray) = synchronized(diskLock) {
            runCatching {
                if (bytes.size !in 1..CACHE_MAX) return@runCatching
                val dir = File(ctx.cacheDir, "elevate-mkv-srt").apply { mkdirs() }
                val target = File(dir, "$key.srt")
                val temp = File.createTempFile("write-", ".tmp", dir)
                try {
                    temp.writeBytes(bytes)
                    check(temp.renameTo(target))
                } finally {
                    temp.delete()
                }
                var total = 0L
                val now = System.currentTimeMillis()
                for ((i, file) in dir.listFiles().orEmpty().filter { it.extension == "srt" }
                    .sortedByDescending { it.lastModified() }.withIndex()) {
                    total += file.length()
                    if (i >= 32 || total > 16L * 1024 * 1024 ||
                        now - file.lastModified() !in 0L..CACHE_TTL) file.delete()
                }
            }.onFailure {
                android.util.Log.w("ElevateMkvSub", "EXTRACT_DISK_WRITE_FAILED type=${it.javaClass.simpleName}")
            }
            Unit
        }

        private val textTypes = setOf("application/x-subrip", "text/x-ssa", "text/vtt", "application/x-media3-cues")
        fun supports(sub: SubtitleData) = sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO &&
            sub.url.toIntOrNull() != null && sub.mimeType in textTypes
    }

    private data class Key(val source: String, val track: Int)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private class Reader(val remote: MatroskaText?, val request: Request? = null) {
        val gate = Mutex()
    }
    private val rangeClient by lazy { MatroskaText.rangeClient(app.baseClient) }
    private val ready = mutableMapOf<Key, SubtitleData>()
    private val pending = mutableMapOf<Key, Deferred<SubtitleData>>()
    private val captured = mutableSetOf<Key>()
    private val progress = mutableMapOf<Key, Int>()
    private val offsets = mutableMapOf<String, Long>()
    private var reader: Reader? = null
    private var session = 0
    private var source: String? = null
    private var episode = -1
    private var enabled = false
    private var directory: File? = null
    var generation = 0
        private set

    private fun VideoLink.location() = first?.url ?: second?.uri?.toString()

    private fun notifyProgress(track: String) {
        runCatching { onProgress(track) }.onFailure {
            android.util.Log.w("ElevateMkvSub", "PROGRESS_UI_FAILED track=$track type=${it.javaClass.simpleName}")
        }
    }

    fun progressFor(track: String): Int? =
        source?.let { uri -> track.toIntOrNull()?.let { progress[Key(uri, it)] } }

    fun reset(vm: PlayerGeneratorViewModel?) {
        generation++
        session++
        val tasks = pending.values.toList()
        if (tasks.isNotEmpty()) android.util.Log.i("ElevateMkvSub", "SESSION_RESET tasks=${tasks.size}")
        pending.clear()
        captured.clear()
        progress.clear()
        tasks.forEach { it.cancel() }
        reader = null
        val urls = ready.values.mapTo(hashSetOf()) { it.url }
        ready.clear()
        offsets.clear()
        source = null
        episode = -1
        val old = directory
        directory = null
        if (vm != null && vm.state.subtitles.any { it.url in urls })
            vm.modifyState { set(subtitles.filterNot { it.url in urls }) }
        if (old != null) scope.launch(Dispatchers.IO) {
            tasks.joinAll()
            old.deleteRecursively()
        }
    }

    private fun publishPortable(f: GeneratorPlayer, vm: PlayerGeneratorViewModel) {
        if (!enabled || episode != vm.state.instance || ready.isEmpty()) return
        val selected = f.player.getCurrentPreferredSubtitle()?.url
        val portable = ready.filter { (key, file) -> key.source != source || file.url == selected }.values
        val urls = ready.values.mapTo(hashSetOf()) { it.url }
        val updated = vm.state.subtitles.filterNot { it.url in urls }.toSet() + portable
        if (updated != vm.state.subtitles) {
            vm.modifyState { set(updated) }
            android.util.Log.i("ElevateMkvSub", "PORTABLE_PUBLISH count=${portable.size} source=${source?.hashCode()}")
        }
    }

    fun bind(f: GeneratorPlayer, vm: PlayerGeneratorViewModel, manage: Boolean): Boolean {
        val next = ElevateHostAccess.currentLink(f)?.location() ?: return false
        if (episode != vm.state.instance || enabled != manage) {
            reset(vm)
            episode = vm.state.instance
            enabled = manage
        }
        val previous = source
        if (previous == next) return false
        source = next
        if (previous == null) return false
        generation++
        reader = null
        // A captured native index is independent of the old Media3 player. Retain
        // its original request and finish the extraction even after switching mirrors.
        val abandoned = pending.filterKeys { it !in captured }
        abandoned.keys.forEach { pending.remove(it) }
        abandoned.values.forEach { it.cancel() }
        android.util.Log.i("ElevateMkvSub", "SOURCE_SWITCH from=${previous.hashCode()} to=${next.hashCode()} retained=${pending.size} canceled=${abandoned.size}")
        if (enabled && ready.isNotEmpty()) {
            offsets[previous] = f.player.getSubtitleOffset()
            val offset = offsets[next] ?: 0L
            if (offsets[previous] != offset) runCatching { f.player.setSubtitleOffset(offset) }
            publishPortable(f, vm)
        }
        return true
    }

    fun request(f: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData): Deferred<SubtitleData> {
        val ctx = f.requireContext().applicationContext
        val link = checkNotNull(ElevateHostAccess.currentLink(f))
        val uri = checkNotNull(link.location())
        require(episode == vm.state.instance && source == uri && supports(sub)) { "source-or-track-invalid" }
        val key = Key(uri, sub.url.toInt())
        ready[key]?.let {
            android.util.Log.i("ElevateMkvSub", "EXTRACT_CACHE track=${key.track}")
            return CompletableDeferred(it)
        }
        pending[key]?.takeIf { it.isActive }?.let {
            android.util.Log.i("ElevateMkvSub", "EXTRACT_JOIN track=${key.track} source=${uri.hashCode()}")
            return it
        }
        check(ready.size + pending.size < 16) { "track-cache-limit" }
        val dir = directory ?: File(ctx.cacheDir, "elevate-mkv/" + java.util.UUID.randomUUID()).also { directory = it }
        val epoch = session
        val sourceGeneration = generation
        val remote = link.first
        require(remote == null || remote.type == ExtractorLinkType.VIDEO) { "not-progressive-video" }
        val label = remote?.name ?: link.second?.name.orEmpty()
        lateinit var task: Deferred<SubtitleData>
        task = scope.async(start = CoroutineStart.LAZY) {
            var stage = "index"
            val started = android.os.SystemClock.elapsedRealtime()
            val sourceId = uri.hashCode()
            android.util.Log.i("ElevateMkvSub", "EXTRACT_START track=${key.track} source=$sourceId remote=${remote != null}")
            try {
                val native = checkNotNull(ElevateHostAccess.matroskaIndex(f.playerView?.player, uri, key.track)) {
                    "Native MKV subtitle index unavailable"
                }
                ensureActive()
                check(epoch == session && sourceGeneration == generation && episode == vm.state.instance &&
                    ElevateHostAccess.currentLink(f)?.location() == uri) { "source-changed-before-index" }
                android.util.Log.i("ElevateMkvSub", "INDEX_READY track=${key.track} source=$sourceId codec=${native.codec} points=${native.points.size} ms=${android.os.SystemClock.elapsedRealtime() - started}")
                val sourceReader = reader ?: (if (remote == null) Reader(null) else {
                    val request = Request.Builder().url(remote.url).apply {
                        app.defaultHeaders.forEach { (k, v) -> header(k, v) }
                        remote.getAllHeaders().forEach { (k, v) -> header(k, v) }
                    }.build()
                    Reader(MatroskaText.remote(rangeClient, request) { ranges ->
                        ElevateHostAccess.cachedMkvRanges(uri, ranges)
                    }, request)
                }).also { reader = it }
                captured.add(key)
                progress[key] = 0
                if (source == uri) notifyProgress(sub.url)
                stage = "reader-gate"
                val gateStart = android.os.SystemClock.elapsedRealtime()
                sourceReader.gate.withLock {
                    android.util.Log.i("ElevateMkvSub", "READER_READY track=${key.track} source=$sourceId waitMs=${android.os.SystemClock.elapsedRealtime() - gateStart}")
                    stage = "blocks"
                    val file = withContext(Dispatchers.IO) {
                        val report: suspend (Int) -> Unit = { percent ->
                            withContext(Dispatchers.Main.immediate) {
                                if (epoch == session && pending[key] === task) {
                                    progress[key] = percent
                                    android.util.Log.i("ElevateMkvSub", "EXTRACT_PROGRESS track=${key.track} source=$sourceId percent=$percent")
                                    if (source == uri) notifyProgress(sub.url)
                                }
                            }
                        }
                        val diskKey = sourceReader.request?.let { cacheKey(it, key.track, native) }
                        val stored = diskKey?.let { readStored(ctx, it) }
                        val bytes = if (stored != null) {
                            android.util.Log.i("ElevateMkvSub", "EXTRACT_DISK_HIT track=${key.track} source=$sourceId bytes=${stored.size}")
                            report(100)
                            stored
                        } else {
                            if (diskKey != null) android.util.Log.i("ElevateMkvSub", "EXTRACT_DISK_MISS track=${key.track} source=$sourceId")
                            val extracted = withTimeoutOrNull(90000L) {
                                val extractor = sourceReader.remote
                                if (extractor != null) extractor.extract(key.track, native, report)
                                else local(ctx, uri, key.track, native, report)
                            } ?: throw IOException("extraction-timeout")
                            ensureActive()
                            diskKey?.let { store(ctx, it, extracted) }
                            extracted
                        }
                        ensureActive()
                        dir.mkdirs()
                        File.createTempFile("track-", ".srt", dir).apply { writeBytes(bytes) }
                    }
                    ensureActive()
                    check(epoch == session && episode == vm.state.instance) { "episode-changed" }
                    android.util.Log.i("ElevateMkvSub", "EXTRACT_READY track=${key.track} source=$sourceId bytes=${file.length()} ms=${android.os.SystemClock.elapsedRealtime() - started} portable=${source != uri}")
                    val suffix = listOf(ctx.getString(R.string.subtitles_from_embedded), label, sub.url)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    sub.copy(url = Uri.fromFile(file).toString(), nameSuffix = suffix,
                        origin = SubtitleOrigin.DOWNLOADED_FILE, mimeType = "application/x-subrip",
                        headers = emptyMap()).also {
                        ready[key] = it
                        if (source != uri) publishPortable(f, vm)
                    }
                }
            } catch (e: CancellationException) {
                android.util.Log.i("ElevateMkvSub", "EXTRACT_CANCEL track=${key.track} source=$sourceId stage=$stage type=${e.javaClass.simpleName}")
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ElevateMkvSub", "EXTRACT_FAILED track=${key.track} source=$sourceId stage=$stage type=${e.javaClass.simpleName} timeout=${e.message == "extraction-timeout"} origin=${e.stackTrace.firstOrNull { it.className.startsWith("com.hsp1020.elevate.") }?.let { "${it.fileName}:${it.lineNumber}" }}")
                throw e
            } catch (e: LinkageError) {
                android.util.Log.w("ElevateMkvSub", "EXTRACT_LINKAGE track=${key.track} source=$sourceId stage=$stage type=${e.javaClass.simpleName}")
                throw IOException("Embedded subtitle extractor unavailable", e)
            } finally {
                if (epoch == session && pending[key] === task) {
                    pending.remove(key)
                    captured.remove(key)
                    progress.remove(key)
                    if (source == uri) notifyProgress(sub.url)
                }
            }
        }
        pending[key] = task
        task.start()
        return task
    }

    private suspend fun local(ctx: Context, location: String, track: Int,
                              native: MatroskaText.TrackIndex, progress: suspend (Int) -> Unit): ByteArray {
        val uri = Uri.parse(location)
        require(uri.scheme == "file" || uri.scheme == "content")
        return checkNotNull(ctx.contentResolver.openFileDescriptor(uri, "r")).use { fd ->
            FileInputStream(fd.fileDescriptor).use { MatroskaText.local(it.channel).extract(track, native, progress) }
        }
    }
}
