package com.hsp1020.elevate

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Manual timing data shares the metadata disk cache; never keys on a URL. */
internal object ManualSubtitleSync {
    const val KIND = "subtitle_manual_sync"
    private const val VERSION = 1L
    data class Saved(val initial: Long, val residual: Long, val reference: String?) {
        fun afterAlignment(key: String): Long = if (reference == key) residual else 0L
        fun encode(): String = listOf(initial, residual, reference.orEmpty()).joinToString("\n")
    }

    fun decode(body: String): Saved? {
        val parts = body.split('\n')
        if (parts.size != 3) return null
        val initial = parts[0].toLongOrNull() ?: return null
        val residual = parts[1].toLongOrNull() ?: return null
        val reference = parts[2].takeIf { it.isNotEmpty() }
        if (reference != null && (reference.length != 64 || reference.any { it !in "0123456789abcdef" })) return null
        return Saved(initial, residual, reference)
    }

    fun key(size: Int, cueAt: (Int) -> Triple<Long, Long, List<String>>): String? {
        if (size !in 1..AutomaticSubtitleSync.MAX_CUES) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(8)
        fun number(value: Long) {
            buffer.clear()
            buffer.putLong(value)
            digest.update(buffer.array())
        }
        number(VERSION)
        number(size.toLong())
        var hasText = false
        for (i in 0 until size) {
            val (start, end, texts) = cueAt(i)
            number(start)
            number(end)
            number(texts.size.toLong())
            for (text in texts) {
                if (text.isNotBlank()) hasText = true
                val bytes = text.toByteArray(Charsets.UTF_8)
                number(bytes.size.toLong())
                digest.update(bytes)
            }
        }
        if (!hasText) return null
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
