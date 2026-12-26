package com.hsp1020.elevate

/**
 * Session-only QNN experiments. Never persist these choices or select them for
 * normal playback until device measurements establish the trade-off.
 */
internal enum class QsnBenchmarkVariant(val nativeId: Int) {
    BASELINE(0), RECT(1), SHARED_MEMORY(2), BATCH(3), GRAPH(4),
    NEON(5), PIPELINE(6), BURST(7), PROFILE(8), GPU_UNPACK(9);

    val diagnostic: Boolean get() = this == PROFILE
}
