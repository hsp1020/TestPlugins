package com.hsp1020.elevate

import android.os.SystemClock
import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp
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
        "tmdb_find_missing" to 1000, "kitsu" to 1000, "plot_translation" to 1200)
    private var quotaChecked = false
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
        val started = SystemClock.elapsedRealtime()
        withContext(Dispatchers.IO) {
            val ioStarted = SystemClock.elapsedRealtime()
            val dir = directory()?.apply { mkdirs() }?.takeIf { it.isDirectory }
                ?: return@withContext
            val temp = runCatching { File.createTempFile("elevate_", ".tmp", dir) }
                .getOrNull() ?: return@withContext
            val prepared = SystemClock.elapsedRealtime()
            var compressed = -1L
            var compressedBytes = -1L
            var waiting = -1L
            var acquired = -1L
            var heldMs = -1L
            var oldTempsMs = -1L
            var renameMs = -1L
            var quotaMs = -1L
            var scanMs = -1L
            var sizeMs = -1L
            var groupEvictionMs = -1L
            var totalEvictionMs = -1L
            var quotaReason = "none"
            var quotaFiles = -1
            var kindCount = -1
            var quotaBytes = -1L
            var status = "error"
            try {
                GZIPOutputStream(temp.outputStream()).bufferedWriter(Charsets.UTF_8).use {
                    it.write(at.toString())
                    it.newLine()
                    it.write(ttlMs.toString())
                    it.newLine()
                    it.write(body)
                }
                compressed = SystemClock.elapsedRealtime()
                compressedBytes = temp.length()
                if (compressedBytes > MAX_FILE_BYTES) {
                    status = "oversize"
                    return@withContext
                }
                waiting = SystemClock.elapsedRealtime()
                synchronized(lock) {
                    acquired = SystemClock.elapsedRealtime()
                    try {
                        if (!cleanedOldTemps) {
                            val phase = SystemClock.elapsedRealtime()
                            cleanedOldTemps = true
                            val cutoff = System.currentTimeMillis() - 10L * 60 * 1000
                            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") &&
                                it != temp && it.lastModified() < cutoff }?.forEach { it.delete() }
                            oldTempsMs = SystemClock.elapsedRealtime() - phase
                        }
                        val renameStarted = SystemClock.elapsedRealtime()
                        val renamed = temp.renameTo(file(dir, kind, key))
                        renameMs = SystemClock.elapsedRealtime() - renameStarted
                        if (renamed) {
                            writesSinceQuota++
                            val now = SystemClock.elapsedRealtime()
                            if (!quotaChecked || writesSinceQuota >= QUOTA_CHECK_WRITES ||
                                now - lastQuotaCheckMs >= QUOTA_CHECK_INTERVAL_MS) {
                                val quotaStarted = SystemClock.elapsedRealtime()
                                quotaReason = when {
                                    !quotaChecked -> "first"
                                    writesSinceQuota >= QUOTA_CHECK_WRITES -> "writes"
                                    else -> "interval"
                                }
                                val files = dir.listFiles()?.filter {
                                    it.isFile && it.name.endsWith(".gz")
                                }.orEmpty()
                                quotaFiles = files.size
                                scanMs = SystemClock.elapsedRealtime() - quotaStarted
                                val sizeStarted = SystemClock.elapsedRealtime()
                                // File names end in an underscore followed by the SHA-256 hash.
                                val groups = files.groupBy { it.name.substringBeforeLast('_') }
                                kindCount = groups[kind]?.size ?: 0
                                quotaBytes = files.sumOf { it.length() }
                                sizeMs = SystemClock.elapsedRealtime() - sizeStarted
                                val groupStarted = SystemClock.elapsedRealtime()
                                for ((group, limit) in limits) {
                                    val entries = groups[group] ?: continue
                                    if (entries.size <= limit) continue
                                    groupEvictionMs = 0L
                                    entries.sortedByDescending { it.lastModified() }
                                        .drop(limit).forEach { it.delete() }
                                }
                                if (groupEvictionMs >= 0L)
                                    groupEvictionMs = SystemClock.elapsedRealtime() - groupStarted
                                if (quotaBytes > MAX_TOTAL_BYTES) {
                                    val totalStarted = SystemClock.elapsedRealtime()
                                    // Recalculate from surviving files, including failed deletions.
                                    val remain = files.filter { it.exists() }
                                    var total = remain.sumOf { it.length() }
                                    if (total > MAX_TOTAL_BYTES) {
                                        for (entry in remain.sortedBy { it.lastModified() }) {
                                            if (total <= MAX_TOTAL_BYTES) break
                                            val bytes = entry.length()
                                            if (entry.delete()) total -= bytes
                                        }
                                    }
                                    totalEvictionMs = SystemClock.elapsedRealtime() - totalStarted
                                }
                                quotaChecked = true
                                writesSinceQuota = 0
                                lastQuotaCheckMs = now
                                quotaMs = SystemClock.elapsedRealtime() - quotaStarted
                            }
                        }
                        status = if (renamed) "ok" else "rename_failed"
                    } finally {
                        heldMs = SystemClock.elapsedRealtime() - acquired
                    }
                }
            } catch (_: Exception) {
                // Cache failures never break metadata display.
            } finally {
                val cleanupStarted = SystemClock.elapsedRealtime()
                temp.delete()
                val finished = SystemClock.elapsedRealtime()
                // Temporary diagnostics: emit only after releasing the shared monitor.
                Log.i("ElevateCacheAudit", "stage=WRITE kind=$kind keyHash=${key.hashCode()} " +
                    "status=$status chars=${body.length} gzipBytes=$compressedBytes " +
                    "startMs=$started ioStartMs=$ioStarted lockAtMs=$acquired " +
                    "dispatchMs=${ioStarted - started} prepareMs=${prepared - ioStarted} " +
                    "gzipMs=${if (compressed >= 0) compressed - prepared else -1} " +
                    "waitMs=${if (acquired >= 0) acquired - waiting else -1} holdMs=$heldMs " +
                    "oldTempsMs=$oldTempsMs renameMs=$renameMs quotaReason=$quotaReason " +
                    "quotaMs=$quotaMs scanMs=$scanMs sizeMs=$sizeMs files=$quotaFiles " +
                    "kindCount=$kindCount bytes=$quotaBytes groupEvictMs=$groupEvictionMs " +
                    "totalEvictMs=$totalEvictionMs cleanupMs=${finished - cleanupStarted} " +
                    "totalMs=${finished - started}")
            }
        }
    }
}

