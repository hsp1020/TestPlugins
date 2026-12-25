package com.hsp1020.elevate

import java.io.File
import java.io.InputStream
import java.util.Locale

/** Local document routing only. Archive validation/extraction and text conversion are shared. */
internal object LocalSubtitleImport {
    sealed interface Result {
        // Preserve the host URI and native parser for ordinary, known text formats.
        data class Direct(val extension: String) : Result
        data class Extracted(val entries: List<SubtitleArchiveResolver.ArchiveEntry>) : Result
    }

    suspend fun prepare(
        input: InputStream, name: String, mime: String?, folder: File,
        trace: (String, String) -> Unit = { _, _ -> }
    ): Result? = input.buffered().use { source ->
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        source.mark(8)
        val archive = SubtitleArchiveResolver.archiveKind(source)
        source.reset()
        if (archive == null) {
            // A broken archive must never be passed to the player as SubRip.
            if (SubtitleArchiveResolver.supportsArchiveExtension(ext)) return@use null
            if (SubtitleArchiveResolver.supportsSubtitleExtension(ext) || ext == "ttml" || ext == "xml")
                return@use Result.Direct(ext)
            if (mime == "application/ttml+xml") return@use Result.Direct("ttml")
            // Unknown filename / generic text type: verify the payload instead of
            // passing arbitrary selected files to the native subtitle parser.
            if (mime != null && !mime.startsWith("text/") && mime !in setOf(
                    "application/octet-stream", "application/x-subrip", "application/x-ssa",
                    "application/x-sami", "application/x-mp4-vtt"
                )) return@use null
        }
        val temp = File.createTempFile("local-", ".tmp", folder)
        try {
            val budget = SubtitleArchiveResolver.budget(folder)
            val maximum = if (archive != null) budget else minOf(budget, SubtitleArchiveResolver.entryLimit().toLong())
            SubtitleArchiveResolver.copyInput(source, temp, maximum, SubtitleArchiveResolver.reserve(folder))
            val bundle = SubtitleArchiveResolver.unpack(temp, folder, name, trace)
            bundle?.takeIf { it.entries.isNotEmpty() }?.let { Result.Extracted(it.entries) }
        } finally {
            temp.delete()
        }
    }

    // The temporary extraction directory belongs to the picker; only the chosen
    // payload gets a stable, content-addressed cache file that playback can read.
    fun keep(entry: SubtitleArchiveResolver.ArchiveEntry, folder: File): File {
        val source = entry.content.second
        val target = File(folder, source.name)
        SubtitleArchiveResolver.write(target, source)
        return target
    }

    fun prune(folder: File, protectedNames: Set<String>, now: Long = System.currentTimeMillis()) {
        folder.listFiles()?.forEach { file ->
            if (now - file.lastModified() < ElevateSubtitleTranslation.CACHE_TTL_MS) return@forEach
            if (file.isFile && file.name.startsWith("payload-") && file.name !in protectedNames)
                file.delete()
            else if (file.name.startsWith("import-") && file.name.endsWith(".tmp"))
                file.deleteRecursively()
        }
    }
}
