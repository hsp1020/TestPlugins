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
        "tmdb_find_missing" to 1000, "kitsuapi" to 1000, "plot_translation" to 1200)
    private val quotaScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var quotaRunning = false
    private val changedDuringQuota = HashSet<File>()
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

    /** Optional provider-published reference to an existing raw TMDB season response.
     * No plugin class dependency, no copied response in syncData, no API key in the reference. */
    suspend fun readSourceSeason(sync: Map<String, String>?, id: String, season: Int,
        locale: String): Entry? = withContext(Dispatchers.IO) {
        val manifest = sync?.get("metadata_tmdb_season_cache")?.let {
            runCatching { org.json.JSONObject(it) }.getOrNull()
        } ?: return@withContext null
        if (manifest.optString("id") != id || !manifest.optString("locale").equals(locale, true))
            return@withContext null
        val name = manifest.optJSONObject("files")?.optString(season.toString())
            ?.takeIf { it.matches(Regex("season_[0-9a-f]{64}\\.gz")) } ?: return@withContext null
        val dir = CloudStreamApp.context?.filesDir?.let { File(it, "stremioc-metadata-v1") }
            ?: return@withContext null
        val target = File(dir, name)
        if (!target.isFile || target.length() > MAX_FILE_BYTES) return@withContext null
        try {
            GZIPInputStream(target.inputStream()).bufferedReader(Charsets.UTF_8).use { reader ->
                val stamp = reader.readLine()?.toLongOrNull() ?: return@use null
                val ttl = 12L * 60 * 60 * 1000
                if (System.currentTimeMillis() - stamp !in 0 until ttl) return@use null
                val body = StringBuilder()
                val chunk = CharArray(8192)
                while (true) {
                    val size = reader.read(chunk)
                    if (size < 0) break
                    if (body.length + size > MAX_RAW_BYTES) return@use null
                    body.append(chunk, 0, size)
                }
                val value = body.toString()
                if (value.toByteArray(Charsets.UTF_8).size > MAX_RAW_BYTES) null
                else Entry(value, stamp, ttl)
            }
        } catch (_: Exception) { null }
    }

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
                    val renameStarted = MetaTrace.now()
                    val destination = file(dir, kind, key)
                    val renamed = temp.renameTo(destination)
                    renameMs = MetaTrace.now() - renameStarted
                    result = if (renamed) "STORED" else "RENAME_FAILED"
                    if (renamed) {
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

    private fun pruneQuota(dir: File) {
        while (true) {
            val started = MetaTrace.now()
            var count = 0
            var success = false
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
                val entries = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".gz") }
                    .orEmpty().map { Snapshot(it, it.length(), it.lastModified()) }
                count = entries.size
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
                success = true
            } catch (_: Exception) {
                // Cache maintenance is best effort; a subsequent write retries.
            }
            MetaTrace.log("DISK_QUOTA", "files=$count ms=${MetaTrace.now() - started} success=$success")
            val repeat = synchronized(lock) {
                quotaChecked = success
                lastQuotaCheckMs = SystemClock.elapsedRealtime()
                changedDuringQuota.clear()
                if (success && writesSinceQuota >= QUOTA_CHECK_WRITES) {
                    writesSinceQuota = 0
                    true
                } else {
                    quotaRunning = false
                    false
                }
            }
            if (!repeat) return
        }
    }

}
