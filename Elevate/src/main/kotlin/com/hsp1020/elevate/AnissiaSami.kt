package com.hsp1020.elevate

import org.jsoup.parser.Parser
import java.util.Locale

/** Convert timed SAMI text to the player's existing UTF-8 SubRip path. */
internal object AnissiaSami {
    private val sync = Regex("""(?i)<sync\s+[^<>]*?\bstart\s*=\s*["']?(\d{1,9})(?=["'\s/>])[^<>]*>""")
    private val lineBreak = Regex("""(?i)<br\s*/?>""")
    private val tag = Regex("""<[^<>]*>""")
    private val unsafe = Regex("""(?i)<(?:script|iframe|object|embed)\b""")

    private fun timestamp(ms: Long) = String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
        ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

    fun toSrt(text: String): ByteArray? {
        if (!text.trimStart().startsWith("<SAMI", true) || unsafe.containsMatchIn(text) || '\u0000' in text) return null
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
