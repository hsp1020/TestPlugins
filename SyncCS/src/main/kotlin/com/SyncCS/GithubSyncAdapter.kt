package com.SyncCS

import android.content.Context
import android.util.Base64
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.utils.DataStore
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** The coordinator owns reconciliation; the backend owns only persisted data. */
internal interface SyncStorage {
    fun userId(): String
    fun cipher(): SyncCipher
    fun pull(previousCursor: Long?): SyncBackend.PullResult
    fun upload(changes: Map<String, String?>, cipher: SyncCipher, revisions: Map<String, Long>)
    fun flush(cipher: SyncCipher)
    fun getEntry(key: String): RemoteEntry?
    fun uploadFile(hash: String, bytes: ByteArray)
    fun downloadFile(hash: String): ByteArray
}

/**
 * GitHub adapter; does not migrate contaminated Supabase data.
 * A new repository is initialized with a single complete commit, not
 * with separately published profile, plugin, and preference manifests.
 */
internal class GithubSyncAdapter(private val context: Context) : SyncStorage {
    private val config = SyncConfiguration(context)
    private val preferences = config.preferences
    private val token: String by lazy { GithubOAuthSession.accessToken(config) }
    private val login = preferences.getString("github_login", null)
        ?: error("Missing GitHub login")
    private val accountId = preferences.getString("github_account_id", null)
        ?: error("Missing GitHub account identifier")
    private val syncDeviceId = config.deviceId
    private val syncDeviceName = config.deviceName
    private val github by lazy {
        GithubBackupStore(token, login,
            deviceName = syncDeviceName, deviceId = syncDeviceId,
            recoverUnauthorized = { rejected ->
                GithubOAuthSession.recoverAfter401(config, rejected)
            })
    }
    private var registrationNeeded = false
    private var latest: GithubBackupStore.Snapshot? = null
    private var verifiedState: Pair<String, Int>? = null
    var createdFreshBackup: Boolean = false
        private set
    var lastFlushPublished: Boolean = false
        private set
    var lastFlushMode: String = "not_started"
        private set

    fun remoteHead(): String = github.remoteHead()

    private fun requireCurrentDeviceSession() {
        check(config.active() && config.deviceId == syncDeviceId &&
            preferences.getString("github_account_id", null) == accountId) {
            "Sync device or account changed during operation"
        }
        config.requireSyncDeviceActive()
    }

    fun verifyPinnedDeviceRevision() {
        requireCurrentDeviceSession()
        val (known, _) = verifiedRevision()
        if (github.remoteHead() != known)
            throw IOException("Sync conflict: remote revision changed.")
    }

    fun recordVerifiedRegistration() {
        config.recordVerifiedDeviceRegistration(verifiedRevision().first, accountId,
            syncDeviceId, syncDeviceName)
    }

    fun verifiedRevision(): Pair<String, Int> =
        verifiedState ?: latest?.let { it.revision to it.generation }
            ?: error("GitHub backup not loaded")
    private val archives = linkedMapOf<String, ByteArray>()
    private val stagedChanges = linkedMapOf<String, String?>()
    private val watchChangeTimes = linkedMapOf<String, Long>()

    fun stageWatchChangeTimes(times: Map<String, Long>) {
        watchChangeTimes.putAll(times)
    }
    private val verifiedDeletionPaths = linkedSetOf<String>()
    fun allowVerifiedDeletions(paths: Set<String>) {
        verifiedDeletionPaths.addAll(paths)
    }
    private var cachedCipher: SyncCipher? = null

    override fun userId() = accountId
    override fun cipher(): SyncCipher = cachedCipher ?: SyncCipher.saved(config).also {
        cachedCipher = it
    }

    private fun localState(): MutableMap<String, String> {
        val profiles = ProfileSync.snapshot(context)
        val keyed = ProfileIdentity.toRemote(SyncData.snapshot(context),
            ProfileSync.decode(profiles))
        keyed["x/profiles"] = profiles
        keyed["x/plugins"] = PluginSync.encode(
            PluginSync.decode(PluginInventory.snapshot(context)))
        return keyed
    }

    private fun uploadAvailableArchives(manifest: String) {
        val all = PluginSync.decode(manifest).items
        val online = PluginManager.getPluginsOnline().toList()
        val local = PluginManager.getPluginsLocal().toList()
        for ((_, entry) in all) {
            val hash = entry.optString("sha")
            check(hash.matches(Regex("[0-9a-f]{64}"))) {
                "Cannot start a verified backup: missing plugin hash."
            }
            val file = if (entry.optString("type") == "online") {
                online.firstOrNull {
                    it.internalName == entry.optString("name") &&
                        it.url == entry.optString("url")
                }?.filePath
            } else {
                local.firstOrNull {
                    it.internalName == entry.optString("name") &&
                        File(it.filePath).name == entry.optString("file")
                }?.filePath
            }?.let(::File)
            check(file != null && file.isFile) {
                "Cannot complete initial backup without plugin binary: " +
                    entry.optString("name")
            }
            val bytes = file.readBytes()
            check(SyncBackend.digestBytes(bytes) == hash) {
                "Plugin binary changed during snapshot: " + entry.optString("name")
            }
            archives[hash] = bytes
        }
    }

    private fun preserveUnlinkedDeviceState() {
        LocalOriginalBackup.capture(context, config)
    }

    private fun checkGeneration(snapshot: GithubBackupStore.Snapshot) {
        val enrolledState = SyncBaselineStore.state(context, accountId)
        val expected = enrolledState?.generation ?: 0
        val enrolled = enrolledState != null
        if (!SyncSafety.acceptGeneration(expected, snapshot.generation, enrolled)) {
            throw IOException("Backup recovery generation changed. This device must be re-linked " +
                "before uploading changes; no local data was published.")
        }
    }

    override fun pull(previousCursor: Long?): SyncBackend.PullResult {
        requireCurrentDeviceSession()
        val cipher = cipher()
        val current = SyncBaselineStore.isCurrent(context, config)
        val baseRevision = if (current) preferences.getString("github_base_revision", null) else null
        val generation = if (current) preferences.getInt("github_generation", 0) else 0
        if (baseRevision != null && generation > 0) {
            val delta = github.incrementalSince(baseRevision, cipher, generation,
                config.deviceRegistrationVerified())
            if (delta != null) {
                registrationNeeded = delta.registrationNeeded
                verifiedState = delta.revision to delta.generation
                latest = null
                val rows = delta.encryptedChanges.map { (key, sealed) ->
                    RemoteEntry(key, sealed, sealed == null, "", "github", 1L)
                }

                return SyncBackend.PullResult(rows, null, false)
            }
        }
        val approvedSource = preferences.getBoolean("github_initial_backup_confirmed", false) &&
            SyncBaselineStore.state(context, accountId) == null
        // A v2 repository can be replaced ONLY on an explicitly approved
        // fresh source device. No legacy decryption or data migration.
        var snapshot = try {
            github.current(cipher)
        } catch (legacy: GithubBackupStore.OldFormat) {
            if (!approvedSource) throw legacy
            null
        }
        if (snapshot == null) {
            val alreadyEnrolled = SyncBaselineStore.state(context, accountId) != null
            check(SyncSafety.canCreateFirstBackup(
                preferences.getBoolean("github_initial_backup_confirmed", false),
                alreadyEnrolled)) {
                "Automatic first backup blocked: enrolled device or missing source approval."
            }
            check(SyncRuntime.refreshLoadedState()) {
                "Waiting for CloudStream plugins before publishing initial backup."
            }
            preserveUnlinkedDeviceState()
            val initial = localState()
            uploadAvailableArchives(initial.getValue("x/plugins"))
            val initialRevision = github.initialize(cipher, initial, archives,
                replaceLegacy = approvedSource)
            createdFreshBackup = true
            archives.clear()
            snapshot = github.current(cipher)
                ?: error("GitHub commit did not produce a verifiable completed backup")
        } else {
            checkGeneration(snapshot)
            preserveUnlinkedDeviceState()
        }
        check(!config.deviceRegistrationVerified() || snapshot.devices.registered(syncDeviceId)) {
            "Verified device registry entry missing"
        }
        registrationNeeded = snapshot.devices.needsRegistration(syncDeviceId, syncDeviceName)
        latest = snapshot
        verifiedState = snapshot.revision to snapshot.generation


        // First enrollment requires a complete verified restore, including
        // all missing plugin archives. Already linked devices may synchronize
        // independent preferences while binary installation is deferred.
        val firstEnrollment = SyncBaselineStore.state(context, accountId) == null &&
            !createdFreshBackup
        val localPluginIds = PluginSync.decode(PluginInventory.snapshot(context)).items
        val previouslySyncedPlugins = if (firstEnrollment) emptyMap()
            else PluginSync.decode(preferences.getString("plugin_baseline", null)).items
        val removedLocally = previouslySyncedPlugins.keys - localPluginIds.keys
        val remotePluginIds = PluginSync.decode(snapshot.values["x/plugins"]).items
        var deferredArchives = 0
        for ((id, plugin) in remotePluginIds) {
            if (id in removedLocally) continue
            val sha = plugin.optString("sha")
            if (localPluginIds[id]?.optString("sha") == sha &&
                sha.matches(Regex("[0-9a-f]{64}"))) continue
            if (!firstEnrollment) {
                deferredArchives++
                continue
            }
            check(sha.matches(Regex("[0-9a-f]{64}"))) {
                "Remote plugin archive has no verifiable hash."
            }
            github.readArchive(snapshot, sha)
        }

        val rows = snapshot.values.keys.map { key ->
            RemoteEntry(key, snapshot.encrypted[key], false, "",
                "github", 1L)
        }
        // Always publish a coherent full snapshot, never a partial event page.
        return SyncBackend.PullResult(rows, null, true)
    }

    // All coordinator stages are assembled before publishing ONE Git commit.
    // A plugin/profile/settings failure must never publish a partial snapshot.
    override fun upload(
        changes: Map<String, String?>, cipher: SyncCipher, revisions: Map<String, Long>
    ) {
        check(verifiedState != null) { "Pull must complete before staging any writes." }
        stagedChanges.putAll(changes)
    }

    override fun flush(cipher: SyncCipher) {
        lastFlushPublished = false
        lastFlushMode = "no_changes"
        requireCurrentDeviceSession()
        if (stagedChanges.isEmpty() && archives.isEmpty() && !registrationNeeded) {
            // A remote revoke during a local-only restore must cause rollback
            // and retry, even when this pass would not publish a Git commit.
            verifyPinnedDeviceRevision()
            return
        }
        val current = latest
        if (current == null) {
            lastFlushMode = "incremental"
            val (known, generation) = verifiedRevision()
            val published = github.publishPartial(known, generation, cipher,
                stagedChanges, verifiedDeletionPaths, archives, watchChangeTimes = watchChangeTimes)
            check(github.remoteHead() == published) {
                "Published GitHub revision was not verified"
            }
            verifiedState = published to generation
            lastFlushPublished = published != known
            registrationNeeded = false
            stagedChanges.clear()
            watchChangeTimes.clear()
            archives.clear()
            verifiedDeletionPaths.clear()
            return
        }
        lastFlushMode = "full"
        checkGeneration(current)
        val target = current.values.toMutableMap()
        for ((key, value) in stagedChanges) {
            if (value == null) target.remove(key) else target[key] = value
        }
        val deletions = stagedChanges.filterValues { it == null }.keys
        val nested = linkedSetOf<String>()
        if (target["x/plugins"] != current.values["x/plugins"]) {
            val before = PluginSync.decode(current.values["x/plugins"])
            val after = PluginSync.decode(target["x/plugins"])
            nested.addAll((before.items.keys - after.items.keys).map { "x/plugins/$it" })
        }
        if (target["x/profiles"] != current.values["x/profiles"]) {
            val before = ProfileSync.decode(current.values["x/profiles"])
            val after = ProfileSync.decode(target["x/profiles"])
            nested.addAll((before.items.keys - after.items.keys).map { "x/profiles/$it" })
        }
        check((deletions + nested).all { it in verifiedDeletionPaths }) {
            "Unrecognized deletion outside an established local baseline."
        }
        val allowed = deletions + nested


        val published = github.update(current, cipher, target, allowed, archives, watchChangeTimes = watchChangeTimes)
        // The writer has already checked the changed shard digests and the
        // Git CAS. Re-validate the authenticated manifest, not 30k+ values.
        github.verifyPublishedRoot(published, current.generation, cipher)
        latest = null // Any subsequent full read must fetch this new revision.
        verifiedState = published to current.generation
        lastFlushPublished = published != current.revision
        registrationNeeded = false
        stagedChanges.clear()
        watchChangeTimes.clear()
        archives.clear()
        verifiedDeletionPaths.clear()
    }

    override fun getEntry(key: String): RemoteEntry? {
        val snapshot = github.current(cipher()) ?: return null
        check(!config.deviceRegistrationVerified() || snapshot.devices.registered(syncDeviceId)) {
            "Verified device registry entry missing"
        }
        registrationNeeded = snapshot.devices.needsRegistration(syncDeviceId, syncDeviceName)
        latest = snapshot
        verifiedState = snapshot.revision to snapshot.generation
        return snapshot.values[key]?.let {
            RemoteEntry(key, snapshot.encrypted[key], false, "", "github", 1L)
        }
    }

    override fun uploadFile(hash: String, bytes: ByteArray) {
        check(hash.matches(Regex("[0-9a-f]{64}")) &&
            SyncBackend.digestBytes(bytes) == hash)
        archives[hash] = bytes
    }

    override fun downloadFile(hash: String): ByteArray {
        val current = latest ?: github.current(cipher())
            ?: error("GitHub backup unavailable")
        return github.readArchive(current, hash)
    }
}
