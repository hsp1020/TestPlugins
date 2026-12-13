package com.hsp1020.elevate

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/** Random access only. Never consume a full response from a server ignoring Range. */
internal class MatroskaText(private val read: suspend (List<LongRange>) -> List<ByteArray>) {
    companion object {
        private const val MAX = 4 * 1024 * 1024
        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
        private val tags = Regex("""\{\\[^}]*}""")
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
        // Grow only on success. Remember a server limit, including single-range-only origins.
        suspend fun fetch(ranges: List<LongRange>): List<ByteArray> {
            val result = ArrayList<ByteArray>()
            while (result.size < ranges.size) {
                val group = ranges.subList(result.size, minOf(ranges.size, result.size + batch)).map {
                    require(it.first >= 0 && it.first < size)
                    it.first..minOf(it.last, size - 1)
                }
                try {
                    result.addAll(get(group))
                    if (group.size == batch && batch > 1) batch = minOf(ceiling, batch * 2)
                } catch (e: UnsupportedBatch) {
                    if (group.size == 1) throw e
                    ceiling = Integer.highestOneBit(group.size - 1)
                    batch = ceiling
                }
            }
            return result
        }

        private class UnsupportedBatch : IOException()
        private suspend fun get(group: List<LongRange>): List<ByteArray> = suspendCancellableCoroutine { result ->
            val req = request.newBuilder().header("Accept-Encoding", "identity")
                .header("Range", group.joinToString(",", "bytes=") { "${it.first}-${it.last}" })
                .apply { validator?.let { header("If-Range", it) } }.build()
            val call = client.newCall(req)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    result.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    result.resumeWith(runCatching { response.use { parse(it, group) } })
                }
            })
        }

        private fun parse(response: Response, group: List<LongRange>): List<ByteArray> {
            if (group.size > 1 && response.code in listOf(200, 400, 416, 431, 501))
                throw UnsupportedBatch()
            check(response.code == 206)
            val tag = response.header("ETag")?.takeUnless { it.startsWith("W/") }
            if (validator == null) validator = tag
            check(tag == null || validator == tag)
            val source = checkNotNull(response.body).source()
            val boundary = response.header("Content-Type")?.substringAfter("boundary=", "")
                ?.substringBefore(';')?.trim()?.trim('"')?.takeIf { it.length in 1..100 }
            if (group.size > 1 && boundary == null) throw UnsupportedBatch()
            val parts = mutableMapOf<Long, ByteArray>()
            var remaining = group.sumOf { it.last - it.first + 1 } + 4096L
            while (parts.size < group.size) {
                var value = response.header("Content-Range")
                if (boundary != null) {
                    var line = source.readUtf8LineStrict(256)
                    if (line.isEmpty()) line = source.readUtf8LineStrict(256)
                    if (line != "--$boundary") throw UnsupportedBatch()
                    value = null
                    for (i in 0..15) {
                        val header = source.readUtf8LineStrict(1024)
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Range:", true)) value = header.substringAfter(':').trim()
                    }
                }
                val (a, b, total) = contentRange.matchEntire(value.orEmpty())?.destructured
                    ?: throw UnsupportedBatch()
                val start = a.toLong()
                val end = b.toLong()
                if (size == Long.MAX_VALUE) size = total.toLong()
                check(total.toLong() == size && start in 0..end && end < size)
                val covered = group.filter { it.first >= start && minOf(it.last, size - 1) <= end }
                if (covered.isEmpty() || end - start >= remaining || covered.any { it.first in parts })
                    throw UnsupportedBatch()
                val data = source.readByteArray(end - start + 1)
                remaining -= data.size
                for (span in covered) parts[span.first] = data.copyOfRange(
                    (span.first - start).toInt(), minOf(data.size.toLong(), span.last - start + 1).toInt())
                if (boundary == null && parts.size < group.size) throw UnsupportedBatch()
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
        fun text() = String(bytes, start, end - start, Charsets.UTF_8)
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

    internal data class Point(val time: Long, val duration: Long?, val cluster: Long, val relative: Long)
    internal data class TrackIndex(val codec: String, val scale: Long, val points: List<Point>)
    private data class Index(val tracks: Element, val cues: Element, val scale: Long, val base: Long)
    private var index: Index? = null

    private suspend fun bytes(p: Long, n: Int): ByteArray {
        require(p >= 0 && n in 1..MAX && p < Long.MAX_VALUE - n)
        return read(listOf(p until p + n)).single()
    }

    private suspend fun load(): Index {
        val head = bytes(0, 16384)
        val header = head.element(0)
        require(header.id == 0x1a45dfa3L)
        val segment = head.element(header.end)
        require(segment.id == 0x18538067L)
        val base = segment.start.toLong()
        val positions = mutableMapOf<Long, Long>()
        var p = segment.start
        while (p < head.size - 12) {
            val e = head.element(p)
            positions[e.id] = p.toLong()
            if (e.id == 0x1f43b675L || e.id == 0x114d9b74L) break
            p = e.end
        }
        suspend fun table(id: Long): Element {
            val pos = positions.getValue(id)
            val first = if (pos <= head.size - 12) head.copyOfRange(pos.toInt(), head.size)
                else bytes(pos, 8192)
            val e = first.element(0)
            require(e.id == id && e.end <= MAX)
            if (e.end <= first.size) return e
            val all = first + bytes(pos + first.size, e.end - first.size)
            require(all.size == e.end)
            return all.element(0)
        }
        if (0x114d9b74L in positions) {
            for (entry in table(0x114d9b74).children().filter { it.id == 0x4dbbL }) {
                val id = entry.child(0x53ab)?.number() ?: continue
                val offset = entry.child(0x53ac)?.number() ?: continue
                positions[id] = base + offset
            }
        }
        require(0x1c53bb6bL in positions) { "No seekable subtitle index" }
        val scale = table(0x1549a966).child(0x2ad7b1)?.number() ?: 1000000L
        require(scale in 1..1000000000L)
        return Index(table(0x1654ae6b), table(0x1c53bb6b), scale, base)
    }

    suspend fun extract(track: Int, native: TrackIndex? = null): ByteArray {
        if (native != null) {
            try {
                return extractTrack(track, native, nativeIndex = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Incomplete native cues or unsupported blocks: retain the independent fallback.
                currentCoroutineContext().ensureActive()
            }
        }
        return extractTrack(track, loadTrack(track), nativeIndex = false)
    }

    private suspend fun loadTrack(track: Int): TrackIndex {
        val idx = index ?: load().also { index = it }
        val info = idx.tracks.children().first { it.id == 0xaeL && it.child(0xd7)?.number() == track.toLong() }
        require(info.child(0x83)?.number() == 17L && info.child(0x6d80) == null)
        val codec = requireNotNull(info.child(0x86)?.text())
        require(codec in listOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA", "S_TEXT/WEBVTT"))
        fun ms(n: Long): Long {
            require(n <= Long.MAX_VALUE / idx.scale)
            return n * idx.scale / 1000000
        }
        val points = ArrayList<Point>()
        for (cue in idx.cues.children().filter { it.id == 0xbbL }) {
            for (loc in cue.children().filter { it.id == 0xb7L }) {
                if (loc.child(0xf7)?.number() != track.toLong()) continue
                val cluster = idx.base + loc.child(0xf1)!!.number()
                val relative = loc.child(0xf0)?.number() ?: 0L
                require(cluster > 0 && relative < Long.MAX_VALUE - cluster - MAX)
                points.add(Point(ms(cue.child(0xb3)!!.number()), loc.child(0xb2)?.number()?.let(::ms),
                    cluster, relative))
                check(points.size <= 10000)
            }
        }
        return TrackIndex(codec, idx.scale, points)
    }

    private suspend fun extractTrack(track: Int, index: TrackIndex, nativeIndex: Boolean): ByteArray {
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
        val starts = clusters.zip(read(clusters.map { it..it + 11 })).associate { (pos, data) ->
            val cluster = data.element(0)
            require(cluster.id == 0x1f43b675L)
            pos to pos + cluster.start
        }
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
        var indexInTrack = 0
        var payload = 0L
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
                    require(e.id in listOf(0xa0L, 0xa3L) && e.end - start <= 65536)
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
                require(id == track.toLong() && offset + 3 <= block.end && data[offset + 2].toInt() and 6 == 0)
                indexInTrack++
                val exactDuration = point.duration ?: (if (group.id == 0xa0L) group.child(0x9b)?.number()?.let(::ms) else null)
                // CloudStream does not retain CueDuration. Consult raw Cues instead of
                // estimating a duration when the native index and block cannot supply one.
                if (nativeIndex) require(exactDuration != null)
                val duration = exactDuration
                    ?: minOf(3000L, (points.getOrNull(indexInTrack)?.time ?: Long.MAX_VALUE) - point.time)
                var line = String(data, offset + 3, block.end - offset - 3, Charsets.UTF_8).trim()
                if (codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA") {
                    line = line.split(',', limit = 9).getOrNull(8)?.replace(tags, "")
                        ?.replace("\\N", "\n")?.replace("\\n", "\n")?.replace("\\h", " ") ?: error("ASS")
                }
                if (line.isBlank()) continue
                out.append(++count).append('\n').append(stamp(point.time)).append(" --> ")
                    .append(stamp(point.time + duration.coerceAtLeast(1))).append('\n').append(line).append("\n\n")
                require(out.length <= MAX)
            }
        }
        return out.toString().toByteArray().also { require(it.size in 1..MAX) }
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
