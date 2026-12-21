package com.hsp1020.elevate

import android.os.SystemClock
import android.util.Log

/** Bounded, diagnostic-only logging. Accept public IDs, not provider JSON, URLs or auth. */
internal object ElevateAnimeTrace {
    private val publicId = Regex("(?:tt|(?:kitsu|mal|anilist|tmdb|tvdb|simkl):)?[0-9]{1,18}")
    private val featureName = Regex("[A-Za-z0-9_]{1,40}")
    private val recent = object : LinkedHashMap<String, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > 512
    }

    fun id(value: String?): String? = value?.takeIf { it.length <= 28 && publicId.matches(it) }

    fun emit(feature: String?, step: String, detail: () -> String) {
        if (feature == null) return
        val text = "feature=${feature.takeIf(featureName::matches) ?: "OTHER"} stage=$step ${detail()}"
        val now = SystemClock.elapsedRealtime()
        val first = synchronized(recent) {
            if (recent[text]?.let { now - it < 15_000 } == true) false
            else { recent[text] = now; true }
        }
        if (first) Log.i("ElevateAnimeTrace", text)
    }
}
