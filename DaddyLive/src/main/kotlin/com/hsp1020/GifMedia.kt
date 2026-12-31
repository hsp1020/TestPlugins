package com.hsp1020

import java.io.ByteArrayInputStream

/**
 * Bounded decoder for GIF87a/GIF89a indexed images used by the existing
 * media-container handler. Reads GIF data sub-blocks in place.
 */
internal object GifMedia {
    private const val MAX_PIXELS = 24 * 1024 * 1024
    private const val DICT_SIZE = 4096
    private val marker = "TIKTIKGF".toByteArray(Charsets.US_ASCII)

    private fun u8(bytes: ByteArray, at: Int) = bytes[at].toInt() and 255
    private fun u16(bytes: ByteArray, at: Int) =
        u8(bytes, at) or (u8(bytes, at + 1) shl 8)

    fun isGif(bytes: ByteArray): Boolean =
        bytes.size >= 6 && bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() &&
            bytes[3] == 0x38.toByte() &&
            (bytes[4] == 0x37.toByte() || bytes[4] == 0x39.toByte()) &&
            bytes[5] == 0x61.toByte()

    /** Returns a bounded view of the already-decoded, gzip-compressed payload. */
    fun compressedPayload(input: ByteArray): ByteArrayInputStream? {
        val pixels = decodeRedPixels(input) ?: return null
        // Unescape in place; writing never passes the current read offset.
        var read = 0
        var size = 0
        while (read < pixels.size) {
            var b = u8(pixels, read++)
            if (b == 255 && read < pixels.size) {
                b = when (val escaped = u8(pixels, read++)) {
                    1 -> 255
                    2 -> 0x31
                    else -> escaped
                }
            }
            pixels[size++] = b.toByte()
        }
        if (size < marker.size + 4) return null
        for (i in 0..size - marker.size - 4) {
            if (pixels[i] != marker[0]) continue
            var matched = true
            for (j in 1 until marker.size) {
                if (pixels[i + j] != marker[j]) {
                    matched = false
                    break
                }
            }
            if (!matched) continue
            val header = i + marker.size
            val length = (u8(pixels, header).toLong() shl 24) or
                (u8(pixels, header + 1).toLong() shl 16) or
                (u8(pixels, header + 2).toLong() shl 8) or
                u8(pixels, header + 3).toLong()
            val start = header + 4
            if (length < 18 || length > size - start) return null
            if (u8(pixels, start) != 0x1f || u8(pixels, start + 1) != 0x8b) return null
            return ByteArrayInputStream(pixels, start, length.toInt())
        }
        return null
    }

    private fun decodeRedPixels(input: ByteArray): ByteArray? {
        if (!isGif(input) || input.size < 14) return null
        var position = 13
        val packed = u8(input, 10)
        var paletteOffset = -1
        var paletteSize = 0
        if (packed and 0x80 != 0) {
            paletteSize = 1 shl ((packed and 7) + 1)
            if (paletteSize * 3 > input.size - position) return null
            paletteOffset = position
            position += paletteSize * 3
        }
        while (position < input.size) {
            when (u8(input, position++)) {
                0x3b -> return null
                0x21 -> {
                    if (position >= input.size) return null
                    position++ // Extension label.
                    while (position < input.size) {
                        val count = u8(input, position++)
                        if (count == 0) break
                        if (count > input.size - position) return null
                        position += count
                    }
                }
                0x2c -> {
                    if (input.size - position < 9) return null
                    val width = u16(input, position + 4)
                    val height = u16(input, position + 6)
                    val flags = u8(input, position + 8)
                    position += 9
                    val count = width.toLong() * height
                    if (count <= 0 || count > MAX_PIXELS) return null
                    if (flags and 0x80 != 0) {
                        paletteSize = 1 shl ((flags and 7) + 1)
                        if (paletteSize * 3 > input.size - position) return null
                        paletteOffset = position
                        position += paletteSize * 3
                    }
                    if (paletteOffset < 0 || position >= input.size) return null
                    val minCodeSize = u8(input, position++)
                    if (minCodeSize !in 2..8) return null
                    return decodeLzw(input, position, minCodeSize, paletteOffset, paletteSize,
                        width, height, flags and 0x40 != 0)
                }
                else -> return null
            }
        }
        return null
    }

    private class SubBlocks(private val input: ByteArray, private var position: Int) {
        private var remaining = 0
        private var bitBuffer = 0
        private var bits = 0

        private fun nextByte(): Int {
            if (remaining == 0) {
                if (position >= input.size) return -1
                remaining = u8(input, position++)
                if (remaining == 0 || remaining > input.size - position) return -1
            }
            remaining--
            return u8(input, position++)
        }

        fun code(width: Int): Int {
            while (bits < width) {
                val b = nextByte()
                if (b < 0) return -1
                bitBuffer = bitBuffer or (b shl bits)
                bits += 8
            }
            val code = bitBuffer and ((1 shl width) - 1)
            bitBuffer = bitBuffer ushr width
            bits -= width
            return code
        }
    }

    private fun decodeLzw(
        input: ByteArray, offset: Int, minSize: Int, paletteOffset: Int, paletteSize: Int,
        width: Int, height: Int, interlaced: Boolean
    ): ByteArray? {
        val size = width * height
        val out = ByteArray(size)
        val prefix = IntArray(DICT_SIZE)
        val suffix = ByteArray(DICT_SIZE)
        val stack = ByteArray(DICT_SIZE)
        val reader = SubBlocks(input, offset)
        val clear = 1 shl minSize
        val end = clear + 1
        var codeWidth = minSize + 1
        var nextCode = end + 1
        var previous = -1
        var first = 0
        var written = 0
        var row = 0
        var col = 0
        var pass = 0
        val starts = intArrayOf(0, 4, 2, 1)
        val steps = intArrayOf(8, 8, 4, 2)

        fun emit(index: Int): Boolean {
            if (index !in 0 until paletteSize || written >= size) return false
            val red = input[paletteOffset + index * 3]
            if (interlaced) {
                if (row !in 0 until height) return false
                out[row * width + col] = red
                col++
                if (col == width) {
                    col = 0
                    row += steps[pass]
                    while (row >= height && pass < 3) row = starts[++pass]
                }
            } else {
                out[written] = red
            }
            written++
            return true
        }

        while (written < size) {
            val code = reader.code(codeWidth)
            if (code < 0 || code == end) return null
            if (code == clear) {
                codeWidth = minSize + 1
                nextCode = end + 1
                previous = -1
                continue
            }
            if (previous < 0) {
                if (code >= clear || !emit(code)) return null
                previous = code
                first = code
                continue
            }
            var symbol = code
            var top = 0
            if (code == nextCode) {
                if (nextCode >= DICT_SIZE) return null
                stack[top++] = first.toByte()
                symbol = previous
            } else if (code > nextCode || code >= DICT_SIZE) {
                return null
            }
            while (symbol > end) {
                if (symbol >= nextCode || top >= stack.size) return null
                stack[top++] = suffix[symbol]
                symbol = prefix[symbol]
            }
            if (symbol !in 0 until clear) return null
            first = symbol
            if (!emit(first)) return null
            while (top > 0) {
                if (!emit(stack[--top].toInt() and 255)) return null
            }
            if (nextCode < DICT_SIZE) {
                prefix[nextCode] = previous
                suffix[nextCode++] = first.toByte()
                if (nextCode == (1 shl codeWidth) && codeWidth < 12) codeWidth++
            }
            previous = code
        }
        return out
    }
}
