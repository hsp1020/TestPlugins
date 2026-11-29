package com.hsp1020

import android.content.res.Resources
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.widget.TextView
import com.fasterxml.jackson.databind.JsonNode
import java.util.Locale
import kotlin.math.roundToInt

/** Ratings already supplied by the addon; no independent HTTP requests. */
internal object StremioCriticRatings {
    const val KEY = "stremioc_critic_ratings"
    private const val MARK = '\u2064'
    private data class Source(val name: String, val symbol: String, val zeroAllowed: Boolean = false)
    private val sources = listOf(
        Source("mal", "Ⓜ️"), Source("imdb", "⭐"), Source("letterboxd", "🟢"),
        Source("tomatoesaudience", "🍿", true), Source("trakt", "Ⓣ"), Source("tmdb", "🎬"),
        Source("metacritic", "🎯", true), Source("tomatoes", "🍅", true),
        Source("rogerebert", "👍", true)
    )
    private val icons = mapOf(
        "Ⓜ️" to "rating_mal", "⭐" to "rating_imdb",
        "🟢" to "rating_letterboxd", "Ⓣ" to "rating_trakt",
        "🎬" to "rating_tmdb", "🎯" to "rating_metacritic", "👍" to "rating_roger_ebert",
        "🍅\u2060" to "rating_rotten_tomatoes_rotten", "🍅" to "rating_rotten_tomatoes",
        "🍿\u2060" to "rating_audience_stale", "🍿" to "rating_audience_score"
    )

    fun line(ratings: JsonNode?): String {
        if (ratings == null || !ratings.isArray) return ""
        return sources.mapNotNull { source ->
            val score = ratings.firstNotNullOfOrNull { row ->
                if (!row.path("source").asText().equals(source.name, true)) return@firstNotNullOfOrNull null
                val value = row.path("value").asDouble(Double.NaN)
                val scale = row.path("scale").asDouble(Double.NaN)
                if (!scale.isFinite() || scale <= 0 || !value.isFinite() ||
                    value < 0 || value > scale || value == 0.0 && !source.zeroAllowed) null
                else value / scale * 10.0
            } ?: return@mapNotNull null
            val symbol = if ((source.symbol == "🍅" || source.symbol == "🍿") && score < 6.0)
                source.symbol + "\u2060" else source.symbol
            symbol + " " + String.format(Locale.US, "%.1f", score)
        }.joinToString("  ")
    }

    private fun plain(text: CharSequence, replacing: Boolean): CharSequence {
        var result = text
        while (result.startsWith(MARK) || replacing && result.startsWith('\u2063')) {
            val end = result.indexOf('\n')
            result = if (end >= 0) result.subSequence(end + 1, result.length) else ""
        }
        return result
    }

    fun decorate(resources: Resources, line: String, plot: CharSequence, size: Float): CharSequence {
        val result = SpannableStringBuilder().append(MARK).append(line)
        val height = (size * .92f).roundToInt().coerceAtLeast(12)
        var offset = 1
        line.split("  ").forEach { token ->
            val symbol = token.substringBefore(' ')
            icons[symbol]?.let { asset ->
                val id = resources.getIdentifier(asset, "drawable", "com.example")
                val drawable = if (id != 0) runCatching { resources.getDrawable(id, null).mutate() }.getOrNull()
                    else null
                drawable?.let {
                    val width = (height.toFloat() * it.intrinsicWidth.coerceAtLeast(1) /
                        it.intrinsicHeight.coerceAtLeast(1)).roundToInt().coerceIn(height / 2, height * 3)
                    it.setBounds(0, 0, width, height)
                    result.setSpan(ImageSpan(it, ImageSpan.ALIGN_BOTTOM), offset, offset + symbol.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            offset += token.length + 2
        }
        if (plot.isNotEmpty()) result.append('\n').append(plot)
        return result
    }

    fun render(resources: Resources, view: TextView, line: String) {
        val old = view.text ?: ""
        val plot = plain(old, line.isNotEmpty())
        val target = if (line.isEmpty()) plot.toString()
            else MARK.toString() + line + if (plot.isEmpty()) "" else "\n" + plot
        if (old.toString() == target) return
        view.setText(if (line.isEmpty()) plot else decorate(resources, line, plot, view.textSize),
            TextView.BufferType.SPANNABLE)
    }
}
