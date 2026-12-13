package com.hsp1020.elevate

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.Dispatcher
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/** Random access only. Never consume a full response from a server ignoring Range. */
internal class MatroskaText(
    private val cached: ((List<LongRange>) -> List<ByteArray?>)? = null,
    private val read: suspend (List<LongRange>) -> List<ByteArray>
) {
    companion object {
        private const val MAX = 4 * 1024 * 1024
        private const val PARALLEL = 16
        private const val TAG = "ElevateMkvSub"
        private fun now() = System.nanoTime() / 1_000_000L

        // Keep the host connection pool, headers, cookies and interceptors, but not its busy dispatcher.
        fun rangeClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .dispatcher(Dispatcher().apply {
                maxRequests = PARALLEL
                maxRequestsPerHost = PARALLEL
            })
            .callTimeout(20L, TimeUnit.SECONDS)
            .apply {
                interceptors().add(0, okhttp3.Interceptor { chain ->
                    chain.request().tag(RangeTiming::class.java)?.let { it.started = now() }
                    chain.proceed(chain.request())
                })
            }.build()

        private class RangeTiming(val queued: Long = now()) {
            @Volatile var started = 0L
        }
        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
        private val tags = Regex("""\{\\[^}]*\}""")
        private val clock = "%02d:%02d:%02d,%03d"
        private fun stamp(ms: Long) = String.format(Locale.ROOT, clock, ms / 3600000,
            ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

        fun local(channel: FileChannel) = MatroskaText { ranges ->
            ranges.map { range ->
                currentCoroutineContext().ensureActive()
                val length = minOf(range.last + 1, channel.size()) - range.first
                require(length in 1L..MAX.toLong())
                val buf = ByteBuffer.allocate(length.toInt())
                while (buf.hasRemaining()) check(channel.read(buf, range.first + buf.position()) > 0)
                buf.array()
            }
        }

        fun remote(client: OkHttpClient, request: Request,
                   cached: (List<LongRange>) -> List<ByteArray?>): MatroskaText {
            val source = HttpRanges(client, request)
            return MatroskaText(cached) { ranges ->
                val hits = cached(ranges)
                val missing = ranges.indices.filter { hits[it] == null }
                val merged = ArrayList<LongRange>()
                val owners = IntArray(ranges.size)
                for (i in missing.sortedBy { ranges[it].first }) {
                    val span = ranges[i]
                    val last = merged.lastOrNull()
                    // Spend at most 32 KiB of gap data to save an HTTP round trip.
                    if (last != null && (span.first <= last.last || (span.first <= last.last + 32769 &&
                        maxOf(last.last, span.last) - last.first < 131072)))
                        merged[merged.lastIndex] = last.first..maxOf(last.last, span.last)
                    else merged.add(span)
                    owners[i] = merged.lastIndex
                }
                val result = hits.toMutableList()
                // Bound each response group to 4 MiB; preserve the original request order.
                var networkBytes = 0L
                var first = 0
                while (first < merged.size) {
                    var end = first
                    var bytes = 0L
                    while (end < merged.size && end - first < 64) {
                        val length = merged[end].last - merged[end].first + 1
                        if (end > first && bytes + length > MAX) break
                        bytes += length
                        end++
                    }
                    val windows = source.fetch(merged.subList(first, end))
                    networkBytes += windows.sumOf { it.size }.toLong()
                    for (i in missing) {
                        val j = owners[i]
                        if (j !in first until end) continue
                        val span = ranges[i]
                        val window = windows[j - first]
                        val start = (span.first - merged[j].first).toInt()
                        val stop = minOf(window.size.toLong(), span.last - merged[j].first + 1).toInt()
                        check(start < stop)
                        result[i] = window.copyOfRange(start, stop)
                    }
                    first = end
                }
                android.util.Log.i(TAG, "RANGE_PLAN source=${request.url.toString().hashCode()} requested=${ranges.size} cacheHits=${ranges.size - missing.size} merged=${merged.size} bytes=$networkBytes")
                result.map { checkNotNull(it) }
            }
        }
    }

    private class HttpRanges(val client: OkHttpClient, val request: Request) {
        private var size = Long.MAX_VALUE
        private var batch = 8
        private var ceiling = 64
        private var parallel = 16
        private var validator: String? = null
        private val identity = Any()
        private val sourceId = request.url.toString().hashCode()
        private data class Reply(val data: List<ByteArray>, val queueMs: Long, val totalMs: Long)
        private fun sizeNow() = synchronized(identity) { size }
        private fun clamp(range: LongRange): LongRange {
            val end = sizeNow()
            require(range.first >= 0 && range.first < end) { "range-outside-file" }
            return range.first..minOf(range.last, end - 1)
        }

        // Probe before parallel requests so all responses share a known file size/validator.
        suspend fun fetch(ranges: List<LongRange>): List<ByteArray> {
            val result = ArrayList<ByteArray>(ranges.size)
            val started = now()
            var calls = 0
            var maxQueue = 0L
            var maxCall = 0L
            fun accept(reply: Reply) {
                calls++
                maxQueue = maxOf(maxQueue, reply.queueMs)
                maxCall = maxOf(maxCall, reply.totalMs)
                result.addAll(reply.data)
            }
            try {
                while (result.size < ranges.size) {
                    currentCoroutineContext().ensureActive()
                    if (batch == 1 && sizeNow() != Long.MAX_VALUE) {
                        val remaining = ranges.subList(result.size, ranges.size).map(::clamp)
                        val next = java.util.concurrent.atomic.AtomicInteger()
                        val replies = arrayOfNulls<Reply>(remaining.size)
                        coroutineScope {
                            List(minOf(parallel, remaining.size)) {
                                async {
                                    while (true) {
                                        val i = next.getAndIncrement()
                                        if (i >= remaining.size) break
                                        replies[i] = get(listOf(remaining[i]))
                                    }
                                }
                            }.awaitAll()
                        }
                        replies.forEach { accept(checkNotNull(it)) }
                        // Reduce contention on slow origins; recover on healthy responses.
                        val slow = replies.count { checkNotNull(it).totalMs >= 3000 }
                        val previous = parallel
                        if (slow * 4 >= replies.size) parallel = maxOf(4, parallel / 2)
                        else if (slow == 0) parallel = minOf(PARALLEL, parallel + 2)
                        if (previous != parallel) android.util.Log.i(TAG,
                            "RANGE_PARALLEL source=$sourceId from=$previous to=$parallel slow=$slow calls=${replies.size}")
                        continue
                    }
                    val group = ranges.subList(result.size, minOf(ranges.size, result.size + batch)).map(::clamp)
                    try {
                        accept(get(group))
                        if (group.size == batch && batch > 1) batch = minOf(ceiling, batch * 2)
                    } catch (e: UnsupportedBatch) {
                        if (group.size == 1) throw e
                        calls++
                        ceiling = if (e.singleOnly) 1 else Integer.highestOneBit(group.size - 1)
                        batch = ceiling
                        android.util.Log.i(TAG, "RANGE_MODE source=$sourceId requested=${group.size} next=$batch reason=${e.reason}")
                    }
                }
                return result
            } finally {
                android.util.Log.i(TAG, "RANGE_BATCH source=$sourceId ranges=${ranges.size} done=${result.size} calls=$calls mode=$batch bytes=${result.sumOf { it.size }} elapsedMs=${now() - started} maxQueueMs=$maxQueue maxCallMs=$maxCall queued=${client.dispatcher.queuedCallsCount()} running=${client.dispatcher.runningCallsCount()}")
            }
        }

        private class UnsupportedBatch(val reason: String, val singleOnly: Boolean = false) : IOException(reason)
        private suspend fun get(group: List<LongRange>): Reply = suspendCancellableCoroutine { result ->
            val timing = RangeTiming()
            val req = request.newBuilder().header("Accept-Encoding", "identity")
                .header("Range", group.joinToString(",", "bytes=") { "${it.first}-${it.last}" })
                .tag(RangeTiming::class.java, timing)
                .apply { synchronized(identity) { validator }?.let { header("If-Range", it) } }.build()
            val call = client.newCall(req)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    android.util.Log.w(TAG, "RANGE_IO source=$sourceId ranges=${group.size} queueMs=${if (timing.started == 0L) now() - timing.queued else timing.started - timing.queued} elapsedMs=${now() - timing.queued} canceled=${call.isCanceled()} type=${e.javaClass.simpleName}")
                    result.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val parsed = runCatching {
                        response.use { Reply(parse(it, group),
                            (timing.started - timing.queued).coerceAtLeast(0L), now() - timing.queued) }
                    }
                    parsed.exceptionOrNull()?.let {
                        android.util.Log.w(TAG, "RANGE_RESPONSE_FAILED source=$sourceId code=${response.code} ranges=${group.size} queueMs=${(timing.started - timing.queued).coerceAtLeast(0L)} elapsedMs=${now() - timing.queued} type=${it.javaClass.simpleName} reason=${(it as? UnsupportedBatch)?.reason ?: "validation-or-read"}")
                    }
                    result.resumeWith(parsed)
                }
            })
        }

        private fun parse(response: Response, group: List<LongRange>): List<ByteArray> {
            if (group.size > 1 && response.code in listOf(200, 400, 416, 431, 501))
                throw UnsupportedBatch("http-${response.code}", response.code == 200)
            check(response.code == 206) { "http-${response.code}" }
            val tag = response.header("ETag")?.takeUnless { it.startsWith("W/") }
            synchronized(identity) {
                if (validator == null) validator = tag
                check(tag == null || validator == tag) { "etag-changed" }
            }
            val source = checkNotNull(response.body).source()
            val boundary = response.header("Content-Type")?.substringAfter("boundary=", "")
                ?.substringBefore(';')?.trim()?.trim('"')?.takeIf { it.length in 1..100 }
            if (group.size > 1 && boundary == null) throw UnsupportedBatch("single-part-206", true)
            val parts = mutableMapOf<Long, ByteArray>()
            var remaining = group.sumOf { it.last - it.first + 1 } + 4096L
            while (parts.size < group.size) {
                var value = response.header("Content-Range")
                if (boundary != null) {
                    var line = source.readUtf8LineStrict(256)
                    if (line.isEmpty()) line = source.readUtf8LineStrict(256)
                    if (line != "--$boundary") throw UnsupportedBatch("multipart-boundary")
                    value = null
                    for (i in 0..15) {
                        val header = source.readUtf8LineStrict(1024)
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Range:", true)) value = header.substringAfter(':').trim()
                    }
                }
                val (a, b, total) = contentRange.matchEntire(value.orEmpty())?.destructured
                    ?: throw UnsupportedBatch("content-range")
                val start = a.toLong()
                val end = b.toLong()
                val length = total.toLong()
                synchronized(identity) {
                    if (size == Long.MAX_VALUE) size = length
                    check(length == size && start in 0..end && end < size) { "range-size-changed" }
                }
                val covered = group.filter { it.first >= start && minOf(it.last, length - 1) <= end }
                if (covered.isEmpty() || end - start >= remaining || covered.any { it.first in parts })
                    throw UnsupportedBatch("range-coverage")
                val data = source.readByteArray(end - start + 1)
                remaining -= data.size
                for (span in covered) parts[span.first] = data.copyOfRange(
                    (span.first - start).toInt(), minOf(data.size.toLong(), span.last - start + 1).toInt())
                if (boundary == null && parts.size < group.size) throw UnsupportedBatch("missing-parts")
            }
            return group.map { parts.getValue(it.first) }
        }
    }

    private inner class Element(val id: Long, val start: Int, val end: Int, val bytes: ByteArray) {
        fun number(): Long {
            require(end - start in 1..8)
            var n = 0L
            for (i in start until end) n = (n shl 8) or (bytes[i].toLong() and 255)
            return n.also { require(it >= 0) }
        }
        fun children() = sequence {
            var p = start
            while (p < end) {
                val child = bytes.element(p)
                require(child.end <= end)
                yield(child)
                p = child.end
            }
        }
        fun child(id: Long) = children().firstOrNull { it.id == id }
    }

    private fun ByteArray.element(p: Int): Element {
        val (id, offset) = vint(p, true)
        val (size, start) = vint(offset, false)
        return Element(id, start, minOf(Int.MAX_VALUE.toLong(), start + size).toInt(), this)
    }

    // Reader is serialized by EmbeddedTextSession; headers are reusable across tracks.
    private val clusterHeaders = object : LinkedHashMap<Long, Int>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Int>?) = size > 10000
    }

    internal data class Point(val time: Long, val cluster: Long, val relative: Long)
    internal data class TrackIndex(val codec: String, val scale: Long, val points: List<Point>)

    suspend fun extract(track: Int, index: TrackIndex, progress: suspend (Int) -> Unit = {}): ByteArray {
        val started = now()
        var stage = "clusters"
        var lastProgress = -5
        suspend fun report(percent: Int) {
            if (percent == 100 || percent - lastProgress >= 5) {
                lastProgress = percent
                progress(percent)
            }
        }
        try {
            val (codec, scale, points) = index
            require(codec in listOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA", "S_TEXT/WEBVTT"))
            require(scale in 1..1000000000L && points.size in 1..10000)
            require(points.all { it.time >= 0 && it.cluster > 0 && it.cluster < Long.MAX_VALUE - MAX &&
                it.relative >= 0 && it.relative < Long.MAX_VALUE - it.cluster - MAX })
            fun ms(n: Long): Long {
                require(n <= Long.MAX_VALUE / scale)
                return n * scale / 1000000
            }
            // A conforming cue points to BlockGroup (A0) or SimpleBlock (A3).
            // With the 4-byte Cluster ID and 1..8-byte size, its start MUST be
            // one of eight offsets. A unique marker identifies it without guessing
            // header width. Ambiguous/missing markers use the exact Cluster header.
            // Only exact headers are cached; never extrapolate from a block probe.
            val ordered = points.sortedWith(compareBy<Point> { it.cluster }.thenBy { it.relative })
            require(ordered.distinctBy { it.cluster to it.relative }.size == points.size)
            val out = StringBuilder()
            var count = 0
            var payload = 0L
            var skippedDuration = 0
            var skippedBlank = 0
            var done = 0
            var headerReads = 0
            var headerHits = 0
            var direct = 0
            var nativeHeaderHits = 0
            stage = "blocks"
            for (batch in ordered.chunked(64)) {
                currentCoroutineContext().ensureActive()
                val clusters = batch.map { it.cluster }.distinct()
                val missing = clusters.filter { it !in clusterHeaders }
                headerHits += clusters.size - missing.size
                fun saveHeader(pos: Long, bytes: ByteArray) {
                    val cluster = bytes.element(0)
                    require(cluster.id == 0x1f43b675L && cluster.start in 5..12) { "cluster-id" }
                    clusterHeaders[pos] = cluster.start
                }
                val cachedHeaders = cached?.invoke(missing.map { it..it + 11 })
                if (cachedHeaders != null) {
                    for ((i, pos) in missing.withIndex()) {
                        val bytes = cachedHeaders[i] ?: continue
                        if (runCatching { saveHeader(pos, bytes) }.isSuccess) nativeHeaderHits++
                    }
                }
                // Local reads are cheap and exact. Remote misses use the 8-byte
                // candidate window, fetching the true header only for ambiguity.
                if (cached == null) {
                    val unknown = clusters.filter { it !in clusterHeaders }
                    val headers = if (unknown.isEmpty()) emptyList() else read(unknown.map { it..it + 11 })
                    for ((i, pos) in unknown.withIndex()) saveHeader(pos, headers[i])
                    headerReads += unknown.size
                }
                val blockRanges = batch.map { point ->
                    val base = point.cluster + point.relative
                    val width = clusterHeaders[point.cluster]
                    if (width != null) base + width..base + width + 127
                    else base + 5..base + 12 + 127
                }
                val windows = read(blockRanges)
                val candidates = IntArray(batch.size) { -1 }
                val ambiguous = linkedSetOf<Long>()
                for ((i, point) in batch.withIndex()) {
                    if (point.cluster in clusterHeaders) continue
                    val data = windows[i]
                    val markers = (0..7).filter { offset ->
                        val id = data.getOrNull(offset)?.toInt()?.and(255)
                        id == 0xa0 || id == 0xa3
                    }
                    if (markers.size == 1 && data.size >= 8) candidates[i] = markers[0]
                    else ambiguous.add(point.cluster)
                }
                if (ambiguous.isNotEmpty()) {
                    val positions = ambiguous.toList()
                    val headers = read(positions.map { it..it + 11 })
                    for ((i, pos) in positions.withIndex()) saveHeader(pos, headers[i])
                    headerReads += positions.size
                }
                val extra = mutableListOf<LongRange>()
                val heads = mutableListOf<Pair<Point, ByteArray>>()
                for ((i, point) in batch.withIndex()) {
                    val span = blockRanges[i]
                    val data = windows[i]
                    val width = clusterHeaders[point.cluster]
                    val start = if (width != null)
                        (point.cluster + point.relative + width - span.first).toInt()
                    else candidates[i].also { require(it in 0..7); direct++ }
                    val e = data.element(start)
                    require(e.id in listOf(0xa0L, 0xa3L) && e.end - start <= 65536) { "subtitle-block-id-or-size" }
                    payload += e.end - start
                    require(payload <= MAX)
                    heads.add(point to data.copyOfRange(start, minOf(e.end, data.size)))
                    if (e.end > data.size) extra.add(span.first + data.size until span.first + e.end)
                }
                val tails = if (extra.isEmpty()) emptyList() else read(extra)
                var next = 0
                for ((point, head) in heads) {
                    val data = if (head.element(0).end > head.size) head + tails[next++] else head
                    val group = data.element(0)
                    require(group.end == data.size)
                    val block = if (group.id == 0xa0L) group.child(0xa1)!! else group
                    val (id, offset) = data.vint(block.start, false)
                    require(id == track.toLong() && offset + 3 <= block.end && data[offset + 2].toInt() and 6 == 0) { "subtitle-block-track-or-lacing" }
                    // Match the native Matroska extractor: skip text samples without BlockDuration.
                    val duration = if (group.id == 0xa0L) group.child(0x9b)?.number()?.let(::ms) else null
                    if (duration == null) { skippedDuration++; continue }
                    var line = String(data, offset + 3, block.end - offset - 3, Charsets.UTF_8).trim()
                    if (codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA") {
                        line = line.split(',', limit = 9).getOrNull(8)?.replace(tags, "")
                            ?.replace("\\N", "\n")?.replace("\\n", "\n")?.replace("\\h", " ") ?: error("ASS")
                    }
                    if (line.isBlank()) { skippedBlank++; continue }
                    out.append(++count).append('\n').append(stamp(point.time)).append(" --> ")
                        .append(stamp(point.time + duration.coerceAtLeast(1))).append('\n').append(line).append("\n\n")
                    require(out.length <= MAX)
                }
                done += batch.size
                android.util.Log.i(TAG, "BLOCK_BATCH track=$track done=$done total=${points.size} direct=$direct headerReads=$headerReads headerHits=$headerHits nativeHeaderHits=$nativeHeaderHits ms=${now() - started}")
                report(done * 100 / points.size)
            }
            android.util.Log.i(TAG, "BLOCK_PLAN track=$track points=${points.size} direct=$direct headerReads=$headerReads headerHits=$headerHits nativeHeaderHits=$nativeHeaderHits")
            val bytes = out.toString().toByteArray().also { require(it.size in 1..MAX) { "no-valid-text-cues" } }
            android.util.Log.i(TAG, "BLOCKS_READY track=$track cues=$count skippedDuration=$skippedDuration skippedBlank=$skippedBlank bytes=${bytes.size} ms=${now() - started}")
            return bytes
        } catch (e: Exception) {
            android.util.Log.w(TAG, "PARSE_END track=$track stage=$stage percent=$lastProgress type=${e.javaClass.simpleName} ms=${now() - started} reason=${e.message?.takeIf { it in setOf("cluster-id", "subtitle-block-id-or-size", "subtitle-block-track-or-lacing", "no-valid-text-cues", "range-outside-file", "etag-changed", "range-size-changed") } ?: "see-origin"} origin=${e.stackTrace.firstOrNull { it.className.startsWith("com.hsp1020.elevate.") }?.let { "${it.fileName}:${it.lineNumber}" }}")
            throw e
        }
    }
}

private fun ByteArray.vint(p: Int, id: Boolean): Pair<Long, Int> {
    val first = this[p].toInt() and 255
    val width = Integer.numberOfLeadingZeros(first) - 23
    require(width in 1..(if (id) 4 else 8))
    var n = (if (id) first else first and (255 shr width)).toLong()
    for (i in 1 until width) n = (n shl 8) or (this[p + i].toLong() and 255)
    return n to p + width
}
