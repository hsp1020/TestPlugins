package com.hsp1020.elevate

import android.os.SystemClock
import com.lagradost.cloudstream3.CloudStreamApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Private, persistent metadata cache. No StremioC code or cache dependency. */
internal object ElevateMetadataDiskCache {
    private const val MAX_RAW_BYTES = 2 * 1024 * 1024
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 50L * 1024 * 1024
    private val lock = Any()
    private var cleanedOldTemps = false
    private val limits = mapOf("manifest" to 100, "meta" to 200,
        "tmdb_detail" to 700, "tmdb_season" to 300, "tmdb_logo" to 200,
        "anime_mapping" to 5000, "tmdb_imdb" to 5000, "imdb_tmdb" to 5000,
        "tmdb_find_missing" to 1000, "kitsuapi" to 1000, "plot_translation" to 1200, "anissia_title" to 300, "story_recap" to 100, "full_summary" to 100, "subtitle_sync" to 300, ManualSubtitleSync.KIND to 300,
        PlaybackSourceMemory.EPISODE_KIND to 1000, PlaybackSourceMemory.SERIES_KIND to 300,
        PlaybackSubtitleMemory.EPISODE_KIND to 1000, PlaybackSubtitleMemory.SERIES_KIND to 300)
    private val quotaScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var quotaRunning = false
    private val changedDuringQuota = HashSet<File>()
    private var quotaChecked = false
    // Lazily checked once per process; true may remain after the last Reset,
    // which is harmless and avoids a directory scan on every subtitle selection.
    @Volatile private var manualEntries: Boolean? = null

    suspend fun mayHaveManualSync(): Boolean = manualEntries ?: withContext(Dispatchers.IO) {
        manualEntries ?: synchronized(lock) {
            manualEntries ?: (directory()?.list { _, name ->
                name.startsWith(ManualSubtitleSync.KIND + "_") && name.endsWith(".gz")
            }?.isNotEmpty() == true).also { manualEntries = it }
        }
    }
    private var writesSinceQuota = 0
    private var lastQuotaCheckMs = 0L
    private const val QUOTA_CHECK_WRITES = 16
    private const val QUOTA_CHECK_INTERVAL_MS = 30_000L

    internal data class Entry(val body: String, val at: Long, val ttlMs: Long)

    private fun directory(): File? = CloudStreamApp.context?.filesDir
        ?.let { File(it, "elevate-metadata-v1") }

    private fun file(dir: File, kind: String, key: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest((kind + ":" + key).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(dir, kind + "_" + hash + ".gz")
    }

    suspend fun read(kind: String, key: String): Entry? = withContext(Dispatchers.IO) {
        val target = directory()?.takeIf { it.isDirectory }?.let { file(it, kind, key) }
            ?: return@withContext null
        if (!target.isFile || target.length() > MAX_FILE_BYTES) return@withContext null
        try {
            GZIPInputStream(target.inputStream()).bufferedReader(Charsets.UTF_8).use { reader ->
                val at = reader.readLine()?.toLongOrNull() ?: return@use null
                val ttl = reader.readLine()?.toLongOrNull() ?: return@use null
                val now = System.currentTimeMillis()
                if (ttl <= 0 || at > now || now - at >= ttl) return@use null
                val body = StringBuilder()
                val chunk = CharArray(8192)
                while (true) {
                    val size = reader.read(chunk)
                    if (size < 0) break
                    if (body.length + size > MAX_RAW_BYTES) return@use null
                    body.append(chunk, 0, size)
                }
                val value = body.toString()
                if (value.toByteArray(Charsets.UTF_8).size > MAX_RAW_BYTES)
                    return@use null
                target.setLastModified(now)
                Entry(value, at, ttl)
            }
        } catch (_: Exception) { null }
    }
    suspend fun write(kind: String, key: String, body: String, ttlMs: Long,
        at: Long = System.currentTimeMillis()) {
        if (ttlMs <= 0L || body.contains("data:image/", true) ||
            body.toByteArray(Charsets.UTF_8).size > MAX_RAW_BYTES) return
        withContext(Dispatchers.IO) {
            val dir = directory()?.apply { mkdirs() }?.takeIf { it.isDirectory }
                ?: return@withContext
            val temp = runCatching { File.createTempFile("elevate_", ".tmp", dir) }
                .getOrNull() ?: return@withContext
            try {
                GZIPOutputStream(temp.outputStream()).bufferedWriter(Charsets.UTF_8).use {
                    it.write(at.toString())
                    it.newLine()
                    it.write(ttlMs.toString())
                    it.newLine()
                    it.write(body)
                }
                if (temp.length() > MAX_FILE_BYTES) return@withContext
                synchronized(lock) {
                    val destination = file(dir, kind, key)
                    val renamed = temp.renameTo(destination)
                    if (renamed) {
                        if (kind == ManualSubtitleSync.KIND) manualEntries = true
                        // On-demand summaries have their own bounded categories.
                        if (kind == "story_recap" || kind == "full_summary") trimSummaries(dir, kind, destination)
                        if (quotaRunning) changedDuringQuota.add(destination)
                        writesSinceQuota++
                        val now = SystemClock.elapsedRealtime()
                        if (!quotaRunning && (!quotaChecked || writesSinceQuota >= QUOTA_CHECK_WRITES ||
                                now - lastQuotaCheckMs >= QUOTA_CHECK_INTERVAL_MS)) {
                            quotaRunning = true
                            writesSinceQuota = 0
                            changedDuringQuota.clear()
                            quotaScope.launch { pruneQuota(dir) }
                        }
                    }
                }
            } catch (error: Exception) {
            } finally {
                temp.delete()
            }
        }
    }

    suspend fun delete(kind: String, key: String) = withContext(Dispatchers.IO) {
        val dir = directory()?.takeIf { it.isDirectory } ?: return@withContext
        synchronized(lock) {
            val destination = file(dir, kind, key)
            if (quotaRunning) changedDuringQuota.add(destination)
            destination.delete()
        }
        Unit
    }

    private fun trimSummaries(dir: File, kind: String, keep: File) {
        val names = dir.list { _, name -> name.startsWith(kind + "_") && name.endsWith(".gz") }
            ?: return
        val excess = names.size - limits.getValue(kind)
        if (excess <= 0) return
        names.asSequence().filter { it != keep.name }
            .map { File(dir, it) }.map { it to it.lastModified() }
            .sortedBy { it.second }.take(excess).forEach { it.first.delete() }
    }

    private fun pruneQuota(dir: File) {

        try {
            val cleanTemps = synchronized(lock) {
                if (cleanedOldTemps) false else { cleanedOldTemps = true; true }
            }
            if (cleanTemps) {
                val cutoff = System.currentTimeMillis() - 10L * 60 * 1000
                dir.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") &&
                    it.lastModified() < cutoff }?.forEach { it.delete() }
            }
            data class Snapshot(val file: File, val bytes: Long, val touched: Long)
            val files = dir.listFiles() ?: throw java.io.IOException("Cache directory listing failed")
            val entries = files.filter { it.isFile && it.name.endsWith(".gz") }
                .map { Snapshot(it, it.length(), it.lastModified()) }

            var total = entries.sumOf { it.bytes }
            val removed = HashSet<File>()
            fun evict(entry: Snapshot) {
                val deleted = synchronized(lock) {
                    entry.file !in changedDuringQuota && entry.file.lastModified() == entry.touched &&
                        entry.file.length() == entry.bytes && entry.file.delete()
                }
                if (deleted) { removed.add(entry.file); total -= entry.bytes }
            }
            for ((kind, group) in entries.groupBy { it.file.name.substringBeforeLast('_') }) {
                val limit = limits[kind] ?: continue
                if (group.size > limit) group.sortedByDescending { it.touched }.drop(limit).forEach(::evict)
            }
            if (total > MAX_TOTAL_BYTES) {
                for (entry in entries.sortedBy { it.touched }) {
                    if (total <= MAX_TOTAL_BYTES) break
                    if (entry.file !in removed) evict(entry)
                }
            }

        } catch (_: Exception) {
            // Cache maintenance is best effort; a subsequent write retries.
        }
        synchronized(lock) {

            // An attempted pass is throttled even if a concurrent write changed its snapshot.
            // Keep writes accumulated during the pass for the next normal quota trigger.
            quotaChecked = true
            lastQuotaCheckMs = SystemClock.elapsedRealtime()
            changedDuringQuota.clear()
            quotaRunning = false
        }
    }

}
