package com.hsp1020.elevate

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/** Screen-space phases of the existing EWA radial kernel. Original weights retain
 * their RGBA16F quantization; only taps outside the tested radius 3.0 are omitted. */
internal object UpscalingEwaPhase {
    private const val GROUPS = 16
    private const val CHANNELS = 4
    private const val LUT_SAMPLES = 1024
    private const val ORIGINAL_RADIUS = 3.177598959115311f
    private const val CANDIDATE_RADIUS = 3.0f

    internal class Table(
        val width: Int,
        val height: Int,
        val weights: ByteBuffer,
        private val phasesX: Int,
        private val phasesY: Int,
        private val zeroX: Int,
        private val zeroY: Int,
    ) {
        /** The original generated shader prefix retains MAIN binding macros and its
         * precision declarations. The unused radial-LUT uniforms are optimized out. */
        fun fragment(source: String): String {
            val start = source.indexOf("const float radius")
            require(start >= 0 && source.contains("vec4 hook()"))
            // A mathematically integer source coordinate may round just below it
            // on a real rasterizer. With the phase for exact fraction zero that
            // would move the whole sampling neighborhood by one texel.
            val xCorrection = if (zeroX >= 0)
                "if (ix == $zeroX && p.x - b.x > 0.5) b.x += 1.0;" else ""
            val yCorrection = if (zeroY >= 0)
                "if (iy == $zeroY && p.y - b.y > 0.5) b.y += 1.0;" else ""
            return source.substring(0, start) + """
                uniform sampler2D phaseWeights;
                vec4 hook() {
                    vec2 p = MAIN_pos * MAIN_size - 0.5;
                    vec2 b = floor(p);
                    ivec2 oi = ivec2(gl_FragCoord.xy);
                    int ix = oi.x % $phasesX;
                    int iy = oi.y % $phasesY;
                    $xCorrection
                    $yCorrection
                    int phase = iy * $phasesX + ix;
                    vec3 acc = vec3(0.0);
                    float total = 0.0;
                    for (int g = 0; g < 16; ++g) {
                        vec4 ws = texelFetch(phaseWeights, ivec2(g, phase), 0);
                        for (int j = 0; j < 4; ++j) {
                            int q = g * 4 + j;
                            float w = ws[j];
                            if (w != 0.0) {
                                vec2 o = vec2(float(q % 8 - 3), float(q / 8 - 3));
                                acc += MAIN_tex((b + o + 0.5) * MAIN_pt).rgb * w;
                                total += w;
                            }
                        }
                    }
                    return vec4(clamp(acc / max(total, 1e-6), 0.0, 1.0), 1.0);
                }
                void main() { color = hook(); }
            """.trimIndent()
        }
    }

    /** Null uses the original shader if the phase table cannot fit the device. */
    fun build(
        input: UpscalingSize,
        output: UpscalingSize,
        originalLut: ByteBuffer,
        maxTextureSize: Int,
    ): Table? {
        if (!input.valid || !output.valid || maxTextureSize < GROUPS) return null
        val phasesX = output.width / gcd(input.width, output.width)
        val phasesY = output.height / gcd(input.height, output.height)
        val rows = phasesX.toLong() * phasesY.toLong()
        if (rows > maxTextureSize.toLong() || rows > Int.MAX_VALUE / (GROUPS * CHANNELS * Float.SIZE_BYTES)) return null
        if (originalLut.remaining() != LUT_SAMPLES * CHANNELS * Float.SIZE_BYTES) return null

        val lutBuffer = originalLut.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val base = lutBuffer.position()
        val lut = FloatArray(LUT_SAMPLES) { i ->
            val value = lutBuffer.getFloat(base + i * CHANNELS * Float.SIZE_BYTES)
            if (!value.isFinite() || abs(value) > 65504f) return null
            halfRounded(value)
        }

        val x = fractions(input.width, output.width, phasesX)
        val y = fractions(input.height, output.height, phasesY)
        val zeroX = x.indexOfFirst { it == 0f }
        val zeroY = y.indexOfFirst { it == 0f }
        val bytes = (rows * GROUPS * CHANNELS * Float.SIZE_BYTES).toInt()
        val weights = try {
            ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        } catch (_: OutOfMemoryError) {
            return null
        }
        for (fy in y) for (fx in x) {
            // row-major vec4 groups match texelFetch(phaseWeights, ivec2(g,phase))
            for (oy in -3..4) for (ox in -3..4) {
                val dx = ox.toFloat() - fx
                val dy = oy.toFloat() - fy
                val d = sqrt(dx * dx + dy * dy)
                val weight = if (d < CANDIDATE_RADIUS) {
                    val index = floor(d / ORIGINAL_RADIUS * (LUT_SAMPLES - 1) + 0.5f).toInt()
                    lut[index.coerceIn(0, LUT_SAMPLES - 1)]
                } else 0f
                weights.putFloat(weight)
            }
        }
        weights.flip()
        return Table(GROUPS, rows.toInt(), weights, phasesX, phasesY, zeroX, zeroY)
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val r = x % y
            x = y
            y = r
        }
        return x
    }

    private fun fractions(source: Int, target: Int, count: Int): FloatArray {
        // Keep the phase precision of the benchmark; guarantee exact zero when the
        // rational source coordinate is an integer (not negative floating noise).
        val scale = source.toFloat() / target
        val divisor = 2L * target
        return FloatArray(count) { i ->
            val numerator = (2L * i + 1L) * source - target
            if (numerator % divisor == 0L) 0f
            else {
                val p = (i.toFloat() + 0.5f) * scale - 0.5f
                p - floor(p)
            }
        }
    }

    /** IEEE-754 binary16 nearest-even conversion, returned as float for RGBA32F
     * upload. No Android-only half API dependency; identical for subnormals. */
    private fun halfRounded(value: Float): Float {
        if (value == 0f) return value
        val exponent = Math.getExponent(value).coerceAtLeast(-14)
        val quantum = Math.scalb(1.0, exponent - 10)
        return (Math.rint(value.toDouble() / quantum) * quantum).toFloat()
    }
}
