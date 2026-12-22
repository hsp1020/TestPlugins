package com.hsp1020.elevate

import java.util.Locale

/** Retimes only event timestamps; preserve the original ASS styles, tags, drawings and fonts. */
internal object AssOverlayTiming {
    private val timestamp = Regex("""(\d+):(\d{1,2}):(\d{1,2})\.(\d{1,3})""")

    private fun parse(value: String): Long? {
        val m = timestamp.matchEntire(value.trim()) ?: return null
        val hours = m.groupValues[1].toLongOrNull() ?: return null
        val minutes = m.groupValues[2].toLongOrNull() ?: return null
        val seconds = m.groupValues[3].toLongOrNull() ?: return null
        val fraction = m.groupValues[4].padEnd(3, '0').toLongOrNull() ?: return null
        if (hours > 1000 || minutes >= 60 || seconds >= 60) return null
        return (hours * 3600 + minutes * 60 + seconds) * 1000 + fraction
    }

    private fun format(ms: Long): String {
        val cs = (ms.coerceAtLeast(0L) + 5) / 10
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d",
            cs / 360000, cs / 6000 % 60, cs / 100 % 60, cs % 100)
    }

    private fun index(starts: LongArray, time: Long): Int {
        var lo = 0
        var hi = starts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= time) lo = mid + 1 else hi = mid
        }
        return (lo - 1).coerceAtLeast(0)
    }

    fun retime(utf8: ByteArray, starts: LongArray, time: (Long, Int) -> Long): ByteArray? {
        if (starts.isEmpty()) return null
        var events = false
        var columns = emptyList<String>()
        var startColumn = -1
        var endColumn = -1
        var changed = false
        val output = StringBuilder(utf8.size)
        for (line in utf8.toString(Charsets.UTF_8).lineSequence()) {
            val trimmed = line.trimStart('\uFEFF', ' ', '\t')
            if (trimmed.startsWith("[")) {
                events = trimmed.trimEnd().equals("[Events]", true)
                columns = emptyList()
            } else if (events && trimmed.startsWith("Format:", true)) {
                columns = trimmed.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                startColumn = columns.indexOf("start")
                endColumn = columns.indexOf("end")
            } else if (events && trimmed.startsWith("Dialogue:", true)) {
                if (startColumn < 0 || endColumn < 0 || columns.lastOrNull() != "text") return null
                val colon = line.indexOf(':')
                val fields = line.substring(colon + 1).split(',', limit = columns.size).toMutableList()
                if (fields.size != columns.size) return null
                val start = parse(fields[startColumn]) ?: return null
                val end = parse(fields[endColumn]) ?: return null
                val i = index(starts, start)
                val nextStart = time(start, i).coerceAtLeast(0)
                val nextEnd = time(end, i)
                changed = true
                if (nextEnd <= 0) continue
                fields[startColumn] = format(nextStart)
                fields[endColumn] = format(nextEnd.coerceAtLeast(nextStart + 10))
                output.append(line.substring(0, colon + 1)).append(fields.joinToString(",")).append('\n')
                continue
            }
            output.append(line).append('\n')
        }
        return if (changed) output.toString().toByteArray(Charsets.UTF_8) else null
    }
}
