package com.hsp1020.elevate

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.jsoup.parser.Parser
import java.util.Locale

/** Convert timed SAMI text to the player's existing UTF-8 SubRip path. */
internal object ElevateSami {
    @Volatile var enabled = false

    // Media3 can reuse a larger buffer. Inspect only the current sample, and
    // avoid decoding ordinary subtitle files or individual video cues twice.
    fun convert(data: ByteArray, offset: Int = 0, length: Int = data.size): ByteArray? {
        if (!enabled || length !in 12..(4 * 1024 * 1024) || offset < 0 || offset > data.size - length) return null
        var i = offset
        val end = offset + length
        // BOM-marked UTF-16 is decoded below. UTF-8 and CP949 share ASCII tags.
        val bom = ((data[i].toInt() and 0xff) shl 8) or (data[i + 1].toInt() and 0xff)
        if (bom != 0xfffe && bom != 0xfeff) {
            if (bom == 0xefbb && data[i + 2] == 0xbf.toByte()) i += 3
            while (i < end && data[i].toInt() in 1..32) i++
            for (letter in "<sami") {
                if (i >= end || !data[i++].toInt().toChar().equals(letter, ignoreCase = true)) return null
            }
        }
        val bytes = if (length == data.size) data else data.copyOfRange(offset, end)
        return decodeText(bytes)?.let(::toSrt)
    }

    fun decodeText(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        if (bytes.size >= 2 && ((bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) ||
                (bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte())))
            return bytes.toString(Charsets.UTF_16).removePrefix("\uFEFF")
        val decoded = runCatching { Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
            ?: runCatching { Charset.forName("MS949").newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
        return decoded?.removePrefix("\uFEFF")?.takeUnless { '\u0000' in it }
    }

    private val sync = Regex("""(?i)<sync\s+[^<>]*?\bstart\s*=\s*["']?(\d{1,9})(?=["'\s/>])[^<>]*>""")
    private val lineBreak = Regex("""(?i)<br\s*/?>""")
    private val tag = Regex("""<[^<>]*>""")
    private val unsafe = Regex("""(?i)<(?:script|iframe|object|embed)\b""")

    private fun timestamp(ms: Long) = String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
        ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

    fun toSrt(text: String): ByteArray? {
        if (!enabled || !text.trimStart().startsWith("<SAMI", true) || unsafe.containsMatchIn(text) || '\u0000' in text) return null
        val output = StringBuilder()
        var count = 0
        var current = sync.find(text) ?: return null
        while (true) {
            val next = current.next()
            val start = current.groupValues[1].toLong()
            val end = next?.groupValues?.get(1)?.toLong() ?: start + 3000
            // Empty SYNC blocks clear the previous caption. Never carry it across a gap.
            val block = text.substring(current.range.last + 1, next?.range?.first ?: text.length)
            val plain = tag.replace(lineBreak.replace(block, "\n"), "")
            val caption = Parser.unescapeEntities(plain, false).replace('\u00a0', ' ')
                .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            if (end > start && caption.isNotEmpty()) {
                if (++count > 100000) return null
                output.append(count).append('\n').append(timestamp(start)).append(" --> ")
                    .append(timestamp(end)).append('\n').append(caption).append("\n\n")
            }
            current = next ?: break
        }
        return if (count == 0) null else output.toString().toByteArray(Charsets.UTF_8)
    }
}
