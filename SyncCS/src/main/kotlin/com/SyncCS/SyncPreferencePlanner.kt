package com.SyncCS

import org.json.JSONObject

/** Opaque native playback-memory record contract, independent of its producer. */
internal object SyncPlaybackMemory {
    private val native = Regex("d/(0|[1-9][0-9]*)/elevate_playback_memory/playback_(source|subtitle)_(episode|series)/[0-9a-f]{64}")
    fun isNativePath(path: String): Boolean = native.matches(path)
    fun isScopedPath(path: String): Boolean {
        if (isNativePath(path)) return true
        if (!path.startsWith("u/")) return false
        val rest = path.removePrefix("u/")
        return ProfileIdentity.valid(rest.substringBefore('/')) &&
            isNativePath("d/0/" + rest.substringAfter('/', ""))
    }
    fun wrapNative(value: String?): String? = value?.let {
        JSONObject().put("type", "string").put("value", it).toString()
    }

    fun time(raw: String?, now: Long): Long? = runCatching {
        val wrapped = JSONObject(raw ?: return null)
        if (wrapped.optString("type") != "string") return null
        val encoded = wrapped.getString("value")
        if (encoded.length > 8192) return null
        val record = JSONObject(encoded)
        if (record.optJSONObject("body") == null) return null
        (record.opt("at") as? Number)?.toLong()?.takeIf { it in 1_000_000_000_000L..(now + 5 * 60 * 1000L) }
    }.getOrNull()

    fun fresh(at: Long?, now: Long): Boolean =
        at != null && now - at < 90L * 24 * 60 * 60 * 1000
}

/**
 * Pure per-preference reconciliation stage, separate from GitHub I/O,
 * CloudStream restoration, and commit/rollback. Never infer a deletion
 * from an uninitialized profile or an unmarked missing preference.
 */
internal object SyncPreferencePlanner {
    data class Plan(
        val apply: MutableMap<String, String?>,
        val upload: MutableMap<String, String?>,
        val next: MutableMap<String, String>,
        val conflicts: MutableMap<String, String>
    )

    private fun fingerprint(value: String?): String =
        if (value == null) "<deleted>" else SyncBackend.digest(value)

    fun reconcile(
        remoteValues: Map<String, String?>,
        local: Map<String, String>,
        base: Map<String, String>,
        profiles: ProfileSync.State,
        activeProfiles: Set<Int>,
        replacedProfileUuids: Set<String>,
        modifiedKeys: Set<String>,
        priorLists: JSONObject,
        firstRemoteRestore: Boolean,
        fullSnapshot: Boolean,
        completeLocalSnapshot: Boolean = true,
        localWatchTimes: Map<String, Long> = emptyMap(),
        remoteWatchTimes: Map<String, Long> = emptyMap(),
        watchNow: Long = System.currentTimeMillis()
    ): Plan {
        val apply = mutableMapOf<String, String?>()
        val upload = mutableMapOf<String, String?>()
        val next = base.toMutableMap()
        next.remove("x/plugins")
        next.remove("x/profiles")
        val conflicts = mutableMapOf<String, String>()
        val candidates = if (fullSnapshot || firstRemoteRestore ||
            completeLocalSnapshot || base.isEmpty()) {
            remoteValues.keys + local.keys + base.keys
        } else {
            remoteValues.keys + modifiedKeys + local.keys.filterNot(base::containsKey)
        }
        val all = candidates.filter {
            it != "x/plugins" && it != "x/profiles"
        }.toSortedSet()

            for (key in all) {
                val nativeKey = ProfileIdentity.nativePath(key, profiles) ?: continue
                // Old backups may contain now-excluded generated import bookkeeping.
                // Do not keep replaying those two-way-changing keys.
                if (!SyncData.isTracked(nativeKey)) {

                    continue
                }
                val current = local[key]
                // Deletions explicitly observed after the initial baseline are normal
                // changes; restore only keys missing without a change event.
                val remotePresent = remoteValues.containsKey(key)
                val remote = remoteValues[key]
                val old = base[key]
                val currentHash = fingerprint(current)
                val remoteHash = fingerprint(remote)

                // A missing profile is inactive, not a request to delete its
                // stored history. Keep both server data and the last baseline
                // intact until that profile index is active again.
                val profileId = if (key.startsWith("d/")) {
                    key.removePrefix("d/").substringBefore('/').toIntOrNull()
                } else null
                if (profileId != null && profileId !in activeProfiles) continue
                // Never attach archived UUID watch state to a new profile that
                // happens to reuse the same CloudStream numeric keyIndex.
                if (key.startsWith("u/") &&
                    ProfileIdentity.nativePath(key, profiles) == null) {
                    continue
                }
                val namespace = key.removePrefix("u/").substringBefore('/')
                if (key.startsWith("u/") && namespace in replacedProfileUuids) {
                    if (remote != current) apply[key] = remote
                    if (remotePresent) next[key] = remoteHash
                    else next.remove(key)
                    continue
                }

                // Playback memory is last actual selection, not the time the
                // encrypted Git commit reached the server. Compare both records
                // even on the first baseline; never cross a replaced UUID.
                if (SyncPlaybackMemory.isNativePath(nativeKey) && current != null) {
                    val localAt = SyncPlaybackMemory.time(current, watchNow)
                    val remoteAt = SyncPlaybackMemory.time(remote, watchNow)
                    if (remotePresent && remote != null && currentHash != remoteHash &&
                        (localAt != null || remoteAt != null)) {
                        if (localAt != null && (remoteAt == null || localAt > remoteAt)) {
                            upload[key] = current
                            next[key] = currentHash
                        } else {
                            apply[key] = remote
                            next[key] = remoteHash
                        }
                        continue
                    }
                    // A pruning tombstone from another device must not erase
                    // a newly confirmed, still-fresh local selection.
                    if ((remotePresent || fullSnapshot) && remote == null && currentHash != old &&
                        SyncPlaybackMemory.fresh(localAt, watchNow)) {
                        upload[key] = current
                        next[key] = currentHash
                        continue
                    }
                    // Keep local-only records of the SAME established profile
                    // on first restore. Replaced profiles were handled above.
                    if (old == null && !remotePresent && firstRemoteRestore &&
                        SyncPlaybackMemory.fresh(localAt, watchNow)) {
                        upload[key] = current
                        next[key] = currentHash
                        continue
                    }
                }

                if (old == null) {
                    if (remotePresent) {
                        if (remote != current) apply[key] = remote
                        next[key] = remoteHash
                    } else if (current != null) {
                        if (firstRemoteRestore) {
                            apply[key] = null
                        } else {
                            upload[key] = current
                            next[key] = currentHash
                        }
                    }
                    continue
                }
                // A missing key is NOT evidence of user deletion. Plugin startup,
                // a failed preferences enumeration, or a filtered snapshot can omit it.
                val explicitlyChanged = modifiedKeys.contains(key)
                // Remote tombstones must be processed even when the selected
                // local key is absent. Missing LOCAL keys without an explicit
                // marker must never create a new upload tombstone.
                if (current == null && !explicitlyChanged &&
                    remotePresent && remote != null) {
                    // A temporarily missing local preference must be repaired
                    // from the complete remote snapshot, never uploaded as delete.
                    apply[key] = remote
                    next[key] = remoteHash
                    continue
                }
                val changedLocal = SyncSafety.localHasRealChange(
                    old, currentHash, current != null, explicitlyChanged
                )
                val changedRemote = if (fullSnapshot) remoteHash != old
                    else remotePresent && remoteHash != old
                when {
                    changedLocal && changedRemote && currentHash == remoteHash -> {
                        next[key] = remoteHash
                    }
                    changedLocal && changedRemote -> {
                        // Collection keys are merged by independent membership
                        // additions/removals, using the last applied raw ancestry.
                        val collectionMerge = SharedListSync.merge(
                            key, priorLists.optString(key).takeIf {
                                priorLists.has(key)
                            }, current, remote
                        )
                        if (collectionMerge != null && collectionMerge != remote) {
                            upload[key] = collectionMerge
                            apply[key] = collectionMerge
                            next[key] = fingerprint(collectionMerge)
                        } else if (collectionMerge == null && SyncWatchChange.preferLocal(
                                key, current, remote, localWatchTimes, remoteWatchTimes, watchNow)) {
                            // A verified newer playback change may be a rewind.
                            // Do not lose the remote candidate or change tombstone policy.
                            if (remote != null) conflicts[key] = remote
                            upload[key] = current
                            next[key] = currentHash
                        } else {
                            // Single-valued keys: the committed server version
                            // wins; retain the losing local value for recovery.
                            if (collectionMerge == null && current != null) conflicts[key] = current
                            apply[key] = remote
                            next[key] = remoteHash
                        }
                    }
                    changedRemote -> {
                        apply[key] = remote
                        next[key] = remoteHash
                    }
                    changedLocal -> {
                        upload[key] = current
                        next[key] = currentHash
                    }
                }
            }

        return Plan(apply, upload, next, conflicts)
    }
}
