package com.hsp1020.elevate

/** Temporary episode metadata diagnostics; never record URLs, credentials or playback payloads. */
internal object EpisodeMetaAudit {
    fun log(stage: String, detail: String) {
        android.util.Log.i("EpisodeMetaAudit", "ms=${android.os.SystemClock.elapsedRealtime()} stage=$stage $detail")
    }

    fun text(value: String?): String = if (value == null) "null" else
        "len=${value.length}:hash=${value.hashCode()}:preview=${value.take(100).replace('\n', ' ').replace('\r', ' ')}"

    fun id(value: String?): String = value?.takeIf {
        it.matches(Regex("(?:tt[0-9]+|(?:kitsu|mal|anilist|tmdb|tvdb):[0-9]+)(?::[0-9]+){0,2}"))
    } ?: "hash=${value?.hashCode()}"

    fun row(value: com.lagradost.cloudstream3.ui.result.ResultEpisode): String =
        "row=${value.id} payload=${value.data.hashCode()} S${value.season}:E${value.episode}" +
            " seasonIndex=${value.seasonIndex} name=${text(value.name)} plot=${text(value.description)}" +
            " runtime=${value.runTime} score=${value.score} air=${value.airDate} poster=${value.poster?.hashCode()}"
}
