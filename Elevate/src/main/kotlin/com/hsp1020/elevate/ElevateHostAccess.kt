package com.hsp1020.elevate

import kotlin.coroutines.resume
import android.os.Handler
import android.util.SparseArray
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.mp4.TrackSampleTable
import androidx.media3.extractor.mp4.TrackEncryptionBox
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.ui.player.FullScreenPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultViewModel2

/** Cache host members only. Never hold the model, player or an optional provider. */
internal object ElevateHostAccess {
    private fun field(owner: Class<*>, name: String) = runCatching {
        owner.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()

    val response by lazy { field(ResultViewModel2::class.java, "currentResponse") }
    val episodes by lazy { field(ResultViewModel2::class.java, "currentEpisodes") }
    val resultLoadJob by lazy { field(ResultViewModel2::class.java, "currentLoadLinkJob") }
    val sourceDialog by lazy { field(FullScreenPlayer::class.java, "selectSourceDialog") }
    val subtitleDialog by lazy { field(FullScreenPlayer::class.java, "selectSubtitlesDialog") }
    val autoLanguage by lazy { field(GeneratorPlayer::class.java, "preferredAutoSelectSubtitles") }
    private val link by lazy { field(GeneratorPlayer::class.java, "currentSelectedLink") }
    fun currentLink(player: GeneratorPlayer) = runCatching {
        link?.get(player) as? com.lagradost.cloudstream3.ui.player.VideoLink
    }.getOrNull()

    class IndexPending : java.io.IOException("MKV index pending")

    /**
     * Read the already-parsed container index on Media3's playback thread. Never replace
     * the extractor, seek the player, or retain the host's mutable track/cue objects.
     */
    suspend fun embeddedIndex(player: Player?, location: String, track: Int): EmbeddedTextIndex? =
        readEmbeddedIndex(player, location, track) { extractor ->
            if (isMp4(extractor)) {
                val tables = mp4Tables(extractor, track) ?: return@readEmbeddedIndex null
                val table = tables.firstOrNull { it.track.id == track }
                    ?: return@readEmbeddedIndex indexReject(track, "stage=mp4 reason=track-not-found")
                if (!clearMp4Track(table)) return@readEmbeddedIndex indexReject(track, "stage=mp4 reason=encrypted-or-transformed-track")
                Mp4Text.snapshot(table) { reason -> indexReject(track, "stage=mp4 reason=$reason") }
                    ?.also {
                        Unit
                    }
            } else snapshotMatroska(extractor, track)
        }

    data class SyncTrackInfo(val language: String?, val sdh: Boolean, val forced: Boolean)
    class SyncTrack(val id: Int, val info: SyncTrackInfo, val starts: LongArray) {
        val language get() = info.language
        val onsets by lazy { AutomaticSubtitleSync.onsets(starts) }
    }

    // Only copy timestamps. No subtitle blocks, codec headers or range requests.
    suspend fun subtitleStarts(player: Player, location: String, ids: Map<Int, SyncTrackInfo>): List<SyncTrack>? =
        readEmbeddedIndex(player, location) { extractor ->
            if (isMp4(extractor)) {
                val tables = mp4Tables(extractor, null) ?: return@readEmbeddedIndex null
                return@readEmbeddedIndex tables.mapNotNull { table ->
                    val id = table.track.id
                    val info = ids[id] ?: return@mapNotNull null
                    if (!clearMp4Track(table)) return@mapNotNull null
                    Mp4Text.starts(table)?.let { SyncTrack(id, info, it) }
                }
            }
            val index = field(extractor.javaClass, "perTrackCues")?.get(extractor) as? SparseArray<*>
                ?: return@readEmbeddedIndex indexReject(null, "stage=mkv reason=per-track-cues-unavailable")
            ids.keys.mapNotNull { id -> (index.get(id) as? List<*>)?.let { id to it } }
                .filter { it.second.size in 40..AutomaticSubtitleSync.MAX_CUES }
                .mapNotNull { (id, cues) ->
                    val type = cues.first()?.javaClass ?: return@mapNotNull null
                    val time = field(type, "timeUs") ?: return@mapNotNull null
                    SyncTrack(id, ids.getValue(id), LongArray(cues.size) { i -> time.getLong(cues[i]) / 1000 })
                }
        }

    // Report the failed branch of native extraction without exposing the source URI.
    // Timestamp-only automatic sync logs the failed index branch without exposing source URI.
    private fun indexReject(track: Int?, reason: String): Nothing? {
        if (track == null) android.util.Log.i("ElevateSubtitleSync", "REFERENCE_INDEX $reason")
        return null
    }

    private suspend fun <T : Any> readEmbeddedIndex(
        player: Player?, location: String, track: Int? = null, readIndex: (Any) -> T?
    ): T? {
        if (player == null) throw IndexPending()
        val exo = player as? ExoPlayer ?: return indexReject(track, "stage=reader reason=not-exoplayer")
        val handler = runCatching { Handler(exo.playbackLooper) }.getOrNull()
            ?: return indexReject(track, "stage=reader reason=playback-handler-unavailable")
        val snapshot = withTimeoutOrNull(500L) {
            suspendCancellableCoroutine<Result<T?>> { result ->
                val read = Runnable {
                    if (result.isActive) result.resume(runCatching { activeExtractor(exo, location, track)?.let(readIndex) })
                }
                result.invokeOnCancellation { handler.removeCallbacks(read) }
                if (!handler.post(read)) {
                    indexReject(track, "stage=reader reason=playback-post-rejected")
                    result.resume(Result.success(null))
                }
            }
        } ?: throw IndexPending()
        return snapshot.getOrElse {
            if (it is IndexPending) throw it
            if (track == null) android.util.Log.i("ElevateSubtitleSync", "REFERENCE_INDEX stage=reader type=${it.javaClass.simpleName}")
            null
        }
    }

    // CloudStream builds CacheDataSource with its default URI key and no custom
    // cache-key factory. Only read complete existing spans; never lock a hole,
    // write to the host cache, or create an upstream request through it.
    private val mkvCacheField by lazy {
        field(com.lagradost.cloudstream3.ui.player.CS3IPlayer::class.java, "simpleCache")
    }

    /** Snapshot only complete existing spans. No cache hole acquisition, writes or network.
     * A file evicted during analysis is a read failure, not an EOF. */
    fun cachedAudioSource(location: String): android.media.MediaDataSource? {
        val cache = runCatching {
            mkvCacheField?.get(null) as? androidx.media3.datasource.cache.Cache
        }.getOrNull() ?: return null
        val length = runCatching {
            androidx.media3.datasource.cache.ContentMetadata.getContentLength(cache.getContentMetadata(location))
        }.getOrDefault(-1L)
        if (length <= 0) return null
        val spans = runCatching { cache.getCachedSpans(location).toList() }.getOrNull() ?: return null
        var covered = 0L
        for (span in spans) {
            if (!span.isCached || span.file == null || span.position > covered || span.length <= 0) return null
            if (span.position > Long.MAX_VALUE - span.length) return null
            covered = maxOf(covered, span.position + span.length)
            if (covered >= length) break
        }
        if (covered < length) return null
        return object : android.media.MediaDataSource() {
            private var file: java.io.RandomAccessFile? = null
            private var filePath: java.io.File? = null
            @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position < 0 || offset < 0 || size < 0 || size > buffer.size - offset)
                    throw java.io.IOException("Invalid cached read")
                if (size == 0) return 0
                if (position >= length) return -1
                var pos = position
                var written = 0
                val required = minOf(size.toLong(), length-position).toInt()
                while (written < required) {
                    val r = spans.binarySearch { it.position.compareTo(pos) }
                    val span = spans.getOrNull(if (r >= 0) r else -r-2)
                        ?: throw java.io.IOException("Cache span unavailable")
                    val start = pos - span.position
                    if (start !in 0 until span.length) throw java.io.IOException("Cache hole")
                    val path = span.file ?: throw java.io.IOException("Cache file unavailable")
                    if (path != filePath) {
                        file?.close()
                        file = java.io.RandomAccessFile(path,"r")
                        filePath = path
                    }
                    val count = minOf((required-written).toLong(),span.length-start).toInt()
                    val read = file ?: throw java.io.IOException("Cache file closed")
                    read.seek(start); read.readFully(buffer,offset+written,count)
                    written += count; pos += count
                }
                return written
            }
            override fun getSize() = length
            @Synchronized override fun close() {
                file?.close(); file=null; filePath=null
            }
        }
    }

    fun cachedMkvRanges(location: String, ranges: List<LongRange>): List<ByteArray?> {
        if (ranges.isEmpty()) return emptyList()
        fun miss(reason: String): List<ByteArray?> {
            if (ranges.size > 1) Unit
            return List(ranges.size) { null }
        }
        val cacheField = mkvCacheField ?: return miss("field")
        val cache = runCatching {
            cacheField.get(null) as? androidx.media3.datasource.cache.Cache
        }.getOrNull() ?: return miss("unavailable")
        val spans = runCatching { cache.getCachedSpans(location).toList() }.getOrNull() ?: return miss("read")
        if (spans.isEmpty()) return miss(runCatching {
            if (ranges.size == 1) return miss("no-spans")
            val keys = cache.keys
            when {
                keys.isEmpty() -> "empty"
                location !in keys -> "key-miss"
                else -> "no-spans"
            }
        }.getOrDefault("unavailable"))
        return ranges.map { range ->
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
            }.getOrNull()
        }.also { results ->
            if (ranges.size > 1 && results.all { it == null }) Unit
        }
    }

    private fun activeExtractor(player: ExoPlayer, location: String, track: Int?): Any? {
        fun get(obj: Any?, name: String): Any? =
            obj?.let { field(it.javaClass, name)?.get(it) }

        // Resolve only the active period, never a preloaded or previous source.
        val queue = get(get(player, "internalPlayer"), "queue")
        val playing = get(queue, "playing") ?: throw IndexPending()
        var failures = ""
        fun miss(reason: String): Nothing? {
            // Multiple merged periods can fail before a valid one is found.
            // Log only if the complete search fails; bound diagnostic size.
            if (failures.length < 512) {
                failures += if (failures.isEmpty()) reason else ",$reason"
            }
            return null
        }
        fun findExtractor(period: Any?, depth: Int = 0): Any? {
            if (period == null) return miss("period-null")
            if (depth > 8) return miss("period-depth")
            return when (period.javaClass.name) {
                "androidx.media3.exoplayer.source.MaskingMediaPeriod",
                "androidx.media3.exoplayer.source.ClippingMediaPeriod" ->
                    findExtractor(get(period, "mediaPeriod"), depth + 1)
                "androidx.media3.exoplayer.source.MergingMediaPeriod" ->
                    (get(period, "periods") as? Array<*>)?.firstNotNullOfOrNull {
                        findExtractor(it, depth + 1)
                    } ?: miss("merged-periods-no-extractor")
                "androidx.media3.exoplayer.source.ProgressiveMediaPeriod" ->
                    if (get(period, "uri")?.toString() == location)
                        get(get(period, "progressiveMediaExtractor"), "extractor") ?: throw IndexPending()
                    else miss("period-uri-mismatch")
                else -> miss("period-type:" + period.javaClass.simpleName)
            }
        }

        val extractor = findExtractor(get(playing, "mediaPeriod"))
            ?: return indexReject(track, "stage=extractor reason=$failures")
        if (isMp4(extractor)) return extractor
        if (extractor.javaClass.name != "androidx.media3.extractor.mkv.UpdatedMatroskaExtractor" &&
            extractor.javaClass.name != "androidx.media3.extractor.mkv.MatroskaExtractor")
            return indexReject(track, "stage=extractor reason=unsupported-extractor type=" + extractor.javaClass.simpleName)
        val sent = get(extractor, "sentSeekMap") as? Boolean
            ?: return indexReject(track, "stage=extractor reason=sent-seek-map-unavailable")
        if (!sent) throw IndexPending()
        return extractor
    }

    private fun isMp4(extractor: Any) =
        extractor.javaClass.name == "androidx.media3.extractor.mp4.Mp4Extractor"

    // Match the original tkhd track ID exposed in Format.id, not array position.
    // Keep host table references only inside the playback-thread snapshot.
    private fun mp4Tables(extractor: Any, track: Int?): List<TrackSampleTable>? {
        val tracks = field(extractor.javaClass, "tracks")?.get(extractor) as? Array<*>
            ?: return indexReject(track, "stage=mp4 reason=tracks-unavailable")
        if (tracks.isEmpty()) throw IndexPending()
        val auxiliaryOffset = field(extractor.javaClass, "sampleOffsetForAuxiliaryTracks")?.get(extractor) as? Long
        if (auxiliaryOffset != 0L) return indexReject(track, "stage=mp4 reason=auxiliary-offset-unavailable-or-nonzero")
        return tracks.mapNotNull { item ->
            item?.let { field(it.javaClass, "sampleTable")?.get(it) as? TrackSampleTable }
        }
    }

    private fun clearMp4Track(table: TrackSampleTable): Boolean {
        val track = table.track
        if (track.type != androidx.media3.common.C.TRACK_TYPE_TEXT ||
            track.sampleTransformation != 0 || track.format.drmInitData != null) return false
        val member = field(track.javaClass, "sampleDescriptionEncryptionBoxes") ?: return false
        val boxes = member.get(track) ?: return true
        return boxes is Array<*> && boxes.all { it == null || (it is TrackEncryptionBox && !it.isEncrypted) }
    }

    private fun snapshotMatroska(extractor: Any, track: Int): MatroskaText.TrackIndex? {
        fun get(obj: Any?, name: String): Any? =
            obj?.let { field(it.javaClass, name)?.get(it) }
        fun reject(reason: String): Nothing? = indexReject(track, "stage=snapshot reason=$reason")
        val tracks = get(extractor, "tracks") as? SparseArray<*> ?: return reject("tracks-unavailable")
        val info = tracks.get(track) ?: return reject("track-not-found count=${tracks.size()}")
        val codec = get(info, "codecId") as? String ?: return reject("codec-unavailable")
        if (codec !in setOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA", "S_TEXT/WEBVTT")) {
            val knownCodec = codec.takeIf { it in setOf("S_HDMV/PGS", "S_VOBSUB", "S_DVBSUB", "S_TEXT/ASCII") }
            return reject("unsupported-codec codec=${knownCodec ?: "other"}")
        }
        val encrypted = get(info, "hasContentEncryption")
        if (encrypted != false) return reject(if (encrypted == true) "encrypted-track" else "encryption-flag-unavailable")
        if (get(info, "sampleStrippedBytes") != null) return reject("stripped-sample")
        val scale = get(extractor, "timecodeScale") as? Long ?: return reject("timecode-scale-unavailable")
        if (scale !in 1..1000000000L) return reject("invalid-timecode-scale")
        val cueField = field(extractor.javaClass, "perTrackCues") ?: return reject("per-track-cues-field-missing")
        val cueIndex = cueField.get(extractor) as? SparseArray<*> ?: return reject("per-track-cues-unavailable")
        val cues = cueIndex.get(track) as? List<*> ?: return reject("track-cues-unavailable indexedTracks=${cueIndex.size()}")
        if (cues.size !in 1..10000) return reject("invalid-cue-count count=${cues.size}")
        val type = cues.first()?.javaClass ?: return reject("first-cue-null")
        val time = field(type, "timeUs") ?: return reject("cue-time-field-missing")
        val cluster = field(type, "clusterPosition") ?: return reject("cue-cluster-field-missing")
        val relative = field(type, "relativePosition") ?: return reject("cue-relative-field-missing")
        val points = ArrayList<MatroskaText.Point>(cues.size)
        for (cue in cues) {
            if (cue == null || cue.javaClass != type) return reject("invalid-cue-type index=${points.size}")
            val us = time.getLong(cue)
            val pos = cluster.getLong(cue)
            val offset = relative.getLong(cue)
            // An unset relative position is not the start of a subtitle block.
            if (us < 0 || pos <= 0 || offset < 0) {
                val reason = when {
                    us < 0 -> "invalid-cue-time"
                    pos <= 0 -> "invalid-cluster-position"
                    else -> "missing-relative-position"
                }
                return reject("$reason index=${points.size} count=${cues.size}")
            }
            points.add(MatroskaText.Point(us / 1000, pos, offset))
        }
        val codecPrivate = if (codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA") {
            (get(info, "codecPrivate") as? ByteArray)?.takeIf { it.isNotEmpty() && it.size <= 4 * 1024 * 1024 }
                ?.copyOf() ?: return reject("invalid-ass-codec-private")
        } else null
        return MatroskaText.TrackIndex(codec, scale, points, codecPrivate)
    }

    val selected by lazy { field(GeneratorPlayer::class.java, "currentSelectedSubtitles") }
    private val subtitleHelperField by lazy {
        field(com.lagradost.cloudstream3.ui.player.CS3IPlayer::class.java, "subtitleHelper")
    }
    private val activeSubtitleField by lazy {
        field(com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper::class.java, "activeSubtitles")
    }

    fun subtitleHelper(target: GeneratorPlayer) = runCatching {
        subtitleHelperField?.get(target.player) as? com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper
    }.getOrNull()

    @Suppress("UNCHECKED_CAST")
    fun activeSubtitles(helper: com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper): Set<SubtitleData>? =
        runCatching { activeSubtitleField?.get(helper) as? Set<SubtitleData> }.getOrNull()

    // Native Apply checks the helper's active set before rebuilding the video.
    // Stage only the row explicitly browsed in the popup; no download or
    // logical selection until Apply has actually changed the requested track.
    class SubtitleStage internal constructor(
        val media: Player, val track: SubtitleData,
        private val helper: com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper,
        private val added: Boolean
    ) {
        fun release(target: GeneratorPlayer) {
            if (!added || target.playerView?.player !== media || subtitleHelper(target) !== helper) return
            // Preserve embedded tracks added by another listener while the popup
            // was open, and never remove a track now present in the media source.
            if (track.getId() in SubtitleLanguageNormalizer.textTracks(media.currentTracks)) return
            runCatching {
                val current = activeSubtitles(helper) ?: return@runCatching
                if (track in current) helper.setActiveSubtitles(current - track)
            }
        }
    }

    fun stageSubtitle(target: GeneratorPlayer, track: SubtitleData): SubtitleStage? = runCatching {
        fun skip(reason: String): SubtitleStage? {
            traceSubtitleReload("STAGE_SKIP", track, "reason=$reason")
            return null
        }
        val media = target.playerView?.player ?: return@runCatching skip("no_player")
        if (track.getId() in SubtitleLanguageNormalizer.textTracks(media.currentTracks)) return@runCatching skip("native_track_present")
        val helper = subtitleHelper(target) ?: return@runCatching skip("no_helper")
        val active = activeSubtitles(helper) ?: return@runCatching skip("no_active_set")
        val added = track !in active
        if (added) helper.setActiveSubtitles(active + track)
        traceSubtitleReload("STAGE_OK", track, "added=$added")
        SubtitleStage(media, track, helper, added)
    }.onFailure { traceSubtitleReload("STAGE_FAILED", track, "type=${it.javaClass.simpleName}") }.getOrNull()

    private val selectedSubtitleTracks by lazy {
        field(com.lagradost.cloudstream3.ui.player.CS3IPlayer::class.java, "playerSelectedSubtitleTracks")
    }

    // The host picker and refresh overlay both read getCurrentPreferredSubtitle().
    // For a locally rendered subtitle only, expose its logical selection through
    // the host's selection snapshot, without changing actual Media3 track groups.
    // Restore only our own snapshot; never overwrite a newer native tracks event.
    class SubtitleProjection internal constructor(
        val media: Player, val track: SubtitleData,
        private val host: Any, private val snapshot: java.lang.reflect.Field
    ) {
        private var original: List<*>? = null
        private var projected: List<Pair<String, Boolean>>? = null

        fun matches(target: GeneratorPlayer) =
            target.player === host && target.playerView?.player === media

        fun requested(target: GeneratorPlayer): Boolean = runCatching {
            (ElevateHostAccess.selected?.get(target) as? SubtitleData)?.url == track.url
        }.getOrDefault(false)

        fun refresh(target: GeneratorPlayer): Boolean = runCatching {
            if (!matches(target) || !requested(target)) return@runCatching false
            val current = snapshot.get(host) as? List<*> ?: return@runCatching false
            if (current === projected && target.player.getCurrentPreferredSubtitle()?.url == track.url)
                return@runCatching true
            // Native external IDs include the row's display name. Localization or
            // cache metadata can replace a row without changing its subtitle URL.
            val rows = subtitleHelper(target)?.getAllSubtitles() ?: return@runCatching false
            val row = rows.firstOrNull { it.url == track.url && it.getId() == track.getId() }
                ?: rows.firstOrNull { it.url == track.url } ?: return@runCatching false
            val id = row.getId()
            val previousId = projected?.singleOrNull()?.first
            if (current !== projected) original = current
            if (current !== projected || previousId != id) {
                val next = listOf(id to true)
                projected = next
                snapshot.set(host, next)
                if (previousId != null && previousId != id)
                    Unit
            }
            target.player.getCurrentPreferredSubtitle()?.url == track.url
        }.getOrDefault(false)

        fun release() {
            val own = projected
            val previous = original
            projected = null
            original = null
            if (own == null || previous == null) return
            runCatching {
                if (snapshot.get(host) === own) snapshot.set(host, previous)
            }.onFailure {
                android.util.Log.w("ElevateSubtitleOverlay", "Selection snapshot restore failed", it)
            }
        }
    }

    fun projectSubtitle(target: GeneratorPlayer, sub: SubtitleData): SubtitleProjection? {
        fun skip(reason: String): SubtitleProjection? {
            traceSubtitleReload("PROJECT_SKIP", sub, "reason=$reason")
            return null
        }
        val media = target.playerView?.player ?: return skip("no_player")
        val snapshot = selectedSubtitleTracks ?: return skip("no_snapshot_field")
        val host = target.player
        if (!snapshot.declaringClass.isInstance(host) || media.playbackState != Player.STATE_READY) return skip("host_or_state state=${media.playbackState}")
        // Manual selection must already have disabled the host's automatic
        // language matching, or a late subtitle-list update could reload it.
        if (runCatching { autoLanguage?.get(target) as? String }.getOrNull() != "") return skip("auto_language_not_cleared")
        val projection = SubtitleProjection(media, sub, host, snapshot)
        if (projection.refresh(target)) return projection
        projection.release()
        return skip("snapshot_refresh_failed")
    }
    val quality by lazy { field(FullScreenPlayer::class.java, "currentQualityProfile") }
    val loadLink by lazy {
        GeneratorPlayer::class.java.getDeclaredMethod("loadLink", Pair::class.java,
            Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
    }
    private val setSubtitles by lazy {
        GeneratorPlayer::class.java.getDeclaredMethod("setSubtitles", SubtitleData::class.java,
            Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
    }

    fun select(player: GeneratorPlayer, sub: SubtitleData?, reason: String = "manual"): Boolean? {
        val media = player.playerView?.player
        val skip = (reason == "trackChange" || reason == "verify") &&
            sub != null && sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO && media != null && runCatching {
                if (selected?.get(player) != sub) return@runCatching false
                val params = media.trackSelectionParameters
                val (group, index) = SubtitleLanguageNormalizer.textTracks(media.currentTracks)[sub.getId()]
                    ?: return@runCatching false
                // Another listener can see the same transition before Media3 applies the override.
                androidx.media3.common.C.TRACK_TYPE_TEXT !in params.disabledTrackTypes &&
                    params.overrides[group.mediaTrackGroup]?.trackIndices == listOf(index)
            }.getOrDefault(false)
        val reload = if (skip) false else setSubtitles.invoke(player, sub, false) as? Boolean

        return reload
    }

    // Capture the user's playback intent, not isPlaying (false while buffering).
    // The native reload attaches and prepares a new player
    // synchronously; setting its intent now avoids a late Play overriding a pause.
    class PlaybackIntent internal constructor(
        val player: Player, val root: android.view.View, val playWhenReady: Boolean
    )

    fun capturePlaybackIntent(target: GeneratorPlayer): PlaybackIntent? {
        val player = target.playerView?.player ?: return null
        val root = target.view ?: return null
        return PlaybackIntent(player, root, player.playWhenReady)
    }

    fun restorePlaybackIntent(target: GeneratorPlayer, before: PlaybackIntent?) {
        if (before == null || target.view !== before.root) return
        val player = target.playerView?.player ?: return
        if (player === before.player || player.playWhenReady == before.playWhenReady) return
        runCatching {
            player.playWhenReady = before.playWhenReady
            Unit
        }.onFailure {
            android.util.Log.w("ElevatePlayback", "Playback intent restore failed", it)
        }
    }

    private const val STREMIO = "com.hsp1020.StremioC"
    fun isStremio(api: String?, provider: String? = null): Boolean {
        if (api.isNullOrBlank()) return false
        if (api.equals("StremioC", true)) return true
        if (provider != null) return provider == STREMIO
        return runCatching {
            APIHolder.allProviders.any { it.name == api && it.javaClass.name == STREMIO }
        }.getOrDefault(false)
    }

    // Optional provider capability. Discover once per player target, not for every
    // link. The provider returns standard stream identity fields for its own link;
    // the consumer need not know the provider's name or implementation class.
    fun playbackMetadataReader(): (String, String) -> Map<String, String>? {
        val providers = runCatching { APIHolder.allProviders.toList().distinctBy { it.javaClass } }
            .getOrDefault(emptyList())
        val readers = providers.mapNotNull { provider ->
            runCatching {
                val method = provider.javaClass.getMethod("streamPlaybackMetadata", String::class.java, String::class.java)
                if (!Map::class.java.isAssignableFrom(method.returnType)) return@runCatching null
                provider to method
            }.getOrNull()
        }
        return { url, name ->
            val found = readers.mapNotNull { (provider, method) ->
                runCatching {
                    val raw = method.invoke(provider, url, name) as? Map<*, *> ?: return@runCatching null
                    raw.entries.mapNotNull { (key, value) ->
                        if (key is String && value is String && key.length <= 64 && value.length <= 1024) key to value else null
                    }.toMap().takeIf { it.isNotEmpty() }
                }.getOrNull()
            }.distinct()
            found.singleOrNull()
        }
    }

    fun stremioMap(name: String): Map<*, *>? = runCatching {
        val provider = APIHolder.allProviders.firstOrNull { it.javaClass.name == STREMIO }
            ?: return@runCatching null
        field(provider.javaClass, name)?.get(null) as? Map<*, *>
    }.getOrNull()
}
