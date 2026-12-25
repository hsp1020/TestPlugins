package com.hsp1020.elevate

import android.os.Build
import kotlinx.coroutines.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import com.github.junrar.Archive
import com.github.junrar.ArchiveOptions

/** Read validated Info-ZIP Unicode Path fields; payloads are still read by ZipFile. */
internal object SubtitleZipNames {
    data class Name(val value: String, val size: Long, val crc: Long)

    fun read(bytes: ByteArray, entryCount: Int): Map<Int, Name> =
        read(bytes.size.toLong(), entryCount) { pos, length ->
            bytes.copyOfRange(pos.toInt(), pos.toInt() + length)
        }

    fun read(file: File, entryCount: Int): Map<Int, Name> =
        RandomAccessFile(file, "r").use { stream ->
            read(stream.length(), entryCount) { pos, length ->
                ByteArray(length).also { stream.seek(pos); stream.readFully(it) }
            }
        }

    private fun read(size: Long, entryCount: Int, chunk: (Long, Int) -> ByteArray): Map<Int, Name> {
        if (size < 22) return emptyMap()
        val tailLength = minOf(size, 65557L).toInt()
        val tail = ByteBuffer.wrap(chunk(size - tailLength, tailLength)).order(ByteOrder.LITTLE_ENDIAN)
        fun u16(b: ByteBuffer, i: Int) = b.getShort(i).toInt() and 0xffff
        fun u32(b: ByteBuffer, i: Int) = b.getInt(i).toLong() and 0xffffffffL
        val end = (tailLength - 22 downTo 0).firstOrNull { i ->
            u32(tail,i) == 0x06054b50L && i + 22 + u16(tail,i+20) == tailLength
        } ?: return emptyMap()
        // ZIP64/multidisk retain the platform names, as before.
        if (u16(tail,end+4) != 0 || u16(tail,end+6) != 0 ||
            u16(tail,end+8) != entryCount || u16(tail,end+10) != entryCount) return emptyMap()
        var position = u32(tail,end+16)
        val limit = position + u32(tail,end+12)
        if (limit > size - tailLength + end) return emptyMap()
        val names = mutableMapOf<Int, Name>()
        for (index in 0 until entryCount) {
            if (position + 46 > limit) return emptyMap()
            val header = ByteBuffer.wrap(chunk(position,46)).order(ByteOrder.LITTLE_ENDIAN)
            if (u32(header,0) != 0x02014b50L) return emptyMap()
            val nameLength = u16(header,28)
            val extraLength = u16(header,30)
            val next = position + 46 + nameLength + extraLength + u16(header,32)
            if (next > limit) return emptyMap()
            val data = chunk(position+46,nameLength+extraLength)
            val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            var extra = nameLength
            while (extra + 4 <= data.size) {
                val id = u16(b,extra)
                val length = u16(b,extra+2)
                val at = extra + 4
                if (at + length > data.size) break
                if (id == 0x7075 && length > 5 && data[at] == 1.toByte() &&
                    CRC32().apply { update(data,0,nameLength) }.value == u32(b,at+1)) {
                    val name = try {
                        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data,at+5,length-5)).toString()
                    } catch (_: CharacterCodingException) { null }
                    if (!name.isNullOrBlank() && name.none(Char::isISOControl))
                        names[index] = Name(name,u32(header,24),u32(header,16))
                    break
                }
                extra = at + length
            }
            position = next
        }
        return names
    }
}

internal object SubtitleArchiveResolver {
    fun supportsSubtitleExtension(ext: String): Boolean = when (ext) {
        "ass", "ssa", "srt", "vtt", "smi", "sami", "ttml", "xml" -> true
        else -> false
    }

    fun supportsArchiveExtension(ext: String) = ext in setOf("zip", "7z", "rar")
    class SizeLimit : IOException("Insufficient storage or memory for subtitle")
    fun heapAvailable(): Long = Runtime.getRuntime().let {
        (it.maxMemory() - it.totalMemory() + it.freeMemory()).coerceAtLeast(0L)
    }
    fun entryLimit(): Int = (heapAvailable()/16).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    fun reserve(folder: File) = folder.usableSpace / 10
    fun budget(folder: File) = (folder.usableSpace - reserve(folder)).coerceAtLeast(0L)
    suspend fun copyInput(input: InputStream, file: File, maximum: Long, reserved: Long): Long {
        var size = 0L
        val buffer = ByteArray(8192)
        file.outputStream().use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                if (n > maximum-size || file.parentFile!!.usableSpace < reserved+n) throw SizeLimit()
                out.write(buffer,0,n); size += n
            }
        }
        return size
    }
    fun digest(file: File): String = file.inputStream().use { input ->
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            md.update(buffer,0,n)
        }
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    suspend fun bounded(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            if (n > limit - out.size()) throw SizeLimit()
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    fun textSubtitle(bytes: ByteArray): Pair<String, ByteArray>? {
        // Keep the original encoding/XML declaration and image payload intact.
        if (ElevateSubtitleTranslation.subtitleMime(bytes) == "application/ttml+xml")
            return "ttml" to bytes
        val text = ElevateSami.decodeText(bytes) ?: return null
        if (text.trimStart().startsWith("<SAMI", true)) {
            return ElevateSami.toSrt(text)?.let { "srt" to it }
        }
        val mime = ElevateSubtitleTranslation.subtitleMime(text.toByteArray(Charsets.UTF_8))
        val ext = when {
            mime == "text/x-ssa" && text.contains("[Events]", true) &&
                text.contains("Dialogue:", true) -> "ass"
            mime == "text/vtt" && text.trimStart().startsWith("WEBVTT", true) -> "vtt"
            Regex("""(?m)\d{1,2}:\d{2}:\d{2}[,.]\d{3}\s*-->\s*\d{1,2}:\d{2}:\d{2}[,.]\d{3}""")
                .containsMatchIn(text) -> "srt"
            else -> return null
        }
        return ext to text.toByteArray(Charsets.UTF_8)
    }

    class RejectedArchive(
        val notice: String = "No valid subtitles in this ZIP",
        val reason: String = "no_unique_valid_subtitle"
    ) : Exception()

    fun archiveKind(file: File): String? = file.inputStream().use { archiveKind(it) }

    // Also used for local documents before copying them to disk.
    fun archiveKind(input: InputStream): String? {
        val bytes = ByteArray(8)
        var n = 0
        while (n < bytes.size) {
            val count = input.read(bytes, n, bytes.size - n)
            if (count <= 0) break
            n += count
        }
        fun matches(vararg magic: Int) = n >= magic.size && magic.indices.all { (bytes[it].toInt() and 255) == magic[it] }
        return when {
            matches(0x50,0x4b) -> "zip"
            matches(0x37,0x7a,0xbc,0xaf,0x27,0x1c) -> "7z"
            matches(0x52,0x61,0x72,0x21,0x1a,0x07,0x00) ||
                matches(0x52,0x61,0x72,0x21,0x1a,0x07,0x01,0x00) -> "rar"
            else -> null
        }
    }

    data class ArchiveEntry(val path: String, val content: Pair<String, File>) {
        val name get() = path.substringAfterLast('/')
    }
    data class ArchiveBundle(val entries: List<ArchiveEntry>, val archive: Boolean)
    private fun safePath(path: String): String? {
        val value = path.replace('\\','/')
        if (value.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(value) ||
            value.any(Char::isISOControl) || value.split('/').any { it == ".." }) return null
        return value.takeIf { it.isNotBlank() }
    }

    private fun stage(folder: File, content: Pair<String, ByteArray>): Pair<String, File> {
        val file = File(folder, "payload-${digest(content.second)}.${content.first}")
        synchronized(this) { write(file, content.second) }
        return content.first to file
    }

    suspend fun unpack(
        file: File, folder: File, filename: String,
        trace: (String, String) -> Unit = { _, _ -> }
    ): ArchiveBundle? {
        val kind = archiveKind(file)
        val parent = safePath(filename)?.substringBeforeLast('/', "").orEmpty()
        fun entry(path: String, content: Pair<String, ByteArray>) = ArchiveEntry(path, stage(folder, content))
        trace("SUBTITLE_EXTRACT_START", "bytes=${file.length()} archive=$kind")
        if (kind == null) {
            val parsed = file.inputStream().use { bounded(it, entryLimit()) }
            return textSubtitle(parsed)?.let { content ->
                ArchiveBundle(listOf(entry(filename, content)), false)
            }.also { trace("SUBTITLE_EXTRACT_RESULT", "archive=false valid=${it != null}") }
        }
        val candidates = mutableListOf<ArchiveEntry>()
        val names = HashSet<String>()
        val context = currentCoroutineContext()
        val maxExpanded = budget(folder)
        val maxMetadata = heapAvailable()/8
        var metadata = 0L
        var expanded = 0L
        var count = 0
        fun validate(path: String, size: Long, directory: Boolean, solid: Boolean = false): String? {
            context.ensureActive()
            count++
            metadata += path.length.toLong()*2 + 256
            if (metadata > maxMetadata) throw SizeLimit()
            if (solid && !directory) {
                if (size < 0L || size > maxExpanded-expanded) throw SizeLimit()
                expanded += size
            }
            val normalized = safePath(path) ?: throw RejectedArchive("Unsafe path in subtitle archive", "unsafe_path")
            if (directory || !supportsSubtitleExtension(normalized.substringAfterLast('.', "").lowercase(Locale.ROOT))) return null
            if (!names.add(normalized)) throw RejectedArchive("Duplicate subtitle filename in archive", "duplicate_entry")
            if (size < 0L || size > entryLimit() || (!solid && size > maxExpanded-expanded)) throw SizeLimit()
            return if (parent.isEmpty()) normalized else "$parent/$normalized"
        }
        fun accept(path: String, payload: ByteArray, expected: Long, crc: Long? = null, solid: Boolean = false) {
            if (expected != payload.size.toLong() || (crc != null && CRC32().apply { update(payload) }.value != crc))
                throw RejectedArchive("A subtitle entry is damaged", "entry_integrity")
            if (!solid) expanded += payload.size
            textSubtitle(payload)?.let { subtitle ->
                val parsed = entry(path, subtitle)
                trace("ZIP_ENTRY_VALID", "index=$count bytes=${payload.size} output=${subtitle.first}")
                candidates += parsed
            } ?: trace("ZIP_ENTRY_SKIP", "index=$count reason=invalid_subtitle")
        }
        try {
            when (kind) {
                "zip" -> {
                    val reader = try { ZipFile(file) } catch (e: ZipException) {
                        if (Build.VERSION.SDK_INT < 24) throw e
                        try { ZipFile(file, java.nio.charset.Charset.forName("MS949")) }
                        catch (_: Exception) { ZipFile(file, Charsets.ISO_8859_1) }
                    }
                    reader.use { zip ->
                        if (zip.size().toLong()*256 > maxMetadata) throw SizeLimit()
                        val unicodeNames = SubtitleZipNames.read(file, zip.size())
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val item = entries.nextElement()
                            val ext = item.name.substringAfterLast('.', "")
                            val path = unicodeNames[count]?.takeIf {
                                it.crc == item.crc && it.size == item.size &&
                                    it.value.substringAfterLast('.', "").equals(ext, true)
                            }?.value ?: item.name
                            trace("ZIP_ENTRY", "index=${count+1} key=${digest(path.toByteArray()).take(12)} unicode=${path != item.name} directory=${item.isDirectory} size=${item.size} compressed=${item.compressedSize}")
                            val safe = validate(path,item.size,item.isDirectory) ?: continue
                            val payload = zip.getInputStream(item).use { bounded(it, minOf(entryLimit().toLong(), maxExpanded-expanded).toInt()) }
                            accept(safe,payload,item.size,item.crc)
                        }
                    }
                }
                "7z" -> {
                    if (Build.VERSION.SDK_INT < 26) throw RejectedArchive("7z requires Android 8 or newer", "android_version")
                    // Commons Compress 1.28 setMaxMemoryLimitKb divides its argument again.
                    SevenZFile.builder().setFile(file).setMaxMemoryLimitKiB((heapAvailable()/4096).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).get().use { archive ->
                        while (true) {
                            val item = archive.nextEntry ?: break
                            val safe = validate(item.name,item.size,item.isDirectory,true) ?: continue
                            if (item.isAntiItem || !item.hasStream()) continue
                            val input = object : InputStream() {
                                override fun read(): Int = archive.read()
                                override fun read(b: ByteArray, off: Int, len: Int): Int = archive.read(b,off,len)
                            }
                            val payload = bounded(input, entryLimit())
                            accept(safe,payload,item.size,item.crcValue.takeIf { item.hasCrc },true)
                        }
                    }
                }
                "rar" -> {
                    if (Build.VERSION.SDK_INT < 26) throw RejectedArchive("RAR requires Android 8 or newer", "android_version")
                    Archive(file, ArchiveOptions.builder().maxDictionarySize(heapAvailable()/4).build()).use { archive ->
                        for (item in archive.fileHeaders) {
                            val safe = validate(item.fileName,item.fullUnpackSize,item.isDirectory,true) ?: continue
                            if (item.isEncrypted || item.isSplitBefore || item.isSplitAfter || item.isUnpSizeUnknown)
                                throw RejectedArchive("Encrypted or split RAR is not supported", "unsupported_entry")
                            val out = ByteArrayOutputStream()
                            val limit = entryLimit()
                            archive.extractFile(item, object : OutputStream() {
                                override fun write(b: Int) { context.ensureActive(); if (out.size() >= limit) throw SizeLimit(); out.write(b) }
                                override fun write(b: ByteArray, off: Int, len: Int) {
                                    context.ensureActive()
                                    if (len > limit-out.size()) throw SizeLimit()
                                    out.write(b,off,len)
                                }
                            })
                            accept(safe,out.toByteArray(),item.fullUnpackSize,solid=true)
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: RejectedArchive) { throw e }
        catch (_: SizeLimit) { throw RejectedArchive("Subtitle archive exceeds available resources", "resource_limit") }
        catch (e: Exception) {
            context.ensureActive()
            trace("ZIP_READ_FAILED", "type=${e.javaClass.simpleName}")
            throw RejectedArchive("Could not read the subtitle archive", "unreadable_archive")
        }
        trace("SUBTITLE_ARCHIVE", "kind=$kind entries=$count expanded=$expanded candidates=${candidates.size}")
        if (candidates.isEmpty()) throw RejectedArchive("No valid subtitles in this archive")
        return ArchiveBundle(candidates, true)
    }

    fun write(file: File, bytes: ByteArray) {
        if (!file.isFile || file.length() != bytes.size.toLong() || digest(file) != digest(bytes)) {
            val tmp = File.createTempFile("subtitle_", ".tmp", file.parentFile)
            try {
                if (tmp.parentFile!!.usableSpace - reserve(tmp.parentFile!!) < bytes.size) throw SizeLimit()
                tmp.writeBytes(bytes)
                check(tmp.renameTo(file)) { "Cannot save subtitle" }
            } finally { tmp.delete() }
        }
        file.setLastModified(System.currentTimeMillis())
    }

    fun write(file: File, source: File) {
        if (file == source) return
        if (!file.isFile || file.length() != source.length() || digest(file) != digest(source)) {
            val tmp = File.createTempFile("subtitle_", ".tmp", file.parentFile)
            try {
                if (source.length() > budget(tmp.parentFile!!)) throw SizeLimit()
                source.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                check(tmp.length() == source.length() && digest(tmp) == digest(source) && tmp.renameTo(file)) {
                    "Cannot save subtitle"
                }
            } finally { tmp.delete() }
        }
        file.setLastModified(System.currentTimeMillis())
    }

}
