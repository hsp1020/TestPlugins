package com.hsp1020.elevate

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.text.style.ParagraphStyle
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import kotlinx.coroutines.CancellationException

// Experimental: keep linked names, hidden spoilers and styled ranges opaque to both engines.
private val descriptionToken = Regex("\\[P\\d+\\]")

internal suspend fun translateAniListDescription(
    original: CharSequence, translator: ElevatePlotTranslation, target: String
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
                if (last != null && start <= last.second)
                    ranges[ranges.lastIndex] = last.first to maxOf(last.second, end)
                else ranges.add(start to end)
            }
        }
        val masked = StringBuilder()
        var offset = 0
        for ((id, range) in ranges.withIndex()) {
            val (start, end) = range
            masked.append(original, offset, start)
            masked.append("[P").append(id).append("]")
            offset = end
        }
        masked.append(original, offset, original.length)

        // Keep line breaks local and never let the shared engine cut a token at 1500 chars.
        val pieces = ArrayList<String>()
        for (line in masked.toString().split('\n')) {
            var remaining = line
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
        val sources = pieces.map { piece ->
            if (descriptionToken.replace(piece, "").any(Char::isLetter))
                TextUtils.htmlEncode(piece) else null
        }
        val keys = sources.filterNotNull().distinct()
        if (keys.isEmpty()) return null
        val results = translator.translateMany(keys, target)
        val output = SpannableStringBuilder()
        val positions = IntArray(ranges.size) { -1 }
        var changed = false
        for ((index, piece) in pieces.withIndex()) {
            val value = sources[index]?.let { results[it] }?.html()?.toString() ?: piece
            val expected = descriptionToken.findAll(piece).map { it.value }.sorted().toList()
            val actual = descriptionToken.findAll(value).map { it.value }.sorted().toList()
            if (actual != expected) {
                android.util.Log.d("ElevateCharacterTranslation", "FALLBACK token mismatch target=$target")
                return null
            }
            changed = changed || value != piece
            var cursor = 0
            for (match in descriptionToken.findAll(value)) {
                output.append(value, cursor, match.range.first)
                val id = match.value.substring(2, match.value.length - 1).toIntOrNull() ?: return null
                val range = ranges.getOrNull(id) ?: return null
                if (positions[id] >= 0) return null
                positions[id] = output.length
                output.append(original.subSequence(range.first, range.second).toString())
                cursor = match.range.last + 1
            }
            output.append(value, cursor, value.length)
        }
        if (!changed || positions.any { it < 0 }) return null
        // Apply the original span objects only after all text is assembled.
        if (styled != null) {
            for (span in spans) {
                val start = styled.getSpanStart(span)
                val end = styled.getSpanEnd(span)
                if (start < 0 || end <= start) continue
                val id = ranges.indexOfFirst { start >= it.first && end <= it.second }
                if (id < 0) return null
                val newStart = positions[id] + start - ranges[id].first
                val newEnd = newStart + end - start
                output.setSpan(span, newStart, newEnd, styled.getSpanFlags(span))
                if (output.getSpanStart(span) != newStart || output.getSpanEnd(span) != newEnd)
                    return null
            }
        }
        android.util.Log.d("ElevateCharacterTranslation", "APPLIED target=$target tokens=${ranges.size}")
        output
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
