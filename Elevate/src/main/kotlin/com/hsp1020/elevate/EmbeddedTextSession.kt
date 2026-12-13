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
internal class EmbeddedTextSession {
    companion object {
        private val textTypes = setOf("application/x-subrip", "text/x-ssa", "text/vtt", "application/x-media3-cues")
        fun supports(sub: SubtitleData) = sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO &&
            sub.url.toIntOrNull() != null && sub.mimeType in textTypes
    }

    private data class Key(val source: String, val track: Int)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serial = Mutex()
    private val ready = mutableMapOf<Key, SubtitleData>()
    private val pending = mutableMapOf<Key, Deferred<SubtitleData>>()
    private val offsets = mutableMapOf<String, Long>()
    private var reader: MatroskaText? = null
    private var source: String? = null
    private var episode = -1
    private var enabled = false
    private var directory: File? = null
    var generation = 0
        private set

    private fun VideoLink.location() = first?.url ?: second?.uri?.toString()

    fun reset(vm: PlayerGeneratorViewModel?) {
        cancel()
        val urls = ready.values.mapTo(hashSetOf()) { it.url }
        if (vm != null && vm.state.subtitles.any { it.url in urls })
            vm.modifyState { set(subtitles.filterNot { it.url in urls }) }
        ready.clear()
        offsets.clear()
        source = null
        episode = -1
        val old = directory
        directory = null
        if (old != null) scope.launch(Dispatchers.IO) { old.deleteRecursively() }
    }

    private fun cancel() {
        generation++
        pending.values.toList().forEach { it.cancel() }
        pending.clear()
        reader = null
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
        cancel()
        if (enabled && ready.isNotEmpty()) {
            offsets[previous] = f.player.getSubtitleOffset()
            val offset = offsets[next] ?: 0L
            if (offsets[previous] != offset) runCatching { f.player.setSubtitleOffset(offset) }
            // Only expose extracted tracks belonging to other mirrors. Never retain a
            // stale embedded id, even when both mirrors use the same track numbers.
            val selected = f.player.getCurrentPreferredSubtitle()?.url
            val portable = ready.filter { (key, file) -> key.source != next || file.url == selected }.values
            val urls = ready.values.mapTo(hashSetOf()) { it.url }
            vm.modifyState { set(subtitles.filterNot { it.url in urls } + portable) }
        }
        return true
    }

    fun request(f: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData): Deferred<SubtitleData> {
        val ctx = f.requireContext().applicationContext
        val link = checkNotNull(ElevateHostAccess.currentLink(f))
        val uri = checkNotNull(link.location())
        require(episode == vm.state.instance && source == uri && supports(sub))
        val key = Key(uri, sub.url.toInt())
        ready[key]?.let {
            android.util.Log.i("ElevateMkvSub", "EXTRACT_CACHE track=${key.track}")
            return CompletableDeferred(it)
        }
        pending[key]?.let {
            android.util.Log.i("ElevateMkvSub", "EXTRACT_JOIN track=${key.track}")
            return it
        }
        check(ready.size + pending.size < 16)
        val dir = directory ?: File(ctx.cacheDir, "elevate-mkv/" + java.util.UUID.randomUUID()).also { directory = it }
        val epoch = generation
        val remote = link.first
        require(remote == null || remote.type == ExtractorLinkType.VIDEO)
        val label = remote?.name ?: link.second?.name.orEmpty()
        val task = scope.async {
            var stage = "index"
            android.util.Log.i("ElevateMkvSub", "EXTRACT_START track=${key.track} remote=${remote != null}")
            try {
                serial.withLock {
                    val native = checkNotNull(ElevateHostAccess.matroskaIndex(f.playerView?.player, uri, key.track)) {
                        "Native MKV subtitle index unavailable"
                    }
                    ensureActive()
                    check(epoch == generation && episode == vm.state.instance &&
                        ElevateHostAccess.currentLink(f)?.location() == uri)
                    android.util.Log.i("ElevateMkvSub", "INDEX_READY track=${key.track} codec=${native.codec} points=${native.points.size}")
                    stage = "blocks"
                    val extractor = if (remote == null) null else reader ?: run {
                        val request = Request.Builder().url(remote.url).apply {
                            app.defaultHeaders.forEach { (k, v) -> header(k, v) }
                            remote.getAllHeaders().forEach { (k, v) -> header(k, v) }
                        }.build()
                        MatroskaText.remote(app.baseClient, request).also { reader = it }
                    }
                    val file = withContext(Dispatchers.IO) {
                        val bytes = withTimeout(90000L) {
                            if (extractor != null) extractor.extract(key.track, native)
                            else local(ctx, uri, key.track, native)
                        }
                        ensureActive()
                        dir.mkdirs()
                        File.createTempFile("track-", ".srt", dir).apply { writeBytes(bytes) }
                    }
                    ensureActive()
                    check(epoch == generation && episode == vm.state.instance &&
                        ElevateHostAccess.currentLink(f)?.location() == uri)
                    android.util.Log.i("ElevateMkvSub", "EXTRACT_READY track=${key.track} bytes=${file.length()}")
                    val suffix = listOf(ctx.getString(R.string.subtitles_from_embedded), label, sub.url)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    sub.copy(url = Uri.fromFile(file).toString(), nameSuffix = suffix,
                        origin = SubtitleOrigin.DOWNLOADED_FILE, mimeType = "application/x-subrip",
                        headers = emptyMap()).also { ready[key] = it }
                }
            } catch (e: CancellationException) {
                android.util.Log.i("ElevateMkvSub", "EXTRACT_CANCEL track=${key.track} stage=$stage type=${e.javaClass.simpleName}")
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ElevateMkvSub", "EXTRACT_FAILED track=${key.track} stage=$stage type=${e.javaClass.simpleName}")
                throw e
            } catch (e: LinkageError) {
                android.util.Log.w("ElevateMkvSub", "EXTRACT_LINKAGE track=${key.track} stage=$stage type=${e.javaClass.simpleName}")
                // A failed optional extractor initialization must not crash playback
                // when a sync or translation coroutine awaits this shared task.
                throw IOException("Embedded subtitle extractor unavailable", e)
            } finally {
                if (generation == epoch) pending.remove(key)
            }
        }
        if (!task.isCompleted) pending[key] = task
        return task
    }

    private suspend fun local(ctx: Context, location: String, track: Int,
                              native: MatroskaText.TrackIndex): ByteArray {
        val uri = Uri.parse(location)
        require(uri.scheme == "file" || uri.scheme == "content")
        return checkNotNull(ctx.contentResolver.openFileDescriptor(uri, "r")).use { fd ->
            FileInputStream(fd.fileDescriptor).use { MatroskaText.local(it.channel).extract(track, native) }
        }
    }
}
