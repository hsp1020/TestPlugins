package com.hsp1020.elevate

import java.text.Normalizer
import java.util.Locale

/** Break a same-episode tie from local source labels; the caller validates episode identity. */
internal object SubtitleVariantResolver {
    private val trailing = Regex("""(?i)[0-9](?:v[0-9]+)?\s*[_-]\s*(.+)$""")
    private val leadingBracket = Regex("""^\s*\[([^\[\]]+)\]""")
    private val trailingBracket = Regex("""[0-9](?:v[0-9]+)?\s*\[([^\[\]]+)\]\s*$""", RegexOption.IGNORE_CASE)
    private val tagShape = Regex("""[\p{L}\p{N}][\p{L}\p{N} ._+\-]{1,62}[\p{L}\p{N}]""")
    private val nonWord = Regex("""[^\p{L}\p{N}]+""")
    private val generic = setOf("sub", "subs", "subtitle", "subtitles", "default", "unknown", "english",
        "korean", "japanese", "web", "web dl", "web rip", "webrip", "raw", "raws", "hdtv", "bluray",
        "proper", "repack", "uncensored", "censored", "fixed", "sync", "batch", "complete", "ass", "srt")
    private val technical = Regex("""(?:x?26[456]|av1|hevc|avc|h[ .]?26[456]|\d+(?:p|i|bit|fps|hz)|[ve][0-9]+)(?:\s.*)?""")

    private fun normalize(value: String) =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun tokenString(value: String) = nonWord.replace(normalize(value), " ").trim()

    private fun candidates(name: String): List<String> {
        val stem = normalize(name.replace('\\', '/').substringAfterLast('/').substringBeforeLast('.'))
        return listOfNotNull(
            trailing.find(stem)?.groupValues?.get(1),
            leadingBracket.find(stem)?.groupValues?.get(1),
            trailingBracket.find(stem)?.groupValues?.get(1)
        ).mapNotNull { raw ->
            val tag = raw.trim()
            if (!tag.matches(tagShape) || tag.none(Char::isLetter)) return@mapNotNull null
            tokenString(tag).takeUnless { it in generic || technical.matches(it) }
        }.distinct()
    }

    fun preferredIndex(names: List<String>, sourceNames: List<String>): Int {
        if (names.size < 2 || sourceNames.isEmpty()) return 0
        val tags = names.map(::candidates)
        val shared = tags.flatten().groupingBy { it }.eachCount()
        for (source in sourceNames) {
            val sourceTokens = " " + source.lineSequence().filterNot { "://" in it }
                .joinToString(" | ") { tokenString(it) } + " "
            val selected = tags.indices.filter { index ->
                tags[index].any { shared[it] == 1 && " $it " in sourceTokens }
            }
            if (selected.isNotEmpty()) return selected.singleOrNull() ?: 0
        }
        return 0
    }
}
