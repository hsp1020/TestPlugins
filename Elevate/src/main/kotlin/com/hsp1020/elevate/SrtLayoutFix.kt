package com.hsp1020.elevate

import android.text.SpannableStringBuilder
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.lagradost.cloudstream3.ui.player.CustomDecoder.Companion.fixSubtitleAlignment
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyle

/** Preserve parsed SubRip placement padding without rewriting the subtitle file. */
@OptIn(UnstableApi::class)
internal object SrtLayoutFix {
    @Volatile var enabled = false

    fun hasPadding(value: CharSequence?): Boolean {
        if (value == null) return false
        // Ignore normal trailing newline terminators, but retain horizontally
        // padded edges and whitespace-only rows at either end of the cue.
        return value.takeWhile { it.isWhitespace() }.any { it != '\r' && it != '\n' } ||
            value.takeLastWhile { it.isWhitespace() }.any { it != '\r' && it != '\n' }
    }

    fun align(builder: Cue.Builder, isSrt: Boolean): Cue.Builder {
        // The native SubRip parser has already consumed alignment tags.
        // Its subsequent fixSubtitleAlignment() would trim meaningful padding.
        return if (enabled && isSrt && hasPadding(builder.text)) builder
        else builder.fixSubtitleAlignment()
    }

    // Keep the stock caption delimiters, but never consume the next line.
    private val captionRegex = Regex("""(-\s?|)[\[({][\S\s]*?[])}][ \t]*""")

    fun styleCue(builder: Cue.Builder, isSrt: Boolean, style: SaveCaptionStyle): Cue.Builder {
        val preserveLayout = enabled && isSrt && hasPadding(builder.text)
        if (!preserveLayout || !style.removeCaptions) {
            return align(builder, isSrt).applyStyle(style)
        }
        val text = SpannableStringBuilder(builder.text ?: return builder.applyStyle(style))
        for (match in captionRegex.findAll(text.toString()).toList().asReversed()) {
            // Keep line breaks even inside a multi-line caption. Existing
            // indentation and whitespace-only rows outside the caption stay intact.
            val breaks = match.value.filter { it == '\r' || it == '\n' }
            text.replace(match.range.first, match.range.last + 1, breaks)
        }
        // Do not run the stock caption remover a second time: its trailing
        // whitespace match would collapse the preserved layout.
        return builder.setText(text).applyStyle(style.copy(removeCaptions = false))
    }

    /** Only replace the native output for cue groups with preserved layout padding. */
    fun nativeCues(cues: List<Cue>, style: SaveCaptionStyle): List<Cue>? {
        if (!enabled || cues.none { hasPadding(it.text) } ||
            cues.any { it.bitmap != null || it.text == null }) return null
        // Match the stock grouping and deduplication for simultaneous captions.
        // A padded single cue keeps its full text and all rows. Ordinary cues
        // in a mixed group retain the stock trimming behavior.
        return cues.groupBy { it.lineAnchor to it.position.times(1000f).toInt() }
            .values.map { entries ->
                val text = SpannableStringBuilder()
                val seen = HashSet<CharSequence>()
                var count = 0
                for (cue in entries) {
                    val value = cue.text ?: continue
                    if (!seen.add(value)) continue
                    if (count++ > 0) text.append('\n')
                    text.append(if (hasPadding(value)) value else value.trim())
                }
                styleCue(entries.first().buildUpon().setText(text), true, style).build()
            }
    }
}
