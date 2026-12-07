package com.hsp1020.elevate

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.text.style.ClickableSpan
import android.text.style.ParagraphStyle
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import kotlinx.coroutines.CancellationException

internal abstract class ElevateBiographyLink(val spoiler: Boolean) : ClickableSpan()

private val descriptionToken = Regex("\\[P\\d+\\]")

private data class ProfileNameMatch(val start: Int, val end: Int)

// Only match aliases actually provided by the profile. A single surname is inferred
// from a full name that occurs in this description, not from nationality or locale.
private fun profileNameMatches(text: String, aliases: Collection<String>): List<ProfileNameMatch> {
    val names = aliases.map(String::trim)
        .filter { it.length >= 2 && it != "null" && it.length <= 120 && it.any(Char::isLetter) }
        .distinctBy { it.lowercase(java.util.Locale.ROOT) }
    if (names.isEmpty()) return emptyList()
    val separator = Regex("[\\s\\-‐‑–]+")
    val components = names.associateWith { separator.split(it).filter(String::isNotBlank) }
    val shortCandidates = components.values.filter { it.size >= 2 }.flatMap {
        // Use both name orders, but only case-sensitive, title-cased standalone forms.
        listOf(it.first(), it.last())
    }.filter { it.length >= 3 && it.first().isUpperCase() && it.all(Char::isLetter) }.toSet()
    fun pattern(name: String, ignoreCase: Boolean): Regex {
        val body = separator.split(name).joinToString("[\\s\\-‐‑–]+") { Regex.escape(it) }
        val expression = "(?<![\\p{L}\\p{M}\\p{N}])" + body + "(?![\\p{L}\\p{M}\\p{N}])"
        return if (ignoreCase) Regex(expression, RegexOption.IGNORE_CASE) else Regex(expression)
    }
    val full = ArrayList<ProfileNameMatch>()
    val anchored = linkedMapOf<String, Int>()
    for (name in names.sortedByDescending { it.length }) {
        val parts = components.getValue(name)
        if (parts.size == 1 && shortCandidates.any { it.equals(name, true) }) continue
        for (match in pattern(name, true).findAll(text)) {
            val start = match.range.first
            val end = match.range.last + 1
            if (full.any { start < it.end && end > it.start }) continue
            full.add(ProfileNameMatch(start, end))
            if (parts.size >= 2) {
                for (part in listOf(parts.first(), parts.last())) {
                    if (part in shortCandidates) anchored[part] = minOf(anchored[part] ?: end, end)
                }
            }
        }
    }

    // An adjacent capitalized word can be another full name (e.g. Lee Min-ho).
    // Reject the entire ambiguous shorthand rather than guessing the referent.
    val nextName = Regex("^\\h+\\p{Lu}[\\p{L}\\p{M}\\-‐‑–]+")
    val previousName = Regex("\\p{Lu}[\\p{L}\\p{M}\\-‐‑–]+\\h+$")
    for ((short, anchor) in anchored) {
        val occurrences = pattern(short, false).findAll(text).filter { match ->
            full.none { match.range.first < it.end && match.range.last + 1 > it.start }
        }.toList()
        if (occurrences.any { match ->
                val left = text.substring(maxOf(0, match.range.first - 80), match.range.first)
                val right = text.substring(match.range.last + 1, minOf(text.length, match.range.last + 81))
                previousName.containsMatchIn(left) || nextName.containsMatchIn(right)
            }) continue
        val afterAnchor = occurrences.filter { it.range.first >= anchor }
        // Repeated standalone usage following a full-name anchor is stronger evidence.
        if (afterAnchor.size < 2) continue
        afterAnchor.forEach { full.add(ProfileNameMatch(it.range.first, it.range.last + 1)) }
    }
    return full.sortedBy { it.start }
}

internal suspend fun translateProfileDescription(
    original: CharSequence, translator: ElevatePlotTranslation, target: String,
    displayName: String, aliases: Collection<String>
): CharSequence? {
    if (original.isBlank() || descriptionToken.containsMatchIn(original)) return null
    return try {
        val styled = original as? Spanned
        val spans = if (styled == null) emptyList<Any>() else
            styled.getSpans(0, original.length, CharacterStyle::class.java).toList() +
                styled.getSpans(0, original.length, ParagraphStyle::class.java).toList()
        val ranges = ArrayList<Pair<Int, Int>>()
        if (styled != null) {
            val sorted = spans.map { styled.getSpanStart(it) to styled.getSpanEnd(it) }
                .filter { (start, end) -> start >= 0 && end > start && end <= original.length }
                .sortedBy { it.first }
            for ((start, end) in sorted) {
                val last = ranges.lastOrNull()
                if (last != null && start < last.second)
                    ranges[ranges.lastIndex] = last.first to maxOf(last.second, end)
                else ranges.add(start to end)
            }
        }
        val ownNames = profileNameMatches(original.toString(), aliases)
        val replacements = HashMap<Pair<Int, Int>, String>()
        if (displayName.isNotBlank()) {
            for (match in ownNames) {
                val range = match.start to match.end
                val overlaps = ranges.filter { range.first < it.second && range.second > it.first }
                // Never modify part of a link, style or hidden spoiler.
                if (overlaps.isEmpty()) {
                    ranges.add(range)
                    replacements[range] = displayName
                } else if (overlaps.size == 1 && overlaps.single() == range &&
                    styled != null && spans.none {
                        styled.getSpanStart(it) < range.second && styled.getSpanEnd(it) > range.first &&
                            (it is ElevateBiographyLink ||
                                styled.getSpanStart(it) != range.first || styled.getSpanEnd(it) != range.second ||
                                it is ParagraphStyle)
                    }) {
                    replacements[range] = displayName
                }
            }
        }
        ranges.sortBy { it.first }

        // Hidden spoilers and partially overlapping styles always stay opaque.
        val eligible = BooleanArray(ranges.size) { id ->
            val (start, end) = ranges[id]
            if (styled == null || ranges[id] in replacements ||
                original.subSequence(start, end).contains('\n')) false
            else {
                val members = spans.filter {
                    styled.getSpanStart(it) < end && styled.getSpanEnd(it) > start
                }
                val links = members.filterIsInstance<ElevateBiographyLink>()
                links.size == 1 && !links.single().spoiler &&
                    members.all {
                        it !is ParagraphStyle && styled.getSpanStart(it) == start &&
                            styled.getSpanEnd(it) == end
                    }
            }
        }

        suspend fun render(contextual: Boolean, combine: Boolean): CharSequence? {
            val paired = BooleanArray(ranges.size) { contextual && eligible[it] }
            val masked = StringBuilder()
            var offset = 0
            for ((id, range) in ranges.withIndex()) {
                val (start, end) = range
                masked.append(original, offset, start)
                val token = if (contextual) id * 2 else id
                masked.append("[P").append(token).append("]")
                if (paired[id]) {
                    masked.append(original, start, end)
                    masked.append("[P").append(token + 1).append("]")
                }
                offset = end
            }
            masked.append(original, offset, original.length)

            val pieces = ArrayList<String>()
            for (line in masked.toString().split('\n')) {
                var remaining = line
                // Do not split contextual link pairs across engine chunks.
                if (contextual && remaining.length > 1400) return null
                while (remaining.length > 1400) {
                    val cut = remaining.lastIndexOf(' ', 1399)
                    if (cut <= 0) return null
                    pieces.add(remaining.substring(0, cut))
                    pieces.add(" ")
                    remaining = remaining.substring(cut + 1)
                }
                pieces.add(remaining)
                pieces.add("\n")
            }
            if (pieces.isNotEmpty()) pieces.removeAt(pieces.lastIndex)
            if (combine && pieces.size > 1) {
                val blocks = ArrayList<String>()
                val block = StringBuilder()
                val breaks = StringBuilder()
                for (piece in pieces) {
                    if (piece.isBlank()) {
                        breaks.append(piece)
                        continue
                    }
                    if (block.isNotEmpty() && block.length + breaks.length + piece.length > 1400) {
                        blocks.add(block.toString())
                        block.setLength(0)
                    }
                    if (block.isEmpty() && breaks.isNotEmpty()) {
                        blocks.add(breaks.toString())
                    } else block.append(breaks)
                    breaks.setLength(0)
                    block.append(piece)
                }
                if (block.isNotEmpty()) blocks.add(block.toString())
                if (breaks.isNotEmpty()) blocks.add(breaks.toString())
                pieces.clear()
                pieces.addAll(blocks)
            }
            val sources = pieces.map { piece ->
                if (descriptionToken.replace(piece, "").any(Char::isLetter))
                    TextUtils.htmlEncode(piece) else null
            }
            val keys = sources.filterNotNull().distinct()
            if (keys.isEmpty()) return null
            if (contextual) {
                // Keep Auto's usual language-based choice; mixed-engine descriptions use opaque mode.
                for (piece in pieces) {
                    if (descriptionToken.replace(piece, "").any(Char::isLetter) &&
                        !translator.prefersGoogleDescription(piece, target)) return null
                }
            }
            val results = translator.translateMany(keys, target, googleOnly = contextual)
            val output = SpannableStringBuilder()
            val positions = IntArray(ranges.size) { -1 }
            val ends = IntArray(ranges.size) { -1 }
            var changed = false
            for ((index, piece) in pieces.withIndex()) {
                val value = sources[index]?.let { results[it] }?.html()?.toString() ?: piece
                if (combine && piece.count { it == '\n' } != value.count { it == '\n' }) return null
                val expected = descriptionToken.findAll(piece).map { it.value }.sorted().toList()
                val matches = descriptionToken.findAll(value).toList()
                if (matches.map { it.value }.sorted() != expected) return null
                changed = changed || value != piece
                var cursor = 0
                var i = 0
                while (i < matches.size) {
                    val match = matches[i++]
                    output.append(value, cursor, match.range.first)
                    val token = match.value.substring(2, match.value.length - 1).toIntOrNull() ?: return null
                    if (contextual && token % 2 != 0) return null
                    val id = if (contextual) token / 2 else token
                    val range = ranges.getOrNull(id) ?: return null
                    if (positions[id] >= 0) return null
                    positions[id] = output.length
                    cursor = match.range.last + 1
                    if (paired[id]) {
                        val close = matches.getOrNull(i++) ?: return null
                        if (close.value != "[P" + (token + 1) + "]") return null
                        val label = value.substring(cursor, close.range.first).trim()
                        val old = original.subSequence(range.first, range.second).toString()
                        if (!label.any(Char::isLetterOrDigit) || label.length > maxOf(32, old.length * 4) ||
                            label.any { it in ".!?。！？" && it !in old }) return null
                        // Reject obvious duplicate labels when the original contains only one occurrence.
                        val unlinked = descriptionToken.replace(value, "")
                        if (!old.equals(label, true) && label.length >= 2 &&
                            unlinked.indexOf(label) != unlinked.lastIndexOf(label) &&
                            piece.indexOf(old) == piece.lastIndexOf(old)) return null
                        output.append(label)
                        cursor = close.range.last + 1
                    } else output.append(replacements[range] ?: original.subSequence(range.first, range.second).toString())
                    ends[id] = output.length
                }
                output.append(value, cursor, value.length)
            }
            if (!changed || positions.any { it < 0 }) return null
            if (styled != null) {
                for (span in spans) {
                    val start = styled.getSpanStart(span)
                    val end = styled.getSpanEnd(span)
                    if (start < 0 || end <= start) continue
                    val id = ranges.indexOfFirst { start >= it.first && end <= it.second }
                    if (id < 0) return null
                    val resized = paired[id] || ranges[id] in replacements
                    val newStart = positions[id] + (if (resized) 0 else start - ranges[id].first)
                    val newEnd = if (resized) ends[id] else positions[id] + end - ranges[id].first
                    output.setSpan(span, newStart, newEnd, styled.getSpanFlags(span))
                    if (output.getSpanStart(span) != newStart || output.getSpanEnd(span) != newEnd)
                        return null
                }
            }
            android.util.Log.d("ElevateCharacterTranslation",
                "APPLIED target=" + target + " tokens=" + ranges.size + " contextual=" + contextual)
            return output
        }

        suspend fun safeRender(contextual: Boolean, combine: Boolean): CharSequence? = try {
            render(contextual, combine)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

        val multiline = original.contains('\n')
        if (eligible.any { it } && translator.prefersGoogleDescription(original.toString(), target)) {
            safeRender(true, multiline)?.let { return it }
            if (multiline) safeRender(true, false)?.let { return it }
            android.util.Log.d("ElevateCharacterTranslation", "FALLBACK contextual target=" + target)
        }
        safeRender(false, multiline) ?: if (multiline) safeRender(false, false) else null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
