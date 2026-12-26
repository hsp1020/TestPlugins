package com.hsp1020.elevate

import java.io.File
import java.io.EOFException
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10

/** Compare exact, uncompressed final-FBO RGBA8 bytes. Executed only by the PNG
 * worker, outside the timed playback window. No image uploads or resizing. */
internal object QsnFrameQuality {
    private const val CHUNK_BYTES = 64 * 1024
    data class Result(
        val pixels: Long, val changedRgbPixels: Long, val changedAlphaPixels: Long,
        val maxRgb: Int, val maxAlpha: Int, val absRgb: Long, val squareRgb: Long,
    ) {
        val mae: Double get() = absRgb / (pixels * 3.0)
        val psnr: Double get() = if (squareRgb == 0L) Double.POSITIVE_INFINITY
            else 10 * log10(255.0 * 255.0 / (squareRgb / (pixels * 3.0)))
    }
    fun save(file: File, data: ByteBuffer, bytes: Int) {
        require(bytes > 0 && bytes % 4 == 0 && data.capacity() >= bytes)
        val source = data.duplicate().apply { clear(); limit(bytes) }
        val next = ByteArray(CHUNK_BYTES)
        file.outputStream().buffered().use { out ->
            while (source.hasRemaining()) {
                val n = minOf(next.size, source.remaining())
                source.get(next, 0, n); out.write(next, 0, n)
            }
        }
    }
    fun compare(file: File, data: ByteBuffer, bytes: Int): Result {
        require(bytes > 0 && bytes % 4 == 0 && data.capacity() >= bytes && file.length() == bytes.toLong())
        val source = data.duplicate().apply { clear(); limit(bytes) }
        val ref = ByteArray(CHUNK_BYTES)
        val next = ByteArray(CHUNK_BYTES)
        var changedRgb = 0L; var changedAlpha = 0L
        var maxRgb = 0; var maxAlpha = 0; var absRgb = 0L; var square = 0L
        file.inputStream().buffered().use { inp ->
            while (source.hasRemaining()) {
                val n = minOf(next.size, source.remaining())
                source.get(next, 0, n)
                var offset = 0
                while (offset < n) {
                    val got = inp.read(ref, offset, n - offset)
                    if (got <= 0) throw EOFException("QSN reference truncated")
                    offset += got
                }
                var i = 0
                while (i < n) {
                    var rgbDifferent = false
                    for (c in 0..2) {
                        val d = abs((ref[i+c].toInt() and 255) - (next[i+c].toInt() and 255))
                        if (d != 0) rgbDifferent = true
                        maxRgb = maxOf(maxRgb, d); absRgb += d; square += d.toLong() * d
                    }
                    if (rgbDifferent) changedRgb++
                    val alpha = abs((ref[i+3].toInt() and 255) - (next[i+3].toInt() and 255))
                    if (alpha != 0) changedAlpha++
                    maxAlpha = maxOf(maxAlpha, alpha)
                    i += 4
                }
            }
            check(inp.read() == -1)
        }
        return Result(bytes.toLong()/4, changedRgb, changedAlpha, maxRgb, maxAlpha, absRgb, square)
    }
}
