package com.hsp1020.elevate

import java.io.File
import java.io.InputStream
import java.util.Locale

/** Local document routing only. Archive validation/extraction and text conversion are shared. */
internal object LocalSubtitleImport {
    const val CACHE_DIRECTORY = "elevate-local-subtitles"
    data class Target(val key: Pair<String, Int>, val episode: Int)
    data class Binding(val target: Target, val entry: SubtitleArchiveResolver.ArchiveEntry)

    data class Skipped(val entry: SubtitleArchiveResolver.ArchiveEntry, val reason: String)
    data class Plan(val bindings: List<Binding>, val skipped: List<Skipped>)

    // Use only actual host episode IDs. A file with ambiguous/multiple
    // episode numbers must not be copied to an unrelated episode.
    fun plan(entries: List<SubtitleArchiveResolver.ArchiveEntry>, targets: List<Target>,
             current: Target, season: Int?, movie: Boolean): Plan {
        if (movie) return Plan(entries.map { Binding(current, it) }, emptyList())
        val byEpisode = targets.distinctBy { it.key }.groupBy { it.episode }
        val bindings = mutableListOf<Binding>()
        val skipped = mutableListOf<Skipped>()
        for (entry in entries) {
            val evidence = SubtitleEpisodeEvidence.fileSpans(entry.path)
            val span = evidence.singleOrNull()
            val episode = SubtitleEpisodeEvidence.verifiedEpisode(evidence, season)
            val candidates = episode?.let { byEpisode[it] }.orEmpty()
            val reason = when {
                evidence.isEmpty() -> "episode not identified"
                span == null || span.multiple -> "ambiguous episode range"
                season == null && span.season != null -> "season not verified"
                span.season != null && span.season != season -> "different season"
                episode == null -> "episode not verified"
                candidates.isEmpty() -> "episode unavailable"
                candidates.size != 1 -> "ambiguous episode ID"
                else -> null
            }
            if (reason == null) bindings += Binding(candidates.single(), entry)
            else skipped += Skipped(entry, reason)
        }
        return Plan(bindings, skipped)
    }

    fun summary(registered: Int, episodes: Int, skipped: List<Skipped>): String =
        "Registered $registered subtitles · $episodes episodes · ${skipped.size} skipped" +
            skipped.takeIf { it.isNotEmpty() }?.joinToString(prefix = " (", postfix = ")", separator = "; ") {
                "${it.entry.path}: ${it.reason}"
            }.orEmpty()

    fun supportedExtension(ext: String) = SubtitleArchiveResolver.supportsSubtitleExtension(ext) ||
        ext == "ttml" || ext == "xml"
    private val payloadName = Regex("payload-[a-f0-9]{64}\\.[a-z]+")
    fun payloadExtension(name: String): String? = name.substringAfterLast('.', "").takeIf {
        payloadName.matches(name) && supportedExtension(it)
    }
    fun cachedFile(folder: File, name: String, now: Long = System.currentTimeMillis()): File? =
        name.takeIf { payloadExtension(it) != null }?.let { File(folder, it) }?.takeIf {
            it.isFile && it.length() > 0 && now - it.lastModified() in 0 until ElevateSubtitleTranslation.CACHE_TTL_MS
        }

    suspend fun prepare(
        input: InputStream, name: String, mime: String?, folder: File,
        trace: (String, String) -> Unit = { _, _ -> }
    ): SubtitleArchiveResolver.ArchiveBundle? = input.buffered().use { source ->
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        source.mark(8)
        val archive = SubtitleArchiveResolver.archiveKind(source)
        source.reset()
        val directExtension = if (archive == null) when {
            SubtitleArchiveResolver.supportsArchiveExtension(ext) -> return@use null
            supportedExtension(ext) -> ext
            mime == "application/ttml+xml" -> "ttml"
            else -> null
        } else null
        // Unknown filename / generic text type: verify the payload instead of
        // passing arbitrary selected files to the native subtitle parser.
        if (archive == null && directExtension == null && mime != null &&
            !mime.startsWith("text/") && mime !in setOf(
                "application/octet-stream", "application/x-subrip", "application/x-ssa",
                "application/x-sami", "application/x-mp4-vtt"
            )) return@use null
        val temp = File.createTempFile("local-", ".tmp", folder)
        try {
            val budget = SubtitleArchiveResolver.budget(folder)
            val maximum = if (archive != null || directExtension != null) budget
                else minOf(budget, SubtitleArchiveResolver.entryLimit().toLong())
            val bytes = SubtitleArchiveResolver.copyInput(source, temp, maximum, SubtitleArchiveResolver.reserve(folder))
            if (bytes == 0L) return@use null
            if (directExtension != null) {
                // Preserve the original bytes and native MIME of directly supplied
                // subtitles (including legacy encodings and XML/TTML). The same
                // staged entry, selection and persisted payload path serves both modes.
                val staged = File(folder, "payload-${SubtitleArchiveResolver.digest(temp)}.$directExtension")
                check(temp.renameTo(staged))
                return@use SubtitleArchiveResolver.ArchiveBundle(listOf(
                    SubtitleArchiveResolver.ArchiveEntry(name, directExtension to staged)), false)
            }
            SubtitleArchiveResolver.unpack(temp, folder, name, trace)?.takeIf { it.entries.isNotEmpty() }
        } finally {
            temp.delete()
        }
    }

    // The temporary extraction directory belongs to the picker; each explicitly
    // selected/mapped payload gets a stable content-addressed cache file.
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
