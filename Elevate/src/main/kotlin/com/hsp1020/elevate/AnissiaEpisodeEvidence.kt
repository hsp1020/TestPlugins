package com.hsp1020.elevate

import java.text.Normalizer

/** Compact, season-scoped episode evidence shared by posts, attachments and archive entries. */
internal object AnissiaEpisodeEvidence {
    data class Span(val season: Int?, val first: Int, val last: Int = first) {
        fun contains(episode: Int, expectedSeason: Int?) =
            (season == null || expectedSeason == null || season == expectedSeason) && episode in first..last
        val multiple get() = first != last
    }

    private const val DASH = """(?:[-~–—−〜～]|至|到|\bto\b|\bthrough\b)"""
    private const val NUMBER = """(\d{1,4})(?:v\d+)?(?![A-Za-z0-9])"""
    private const val EN_NUMBER = """(\d{1,4})(?:v\d+)?(?:(?![A-Za-z0-9])|(?=e\d))"""
    private const val EP = """(?:episodes?|ep|e)[ ._-]*"""
    private const val UNIT = """(?:화|회|부(?!작)|편|話|话|集)"""
    private const val PREFIX = """(?:제|第)\s*"""
    private const val FILE_END = """\.(?:ass|ssa|srt|vtt|smi|zip|rar|7z)$"""
    private val englishFirst = Regex(
        """(?i)(?<![A-Za-z0-9])(?:s(\d{1,2})[ ._-]*)?$EP$EN_NUMBER""" +
            """(?:\s*$DASH\s*(?:s(\d{1,2})[ ._-]*)?(?:$EP)?$EN_NUMBER)?"""
    )
    private val englishTail = Regex(
        """(?i)(?:\s*[,、+]\s*|(?=e\d))(?:s(\d{1,2})[ ._-]*)?(?:$EP)?$EN_NUMBER""" +
            """(?:\s*$DASH\s*(?:s(\d{1,2})[ ._-]*)?(?:$EP)?$EN_NUMBER)?"""
    )
    private val seasonToken = Regex("""(?i)(?<![A-Za-z0-9])s(?:eason)?[ ._-]*(\d{1,2})(?!\d)|(?:(?:시즌|シーズン)\s*(\d{1,2})|第\s*(\d{1,2})\s*(?:季|期))|(?<!\d)(\d{1,2})\s*(?:기|期)(?!\d)""")
    private val full = Regex("""(?i)(?:(?:총|전체)\s*$NUMBER\s*(?:부작|화|회)|全\s*$NUMBER\s*(?:集|話|话)|$NUMBER\s*부작)""")
    // One term can carry an episode unit on either endpoint. A list can mix singles and ranges.
    private const val TERM = """(?:$PREFIX)?$NUMBER(?:\s*$UNIT)?(?:\s*$DASH\s*(?:$PREFIX)?$NUMBER(?:\s*$UNIT)?)?"""
    private val expression = Regex("""(?i)(?<![A-Za-z0-9])$TERM(?:\s*[,、+]\s*$TERM)*""")
    private val term = Regex(TERM, RegexOption.IGNORE_CASE)
    private val markedUnit = Regex(UNIT)
    private val separator = Regex("""[,、+]""")
    private val bareEnd = Regex("""(?i)^\s*(?:[)\],+:;.(\[]|완결|完|end\b|$FILE_END|$)""")
    private val bracketSingle = Regex("""(?i)[(\[]\s*$NUMBER\s*[)\]]""")
    private val releaseSingle = Regex("""(?i)(?:^|\s[-–—]\s|[._-]|\s)$NUMBER(?=\s*(?:\(|\[|$FILE_END|$))""")
    private val date = Regex("""(?<!\d)(?:18|19|20)\d{2}[-./]\d{1,2}[-./]\d{1,2}(?!\d)""")
    private val technicalNumbers = setOf(360, 480, 540, 576, 720, 1080, 1440, 2160, 4320)
    private fun bareNumber(n: Int) = n > 0 && n !in 1800..2099 && n !in technicalNumbers
    private fun seasonOf(name: String): Int? = seasonToken.findAll(name)
        .mapNotNull { m -> m.groupValues.drop(1).firstNotNullOfOrNull { it.toIntOrNull() } }
        .distinct().singleOrNull()

    /** Do not treat an archive's folder range as the identity of every file inside it. */
    fun fileSpans(path: String): List<Span> {
        val normalized = Normalizer.normalize(path.replace('\\', '/'), Normalizer.Form.NFKC)
        val base = normalized.substringAfterLast('/')
        val folderSeason = seasonOf(normalized.substringBeforeLast('/', ""))
        return spans(base).map { span ->
            if (span.season == null && folderSeason != null) span.copy(season = folderSeason) else span
        }
    }

    fun spans(raw: String): List<Span> {
        val name = date.replace(Normalizer.normalize(raw, Normalizer.Form.NFKC), " ")
        val inheritedSeason = seasonOf(name)
        val result = mutableListOf<Span>()
        fun add(season: Int?, a: Int?, b: Int? = a) {
            if (a != null && b != null && a > 0 && a <= b) result += Span(season, a, b)
        }
        // The explicit E token takes priority over all unqualified numbers.
        var consumed = -1
        for (firstMatch in englishFirst.findAll(name)) {
            if (firstMatch.range.first <= consumed) continue
            var current = firstMatch
            var season = inheritedSeason
            while (true) {
                val (s, a, endSeason, b) = current.destructured
                season = s.toIntOrNull() ?: season
                val first = a.toIntOrNull()
                val last = b.toIntOrNull() ?: first
                val otherSeason = endSeason.toIntOrNull()
                if (otherSeason != null && season != null && season != otherSeason) {
                    // Cross-season pack: endpoint identity is known; intermediate season lengths are not.
                    add(season, first)
                    add(otherSeason, last)
                    season = otherSeason
                } else add(season ?: otherSeason, first, last)
                consumed = current.range.last
                val next = englishTail.find(name, consumed + 1)
                    ?.takeIf { it.range.first == consumed + 1 } ?: break
                current = next
            }
        }
        if (consumed >= 0) return result.distinct()

        val used = mutableListOf<IntRange>()
        for (m in full.findAll(name)) {
            val count = m.groupValues.drop(1).firstNotNullOfOrNull { it.toIntOrNull() }
            add(inheritedSeason, 1, count)
            used += m.range
        }
        val ranges = expression.findAll(name).toList()
        // Prefer locally marked spans or lists (화/회/集 etc.) over bare numbers.
        for (marked in listOf(true, false)) {
            if (!marked && result.isNotEmpty()) break
            for (m in ranges) {
                if (markedUnit.containsMatchIn(m.value) != marked ||
                    used.any { m.range.first <= it.last && it.first <= m.range.last }) continue
                val terms = term.findAll(m.value).mapNotNull {
                    val a = it.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                    val b = it.groupValues[2].toIntOrNull() ?: a
                    a to b
                }.toList()
                if (!marked) {
                    if (terms.isEmpty() || terms.size == 1 && terms[0].first == terms[0].second &&
                        !separator.containsMatchIn(m.value)) continue
                    if (!bareEnd.containsMatchIn(name.substring(m.range.last + 1)) ||
                        terms.any { (a, b) -> a <= 0 || b <= 0 || a in 1800..2099 || b in 1800..2099 ||
                            (a == b && !bareNumber(a)) }) continue
                }
                terms.forEach { (a, b) -> add(inheritedSeason, a, b) }
                used += m.range
            }
        }
        if (result.isEmpty() && used.isEmpty()) {
            bracketSingle.findAll(name).forEach { m ->
                m.groupValues[1].toIntOrNull()?.takeIf(::bareNumber)?.let { add(inheritedSeason, it) }
            }
            if (result.isEmpty()) releaseSingle.findAll(name).forEach { m ->
                m.groupValues[1].toIntOrNull()?.takeIf(::bareNumber)?.let { add(inheritedSeason, it) }
            }
        }
        return result.distinct()
    }

    fun match(spans: List<Span>, episode: Int?, season: Int? = null): Boolean =
        episode == null || spans.any { it.contains(episode, season) }

    fun bundled(spans: List<Span>): Boolean = spans.any { it.multiple } || spans.distinct().size > 1

    fun single(spans: List<Span>, episode: Int?, season: Int? = null): Boolean =
        spans.singleOrNull()?.let { !it.multiple && (episode == null || it.contains(episode, season)) } == true
}
