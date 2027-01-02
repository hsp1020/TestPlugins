package com.hsp1020.elevate.audio

import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Bounded speech likelihood buffer. Zero is unknown, not silence.
 * Uses the same 32ms sqrt-quantized representation as the validated VAD. */
internal class SpeechTimeline {
    private var bytes = ByteArray(4096)
    var endFrame = 0
        private set
    fun record(frame: Int, probability: Float) {
        if (frame !in 0 until MAX_FRAMES || !probability.isFinite()) return
        if (frame >= bytes.size) bytes = bytes.copyOf(maxOf(frame + 1, bytes.size * 2).coerceAtMost(MAX_FRAMES))
        bytes[frame] = (1 + (sqrt(probability.coerceIn(0f,1f))*254f + .5f).toInt()).toByte()
        endFrame = maxOf(endFrame,frame+1)
    }
    fun snapshot(): FloatArray = FloatArray(endFrame) { i ->
        val b = bytes[i].toInt() and 255
        if (b==0) Float.NaN else ((b-1)/254f).let { it*it }
    }
    companion object {
        const val FRAME_DURATION_MS = 32
        const val FRAME_DURATION_US = 32_000L
        const val MAX_FRAMES = 337_500 // bounded to a 3-hour source
    }
}
