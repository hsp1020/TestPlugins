package com.SyncCS

import org.json.JSONObject

/**
 * Only native per-profile playback values participate in timestamp ordering.
 * A position has no timestamp in CloudStream. Its optional proof is tied to
 * the exact encrypted value in the authenticated v3 snapshot, not commit time.
 * Old clients ignore the x/ key and invalid/missing evidence is remote-wins.
 */
internal object SyncWatchChange {
    const val REMOTE_PREFIX = "x/watch-change/"
    const val MARKER_PREFIX = "watch-change-marker/"
    private val playbackKinds = setOf("video_pos_dur", "result_resume_watching_2")

    private fun kind(key: String): String? {
        if (!key.startsWith("u/")) return null
        val parts = key.split('/')
        return parts.getOrNull(2)?.takeIf {
            parts.size == 4 && ProfileIdentity.valid(parts[1]) &&
                it in playbackKinds && parts[3].toIntOrNull() != null
        }
    }

    fun isPosition(key: String): Boolean = kind(key) == "video_pos_dur"

    private fun nativeValue(raw: String?): JSONObject? = runCatching {
        val value = JSONObject(raw ?: return@runCatching null)
        if (value.getString("type") != "string") return@runCatching null
        JSONObject(value.getString("value"))
    }.getOrNull()

    fun validPosition(raw: String?): Boolean {
        val row = nativeValue(raw) ?: return false
        val position = row.opt("position") as? Number ?: return false
        val duration = row.opt("duration") as? Number ?: return false
        return position.toLong() >= 0 && duration.toLong() >= 30_000
    }

    // Reject seconds, zero/sentinel timestamps and clocks ahead of this device.
    // Wall-clock ordering cannot establish an order for equal or invalid times.
    private fun validTime(time: Long, now: Long): Boolean =
        time in 1_000_000_000_000L..now

    private data class ResumeEvidence(val episodeId: Int, val season: Int?,
                                      val episode: Int?, val updateTime: Long)

    private fun resumeEvidence(key: String, raw: String?, now: Long): ResumeEvidence? {
        val row = nativeValue(raw) ?: return null
        val id = row.opt("parentId") as? Number ?: return null
        if (id.toLong() != key.substringAfterLast('/').toLongOrNull()) return null
        val episodeId = (row.opt("episodeId") as? Number)?.toInt() ?: return null
        val season = (row.opt("season") as? Number)?.toInt()
        val episode = (row.opt("episode") as? Number)?.toInt()
        val time = (row.opt("updateTime") as? Number)?.toLong() ?: return null
        if (!validTime(time, now)) return null
        return ResumeEvidence(episodeId, season, episode, time)
    }

    fun isNativePosition(path: String): Boolean {
        val parts = path.split('/')
        return parts.size == 4 && parts[0] == "d" &&
            (parts[1].toIntOrNull() ?: -1) >= 0 &&
            parts[2] == "video_pos_dur" && parts[3].toIntOrNull() != null
    }

    fun wrapNative(nativeString: String): String =
        JSONObject().put("type", "string").put("value", nativeString).toString()

    fun marker(time: Long, nativeString: String): String? {
        val raw = wrapNative(nativeString)
        if (!validPosition(raw)) return null
        return "$time:${SyncBackend.digest(raw)}"
    }

    fun localPositionTime(key: String, raw: String?, time: Long?, proof: String?, now: Long): Long? {
        if (!isPosition(key) || raw == null || !validPosition(raw) ||
            time == null || !validTime(time, now)) return null
        return time.takeIf { proof == "$time:${SyncBackend.digest(raw)}" }
    }

    /**
     * Put each companion in the SAME existing v3 bucket, so updating playback
     * does not add a shard request or a separate Git commit. No bucket format
     * or assignment rules change; the salt is simply part of the key.
     */
    fun companionKey(key: String): String? {
        if (!isPosition(key)) return null
        val bucket = SyncBackend.digest(key).first()
        for (salt in 0 until 256) {
            val candidate = "$REMOTE_PREFIX$key/$salt"
            if (SyncBackend.digest(candidate).first() == bucket) return candidate
        }
        return null // optional evidence, never block the normal position update
    }

    fun proof(time: Long, encrypted: String): String = JSONObject()
        .put("format", 1).put("at", time)
        .put("cipherHash", SyncBackend.digest(encrypted)).toString()

    /** Only compare evidence carried in the same authenticated snapshot/delta. */
    fun remotePositionTimes(
        values: Map<String, String?>, rows: Map<String, RemoteEntry>, now: Long, candidateKeys: Set<String>? = null
    ): Map<String, Long> {
        val result = linkedMapOf<String, Long>()
        val ambiguous = mutableSetOf<String>()
        for ((sidecar, raw) in values) {
            if (!sidecar.startsWith(REMOTE_PREFIX) || raw == null) continue
            val key = sidecar.removePrefix(REMOTE_PREFIX).substringBeforeLast('/')
            if (candidateKeys != null && key !in candidateKeys) continue
            if (!isPosition(key) || !validPosition(values[key])) continue
            val salt = sidecar.substringAfterLast('/').toIntOrNull() ?: continue
            // Check assignment without repeating the salt search for old history.
            if (salt !in 0 until 256 ||
                SyncBackend.digest(sidecar).first() != SyncBackend.digest(key).first()) continue
            val encrypted = rows[key]?.takeUnless { it.deleted }?.cipher ?: continue
            val time = runCatching {
                val parsed = JSONObject(raw)
                val at = (parsed.opt("at") as? Number)?.toLong() ?: return@runCatching null
                if (parsed.optInt("format") == 1 && validTime(at, now) &&
                    parsed.optString("cipherHash") == SyncBackend.digest(encrypted)) at else null
            }.getOrNull() ?: continue
            if (result.put(key, time) != null) ambiguous.add(key)
        }
        ambiguous.forEach(result::remove)
        return result
    }

    fun preferLocal(
        key: String, local: String?, remote: String?,
        localPositionTimes: Map<String, Long>, remotePositionTimes: Map<String, Long>,
        now: Long
    ): Boolean {
        // Preserve the existing explicit deletion/tombstone conflict policy.
        if (local == null || remote == null) return false
        val localTime: Long?
        val remoteTime: Long?
        when (kind(key)) {
            "video_pos_dur" -> {
                if (!validPosition(local) || !validPosition(remote)) return false
                localTime = localPositionTimes[key]?.takeIf { validTime(it, now) }
                remoteTime = remotePositionTimes[key]?.takeIf { validTime(it, now) }
            }
            "result_resume_watching_2" -> {
                val l = resumeEvidence(key, local, now) ?: return false
                val r = resumeEvidence(key, remote, now) ?: return false
                if (l.episodeId != r.episodeId || l.season != r.season || l.episode != r.episode) return false
                localTime = l.updateTime
                remoteTime = r.updateTime
            }
            else -> return false
        }
        return localTime != null && remoteTime != null && localTime > remoteTime
    }
}
