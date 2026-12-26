package com.hsp1020.elevate

import java.text.Normalizer

/** Compact, season-scoped episode evidence shared by posts, attachments and archive entries. */
internal object SubtitleEpisodeEvidence {
    data class Span(val season: Int?, val first: Int, val last: Int = first) {
        fun contains(episode: Int, expectedSeason: Int?) =
            (season == null || expectedSeason == null || season == expectedSeason) && episode in first..last
        val multiple get() = first != last
    }

    private const val DASH = """(?:[-~–—−〜～]|至|到|\bto\b|\bthrough\b)"""
    private const val BARE_DASH = """(?:$DASH|(?<=\d)_(?=\d))"""
    private const val NUMBER = """(\d{1,4})(?:v\d+)?(?![A-Za-z0-9])"""
    private const val EN_NUMBER = """(\d{1,4})(?:v\d+)?(?:(?![A-Za-z0-9])|(?=e\d))"""
    private const val EP = """(?:episodes?|에피소드|ep|e)[ ._-]*"""
    private const val UNIT = """(?:화|회|부(?!작)|편|話|话|集)"""
    private const val PREFIX = """(?:제|第)\s*"""
    private const val FILE_END = """\.(?:ass|ssa|srt|vtt|smi|sami|zip|rar|7z)$"""
    private val englishFirst = Regex(
        """(?i)(?<![A-Za-z0-9])(?:s(\d{1,2})[ ._-]*)?$EP$EN_NUMBER""" +
            """(?:\s*$DASH\s*(?:s(\d{1,2})[ ._-]*)?(?:$EP)?$EN_NUMBER)?"""
    )
    private val englishTail = Regex(
        """(?i)(?:\s*[,、+]\s*|(?=e\d))(?:s(\d{1,2})[ ._-]*)?(?:$EP)?$EN_NUMBER""" +
            """(?:\s*$DASH\s*(?:s(\d{1,2})[ ._-]*)?(?:$EP)?$EN_NUMBER)?"""
    )
    private const val SEASON_NUM = """(?:\d{1,2}|[IVXLCDM]+|[一二三四五六七八九十]{1,3})"""
    private const val SEASON_MARK = """(?:seasons?|시즌|シーズン)"""
    private val seasonToken = Regex(
        """(?i)(?<![A-Za-z0-9])(?:$SEASON_MARK[ ._-]*($SEASON_NUM)(?![A-Za-z0-9])|s[ ._-]*(\d{1,2})(?!\d)|""" +
            """(\d{1,2})(st|nd|rd|th)[ ._-]*season\b|(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)[ ._-]+season\b|""" +
            """(퍼스트|세컨드|서드|포스)\s*시즌|第\s*($SEASON_NUM)\s*(?:季|期)|(?<!\d)(\d{1,2})\s*(?:기|期|シーズン)(?!\d))"""
    )
    private val seasonRange = Regex("""(?i)(?<![A-Za-z0-9])s[ ._-]*(\d{1,2})\s*([-~–—+])\s*s[ ._-]*(\d{1,2})(?![A-Za-z0-9])""")
    private val partToken = Regex("""(?i)(?<![A-Za-z0-9])(?:part(?:ie)?|cour|pt|p|파트|volume|볼륨|class)[ ._-]*(\d{1,2})(?![A-Za-z0-9])|(?<!\d)(\d{1,2})\s*(?:쿨|부)(?!작)""")
    private val partRange = Regex("""(?i)(?<![A-Za-z0-9])(?:part(?:ie)?|cour|pt|p|파트)[ ._-]*(\d{1,2})\s*([-~–—+])\s*(?:(?:part(?:ie)?|cour|pt|p|파트)[ ._-]*)?(\d{1,2})(?![A-Za-z0-9])""")
    private val roman = listOf("XC" to 90,"L" to 50,"XL" to 40,"X" to 10,"IX" to 9,"V" to 5,"IV" to 4,"I" to 1)
    private val words = listOf("first","second","third","fourth","fifth","sixth","seventh","eighth","ninth","tenth")
    private fun number(raw: String): Int? {
        raw.toIntOrNull()?.let { return it.takeIf { n -> n in 0..99 } }
        val word = words.indexOf(raw.lowercase())
        if (word >= 0) return word + 1
        val ko = listOf("퍼스트","세컨드","서드","포스").indexOf(raw)
        if (ko >= 0) return ko + 1
        val cn = "一二三四五六七八九"
        if (raw.all { it == '十' || it in cn } && raw.isNotEmpty()) {
            fun digit(c: Char) = cn.indexOf(c) + 1
            val parts = raw.split('十')
            if (parts.size == 1 && raw.length == 1) return digit(raw[0])
            if (parts.size == 2 && parts.all { it.length <= 1 })
                return (parts[0].firstOrNull()?.let(::digit) ?: 1) * 10 + (parts[1].firstOrNull()?.let(::digit) ?: 0)
        }
        val value = raw.uppercase(java.util.Locale.ROOT)
        var rest = value
        var n = 0
        for ((symbol, count) in roman) while (rest.startsWith(symbol)) { n += count; rest = rest.drop(symbol.length) }
        if (rest.isNotEmpty() || n !in 1..99) return null
        var left = n
        val canonical = buildString {
            for ((symbol, count) in roman) while (left >= count) { append(symbol); left -= count }
        }
        return n.takeIf { canonical == value }
    }
    private fun seasonNumber(m: MatchResult): Int? {
        val g = m.groupValues
        if (g[3].isNotEmpty()) {
            val n = g[3].toIntOrNull() ?: return null
            val expected = if (n % 100 in 11..13) "th" else when (n % 10) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }
            return n.takeIf { g[4].equals(expected, true) }
        }
        return listOf(g[1],g[2],g[5],g[6],g[7],g[8]).firstOrNull { it.isNotEmpty() }?.let(::number)
    }
    private fun partNumber(m: MatchResult) = m.groupValues.drop(1).firstNotNullOfOrNull { it.toIntOrNull() }
    private fun normalized(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFKC)
    fun seasons(raw: String): Set<Int> {
        val name = normalized(raw)
        val ranges = seasonRange.findAll(name).toList()
        return buildSet {
            ranges.forEach { m ->
                val (a, sep, b) = m.destructured
                val first = a.toInt(); val last = b.toInt()
                if (first <= last) addAll(if (sep == "+") listOf(first,last) else (first..last).toList())
            }
            seasonToken.findAll(name).filter { token -> ranges.none { token.range.first in it.range } }
                .mapNotNull(::seasonNumber).forEach(::add)
        }
    }
    fun parts(raw: String): Set<Int> {
        val name = normalized(raw)
        val ranges = partRange.findAll(name).toList()
        return buildSet {
            ranges.forEach { m ->
                val (a, sep, b) = m.destructured
                val first = a.toInt(); val last = b.toInt()
                if (first <= last) addAll(if (sep == "+") listOf(first, last) else (first..last).toList())
            }
            partToken.findAll(name).filter { token -> ranges.none { token.range.first in it.range } }
                .filter { it.groupValues[1].isNotEmpty() || it.value.endsWith("쿨") }
                .mapNotNull(::partNumber).forEach(::add)
        }
    }
    data class Suffix(val base: String, val season: Int? = null, val part: Int? = null)
    fun suffix(raw: String): Suffix? {
        val value = normalized(raw).trim()
        val name = value.trimEnd(')',']','】').trimEnd()
        val s = seasonToken.findAll(name).lastOrNull { it.range.last == name.lastIndex }
        val p = partToken.findAll(name).lastOrNull { it.range.last == name.lastIndex }
        val m = s ?: p ?: return null
        val n = if (s != null) seasonNumber(m) else partNumber(m)
        if (n == null) return null
        val base = name.substring(0, m.range.first).trimEnd(' ', '-', ':','·','(','[','【')
        return base.takeIf { it.isNotBlank() }?.let { Suffix(it, n.takeIf { s != null }, n.takeIf { p != null && s == null }) }
    }
    private val coordinate = Regex("""(?i)(?<![A-Za-z0-9])(?:s\s*(\d{1,2})[ ._-]+(\d{1,4})|(?:(?:시즌|シーズン)\s*(\d{1,2})\s*(?:화|회|부|에피소드)\s*(\d{1,4}))|(\d{1,2})[xх](\d{1,4}))(?![A-Za-z0-9])""")
    private val ofTotal = Regex("""(?i)(?<![A-Za-z0-9])(?:$EP)?(\d{1,4})[ ._-]*(?:of|из|iz)[ ._-]*(\d{1,4})(?![A-Za-z0-9])""")
    private val full = Regex("""(?i)(?:(?:총|전체)\s*$NUMBER\s*(?:부작|화|회)|全\s*$NUMBER\s*(?:集|話|话)|$NUMBER\s*부작)""")
    // One term can carry an episode unit on either endpoint. A list can mix singles and ranges.
    private const val TERM = """(?:$PREFIX)?$NUMBER(?:\s*$UNIT)?(?:\s*$BARE_DASH\s*(?:$PREFIX)?$NUMBER(?:\s*$UNIT)?)?"""
    private val expression = Regex("""(?i)(?<![A-Za-z0-9])$TERM(?:\s*[,、+]\s*$TERM)*""")
    private val term = Regex(TERM, RegexOption.IGNORE_CASE)
    private val markedUnit = Regex(UNIT)
    private val separator = Regex("""[,、+]""")
    private val bareEnd = Regex("""(?i)^\s*(?:[)\],+:;.(\[]|완결|完|end\b|$FILE_END|$)""")
    private val bracketSingle = Regex("""(?i)[(\[]\s*$NUMBER\s*[)\]]""")
    private val releaseSingle = Regex("""(?i)(?:^|\s[-–—]\s|[._-]|\s)$NUMBER(?=\s*(?:\(|\[|$FILE_END|$))""")
    private val date = Regex("""(?<!\d)(?:(?:18|19|20)\d{2}[-._/ ]?\d{2}[-._/ ]?\d{2}|\d{2}[-._/ ]?(?:0[1-9]|1[0-2])[-._/ ]?(?:0[1-9]|[12]\d|3[01]))(?!\d)""")
    private val technicalNumbers = setOf(360, 480, 540, 576, 720, 1080, 1440, 2160, 4320)
    private fun bareNumber(n: Int) = n > 0 && n !in 1800..2099 && n !in technicalNumbers
    private fun seasonOf(name: String): Int? = seasons(name).singleOrNull()

    private val attachedRelease = Regex("""(?i)(?:^|[ ._-])(\d{1,3})(?!bit\b|fps\b|hz\b|mb\b|gb\b|p\b)(?=[a-z]+\.(?:smi|sami)$)""")

    // A delimiter after the number introduces an opaque suffix, not a work/variant identity.
    private val suffixEnd = Regex("""(?i)^[_-]+\s*(?:\p{L}[\p{L}\p{M}\p{N} ._+&-]*)?(?:$FILE_END)?$""")
    private val suffixedEpisode = Regex("""(?i)(?:^|[ ._-]+)$NUMBER(?=[_-])""")

    /** Do not treat an archive's folder range as the identity of every file inside it. */
    fun fileSpans(path: String): List<Span> {
        val normalized = Normalizer.normalize(path.replace('\\', '/'), Normalizer.Form.NFKC)
        val base = normalized.substringAfterLast('/')
        val folderSeason = seasonOf(normalized.substringBeforeLast('/', ""))
        // SAMI archives often append a release group or cut directly to the episode.
        return spans(base).ifEmpty {
            val n = attachedRelease.find(base)?.groupValues?.get(1)?.toIntOrNull()
            if (n != null && bareNumber(n)) listOf(Span(seasonOf(base), n)) else emptyList()
        }.map { span ->
            if (span.season == null && folderSeason != null) span.copy(season = folderSeason) else span
        }
    }

    fun spans(raw: String): List<Span> {
        val name = date.replace(normalized(raw), " ")
        val inheritedSeason = seasonOf(name)
        val result = mutableListOf<Span>()
        fun add(season: Int?, a: Int?, b: Int? = a) {
            if (a != null && b != null && a > 0 && a <= b) result += Span(season, a, b)
        }
        // Explicit coordinate and episode-of-total forms cannot become bare range/list numbers.
        for (m in coordinate.findAll(name)) {
            val g = m.groupValues
            val pair = listOf(1, 3, 5).firstOrNull { g[it].isNotEmpty() } ?: continue
            add(g[pair].toIntOrNull(), g[pair + 1].toIntOrNull())
        }
        for (m in ofTotal.findAll(name)) {
            val a = m.groupValues[1].toInt(); val total = m.groupValues[2].toInt()
            if (a in 1..total) add(inheritedSeason, a)
        }
        if (coordinate.containsMatchIn(name) || ofTotal.containsMatchIn(name)) return result.distinct()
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
        val scoped = (seasonToken.findAll(name).map { it.range } +
            seasonRange.findAll(name).map { it.range } +
            partRange.findAll(name).map { it.range } +
            partToken.findAll(name).filter { it.groupValues[1].isNotEmpty() || it.value.endsWith("쿨") }.map { it.range }).toList()
        used += scoped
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
                    val tail = name.substring(m.range.last + 1)
                    val decorated = suffixEnd.matches(tail)
                    if (('_' in m.value || decorated) && terms.any { (a, b) -> a > b || !bareNumber(a) || !bareNumber(b) }) {
                        used += m.range // Do not reinterpret one endpoint of an invalid numeric pair.
                        continue
                    }
                    if ((!bareEnd.containsMatchIn(tail) && !decorated) ||
                        terms.any { (a, b) -> a <= 0 || b <= 0 || a in 1800..2099 || b in 1800..2099 ||
                            (a == b && !bareNumber(a)) }) continue
                }
                terms.forEach { (a, b) -> add(inheritedSeason, a, b) }
                used += m.range
            }
        }
        if (result.isEmpty() && used.size == scoped.size) {
            val bareName = name.mapIndexed { i, c -> if (scoped.any { i in it }) ' ' else c }.joinToString("")
            bracketSingle.findAll(bareName).forEach { m ->
                m.groupValues[1].toIntOrNull()?.takeIf(::bareNumber)?.let { add(inheritedSeason, it) }
            }
            if (result.isEmpty()) releaseSingle.findAll(bareName).forEach { m ->
                m.groupValues[1].toIntOrNull()?.takeIf(::bareNumber)?.let { add(inheritedSeason, it) }
            }
            if (result.isEmpty()) suffixedEpisode.findAll(bareName).forEach { m ->
                if (suffixEnd.matches(bareName.substring(m.range.last + 1))) {
                    m.groupValues[1].toIntOrNull()?.takeIf(::bareNumber)?.let { add(inheritedSeason, it) }
                }
            }
        }
        return result.distinct()
    }

    /** Strip only recognised episode notation for title comparison; keep the season/part label. */
    fun titleWithoutEpisode(raw: String): String {
        var text = normalized(raw).trim()
        val names = listOf(englishFirst, ofTotal, coordinate, full)
        val partScopes = partRange.findAll(text).map { it.range }.toList() +
            partToken.findAll(text).filter { it.groupValues[1].isNotEmpty() || it.value.endsWith("쿨") }.map { it.range }
        val marks = names.flatMap { it.findAll(text).toList() } +
            expression.findAll(text).filter { m -> markedUnit.containsMatchIn(m.value) &&
                partScopes.none { m.range.first <= it.last && it.first <= m.range.last } }.toList()
        val first = marks.minOfOrNull { it.range.first }
        if (first != null && first > 0) {
            // A coordinate itself contains season information; callers also check seasons(raw).
            text = text.substring(0, first).trimEnd(' ', '-', ':','·','(','[','【')
        }
        return text
    }

    fun matchesSeason(raw: String, season: Int?): Boolean {
        if (season == null) return true
        val explicit = seasons(raw)
        // A list of scoped episode spans may deliberately cover multiple seasons.
        if (explicit.size > 1 && !seasonRange.containsMatchIn(normalized(raw))) {
            val scopes = spans(raw).mapNotNull { it.season }.toSet()
            return scopes.size > 1 && season in scopes
        }
        return explicit.isEmpty() || season in explicit
    }

    fun match(spans: List<Span>, episode: Int?, season: Int? = null): Boolean =
        episode == null || spans.any { it.contains(episode, season) }

    fun bundled(spans: List<Span>): Boolean = spans.any { it.multiple } || spans.distinct().size > 1

    // Only a standalone episode label can inherit the title of its enclosing article.
    fun episodeOnly(label: String, episode: Int, season: Int?): Boolean {
        val text = normalized(label).trim()
        return (term.matches(text) || coordinate.matches(text)) && single(spans(text), episode, season)
    }

    /** A bare range/list label inside a verified article can identify a pack,
     * but only the downloaded payload can prove that it is an archive. */
    fun episodeRangeOnly(label: String): Boolean =
        expression.matches(normalized(label).trim()) && bundled(spans(label))

    /** Shared season-pack index: only unambiguous entries can be reused across episodes. */
    fun verifiedEpisode(spans: List<Span>,season: Int?): Int? =
        spans.singleOrNull()?.takeIf { !it.multiple && it.first>0 &&
            (it.season==null || season==null || it.season==season) }?.first

    fun single(spans: List<Span>, episode: Int?, season: Int? = null): Boolean =
        spans.singleOrNull()?.let { !it.multiple && (episode == null || it.contains(episode, season)) } == true
    /** One verified local -> alternate numbering scheme for a single season.
     * Never infer an offset from the user's selection. Explicit S/E filenames stay local.
     */
    data class Numbers(val locals: Set<Int> = emptySet(), val alternate: Map<Int,Int> = emptyMap(),
        val source: String = "LOCAL") {
        enum class Scheme { UNKNOWN, LOCAL, ALTERNATE, CONFLICT }
        private val inverse = alternate.entries.associate { it.value to it.key }
        fun scheme(numbers: Collection<Int>): Scheme {
            if (alternate.isEmpty() || numbers.isEmpty()) return Scheme.UNKNOWN
            val localOnly = numbers.any { it in locals && it !in inverse }
            val alternateOnly = numbers.any { it in inverse && it !in locals }
            return when {
                localOnly && alternateOnly -> Scheme.CONFLICT
                alternateOnly -> Scheme.ALTERNATE
                localOnly -> Scheme.LOCAL
                else -> Scheme.UNKNOWN
            }
        }
        // A season in a work/folder name only scopes the file to that season.
        // It is not the same as an explicit S02E01/2x01 coordinate.
        fun numberingSpans(spans: List<Span>, raw: String, season: Int?): List<Span> {
            if (alternate.isEmpty() || season == null || coordinate.containsMatchIn(normalized(raw)) ||
                englishFirst.findAll(normalized(raw)).any { it.groupValues[1].isNotEmpty() } ||
                seasons(raw).any { it != season }) return spans
            return spans.map { if (it.season == season) it.copy(season = null) else it }
        }

        fun bundleScheme(rows: List<List<Span>>): Scheme =
            scheme(rows.mapNotNull { it.singleOrNull()?.takeIf { s -> s.season == null && !s.multiple }?.first })

        fun localEpisode(spans: List<Span>, season: Int?, scheme: Scheme = Scheme.UNKNOWN): Int? {
            val n = verifiedEpisode(spans, season) ?: return null
            if (alternate.isEmpty()) return n
            if (spans.single().season != null) return n.takeIf { it in locals }
            return when (scheme) {
                Scheme.LOCAL -> n.takeIf { it in locals }
                Scheme.ALTERNATE -> inverse[n]
                Scheme.UNKNOWN -> listOfNotNull(n.takeIf { it in locals }, inverse[n]).distinct().singleOrNull()
                Scheme.CONFLICT -> null
            }
        }

        // Discovery may expose both candidates. Automatic application must still
        // verify the actual file, including ambiguous overlapping numbers.
        fun matches(spans: List<Span>, episode: Int?, season: Int?, scheme: Scheme = Scheme.UNKNOWN): Boolean {
            if (episode == null) return true
            if (alternate.isEmpty()) return match(spans, episode, season)
            return spans.any { span ->
                if (span.season != null) span.contains(episode, season)
                else (scheme != Scheme.ALTERNATE && span.contains(episode, season)) ||
                    (scheme != Scheme.LOCAL && alternate[episode]?.let { span.contains(it, season) } == true)
            }
        }
        fun possibleSingle(spans: List<Span>, episode: Int?, season: Int?, scheme: Scheme = Scheme.UNKNOWN): Boolean =
            spans.singleOrNull()?.let { !it.multiple && matches(spans, episode, season, scheme) } == true
    }

}
