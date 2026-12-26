package com.hsp1020.elevate

import java.io.File
import java.util.Locale

/** Identify the payload, not the provider, alias suffix or release name. */
internal enum class SubtitleFormat(val extension: String, val mimeType: String) {
    SRT("srt", "application/x-subrip"),
    VTT("vtt", "text/vtt"),
    ASS("ass", "text/x-ssa"),
    SSA("ssa", "text/x-ssa"),
    SAMI("smi", "application/x-sami"),
    TTML("ttml", "application/ttml+xml");

    // Preserve equivalent filename suffixes, but never an incompatible one.
    fun extensionFor(name: String?): String {
        val ext = name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return ext?.takeIf { fromExtension(it) == this } ?: extension
    }

    companion object {
        private const val HEADER_BYTES = 64 * 1024
        private val ttmlRoot = Regex("""(?s)^(?:<\?xml\b[^?]*\?>\s*|<!--.*?-->\s*)*<(?:[\w.-]+:)?tt(?=\s|/?>)""")
        private val samiRoot = Regex("""(?i)^<sami(?=\s|>)""")
        private val assHeader = Regex("""(?im)^\s*\[(?:Script Info|V4\+? Styles|Events)]\s*$""")
        private val ssaHeader = Regex("""(?im)^\s*\[V4 Styles]\s*$|^\s*ScriptType\s*:\s*v4\.00\s*$""")
        private val assV4Plus = Regex("""(?im)^\s*\[V4\+ Styles]\s*$|^\s*ScriptType\s*:\s*v4\.00\+\s*$""")
        private val srtTime = Regex("""(?m)^\s*\d{1,3}:\d{2}:\d{2}[,.]\d{3}\s*-->\s*\d{1,3}:\d{2}:\d{2}[,.]\d{3}""")

        // The existing opt-in SAMI converter presents SubRip to the host. The
        // downloaded file still uses SAMI's actual MIME/extension.
        private fun playbackMime(format: SubtitleFormat?): String =
            format?.takeUnless { it == SAMI }?.mimeType ?: SRT.mimeType
        fun playbackMime(bytes: ByteArray): String = playbackMime(detect(bytes))
        fun playbackMime(file: File): String = playbackMime(detect(file))
        // Lazily discovered URL rows have no payload yet; this is only a hint.
        fun playbackMimeForName(name: String): String = playbackMime(fromExtension(name.substringAfterLast('.', "")))

        fun fromExtension(ext: String): SubtitleFormat? = when (ext.lowercase(Locale.ROOT)) {
            "srt" -> SRT
            "vtt" -> VTT
            "ass" -> ASS
            "ssa" -> SSA
            "smi", "sami" -> SAMI
            "ttml", "xml" -> TTML
            else -> null
        }

        fun detect(text: String): SubtitleFormat? {
            val head = text.trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            return when {
                ttmlRoot.containsMatchIn(head) -> TTML
                samiRoot.containsMatchIn(head) -> SAMI
                head.startsWith("WEBVTT", true) &&
                    (head.length == 6 || head[6].isWhitespace()) -> VTT
                assHeader.containsMatchIn(text) ->
                    if (ssaHeader.containsMatchIn(text) && !assV4Plus.containsMatchIn(text)) SSA else ASS
                srtTime.containsMatchIn(text) -> SRT
                else -> null
            }
        }

        fun detect(bytes: ByteArray): SubtitleFormat? {
            if (bytes.isEmpty()) return null
            // Format signatures are ASCII even in legacy subtitle encodings.
            // Decode BOM or BOM-less UTF-16 header without changing stored bytes.
            val utf16 = when {
                bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
                bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
                bytes.size >= 4 && bytes[1] == 0.toByte() && bytes[3] == 0.toByte() -> Charsets.UTF_16LE
                bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[2] == 0.toByte() -> Charsets.UTF_16BE
                else -> null
            }
            val prefix = if (bytes.size > HEADER_BYTES) bytes.copyOf(HEADER_BYTES) else bytes
            return detect(prefix.toString(utf16 ?: Charsets.UTF_8))
        }

        // Read a bounded header, not the whole file. No cap on file/download size.
        fun detect(file: File): SubtitleFormat? = runCatching {
            file.inputStream().use { input ->
                val prefix = ByteArray(HEADER_BYTES)
                var size = 0
                while (size < prefix.size) {
                    val n = input.read(prefix, size, prefix.size - size)
                    if (n <= 0) break
                    size += n
                }
                detect(prefix.copyOf(size))
            }
        }.getOrNull()
    }
}
