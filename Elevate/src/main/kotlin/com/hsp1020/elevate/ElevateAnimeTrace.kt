package com.hsp1020.elevate


/** Bounded, diagnostic-only logging. Accept public IDs, not provider JSON, URLs or auth. */
internal object ElevateAnimeTrace {
    private val publicId = Regex("(?:tt|(?:kitsu|mal|anilist|tmdb|tvdb|simkl):)?[0-9]{1,18}")
    fun id(value: String?): String? = value?.takeIf { it.length <= 28 && publicId.matches(it) }

    @Suppress("UNUSED_PARAMETER", "NOTHING_TO_INLINE")
    inline fun emit(feature: String?, step: String, detail: () -> String) = Unit
}
