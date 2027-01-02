package com.hsp1020.elevate

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.mp4.TrackSampleTable
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer

internal sealed interface EmbeddedTextIndex {
    val count: Int
    val extension: String
    val mimeType: String
}

/** Non-fragmented MP4: copy text sample descriptors from the host, then
 * read the original samples through the existing local/HTTP range pipeline. */
internal object Mp4Text {
    private const val MAX = 4 * 1024 * 1024
    private const val MAX_SAMPLE = 65536
    private const val MAX_SAMPLES = 20000

    data class Sample(val startUs: Long, val endUs: Long, val offset: Long, val size: Int)
    data class Index(
        val codec: String, val subsampleOffsetUs: Long,
        val initializationData: List<ByteArray>, val samples: List<Sample>
    ) : EmbeddedTextIndex {
        override val count get() = samples.size
        override val extension get() = "srt"
        override val mimeType get() = "application/x-subrip"
    }

    private fun minimumPayload(mime: String?) = when (mime) {
        MimeTypes.APPLICATION_TX3G -> 3 // two-byte zero text length denotes a clear sample
        MimeTypes.APPLICATION_MP4VTT -> 9 // an eight-byte vtte box denotes a clear sample
        MimeTypes.APPLICATION_TTML -> 1
        else -> Int.MAX_VALUE
    }

    private fun validTable(table: TrackSampleTable, limit: Int = MAX_SAMPLES): Boolean {
        val n = table.sampleCount
        return n in 1..limit && table.offsets.size == n &&
            table.sizes.size == n && table.timestampsUs.size == n
    }

    private fun end(table: TrackSampleTable, i: Int): Long =
        if (i + 1 < table.sampleCount) table.timestampsUs[i + 1] else table.durationUs

    fun snapshot(table: TrackSampleTable, reject: (String) -> Nothing?): Index? {
        val format = table.track.format
        val codec = format.sampleMimeType ?: return reject("codec-unavailable")
        val minimum = minimumPayload(codec)
        if (minimum == Int.MAX_VALUE) return reject("unsupported-text-codec")
        if (!validTable(table)) return reject("invalid-sample-table count=${table.sampleCount}")
        if (format.initializationData.sumOf { it.size.toLong() } > MAX) return reject("invalid-initialization-data")
        val samples = ArrayList<Sample>()
        var bytes = 0L
        for (i in 0 until table.sampleCount) {
            val start = table.timestampsUs[i]
            val finish = end(table, i)
            val size = table.sizes[i]
            if (size < 0 || (i > 0 && start < table.timestampsUs[i - 1]))
                return reject("invalid-sample-order-or-size index=$i")
            if (size < minimum) continue
            // Replacement formats end at the next sample, including empty
            // samples. TTML supplies its own internal times.
            if (codec != MimeTypes.APPLICATION_TTML && (finish <= start || finish <= 0)) continue
            val offset = table.offsets[i]
            if (size > MAX_SAMPLE || offset < 0 || offset > Long.MAX_VALUE - size ||
                start == C.TIME_UNSET) return reject("invalid-sample index=$i size=$size")
            bytes += size
            if (bytes > MAX || samples.size >= 10000) return reject("sample-budget")
            samples.add(Sample(start, finish, offset, size))
        }
        if (samples.isEmpty()) return reject("no-text-samples")
        return Index(codec, format.subsampleOffsetUs, format.initializationData.map { it.copyOf() }, samples)
    }

    // No payload requests for sync. Use nonempty replacement samples as
    // candidate onsets. TTML document timestamps do not represent cue onsets.
    fun starts(table: TrackSampleTable): LongArray? {
        val codec = table.track.format.sampleMimeType
        val minimum = when (codec) {
            MimeTypes.APPLICATION_TX3G, MimeTypes.APPLICATION_MP4VTT -> minimumPayload(codec)
            // An SPU header (4), control header (4), stop (1) and terminator (1)
            // can form a ten-byte clear packet. Size alone cannot prove visibility.
            // Keep VobSub support local to sync; snapshot() remains text-only.
            MimeTypes.APPLICATION_VOBSUB -> 11
            else -> return null
        }
        // Count clear samples too. The payload extraction budget stays unchanged.
        if (!validTable(table, 2 * AutomaticSubtitleSync.MAX_CUES)) return null
        val values = LongArray(table.sampleCount)
        var count = 0
        for (i in 0 until table.sampleCount) {
            val start = table.timestampsUs[i]
            if (i > 0 && start < table.timestampsUs[i - 1]) return null
            if (start >= 0 && end(table, i) > start && table.sizes[i] in minimum..MAX_SAMPLE)
                values[count++] = start / 1000
        }
        return if (count in 40..AutomaticSubtitleSync.MAX_CUES) values.copyOf(count) else null
    }

    // Media3's MP4 text parsers expect positive, bounded atom sizes.
    private fun boxes(data: ByteArray, start: Int, limit: Int, nested: Boolean) {
        val buffer = ByteBuffer.wrap(data)
        var pos = start
        while (pos < limit) {
            require(limit - pos >= 8)
            val size = buffer.getInt(pos)
            require(size in 8..(limit - pos))
            if (nested && buffer.getInt(pos + 4) == 0x76747463) // vttc
                boxes(data, pos + 8, pos + size, false)
            pos += size
        }
    }

    private data class Line(val start: Long, val end: Long, val text: String)

    suspend fun extract(
        index: Index, read: suspend (List<LongRange>) -> List<ByteArray>,
        stream: (suspend (List<LongRange>, suspend (Int, ByteArray, Int) -> Unit) -> Unit)?,
        progress: suspend (Int) -> Unit
    ): ByteArray {
        val samples = index.samples
        val ranges = samples.map { it.offset until it.offset + it.size }
        val payloads = arrayOfNulls<ByteArray>(samples.size)
        val lock = Mutex()
        var done = 0
        var last = 0
        suspend fun consume(i: Int, data: ByteArray, from: Int) {
            currentCoroutineContext().ensureActive()
            val size = samples[i].size
            require(from >= 0 && from <= data.size - size)
            payloads[i] = data.copyOfRange(from, from + size)
            lock.withLock {
                val percent = ++done * 90 / samples.size
                if (percent - last >= 5) {
                    last = percent
                    progress(percent)
                }
            }
        }
        if (stream != null) stream.invoke(ranges, ::consume)
        else for ((i, range) in ranges.withIndex()) consume(i, read(listOf(range)).single(), 0)

        // Use the host's existing text decoders, serially on the extraction
        // dispatcher. The exported SRT preserves plain text and timing.
        val format = Format.Builder().setSampleMimeType(index.codec)
            .setSubsampleOffsetUs(index.subsampleOffsetUs)
            .setInitializationData(index.initializationData).build()
        val parser = DefaultSubtitleParserFactory().create(format)
        val lines = ArrayList<Line>()
        var chars = 0L
        for ((i, sample) in samples.withIndex()) {
            currentCoroutineContext().ensureActive()
            val data = checkNotNull(payloads[i])
            payloads[i] = null
            when (index.codec) {
                MimeTypes.APPLICATION_TX3G -> {
                    require(data.size >= 2)
                    val length = ((data[0].toInt() and 255) shl 8) or (data[1].toInt() and 255)
                    require(length <= data.size - 2)
                    if (length == 0) continue
                    if (data.size - 2 - length >= 8) boxes(data, 2 + length, data.size, false)
                }
                MimeTypes.APPLICATION_MP4VTT -> boxes(data, 0, data.size, true)
            }
            parser.parse(data, SubtitleParser.OutputOptions.allCues()) { group ->
                val text = group.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotBlank) }
                    .joinToString("\n")
                if (text.isNotBlank()) {
                    val startUs = when {
                        group.startTimeUs == C.TIME_UNSET -> sample.startUs
                        index.subsampleOffsetUs == Format.OFFSET_SAMPLE_RELATIVE -> sample.startUs + group.startTimeUs
                        else -> group.startTimeUs + index.subsampleOffsetUs
                    }
                    val endUs = if (group.durationUs == C.TIME_UNSET) sample.endUs
                        else startUs + group.durationUs
                    if (endUs > maxOf(0L, startUs)) {
                        val start = maxOf(0L, startUs) / 1000
                        val end = maxOf(start + 1, endUs / 1000)
                        chars += text.length
                        require(chars <= MAX && lines.size < 10000)
                        lines.add(Line(start, end, text))
                    }
                }
            }
        }
        require(lines.isNotEmpty()) { "no-valid-text-cues" }
        val out = buildString {
            for ((i, line) in lines.sortedBy { it.start }.withIndex()) {
                append(i + 1).append('\n')
                append(MatroskaText.stamp(line.start)).append(" --> ").append(MatroskaText.stamp(line.end))
                append('\n').append(line.text).append("\n\n")
                require(length <= MAX)
            }
        }.toByteArray(Charsets.UTF_8)
        require(out.size in 1..MAX)
        progress(100)

        return out
    }
}
