package com.hsp1020.elevate

/** A missing provider policy means no per-catalog restriction. */
internal object ElevateWatchProgressRules {
    fun flag(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }

    fun expectedDurationMs(minutes: Int?): Long? =
        minutes?.takeIf { it in 1 until 1_440 }?.toLong()?.times(60_000L)

    /** Reject wrong streams before any automatic watch/progress state is updated. */
    fun approvedRuntime(actualMs: Long, expectedMs: Long?): Boolean {
        if (actualMs <= 0L) return false
        val minimum = expectedMs?.let { (it + 1L) / 2L } ?: 300_000L
        return actualMs >= minimum && (expectedMs?.let {
            it > Long.MAX_VALUE - it / 2L || actualMs <= it + it / 2L
        } ?: true)
    }
}
