package com.hsp1020.elevate

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode

/** A missing provider policy means no per-catalog restriction. */
internal object ElevateWatchProgressRules {
    fun flag(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }

    const val COMPLETION_PERCENT = 80L

    // First whole millisecond at or beyond the threshold. Avoid position * 100 overflow.
    fun completionMs(duration: Long): Long = duration / 100 * COMPLETION_PERCENT +
        (duration % 100 * COMPLETION_PERCENT + 99) / 100

    fun completed(position: Long, duration: Long) = duration > 0 && position >= completionMs(duration)

    fun playbackDuration(context: android.content.Context,
        file: com.lagradost.cloudstream3.ui.player.ExtractorUri?,
        response: LoadResponse?, episode: ResultEpisode?): Long? =
        if (file != null) ElevateOfflineMedia.expectedDurationMs(context, file.id)
        else expectedDurationMs(response, episode)

    fun expectedDurationMs(minutes: Int?): Long? =
        minutes?.takeIf { it in 1 until 1_440 }?.toLong()?.times(60_000L)

    // CloudStream's episode UI and StremioC use minutes, despite the old API comment.
    fun expectedDurationMs(response: LoadResponse?, episode: ResultEpisode?): Long? =
        expectedDurationMs((response as? MovieLoadResponse)?.duration ?: episode?.runTime)

    // A missing reference cannot disprove valid local playback; the five-minute floor is for external reports.
    fun approvedLocalRuntime(actualMs: Long, expectedMs: Long?): Boolean =
        actualMs > 0L && (expectedMs == null || approvedRuntime(actualMs, expectedMs))

    fun approvedRuntime(actualMs: Long, expectedMs: Long?): Boolean {
        if (actualMs <= 0L) return false
        val minimum = expectedMs?.let { (it + 1L) / 2L } ?: 300_000L
        return actualMs >= minimum && (expectedMs?.let {
            it > Long.MAX_VALUE - it / 2L || actualMs <= it + it / 2L
        } ?: true)
    }
}
