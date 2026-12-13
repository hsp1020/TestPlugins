package com.hsp1020.elevate

import android.os.Handler
import android.util.SparseArray
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.ui.player.FullScreenPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultViewModel2

/** Cache host members only. Never hold the model, player or an optional provider. */
internal object ElevateHostAccess {
    private fun field(owner: Class<*>, name: String) = runCatching {
        owner.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    val response by lazy { field(ResultViewModel2::class.java, "currentResponse") }
    val episodes by lazy { field(ResultViewModel2::class.java, "currentEpisodes") }
    val sourceDialog by lazy { field(FullScreenPlayer::class.java, "selectSourceDialog") }
    val subtitleDialog by lazy { field(FullScreenPlayer::class.java, "selectSubtitlesDialog") }
    val autoLanguage by lazy { field(GeneratorPlayer::class.java, "preferredAutoSelectSubtitles") }
    private val link by lazy { field(GeneratorPlayer::class.java, "currentSelectedLink") }
    fun currentLink(player: GeneratorPlayer) = runCatching {
        link?.get(player) as? com.lagradost.cloudstream3.ui.player.VideoLink
    }.getOrNull()
    /**
     * Read the already-parsed MKV index on Media3's playback thread. Never replace
     * the extractor, seek the player, or retain the host's mutable track/cue objects.
     */
    suspend fun matroskaIndex(player: Player?, location: String, track: Int): MatroskaText.TrackIndex? {
        val exo = player as? ExoPlayer ?: return indexMiss(track, "no-exoplayer")
        val handler = runCatching { Handler(exo.playbackLooper) }.getOrNull()
            ?: return indexMiss(track, "playback-looper")
        val result = withTimeoutOrNull(500L) {
            suspendCancellableCoroutine<MatroskaText.TrackIndex?> { result ->
                val read = Runnable {
                    if (result.isActive) result.resumeWith(Result.success(
                        runCatching { snapshotMatroska(exo, location, track) }.getOrElse {
                            indexMiss(track, "reflection-${it.javaClass.simpleName}")
                        }
                    ))
                }
                result.invokeOnCancellation { handler.removeCallbacks(read) }
                if (!handler.post(read)) result.resumeWith(Result.success(indexMiss(track, "looper-post")))
            }
        }
        if (result == null) android.util.Log.w("ElevateMkvSub", "INDEX_UNAVAILABLE track=$track source=${location.hashCode()}")
        return result
    }

    // CloudStream builds CacheDataSource with its default URI key and no custom
    // cache-key factory. Only read complete existing spans; never lock a hole,
    // write to the host cache, or create an upstream request through it.
    private val mkvCacheField by lazy {
        field(com.lagradost.cloudstream3.ui.player.CS3IPlayer::class.java, "simpleCache")
    }

    fun cachedMkvRanges(location: String, ranges: List<LongRange>): List<ByteArray?> {
        if (ranges.isEmpty()) return emptyList()
        val sourceId = location.hashCode()
        val cache = runCatching {
            mkvCacheField?.get(null) as? androidx.media3.datasource.cache.Cache
        }.getOrElse {
            android.util.Log.i("ElevateMkvSub", "NATIVE_CACHE source=$sourceId reason=access-${it.javaClass.simpleName} requested=${ranges.size}")
            null
        }
        if (cache == null) {
            android.util.Log.i("ElevateMkvSub", "NATIVE_CACHE source=$sourceId reason=${if (mkvCacheField == null) "field-missing" else "cache-unavailable"} requested=${ranges.size}")
            return List(ranges.size) { null }
        }
        val spans = runCatching { cache.getCachedSpans(location).toList() }.getOrElse {
            android.util.Log.i("ElevateMkvSub", "NATIVE_CACHE source=$sourceId reason=spans-${it.javaClass.simpleName}")
            return List(ranges.size) { null }
        }
        if (spans.isEmpty()) {
            val keys = runCatching { cache.keys.size }.getOrDefault(-1)
            android.util.Log.i("ElevateMkvSub", "NATIVE_CACHE source=$sourceId reason=no-key-spans keys=$keys requested=${ranges.size}")
            return List(ranges.size) { null }
        }
        var uncovered = 0
        var failed = 0
        val result = ranges.map { range ->
            runCatching {
                val length = range.last - range.first + 1
                require(length in 1L..65536L)
                val bytes = ByteArray(length.toInt())
                var position = range.first
                var written = 0
                while (written < bytes.size) {
                    val i = spans.binarySearch { it.position.compareTo(position) }
                    val span = spans.getOrNull(if (i >= 0) i else -i - 2)
                    val offset = if (span != null) position - span.position else -1L
                    if (span == null || !span.isCached || offset !in 0 until span.length) {
                        uncovered++
                        return@runCatching null
                    }
                    val count = minOf((bytes.size - written).toLong(), span.length - offset).toInt()
                    java.io.RandomAccessFile(span.file ?: return@runCatching null, "r").use {
                        it.seek(offset)
                        it.readFully(bytes, written, count)
                    }
                    written += count
                    position += count
                }
                bytes
            }.onFailure { failed++ }.getOrNull()
        }
        android.util.Log.i("ElevateMkvSub", "NATIVE_CACHE source=$sourceId spans=${spans.size} spanBytes=${spans.sumOf { it.length }} requested=${ranges.size} hits=${result.count { it != null }} uncovered=$uncovered readFailed=$failed")
        return result
    }

    private fun indexMiss(track: Int, reason: String): MatroskaText.TrackIndex? {
        android.util.Log.w("ElevateMkvSub", "INDEX_MISS track=$track reason=$reason")
        return null
    }

    private fun snapshotMatroska(player: ExoPlayer, location: String, track: Int): MatroskaText.TrackIndex? {
        fun get(obj: Any?, name: String): Any? =
            obj?.let { field(it.javaClass, name)?.get(it) }

        // Resolve only the active period, never a preloaded or previous source.
        val queue = get(get(player, "internalPlayer"), "queue")
        val playing = get(queue, "playing") ?: return indexMiss(track, "no-playing-period")
        val seen = linkedSetOf<String>()
        fun findExtractor(period: Any?, depth: Int = 0): Any? {
            if (period == null || depth > 8) return null
            seen.add(period.javaClass.simpleName)
            return when (period.javaClass.name) {
                "androidx.media3.exoplayer.source.MaskingMediaPeriod",
                "androidx.media3.exoplayer.source.ClippingMediaPeriod" ->
                    findExtractor(get(period, "mediaPeriod"), depth + 1)
                "androidx.media3.exoplayer.source.MergingMediaPeriod" ->
                    (get(period, "periods") as? Array<*>)?.firstNotNullOfOrNull {
                        findExtractor(it, depth + 1)
                    }
                "androidx.media3.exoplayer.source.ProgressiveMediaPeriod" ->
                    if (get(period, "uri")?.toString() == location)
                        get(get(period, "progressiveMediaExtractor"), "extractor")
                    else null
                else -> null
            }
        }

        val extractor = findExtractor(get(playing, "mediaPeriod"))
            ?: return indexMiss(track, "no-matching-extractor periods=${seen.joinToString(",")}")
        if (extractor.javaClass.name != "androidx.media3.extractor.mkv.UpdatedMatroskaExtractor" &&
            extractor.javaClass.name != "androidx.media3.extractor.mkv.MatroskaExtractor")
            return indexMiss(track, "extractor-${extractor.javaClass.simpleName}")
        if (get(extractor, "sentSeekMap") != true) return indexMiss(track, "seek-map-not-ready")
        val tracks = get(extractor, "tracks") as? SparseArray<*> ?: return indexMiss(track, "tracks-field")
        val info = tracks.get(track) ?: return indexMiss(track, "track-not-found")
        val codec = get(info, "codecId") as? String ?: return indexMiss(track, "codec-field")
        if (codec !in setOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA", "S_TEXT/WEBVTT") ||
            get(info, "hasContentEncryption") != false || get(info, "sampleStrippedBytes") != null)
            return indexMiss(track, "unsupported-or-encoded-codec")
        val scale = get(extractor, "timecodeScale") as? Long ?: return indexMiss(track, "scale-field")
        if (scale !in 1..1000000000L) return indexMiss(track, "scale-invalid")
        val cues = (get(extractor, "perTrackCues") as? SparseArray<*>)?.get(track) as? List<*>
            ?: return indexMiss(track, "no-track-cues")
        if (cues.size !in 1..10000) return indexMiss(track, "cue-count-${cues.size}")
        val type = cues.first()?.javaClass ?: return indexMiss(track, "empty-cue")
        val time = field(type, "timeUs") ?: return indexMiss(track, "cue-time-field")
        val cluster = field(type, "clusterPosition") ?: return indexMiss(track, "cue-cluster-field")
        val relative = field(type, "relativePosition") ?: return indexMiss(track, "cue-relative-field")
        val points = ArrayList<MatroskaText.Point>(cues.size)
        for (cue in cues) {
            if (cue == null || cue.javaClass != type) return indexMiss(track, "cue-type")
            val us = time.getLong(cue)
            val pos = cluster.getLong(cue)
            val offset = relative.getLong(cue)
            // An unset relative position is not the start of a subtitle block.
            if (us < 0 || pos <= 0 || offset < 0) return indexMiss(track, "cue-position-invalid")
            points.add(MatroskaText.Point(us / 1000, pos, offset))
        }
        return MatroskaText.TrackIndex(codec, scale, points)
    }

    val selected by lazy { field(GeneratorPlayer::class.java, "currentSelectedSubtitles") }
    val quality by lazy { field(FullScreenPlayer::class.java, "currentQualityProfile") }
    val loadLink by lazy {
        GeneratorPlayer::class.java.getDeclaredMethod("loadLink", Pair::class.java,
            Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
    }
    private val setSubtitles by lazy {
        GeneratorPlayer::class.java.getDeclaredMethod("setSubtitles", SubtitleData::class.java,
            Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
    }

    fun select(player: GeneratorPlayer, sub: SubtitleData?) =
        setSubtitles.invoke(player, sub, false) as? Boolean

    private const val STREMIO = "com.hsp1020.StremioC"
    fun isStremio(api: String?, provider: String? = null): Boolean {
        if (api.isNullOrBlank()) return false
        if (api.equals("StremioC", true)) return true
        if (provider != null) return provider == STREMIO
        return runCatching {
            APIHolder.allProviders.any { it.name == api && it.javaClass.name == STREMIO }
        }.getOrDefault(false)
    }

    fun stremioMap(name: String): Map<*, *>? = runCatching {
        val provider = APIHolder.allProviders.firstOrNull { it.javaClass.name == STREMIO }
            ?: return@runCatching null
        field(provider.javaClass, name)?.get(null) as? Map<*, *>
    }.getOrNull()
}
