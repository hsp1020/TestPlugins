package com.hsp1020.elevate

import android.os.SystemClock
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
        "tmdb_find_missing" to 1000, "kitsuapi" to 1000, "plot_translation" to 1200)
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

    suspend fun read(kind: String, key: String): Entry? = MetaTrace.timed("ELEVATE_DISK_READ_$kind", key.hashCode().toString()) { withContext(Dispatchers.IO) {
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
    } }

    suspend fun write(kind: String, key: String, body: String, ttlMs: Long,
        at: Long = System.currentTimeMillis()) {
        if (ttlMs <= 0L || body.contains("data:image/", true) ||
            body.toByteArray(Charsets.UTF_8).size > MAX_RAW_BYTES) return
        val ioQueued = MetaTrace.now()
        MetaTrace.timed("ELEVATE_DISK_WRITE_$kind", key.hashCode().toString()) { withContext(Dispatchers.IO) {
            val ioStarted = MetaTrace.now()
            val operation = MetaTrace.next()
            var compressMs = -1L
            var acquiredAt = -1L
            var lockQueued = -1L
            var lockHoldMs = -1L
            var renameMs = -1L
            var quotaMs = -1L
            var quotaFiles = -1
            var cleanupMs = -1L
            var result = "SKIPPED"
            val dir = directory()?.apply { mkdirs() }?.takeIf { it.isDirectory }
                ?: return@withContext
            val temp = runCatching { File.createTempFile("elevate_", ".tmp", dir) }
                .getOrNull() ?: return@withContext
            try {
                val compressStarted = MetaTrace.now()
                GZIPOutputStream(temp.outputStream()).bufferedWriter(Charsets.UTF_8).use {
                    it.write(at.toString())
                    it.newLine()
                    it.write(ttlMs.toString())
                    it.newLine()
                    it.write(body)
                }
                compressMs = MetaTrace.now() - compressStarted
                if (temp.length() > MAX_FILE_BYTES) return@withContext
                lockQueued = MetaTrace.now()
                synchronized(lock) {
                    acquiredAt = MetaTrace.now()
                    val cleanupStarted = acquiredAt
                    if (!cleanedOldTemps) {
                        cleanedOldTemps = true
                        val cutoff = System.currentTimeMillis() - 10L * 60 * 1000
                        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") &&
                            it != temp && it.lastModified() < cutoff }?.forEach { it.delete() }
                    }
                    cleanupMs = MetaTrace.now() - cleanupStarted
                    val renameStarted = MetaTrace.now()
                    val renamed = temp.renameTo(file(dir, kind, key))
                    renameMs = MetaTrace.now() - renameStarted
                    result = if (renamed) "STORED" else "RENAME_FAILED"
                    if (renamed) {
                        writesSinceQuota++
                        val now = SystemClock.elapsedRealtime()
                        if (!quotaChecked || writesSinceQuota >= QUOTA_CHECK_WRITES ||
                            now - lastQuotaCheckMs >= QUOTA_CHECK_INTERVAL_MS) {
                            val quotaStarted = MetaTrace.now()
                            val files = dir.listFiles()?.filter {
                                it.isFile && it.name.endsWith(".gz")
                            }.orEmpty()
                            quotaFiles = files.size
                            // File names end in an underscore followed by the SHA-256 hash.
                            val groups = files.groupBy { it.name.substringBeforeLast('_') }
                            val quotaBytes = files.sumOf { it.length() }
                            for ((group, limit) in limits) {
                                val entries = groups[group] ?: continue
                                if (entries.size <= limit) continue
                                entries.sortedByDescending { it.lastModified() }
                                    .drop(limit).forEach { it.delete() }
                            }
                            if (quotaBytes > MAX_TOTAL_BYTES) {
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
                            }
                            quotaChecked = true
                            writesSinceQuota = 0
                            lastQuotaCheckMs = now
                            quotaMs = MetaTrace.now() - quotaStarted
                        }
                    }
                    lockHoldMs = MetaTrace.now() - acquiredAt
                }
            } catch (error: Exception) {
                result = error.javaClass.simpleName
            } finally {
                temp.delete()
                MetaTrace.log("DISK_WRITE_DETAIL", "id=$operation kind=$kind key=${key.hashCode()} result=$result ioWaitMs=${ioStarted - ioQueued} compressMs=$compressMs lockWaitMs=${if (acquiredAt < 0) -1 else acquiredAt - lockQueued} lockHoldMs=$lockHoldMs renameMs=$renameMs cleanupMs=$cleanupMs quotaMs=$quotaMs quotaFiles=$quotaFiles totalMs=${MetaTrace.now() - ioQueued}")
            }
        } }
    }
}
