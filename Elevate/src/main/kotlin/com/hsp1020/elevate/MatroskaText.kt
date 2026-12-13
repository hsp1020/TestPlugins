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
internal class MatroskaText(private val read: suspend (List<LongRange>) -> List<ByteArray>) {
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

        fun remote(client: OkHttpClient, request: Request): MatroskaText {
            val source = HttpRanges(client, request)
            return MatroskaText(source::fetch)
        }
    }

    private class HttpRanges(val client: OkHttpClient, val request: Request) {
        private var size = Long.MAX_VALUE
        private var batch = 8
        private var ceiling = 64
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
                        val wave = ranges.subList(result.size, minOf(ranges.size, result.size + PARALLEL))
                            .map(::clamp)
                        val replies = coroutineScope {
                            wave.map { span -> async { get(listOf(span)) } }.awaitAll()
                        }
                        replies.forEach(::accept)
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
            // Cluster sizes are EBML vints. Read their exact widths once per distinct cluster.
            val clusters = points.map { it.cluster }.distinct().sorted()
            val starts = HashMap<Long, Long>(clusters.size)
            for (chunk in clusters.chunked(64)) {
                for ((pos, data) in chunk.zip(read(chunk.map { it..it + 11 }))) {
                    val cluster = data.element(0)
                    require(cluster.id == 0x1f43b675L) { "cluster-id" }
                    starts[pos] = pos + cluster.start
                }
                report(starts.size * 35 / clusters.size)
            }
            android.util.Log.i(TAG, "CLUSTERS_READY track=$track clusters=${clusters.size} ms=${now() - started}")
            stage = "blocks"
            val blocks = points.associateBy { starts.getValue(it.cluster) + it.relative }.toSortedMap()
            require(blocks.size == points.size)
            val spans = ArrayList<LongRange>()
            for (pos in blocks.keys) {
                val last = spans.lastOrNull()
                if (last != null && pos <= last.last + 80 && pos - last.first < 8192)
                    spans[spans.lastIndex] = last.first..pos + 127
                else spans.add(pos..pos + 127)
            }
            val out = StringBuilder()
            var count = 0
            var payload = 0L
            var skippedDuration = 0
            var skippedBlank = 0
            var done = 0
            android.util.Log.i(TAG, "BLOCK_PLAN track=$track points=${points.size} spans=${spans.size}")
            for (batch in spans.chunked(64)) {
                currentCoroutineContext().ensureActive()
                val windows = read(batch)
                val extra = mutableListOf<LongRange>()
                val heads = mutableListOf<Pair<Point, ByteArray>>()
                for ((i, span) in batch.withIndex()) {
                    for ((pos, point) in blocks.subMap(span.first, span.last + 1)) {
                        val data = windows[i]
                        val start = (pos - span.first).toInt()
                        val e = data.element(start)
                        require(e.id in listOf(0xa0L, 0xa3L) && e.end - start <= 65536) { "subtitle-block-id-or-size" }
                        payload += e.end - start
                        require(payload <= MAX)
                        heads.add(point to data.copyOfRange(start, minOf(e.end, data.size)))
                        if (e.end > data.size) extra.add(span.first + data.size until span.first + e.end)
                    }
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
                report(35 + done * 65 / spans.size)
            }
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
