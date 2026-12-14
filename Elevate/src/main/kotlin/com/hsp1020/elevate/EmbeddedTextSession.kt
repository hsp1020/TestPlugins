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
        private const val CACHE_TTL = 3 * 60 * 60 * 1000L
        private val diskLock = Any()

        // Include request identity and the complete native index, not just track number
        // or title. The hashed key contains no plaintext URL or credentials.
        private fun cacheKey(request: Request, track: Int, native: EmbeddedTextIndex): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                digest.update(bytes)
            }
            add(when (native) {
                is MatroskaText.TrackIndex -> if (native.ass) "mkv-ass-v2" else "mkv-srt-v1"
                is Mp4Text.Index -> "mp4-srt-v1"
            })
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
            when (native) {
                is MatroskaText.TrackIndex -> {
                    add(native.codec)
                    native.codecPrivate?.let {
                        add(it.size.toString())
                        digest.update(it)
                    }
                    add(native.scale.toString())
                    add(native.points.size.toString())
                    for (point in native.points) {
                        add("${point.time}:${point.cluster}:${point.relative}")
                    }
                }
                is Mp4Text.Index -> {
                    add(native.codec)
                    add(native.subsampleOffsetUs.toString())
                    add(native.initializationData.size.toString())
                    for (bytes in native.initializationData) {
                        add(bytes.size.toString())
                        digest.update(bytes)
                    }
                    add(native.samples.size.toString())
                    for (sample in native.samples)
                        add("${sample.startUs}:${sample.endUs}:${sample.offset}:${sample.size}")
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }

        // Share the exact extraction cache file with the episode download index.
        fun cachedFile(ctx: Context, key: String, extension: String): File? {
            if (key.length != 64 || key.any { it !in '0'..'9' && it !in 'a'..'f' } ||
                extension !in setOf("srt", "ass", "ssa")) return null
            val file = File(ctx.cacheDir, "elevate-mkv-srt/$key.$extension")
            return file.takeIf { it.isFile && it.length() in 1L..CACHE_MAX.toLong() &&
                System.currentTimeMillis() - it.lastModified() in 0L..CACHE_TTL }
        }

        private fun readStored(ctx: Context, key: String, extension: String): ByteArray? = synchronized(diskLock) {
            runCatching {
                cachedFile(ctx, key, extension)?.readBytes()?.takeIf { it.isNotEmpty() && it.size <= CACHE_MAX }
            }.getOrNull()
        }

        private fun store(ctx: Context, key: String, extension: String, bytes: ByteArray) = synchronized(diskLock) {
            runCatching {
                if (bytes.size !in 1..CACHE_MAX) return@runCatching
                val dir = File(ctx.cacheDir, "elevate-mkv-srt").apply { mkdirs() }
                val target = File(dir, "$key.$extension")
                val temp = File.createTempFile("write-", ".tmp", dir)
                try {
                    temp.writeBytes(bytes)
                    check(temp.renameTo(target))
                } finally {
                    temp.delete()
                }
                var total = 0L
                val now = System.currentTimeMillis()
                for ((i, file) in dir.listFiles().orEmpty().filter { it.extension in setOf("srt", "ass", "ssa") }
                    .sortedByDescending { it.lastModified() }.withIndex()) {
                    total += file.length()
                    if (i >= 32 || total > 16L * 1024 * 1024 ||
                        now - file.lastModified() !in 0L..CACHE_TTL) file.delete()
                }
            }
            Unit
        }

        private val textTypes = setOf("application/x-subrip", "text/x-ssa", "text/vtt",
            "application/x-quicktime-tx3g", "application/x-mp4-vtt", "application/ttml+xml")
        internal fun originalMime(format: androidx.media3.common.Format?): String? =
            if (format?.sampleMimeType == "application/x-media3-cues") format.codecs else format?.sampleMimeType

        fun supports(sub: SubtitleData, player: androidx.media3.common.Player?): Boolean {
            if (sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO || sub.url.toIntOrNull() == null) return false
            val format = SubtitleLanguageNormalizer.textTracks(player?.currentTracks)[sub.url]
                ?.let { (group, i) -> group.getTrackFormat(i) }
            val mime = originalMime(format) ?: sub.mimeType
            return mime in textTypes
        }
    }

    private data class Key(val source: String, val track: Int)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private class Reader(val remote: MatroskaText?, val request: Request? = null) {
        val gate = Mutex()
    }
    private val rangeClient by lazy { MatroskaText.rangeClient(app.baseClient) }
    private val ready = LinkedHashMap<Key, SubtitleData>(16, 0.75f, true)
    private var indexEvent: CompletableDeferred<Unit>? = null
    private val translationUsers = mutableMapOf<Deferred<SubtitleData>, Int>()
    private val translationOnly = mutableSetOf<Deferred<SubtitleData>>()
    private var managingOffsets = false
    private val pending = mutableMapOf<Key, Deferred<SubtitleData>>()
    private val captured = mutableSetOf<Key>()
    private val progress = mutableMapOf<Key, Int>()
    private val offsets = mutableMapOf<String, Long>()
    private var reader: Reader? = null
    private var session = 0
    var source: String? = null
        private set
    private var episode = -1
    private var enabled = false
    private var directory: File? = null
    var generation = 0
        private set

    private fun VideoLink.location() = first?.url ?: second?.uri?.toString()

    private fun notifyProgress(track: String) {
        runCatching { onProgress(track) }
    }

    fun progressFor(track: String): Int? =
        source?.let { uri -> track.toIntOrNull()?.let { progress[Key(uri, it)] } }

    fun reset(vm: PlayerGeneratorViewModel?) {
        generation++
        session++
        val tasks = pending.values.toList()
        if (tasks.isNotEmpty()) SubtitleSwitchDiagnostics.log("MKV_SESSION_RESET",
            "instance=$episode reason=session-reset canceled=${pending.keys.joinToString(",") { "${SubtitleSwitchDiagnostics.key(it.source)}:${it.track}" }}")
        pending.clear()
        indexEvent = null
        translationOnly.clear()
        translationUsers.clear()
        managingOffsets = false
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

    // Only reuse an extraction whose native index belongs to the outgoing mirror.
    fun portableSelection(track: String?): Deferred<SubtitleData>? {
        val key = Key(source ?: return null, track?.toIntOrNull() ?: return null)
        return ready[key]?.let { CompletableDeferred(it) }
            ?: pending[key]?.takeIf { key in captured }
    }

    fun willChange(f: GeneratorPlayer, vm: PlayerGeneratorViewModel, manage: Boolean): Boolean {
        val next = ElevateHostAccess.currentLink(f)?.location() ?: return false
        return episode == vm.state.instance && enabled == manage && source != null && source != next
    }

    private fun publishPortable(f: GeneratorPlayer, vm: PlayerGeneratorViewModel) {
        if (!enabled || episode != vm.state.instance || ready.isEmpty()) return
        val selected = f.player.getCurrentPreferredSubtitle()?.url
        val portable = ready.filter { (key, file) -> key.source != source || file.url == selected }.values
        val urls = ready.values.mapTo(hashSetOf()) { it.url }
        val updated = vm.state.subtitles.filterNot { it.url in urls }.toSet() + portable
        if (updated != vm.state.subtitles) {
            vm.modifyState { set(updated) }
            SubtitleSwitchDiagnostics.log("MKV_PORTABLE_PUBLISH",
                "instance=$episode generation=$generation files=${portable.joinToString(",") { SubtitleSwitchDiagnostics.key(it.url) }}")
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
        SubtitleSwitchDiagnostics.log("MKV_SOURCE_SWITCH",
            "instance=$episode generation=$generation from=${SubtitleSwitchDiagnostics.key(previous)} to=${SubtitleSwitchDiagnostics.key(next)} " +
                "retained=${pending.keys.joinToString(",") { "${SubtitleSwitchDiagnostics.key(it.source)}:${it.track}" }} " +
                "canceledBeforeIndex=${abandoned.keys.joinToString(",") { "${SubtitleSwitchDiagnostics.key(it.source)}:${it.track}" }}")
        if (enabled && managingOffsets) {
            offsets[previous] = f.player.getSubtitleOffset()
            val offset = offsets[next] ?: 0L
            if (offsets[previous] != offset) runCatching { f.player.setSubtitleOffset(offset) }
            publishPortable(f, vm)
        }
        return true
    }

    fun onIndexEvent() {
        val event = indexEvent ?: return
        indexEvent = null
        event.complete(Unit)
    }

    private suspend fun index(f: GeneratorPlayer, key: Key): EmbeddedTextIndex {
        // Arm before posting to playbackLooper so a concurrent track event isn't lost.
        val signal = indexEvent ?: CompletableDeferred<Unit>().also { indexEvent = it }
        suspend fun read() = checkNotNull(ElevateHostAccess.embeddedIndex(
            f.playerView?.player, key.source, key.track)) { "Native embedded subtitle index unavailable" }
        return try {
            read()
        } catch (pending: ElevateHostAccess.IndexPending) {
            SubtitleSwitchDiagnostics.log("MKV_INDEX_WAIT", "track=${key.track} generation=$generation")
            if (withTimeoutOrNull(10_000L) { signal.await() } == null) throw pending
            read()
        }
    }

    fun cancelWaitingExcept(url: String?) {
        pending.filterKeys { it.source == source && it !in captured && it.track.toString() != url }
            .values.filterNot { it in translationUsers }.forEach { it.cancel() }
    }

    suspend fun translationSource(f: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData,
                                  analysisOnly: Boolean = false): SubtitleData {
        val work = request(f, vm, sub, translation = true, analysisOnly = analysisOnly)
        translationUsers[work] = (translationUsers[work] ?: 0) + 1
        try {
            return work.await()
        } finally {
            // A manual selection or sync request may have joined the same extraction.
            val count = translationUsers[work] ?: 0
            if (count > 1) translationUsers[work] = count - 1
            else {
                translationUsers.remove(work)
                // A captured outgoing-mirror extraction remains portable. Keep
                // the existing cancellation policy for the current mirror.
                if (translationOnly.remove(work) && work.isActive &&
                    pending.none { (key, value) -> value === work && key in captured && key.source != source }) work.cancel()
            }
        }
    }

    private fun makeRoom(f: GeneratorPlayer, vm: PlayerGeneratorViewModel) {
        if (ready.size + pending.size < 16) return
        val playing = f.player.getCurrentPreferredSubtitle()?.url
        val chosen = SubtitleLanguageNormalizer.manualChoice(f, episode)?.subtitle?.url
        val oldest = ready.entries.firstOrNull { (key, file) ->
            file.url != playing && file.url != chosen &&
                (key.source != source || (key.track.toString() != playing && key.track.toString() != chosen))
        } ?: error("track-cache-busy")
        val url = oldest.value.url
        ready.remove(oldest.key)
        if (vm.state.subtitles.any { it.url == url })
            vm.modifyState { set(subtitles.filterNot { it.url == url }) }
        // Keep the file until session cleanup if a decoder still holds its URI.
    }

    fun request(f: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData,
                translation: Boolean = false, analysisOnly: Boolean = false): Deferred<SubtitleData> {
        val ctx = f.requireContext().applicationContext
        val link = checkNotNull(ElevateHostAccess.currentLink(f))
        val uri = checkNotNull(link.location())
        require(episode == vm.state.instance && source == uri && supports(sub, f.playerView?.player)) { "source-or-track-invalid" }
        val key = Key(uri, sub.url.toInt())
        if (enabled && !analysisOnly) managingOffsets = true
        ready[key]?.let {
            SubtitleSwitchDiagnostics.log("MKV_HIT", "track=${key.track} source=session")
            return CompletableDeferred(it)
        }
        pending[key]?.takeIf { it.isActive }?.let {
            SubtitleSwitchDiagnostics.log("MKV_HIT", "track=${key.track} source=inflight")
            if (!translation) translationOnly.remove(it)
            return it
        }
        val dir = directory ?: File(ctx.cacheDir, "elevate-mkv/" + java.util.UUID.randomUUID()).also { directory = it }
        val epoch = session
        val sourceGeneration = generation
        val remote = link.first
        require(remote == null || remote.type == ExtractorLinkType.VIDEO) { "not-progressive-video" }
        makeRoom(f, vm)
        val label = remote?.name ?: link.second?.name.orEmpty()
        val media = if (enabled) ElevateSubtitleCacheHook.mediaKey(ctx, vm) else null
        lateinit var task: Deferred<SubtitleData>
        task = scope.async(start = CoroutineStart.LAZY) {
            val start = System.nanoTime()
            fun elapsed() = (System.nanoTime() - start) / 1_000_000L
            val id = "track=${key.track} generation=$sourceGeneration source=${SubtitleSwitchDiagnostics.key(key.source)}"
            var stage = "index"
            try {
                val native = index(f, key)
                val indexMs = elapsed()
                stage = "queue"
                ensureActive()
                check(epoch == session && sourceGeneration == generation && episode == vm.state.instance &&
                    ElevateHostAccess.currentLink(f)?.location() == uri) { "source-changed-before-index" }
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
                sourceReader.gate.withLock {
                    val queueMs = elapsed() - indexMs
                    stage = "disk"
                    var registeredKey: String? = null
                    val file = withContext(Dispatchers.IO) {
                        val report: suspend (Int) -> Unit = { percent ->
                            withContext(Dispatchers.Main.immediate) {
                                if (epoch == session && pending[key] === task) {
                                    progress[key] = percent
                                    if (source == uri) notifyProgress(sub.url)
                                }
                            }
                        }
                        val diskKey = sourceReader.request?.let { cacheKey(it, key.track, native) }
                        val stored = diskKey?.let { readStored(ctx, it, native.extension) }
                        val beforeRead = elapsed()
                        SubtitleSwitchDiagnostics.log("MKV_SOURCE", "$id points=${native.count} indexMs=$indexMs " +
                            "queueMs=$queueMs diskMs=${beforeRead - indexMs - queueMs} diskHit=${stored != null} remote=${remote != null}")
                        stage = "extract"
                        val bytes = if (stored != null) {
                            report(100)
                            stored
                        } else {
                            val extracted = withTimeoutOrNull(90000L) {
                                val extractor = sourceReader.remote
                                if (extractor != null) extractor.extract(key.track, native, report, diskKey)
                                else local(ctx, uri, key.track, native, report)
                            } ?: throw IOException("extraction-timeout")
                            ensureActive()
                            diskKey?.let { store(ctx, it, native.extension, extracted) }
                            extracted
                        }
                        ensureActive()
                        stage = "write"
                        // Offline sources have no HTTP request key. Give only their extracted
                        // bytes a bounded disk-cache entry when an episode can be identified.
                        if (media != null) {
                            val savedKey = diskKey ?: java.security.MessageDigest.getInstance("SHA-256").apply {
                                update("mkv-local-v1|$uri|${key.track}|${native.extension}|".toByteArray(Charsets.UTF_8))
                                update(bytes)
                            }.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                            if (diskKey == null && cachedFile(ctx, savedKey, native.extension) == null)
                                store(ctx, savedKey, native.extension, bytes)
                            if (cachedFile(ctx, savedKey, native.extension) != null) registeredKey = savedKey
                        }
                        dir.mkdirs()
                        File.createTempFile("track-", ".${native.extension}", dir).apply {
                            writeBytes(bytes)
                        }
                    }
                    ensureActive()
                    check(epoch == session && episode == vm.state.instance) { "episode-changed" }
                    val suffix = listOf(ctx.getString(R.string.subtitles_from_embedded), label, sub.url)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    sub.copy(url = Uri.fromFile(file).toString(), nameSuffix = suffix,
                        origin = SubtitleOrigin.DOWNLOADED_FILE, mimeType = native.mimeType,
                        headers = emptyMap()).also {
                        stage = "ready"
                        ready[key] = it
                        SubtitleSwitchDiagnostics.log("DL_EXTRACT_READY",
                            "episode=$media hash=${registeredKey?.take(12)} extension=${native.extension} ${SubtitleSwitchDiagnostics.dlRow(it)}")
                        if (media != null) registeredKey?.let { hash ->
                            runCatching { ElevateSubtitleCacheHook.bindEmbedded(ctx, media, hash, native.extension, it) }
                                .onFailure { error -> SubtitleSwitchDiagnostics.log("DL_BIND_ERROR",
                                    "episode=$media hash=${hash.take(12)} type=${error.javaClass.simpleName}") }
                        }
                        SubtitleSwitchDiagnostics.log("MKV_PORTABLE_READY",
                            "$id file=${SubtitleSwitchDiagnostics.key(it.url)} currentGeneration=$generation carried=${source != uri}")
                        if (source != uri) publishPortable(f, vm)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                runCatching { SubtitleSwitchDiagnostics.log("MKV_FAILED",
                    "$id stage=$stage ms=${elapsed()} " + SubtitleSwitchDiagnostics.failure(e)) }
                throw IOException("Embedded subtitle extractor unavailable", e)
            } catch (e: Exception) {
                runCatching { SubtitleSwitchDiagnostics.log("MKV_FAILED",
                    "$id stage=$stage ms=${elapsed()} " + SubtitleSwitchDiagnostics.failure(e)) }
                throw e
            } finally {
                SubtitleSwitchDiagnostics.log("MKV_END", "$id stage=$stage ms=${elapsed()} cancelled=${!isActive}")
                if (epoch == session && pending[key] === task) {
                    pending.remove(key)
                    captured.remove(key)
                    progress.remove(key)
                    if (source == uri) notifyProgress(sub.url)
                }
            }
        }
        if (translation) translationOnly.add(task)
        pending[key] = task
        task.start()
        return task
    }

    private suspend fun local(ctx: Context, location: String, track: Int,
                              native: EmbeddedTextIndex, progress: suspend (Int) -> Unit): ByteArray {
        val uri = Uri.parse(location)
        require(uri.scheme == "file" || uri.scheme == "content")
        return checkNotNull(ctx.contentResolver.openFileDescriptor(uri, "r")).use { fd ->
            FileInputStream(fd.fileDescriptor).use { MatroskaText.local(it.channel).extract(track, native, progress) }
        }
    }
}
