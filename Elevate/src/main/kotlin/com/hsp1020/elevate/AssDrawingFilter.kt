package com.hsp1020.elevate

/** Change only Dialogue text in a display copy; a null result means the input is unchanged. */
internal object AssDrawingFilter {
    private val overrideTag = Regex("""\{[^}]*\}""")
    private val drawingMode = Regex("""\\p\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val lineBreaks = charArrayOf('\r', '\n')

    fun columns(format: String): Int {
        val line = format.trimStart('\uFEFF', ' ', '\t')
        if (!line.startsWith("Format:", true)) return 0
        val names = line.substringAfter(':').split(',')
        return names.size.takeIf { it > 1 && names.last().trim().equals("Text", true) } ?: 0
    }

    private fun dialogue(line: String, columns: Int): String? {
        if (columns < 2 || !line.trimStart(' ', '\t').startsWith("Dialogue:", true)) return null
        var start = 0
        repeat(columns - 1) {
            start = line.indexOf(',', start) + 1
            if (start == 0) return null
        }
        val raw = line.substring(start)
        if (!drawingMode.containsMatchIn(raw)) return null
        var cursor = 0
        var drawing = false
        var removed = false
        val visible = buildString {
            for (tag in overrideTag.findAll(raw)) {
                if (!drawing) append(raw, cursor, tag.range.first)
                else if (cursor < tag.range.first) removed = true
                append(tag.value)
                for (mode in drawingMode.findAll(tag.value)) {
                    drawing = (mode.groupValues[1].toIntOrNull() ?: 0) > 0
                }
                cursor = tag.range.last + 1
            }
            if (!drawing) append(raw, cursor, raw.length)
            else if (cursor < raw.length) removed = true
        }
        return if (removed) line.substring(0, start) + visible else null
    }

    fun filter(data: ByteArray, offset: Int, length: Int, sampleColumns: Int = 0): ByteArray? {
        if (offset < 0 || length < 2 || offset > data.size - length) return null
        val end = offset + length
        // Matroska ASS is UTF-8. Preserve all bytes of other encodings, including
        // BOM-marked UTF-16, rather than converting the original file to UTF-8.
        val first = data[offset].toInt() and 255
        val second = data[offset + 1].toInt() and 255
        val charset = when {
            first == 255 && second == 254 -> Charsets.UTF_16LE
            first == 254 && second == 255 -> Charsets.UTF_16BE
            else -> Charsets.ISO_8859_1
        }
        if (charset == Charsets.ISO_8859_1) {
            var i = offset
            while (i + 1 < end && !(data[i] == 92.toByte() &&
                    (data[i + 1] == 112.toByte() || data[i + 1] == 80.toByte()))) i++
            if (i + 1 >= end) return null
        }
        val script = String(data, offset, length, charset)
        if (!drawingMode.containsMatchIn(script)) return null
        var events = sampleColumns > 0
        var count = sampleColumns
        var pos = 0
        var copied = 0
        var out: StringBuilder? = null
        while (pos < script.length) {
            val lineEnd = script.indexOfAny(lineBreaks, pos).let { if (it < 0) script.length else it }
            val line = script.substring(pos, lineEnd)
            val trimmed = line.removePrefix("\uFEFF").removePrefix("\u00ef\u00bb\u00bf").trimStart(' ', '\t')
            if (trimmed.startsWith("[")) {
                events = trimmed.trimEnd().equals("[Events]", true)
                count = 0
            } else if (events && trimmed.startsWith("Format:", true)) {
                count = columns(trimmed)
            } else if (events && count > 1) {
                dialogue(line, count)?.let { replacement ->
                    val builder = out ?: StringBuilder(script.length).also { out = it }
                    builder.append(script, copied, pos).append(replacement)
                    copied = lineEnd
                }
            }
            pos = lineEnd + 1
            if (lineEnd < script.length && script[lineEnd] == '\r' &&
                pos < script.length && script[pos] == '\n') pos++
        }
        return out?.append(script, copied, script.length)?.toString()?.toByteArray(charset)
    }
}
