package com.SyncCS

import android.app.Activity
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.PluginManager
import kotlinx.coroutines.Job
import com.lagradost.cloudstream3.utils.DataStore
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal object SyncCoordinator {
    private val lock = Mutex()

    // A coroutine Mutex is not shared by separately loaded SyncCS classloaders.
    // Guard both the undo journal and plugin files across all instances in this process.
    private fun transactionLease(context: Context): Closeable? {
        val handle = RandomAccessFile(File(context.filesDir, "synccs-transaction.lock"), "rw")
        try {
            val exclusive = try {
                handle.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (exclusive == null) {
                handle.close()
                return null
            }
            return Closeable {
                try {
                    exclusive.release()
                } finally {
                    handle.close()
                }
            }
        } catch (error: Exception) {
            handle.close()
            throw error
        }
    }
    @Volatile var applying = false
        private set
    @Volatile var lastStatus: String = "Not connected"
        private set
    @Volatile var lastSuccessfulSyncAt: Long = 0L
        private set
    private const val LOCAL_AUDIT_INTERVAL_MS = 60L * 60L * 1000L
    private const val LAST_AUDIT_AT = "synccs_last_verified_local_audit_wall"
    private const val LAST_AUDIT_ACCOUNT = "synccs_last_verified_local_audit_account"
    private const val STREMIO_LINKS = "p/StremioC/stremio_saved_links"

    private suspend fun reloadStremioProviders(context: Context) {
        val plugin = synchronized(PluginManager.plugins) {
            PluginManager.plugins.values.firstOrNull {
                it.javaClass.name == "com.hsp1020.StremioCPlugin"
            }
        } ?: return // A plugin not yet loaded reads the committed preferences on startup.
        val job = plugin.javaClass.getMethod("reloadFromSync", Context::class.java)
            .invoke(plugin, context.applicationContext) as? Job
        job?.join()
    }

    // A successful restore may alter the catalog layout of the current Evo
    // instance. Reload via CloudStream's own home event, never the player.
    private fun shouldReloadEvoHome(changedPaths: Set<String>, mainUrl: String?): Boolean {
        if (mainUrl == null || !mainUrl.startsWith("ultima_evo_")) return false
        val instance = mainUrl.removePrefix("ultima_evo_")
        if (instance.toIntOrNull()?.let { it > 0 && it.toString() == instance } != true) return false
        val prefix = "p/${SyncData.ULTIMA_PREFS}/"
        return changedPaths.any { path ->
            if (!path.startsWith(prefix)) return@any false
            val key = path.removePrefix(prefix)
            key == "evo_active_cats_json_$instance" ||
                key == "evo_visibility_enabled_$instance" ||
                key.startsWith("provider_enabled_${instance}_") ||
                key.startsWith("auto_add_${instance}_") ||
                key.startsWith("cat_toggle_${instance}_") ||
                key.startsWith("cat_rename_${instance}_")
        }
    }

    private fun reloadEvoHome() {
        // Legacy HomeViewModel subscribes to reloadHomeEvent. The newer
        // HomeFragment2 uses AndroidRepository.reloadHomepage instead.
        // Use the existing receiver, without a global plugin-loaded event or
        // additional poller. Reflect the new host API for older CS builds.
        if (MainActivity.reloadHomeEvent.size > 0) {
            MainActivity.reloadHomeEvent.invoke(true)
            return
        }
        val repository = try {
            Class.forName("com.lagradost.cloudstream3.ui.home.AndroidRepository",
                false, MainActivity::class.java.classLoader)
        } catch (_: ClassNotFoundException) {
            MainActivity.reloadHomeEvent.invoke(true)
            return
        }
        val instance = repository.getField("INSTANCE").get(null)
        @Suppress("UNCHECKED_CAST")
        val channel = repository.getMethod("getReloadHomepage").invoke(instance)
            as? kotlinx.coroutines.channels.SendChannel<Unit>
            ?: error("CloudStream home reload channel is unavailable")
        check(channel.trySend(Unit).isSuccess) { "CloudStream home reload channel is closed" }
    }

    /** Only a committed baseline plus a recent audit for this account can skip a full scan. */
    private fun needsLocalAudit(context: Context, config: SyncConfiguration): Boolean {
        val prefs = config.preferences
        val account = prefs.getString("github_account_id", null) ?: return true
        val recorded = prefs.getLong(LAST_AUDIT_AT, 0L)
        val now = System.currentTimeMillis()
        return prefs.getString(LAST_AUDIT_ACCOUNT, null) != account ||
            recorded <= 0L || now < recorded || now - recorded >= LOCAL_AUDIT_INTERVAL_MS ||
            !SyncBaselineStore.isCurrent(context, config)
    }

    private fun fingerprint(raw: String?): String =
        if (raw == null) "<deleted>" else SyncBackend.digest(raw)

    private fun isLocalLibraryKey(key: String): Boolean =
        key.startsWith("d/") && (
            "/result_watch_state/" in key ||
            "/result_watch_state_data/" in key ||
            "/result_favorites_state_data/" in key ||
            "/result_subscribed_state_data/" in key
        )

    private data class AppliedValue(val raw: String?, val token: Any)
    private val appliedValues = java.util.concurrent.ConcurrentHashMap<String, AppliedValue>()

    // SharedPreferences may notify its listeners on the main queue after an
    // IO-thread commit has returned. Protect timestamp evidence and suppress
    // playback-memory dirty markers only for the exact applied value.
    internal fun suppressAppliedValues(changes: Map<String, String?>): () -> Unit {
        if (changes.isEmpty()) return {}
        val token = Any()
        val expected = changes.mapValues { AppliedValue(it.value, token) }
        appliedValues.putAll(expected)
        return {
            val release = Runnable {
                expected.forEach { (key, value) -> appliedValues.remove(key, value) }
            }
            if (!android.os.Handler(android.os.Looper.getMainLooper()).post(release)) release.run()
        }
    }

    fun markChanged(context: Context, path: String): Boolean {
        val playbackMemory = SyncPlaybackMemory.isNativePath(path)
        if (applying && !playbackMemory) return false
        if (playbackMemory) {
            val expected = appliedValues[path]
            if (expected != null) {
                val actual = with(DataStore) { context.getSharedPrefs() }
                    .let { runCatching { it.getString(path.removePrefix("d/"), null) }.getOrNull() }
                if (SyncApplyVerification.equivalent(SyncPlaybackMemory.wrapNative(actual), expected.raw)) return false
            }
        }
        val config = SyncConfiguration(context)
        val remotePath = ProfileIdentity.remotePathForChange(context, path)
        val key = "modified/" + remotePath
        val timestamp = System.currentTimeMillis()
        val edit = config.preferences.edit().putLong(key, timestamp)
        if (SyncWatchChange.isPosition(remotePath)) {
            // Read this one native string, not a full preference snapshot on
            // the player callback. The proof must match the value later read.
            val proof = runCatching {
                with(DataStore) { context.getSharedPrefs() }
                    .getString(path.removePrefix("d/"), null)
                    ?.let {
                        if (appliedValues[path]?.raw == SyncWatchChange.wrapNative(it)) null
                        else SyncWatchChange.marker(timestamp, it)
                    }
            }.getOrNull()
            val proofKey = SyncWatchChange.MARKER_PREFIX + remotePath
            if (proof == null) edit.remove(proofKey) else edit.putString(proofKey, proof)
        }
        edit.apply()
        return true
    }

    suspend fun synchronize(context: Context, activity: Activity? = null): String = lock.withLock {
        val syncId = java.util.UUID.randomUUID().toString()
        val started = android.os.SystemClock.elapsedRealtime()
        fun report(result: String, reason: String, counts: String = ""): String {
            val event = when {
                result.startsWith("Synced:") -> "SYNC_SUCCESS"
                result.startsWith("Sync incomplete:") -> "SYNC_INCOMPLETE"
                else -> "SYNC_FAILED"
            }
            runCatching {
                val line = "$event syncId=$syncId reason=$reason elapsedMs=" +
                    (android.os.SystemClock.elapsedRealtime() - started) +
                    counts + " message=" + result
                if (event == "SYNC_SUCCESS") Log.i("SyncCS", line)
                else Log.w("SyncCS", line)
            }
            return result
        }
        try {
        val lease = transactionLease(context) ?: run {
            return@withLock report("Sync deferred: another SyncCS instance is updating local data.", "transaction-lease-busy")
        }
        try {
        val config = SyncConfiguration(context)
        val activityReady = activity != null && !activity.isFinishing && !activity.isDestroyed
        fun pause(reason: String, message: String): String {
            lastStatus = message
            return report(message, reason)
        }

        if (LocalSyncJournal.pending(context)) {
            applying = true
            try {

                LocalSyncJournal.recover(context, activity, LocalOriginalBackup.offlineRecoverySource())
            } catch (recovery: Exception) {
                return@withLock pause("journal-recovery-incomplete",
                    "Sync blocked: local rollback incomplete: " +
                        (recovery.message ?: recovery.javaClass.simpleName).take(170))
            } finally {
                applying = false
            }
        }
        if (config.preferences.getBoolean("github_local_restore_pause", false)) {
            return@withLock pause("local-original-restore",
                "Sync paused after local original restore. Disconnect or relink explicitly.")
        }
        if (!config.active()) {
            return@withLock pause("not-authenticated", "Sign in to enable sync")
        }
        if (config.isDeviceRevoked()) {
            return@withLock pause("device-revoked",
                SyncDeviceRevoked().message.orEmpty())
        }
        if (SyncAuthGuard.needsReauthentication(config)) {

            if (!GithubOAuthSession.resumeRejected(config))
                return@withLock pause("github-credential-rejected", SyncAuthGuard.MESSAGE)
        }
        if (config.preferences.getBoolean("github_recovery_in_progress", false)) {
            return@withLock pause("github-restore-in-progress",
                "Sync paused: a GitHub backup revision is being restored.")
        }
        if (config.preferences.getBoolean("account_switch_blocked", false)) {
            return@withLock pause("github-account-changed",
                "Sync paused: account changed. Clear local CloudStream data before linking a different account.")
        }
        // A committed baseline/revision persists across restarts; pending local
        // journals were handled above, so clean restarts need only a HEAD check.
        val pendingPlugins = config.preferences.contains("pending_plugins")
        val restoreActivity = activity?.takeIf { !it.isFinishing && !it.isDestroyed }
        if (!needsLocalAudit(context, config) && SyncBaselineStore.isCurrent(context, config) &&
            config.deviceRegistrationVerified() &&
            (!pendingPlugins || restoreActivity == null) &&
            config.preferences.all.keys.none { it.startsWith("modified/") }) {
            val known = config.preferences.getString("github_base_revision", null)
            if (known != null && SyncRuntime.refreshLoadedState()) {
                val localRoster = ProfileSync.encode(ProfileSync.decode(ProfileSync.snapshot(context)))
                val savedRoster = runCatching {
                    val encrypted = config.preferences.getString("profile_baseline", null)
                    ProfileSync.encode(ProfileSync.decode(
                        encrypted?.let { String(LocalVault.decrypt(it), Charsets.UTF_8) }))
                }.getOrNull()
                val savedPlugins = config.preferences.getString("plugin_baseline", null)
                val samePlugins = (pendingPlugins && restoreActivity == null) ||
                    (savedPlugins != null &&
                        PluginSync.matches(PluginSync.decode(PluginInventory.snapshot(context)),
                            PluginSync.decode(savedPlugins)))
                if (localRoster == savedRoster && samePlugins) {
                    val headAttempt = runCatching {
                        GithubSyncAdapter(context).remoteHead()
                    }
                    val headError = headAttempt.exceptionOrNull()
                    if (headError is GithubBackupStore.ApiException &&
                        headError.code == 401) {
                        SyncAuthGuard.reject(config, 401)
                        return@withLock pause("github-401-head-check",
                            SyncAuthGuard.MESSAGE)
                    }
                    val remoteRevision = headAttempt.getOrNull()
                    if (remoteRevision != null) {

                        if (remoteRevision == known) {
                            lastSuccessfulSyncAt = System.currentTimeMillis()
                            val status = if (pendingPlugins)
                                "Sync incomplete: plugins waiting for foreground; other data up to date"
                            else "Synced: verified current revision; no changes"

                            lastStatus = status
                            return@withLock report(status, "verified-current-revision", " downloaded=0 uploaded=0")
                        }
                    }
                }
            }
        }
        // The Git commit uses CAS. Re-read and re-merge any conflicting batch.
        for (attempt in 0 until 3) {
            val result = synchronizePass(context, activity, syncId, attempt + 1)
            if (!result.startsWith("Sync conflict:")) {

                if (result.startsWith("Synced:") ||
                    (result.startsWith("Sync incomplete:") &&
                        result.contains("plugins pending:") &&
                        !result.contains("screen refresh dispatch failed"))) {
                    // Verified independent data is current even while a plugin
                    // binary is waiting for a foreground Activity.
                    lastSuccessfulSyncAt = System.currentTimeMillis()
                }
                return@withLock if (result.startsWith("Synced:") ||
                    result.startsWith("Sync incomplete:")) report(result, "verified-sync-pass")
                else result // The pass already logged this exact failure and its exception.
            }
            if (attempt < 2) {
                val backoff = 250L * (attempt + 1)
                delay(backoff)
            }
        }

        lastStatus = "Sync failed: repeated concurrent edits; changes retained for retry"
        report(lastStatus, "conflict-retries-exhausted")
        } finally {
            lease.close()
        }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // Failures outside synchronizePass still reach the settings dialog.
            runCatching {
                Log.e("SyncCS", "SYNC_FAILED syncId=$syncId reason=coordinator-exception message=Sync failed: " +
                    (error.message ?: error.javaClass.simpleName).take(160), error)
            }
            throw error
        }
    }

    /** Same local transaction lease as automatic synchronization. No device
     * management action may race another SyncCS writer on this installation. */
    suspend fun revokeDevice(context: Context, targetId: String, expectedAccount: String?, expectedDevice: String): Unit = lock.withLock {
        val lease = transactionLease(context)
            ?: error("Another SyncCS instance is updating local data.")
        try {
            val config = SyncConfiguration(context)
            check(config.active()) { "Sign in to GitHub first." }
            config.requireSyncDeviceActive()
            val accountId = config.preferences.getString("github_account_id", null)
                ?: error("Missing GitHub account")
            val currentId = config.deviceId
            check(accountId == expectedAccount && currentId == expectedDevice) {
                "Sync account changed. Reload the device list."
            }
            val store = GithubBackupStore(GithubOAuthSession.accessToken(config),
                config.preferences.getString("github_login", null) ?: error("Missing GitHub login"),
                deviceName = config.deviceName, deviceId = currentId,
                recoverUnauthorized = { rejected -> GithubOAuthSession.recoverAfter401(config, rejected) })
            store.revokeDevice(SyncCipher.saved(config), targetId)
            if (targetId == currentId &&
                config.preferences.getString("github_account_id", null) == accountId &&
                config.deviceId == currentId) {
                config.markDeviceRevoked(accountId)
                lastStatus = SyncDeviceRevoked().message.orEmpty()
            }
        } finally {
            lease.close()
        }
    }

    /** Pin edits use the existing transaction lease; no sync or new data commit. */
    suspend fun setBackupPinned(context: Context, revision: String, pinned: Boolean,
                                expectedAccount: String, expectedDevice: String) = lock.withLock {
        val lease = transactionLease(context)
            ?: error("Another SyncCS instance is updating local data.")
        try {
            val config = SyncConfiguration(context)
            fun verifySession() {
                check(config.active() && config.deviceId == expectedDevice &&
                    config.preferences.getString("github_account_id", null) == expectedAccount) {
                    "Sync account changed. Reload backup history."
                }
                config.requireSyncDeviceActive()
                check(!SyncAuthGuard.needsReauthentication(config) &&
                    !LocalSyncJournal.pending(context) &&
                    !config.preferences.getBoolean("github_recovery_in_progress", false)) {
                    "Complete authorization or recovery before editing backup pins."
                }
            }
            verifySession()
            val login = config.preferences.getString("github_login", null)
                ?: error("Missing GitHub login")
            val token = GithubOAuthSession.accessToken(config)
            val cipher = SyncCipher.saved(config)
            verifySession()
            val store = GithubBackupStore(token, login,
                deviceName = config.deviceName, deviceId = expectedDevice,
                recoverUnauthorized = { rejected ->
                    verifySession()
                    GithubOAuthSession.recoverAfter401(config, rejected)
                })
            store.setBackupPinned(cipher, revision, pinned, ::verifySession)
        } finally {
            lease.close()
        }
    }

    suspend fun restoreOriginal(context: Context, activity: Activity,
                                entry: LocalOriginalBackup.Entry): String = lock.withLock {
        val lease = transactionLease(context)
            ?: error("Another SyncCS instance is using the recovery journal. Restore not started.")
        try {
        check(!activity.isFinishing && !activity.isDestroyed) {
            "Original backup restore requires a foreground CloudStream activity."
        }
        check(!LocalSyncJournal.pending(context)) {
            "Finish the previous local rollback before restoring an original backup."
        }
        check(SyncRuntime.pluginsLoaded) {
            "Wait until CloudStream has loaded installed plugins before restoring."
        }
        val saved = LocalOriginalBackup.read(context, entry)
        LocalOriginalBackup.preflight(context, saved)
        val roster = ProfileSync.decode(saved.profiles)
        val source = LocalOriginalBackup.storage(saved)
        val rollbackSource = LocalOriginalBackup.offlineRecoverySource()
        // A crash or failed installation must not erase the previous local state.
        LocalSyncJournal.capture(context)
        applying = true
        try {
            ProfileSync.apply(context, roster)
            fun restoreSettings() {
                val existing = SyncData.snapshot(context)
                val changes = linkedMapOf<String, String?>()
                for ((key, value) in saved.values) {
                    if (existing[key] != value) changes[key] = value
                }
                for (key in existing.keys - saved.values.keys) changes[key] = null
                SyncData.apply(context, changes, refreshNativeSnapshots = false)
            }
            restoreSettings()
            val installErrors = PluginInventory.restore(context, activity, source, saved.plugins)
            check(installErrors.isEmpty()) {
                "Original plugin restore failed: " + installErrors.joinToString("; ").take(220)
            }
            // Plugin activation may replay its own settings; restore their exact
            // pre-link values a second time and verify the final state.
            restoreSettings()
            LocalOriginalBackup.restoreNativeAddons(context, saved.nativeAddons)
            val observed = SyncData.snapshot(context)
            check(observed.keys == saved.values.keys &&
                saved.values.all { (key, value) -> observed[key] == value }) {
                "Original preferences were not fully restored; local rollback required."
            }
            check(ProfileSync.encode(ProfileSync.decode(ProfileSync.snapshot(context))) ==
                ProfileSync.encode(roster)) {
                "Restored profile identities do not match the original backup."
            }
            check(PluginSync.matches(PluginSync.decode(PluginInventory.snapshot(context)),
                PluginSync.decode(saved.plugins))) {
                "Restored plugin binaries do not match the original backup."
            }
            val config = SyncConfiguration(context)
            // Even if the app dies after the journal is retired but before
            // disconnect, this durable flag blocks every automatic upload.
            check(config.preferences.edit()
                .putBoolean("github_local_restore_pause", true).commit())
            // Restore is local only. Clear account while the rollback journal
            // still exists, so an interrupted disconnect can also be undone.
            config.clearAccount()
            LocalSyncJournal.finish(context)
            lastStatus = "Original device backup restored locally. GitHub backup unchanged; sync disconnected."
            lastStatus
        } catch (error: Throwable) {
            val recoveryError = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    LocalSyncJournal.recover(context, activity, rollbackSource)
                }
                null
            } catch (rollback: Exception) {
                rollback.message ?: rollback.javaClass.simpleName
            }
            if (recoveryError != null) {
                throw IOException("Local original restore failed; rollback incomplete: " +
                    recoveryError, error)
            }
            throw error
        } finally {
            applying = false
        }
        } finally {
            lease.close()
        }
    }

    /**
     * Explicit deletion evidence only. No missing key in a partial local
     * snapshot can be interpreted as a request to delete remote data.
     */
    private fun verifiedDeletionPaths(
        context: Context, config: SyncConfiguration, preflightBase: Map<String, String>
    ): Set<String> {
    val preflightMarked = config.preferences.all.keys.asSequence()
        .filter { it.startsWith("modified/") }
        .map { it.removePrefix("modified/") }.toSet()
    val preflightProfiles = ProfileSync.decode(ProfileSync.snapshot(context))
    val preflightNative = preflightMarked.mapNotNull {
        ProfileIdentity.nativePath(it, preflightProfiles)
    }
    val preflightLocal = ProfileIdentity.toRemote(
        SyncData.snapshotSelected(context, preflightNative), preflightProfiles)
    val preferenceRemovals = preflightMarked.filter { key ->
        key in preflightBase && key !in preflightLocal
    }.toSet()

    val profileBaselineValue = config.preferences.getString("profile_baseline", null)
    val baseProfileState = ProfileSync.decode(profileBaselineValue?.let {
        String(LocalVault.decrypt(it), Charsets.UTF_8)
    })
    val localProfileState = ProfileSync.decode(ProfileSync.snapshot(context))
    val profileRemovals = (baseProfileState.items.keys -
        localProfileState.items.keys).filter { it > 0 }.toSet()
    val previousInventory = PluginSync.decode(
        config.preferences.getString("plugin_baseline", null))
    val localInventory = PluginSync.decode(PluginInventory.snapshot(context))
    val pluginRemovals = if (SyncRuntime.pluginsLoaded) {
        previousInventory.items.keys - localInventory.items.keys
    } else emptySet()
    val verifiedRemovals = preferenceRemovals +
        profileRemovals.map { "x/profiles/$it" } +
        pluginRemovals.map { "x/plugins/$it" }


        return verifiedRemovals
    }

    /** Exact collection ancestry equality; JSON key iteration order is irrelevant. */
    internal fun sameListBaselines(before: JSONObject, after: JSONObject): Boolean {
        if (before.length() != after.length()) return false
        val keys = before.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!after.has(key) || before.opt(key) != after.opt(key)) return false
        }
        return true
    }

    /**
     * Persist the Git cursor and list ancestry first, then atomically update
     * the SQLite hash/version rows and their matching cursor. A crash between
     * stores invalidates the incremental fast path and forces an authenticated
     * full pull; old JSON baselines are never imported.
     */
    private fun persistCommittedBaseline(
        context: Context, config: SyncConfiguration,
        previous: SyncBaselineStore.Snapshot?,
        next: Map<String, String>, versions: Map<String, Long>,
        priorLists: JSONObject, completeLocal: Boolean,
        previousListCipher: String?,
        local: Map<String, String>, apply: Map<String, String?>,
        marked: Set<String>, remoteKeys: Set<String>,
        upload: Map<String, String?>, remoteCursor: Long?,
        githubRevision: String, githubGeneration: Int, serverPluginManifest: String?
    ) {
        val listBaselineJson = if (completeLocal) JSONObject()
            else JSONObject(priorLists.toString())
        val keysToRecord = if (completeLocal) local.keys + apply.keys
            else (marked + remoteKeys + apply.keys + upload.keys)
        for (key in keysToRecord) {
            val raw = if (apply.containsKey(key)) apply[key] else local[key]
            if (raw != null && SharedListSync.isCollection(key, raw)) {
                listBaselineJson.put(key, raw)
            } else listBaselineJson.remove(key)
        }
        val reuseListCipher = !completeLocal && previousListCipher != null &&
            sameListBaselines(priorLists, listBaselineJson)
        val listCipher = if (reuseListCipher) previousListCipher!!
            else LocalVault.encrypt(listBaselineJson.toString().toByteArray(Charsets.UTF_8))
        val editor = config.preferences.edit()
            .remove("base").remove("remote_versions")
            .putString("list_baselines", listCipher)
        if (remoteCursor != null) editor.putLong("remote_cursor", remoteCursor)
        else editor.remove("remote_cursor")
        editor.putString("github_base_revision", githubRevision)
            .putInt("github_generation", githubGeneration)
        if (serverPluginManifest != null) editor.putString("plugin_remote_snapshot", serverPluginManifest)
        else editor.remove("plugin_remote_snapshot")
        check(editor.commit())
        val accountId = config.preferences.getString("github_account_id", null)
            ?: error("Missing GitHub account for verified SQLite baseline")
        SyncBaselineStore.commit(context, accountId, previous,
            next, versions, githubRevision, githubGeneration)
    }

    private suspend fun synchronizePass(context: Context, activity: Activity?,
                                        syncId: String, attempt: Int): String {
        val config = SyncConfiguration(context)
        val backend: SyncStorage = GithubSyncAdapter(context)
        val startedDevice = config.deviceId
        val dirtyBarrier = System.currentTimeMillis()
        var stage = "loading cloud state"
        fun stageTo(next: String) {
            stage = next
        }
        stageTo(stage)
        var undoStarted = false
        fun ensureUndo() {
            if (!undoStarted) {
                LocalSyncJournal.capture(context)
                undoStarted = true
            }
        }
        suspend fun undoIfNeeded(): String? {
            if (!undoStarted) {
                return null
            }
            applying = true
            return try {
                LocalSyncJournal.recover(context, activity, backend)
                null
            } catch (failure: Exception) {
                "Local rollback incomplete; sync blocked until recovery: " +
                    (failure.message ?: failure.javaClass.simpleName).take(170)
            } finally {
                applying = false
            }
        }
        try {
            val startedUser = backend.userId()
            fun verifyAccount() {
                check(config.active() &&
                    config.preferences.getString("github_account_id", null) == startedUser &&
                    config.deviceId == startedDevice &&
                    !config.preferences.getBoolean("account_switch_blocked", false)) {
                    "Sync account changed during operation"
                }
            }

            val cipher = backend.cipher()
            // GitHub sign-in can finish before CloudStream's plugin loader.
            // Never capture or publish a partial inventory while it is loading.
            stageTo("waiting for CloudStream plugins")
            for (attempt in 0 until 60) {
                if (SyncRuntime.refreshLoadedState()) break
                delay(500L)
                verifyAccount()
            }
            val pluginsReady = SyncRuntime.refreshLoadedState()
            check(pluginsReady) {
                "CloudStream plugins have not finished loading. No backup was published; retry Sync now after loading completes."
            }
            stageTo("loading cloud state")

            // Older commits without a sealed change journal fall back to full
            // authenticated recovery; Git revision is the durable delta cursor.
            val previousCursor = if (config.preferences.contains("remote_cursor"))
                config.preferences.getLong("remote_cursor", 0L) else null
            val pull = backend.pull(previousCursor)
            // The registry was checked at the pinned remote revision. Refuse
            // a stale pull before any profile, plug-in or preference apply.
            (backend as GithubSyncAdapter).verifyPinnedDeviceRevision()

            stageTo("decrypting remote changes")
            val remoteValues = pull.entries.associate { item ->
                item.key to if (item.deleted) null else cipher.decrypt(
                    item.key, item.cipher ?: error("Missing encrypted value for " + item.key)
                )
            }
            // On first link, an existing cloud account takes precedence over
            // unrelated settings and watch history already stored on this device.
            val freshBaseline = SyncBaselineStore.state(context, startedUser) == null
            val firstRemoteRestore = SyncSafety.firstRemoteRestore(
                !freshBaseline,
                (backend as GithubSyncAdapter).createdFreshBackup,
                config.preferences.getBoolean("github_initial_backup_confirmed", false),
                remoteValues.keys.any {
                    it == "x/profiles" || it == "x/plugins" ||
                        it.startsWith("d/") || it.startsWith("u/") ||
                        it.startsWith("s/") || it.startsWith("p/")
                }
            )




            val remoteByKey = pull.entries.associateBy { it.key }
            val observedKeys = if (pull.full || needsLocalAudit(context, config)) null else
                (remoteValues.keys + config.preferences.all.keys.asSequence()
                    .filter { it.startsWith("modified/") }
                    .map { it.removePrefix("modified/") }.toSet() +
                    setOf("x/plugins", "x/profiles")).toSet()
            var priorBaseline = SyncBaselineStore.snapshot(context, startedUser, observedKeys)
            var versions = (if (pull.full) emptyMap() else priorBaseline?.versions.orEmpty())
                .toMutableMap()
            for (entry in pull.entries) versions[entry.key] = entry.version
            var base = priorBaseline?.hashes.orEmpty()
            // A synced device may propagate actual deletions automatically.
            // An unlinked device has no baseline and never emits deletions.
            val verifiedRemovals = verifiedDeletionPaths(context, config, base)
            // The final Git commit checks membership against this verified set.
            (backend as GithubSyncAdapter).allowVerifiedDeletions(verifiedRemovals)

            stageTo("reconciling CloudStream profiles")
            fun protectedProfileValue(key: String): String? {
                val stored = config.preferences.getString(key, null) ?: return null
                // Accept a manifest briefly stored by the first v340 build.
                if (stored.startsWith("{")) return stored
                return String(LocalVault.decrypt(stored), Charsets.UTF_8)
            }
            val previousProfiles = if (freshBaseline) null
                else protectedProfileValue("profile_baseline")
            val profileServer = if (pull.full || remoteValues.containsKey("x/profiles")) {
                remoteValues["x/profiles"]
            } else protectedProfileValue("profile_remote_snapshot")
            val profileLocal = ProfileSync.snapshot(context)
            val profileMerge = ProfileSync.merge(
                profileLocal, profileServer, previousProfiles)
            val targetProfiles = ProfileSync.encode(profileMerge.target)


            val nativeBefore = ProfileSync.decode(profileLocal)
            var retiredLibraryData = false
            val obsoleteSlots = nativeBefore.items.keys.filter { slot ->
                val old = nativeBefore.items.getValue(slot)
                val adopted = profileMerge.target.items[slot]
                adopted == null || ProfileIdentity.uuid(old) != ProfileIdentity.uuid(adopted)
            }.toSet()
            if (obsoleteSlots.isNotEmpty()) {
                // An old B profile can leave numeric-slot watch keys behind even
                // after the roster is replaced. Remove tracked native data
                // BEFORE adopting the server's UUID, under the undo journal.
                val obsolete = SyncData.snapshot(context).keys.filter { path ->
                    val slot = if (path.startsWith("d/")) {
                        path.removePrefix("d/").substringBefore('/').toIntOrNull()
                    } else null
                    slot in obsoleteSlots
                }
                if (obsolete.isNotEmpty()) {
                    retiredLibraryData = obsolete.any(::isLocalLibraryKey)
                    ensureUndo()
                    applying = true
                    try {
                        SyncData.apply(context, obsolete.associateWith { null },
                            refreshNativeSnapshots = false)
                    } finally {
                        applying = false
                    }
                }
            }
            // If another device replaced profile #1 (same number, new UUID),
            // all records on this stale device's old #1 are untrusted.
            // They must be restored from the new server UUID, never uploaded.
            val replacedProfileUuids = ProfileIdentity.replacedByServer(
                ProfileSync.decode(profileLocal), profileMerge.target)
            if (profileMerge.changedRemote) {
                verifyAccount()
                backend.upload(mapOf("x/profiles" to targetProfiles), cipher, versions)
                versions["x/profiles"] = (versions["x/profiles"] ?: 0L) + 1L
            }
            verifyAccount()
            if (ProfileSync.encode(ProfileSync.decode(profileLocal)) != targetProfiles) {
                ensureUndo()
            }
            applying = true
            try {
                ProfileSync.apply(context, profileMerge.target)
            } finally {
                applying = false
            }
            // Profile metadata is an independently committed unit. A later failure
            // in extension restoration cannot undo an already applied profile.
            val protectedProfiles = LocalVault.encrypt(
                targetProfiles.toByteArray(Charsets.UTF_8))
            check(config.preferences.edit()
                .putString("profile_baseline", protectedProfiles)
                .putString("profile_remote_snapshot", protectedProfiles).commit())
            val activeProfiles = profileMerge.target.items.keys

            stageTo("reading local preferences")

            val markerSnapshot = config.preferences.all
            val marked = markerSnapshot.keys.asSequence()
                .filter { it.startsWith("modified/") }
                .map { it.removePrefix("modified/") }.toSet()
            val oldRoster = ProfileSync.decode(profileLocal)
            val rosterIdentitiesChanged =
                oldRoster.items.mapValues { ProfileIdentity.uuid(it.value) } !=
                    profileMerge.target.items.mapValues { ProfileIdentity.uuid(it.value) }
            // Received generated headers need the full reference graph for safe
            // restore. Dirty local headers alone do not require repeating an audit.
            val incomingHeaders = remoteValues.keys.any {
                it.startsWith("d/download_header_cache/")
            }
            val periodicAuditDue = needsLocalAudit(context, config)
            val completeLocal = pull.full || firstRemoteRestore ||
                rosterIdentitiesChanged || incomingHeaders || periodicAuditDue
            if (completeLocal && priorBaseline?.selectedKeys != null) {
                // Roster changes and scheduled full audits require a complete
                // baseline, but ordinary partial passes never do.
                priorBaseline = SyncBaselineStore.snapshot(context, startedUser)
                base = priorBaseline?.hashes.orEmpty()
                versions = (if (pull.full) emptyMap() else priorBaseline?.versions.orEmpty())
                    .toMutableMap()
                for (entry in pull.entries) versions[entry.key] = entry.version
            }

            val local = if (completeLocal) {
                ProfileIdentity.toRemote(SyncData.snapshot(context), profileMerge.target)
            } else {
                val selectedRemote = (remoteValues.keys + marked)
                    .mapNotNull { ProfileIdentity.nativePath(it, profileMerge.target) }
                ProfileIdentity.toRemote(
                    SyncData.snapshotSelected(context, selectedRemote), profileMerge.target)
            }

            val watchNow = System.currentTimeMillis()
            val localWatchTimes = marked.mapNotNull { key ->
                SyncWatchChange.localPositionTime(key, local[key],
                    (markerSnapshot["modified/" + key] as? Number)?.toLong(),
                    markerSnapshot[SyncWatchChange.MARKER_PREFIX + key] as? String,
                    watchNow)?.let { key to it }
            }.toMap()
            val remoteWatchTimes = SyncWatchChange.remotePositionTimes(
                remoteValues, remoteByKey, watchNow, localWatchTimes.keys)
            val currentPlugins = PluginInventory.snapshot(context)
            stageTo("comparing changed settings")
            val savedLists = if (priorBaseline == null) null
                else config.preferences.getString("list_baselines", null)
            val priorLists = if (savedLists == null) JSONObject() else JSONObject(
                String(LocalVault.decrypt(savedLists), Charsets.UTF_8)
            )
            var planned = SyncPreferencePlanner.reconcile(
                remoteValues, local, base, profileMerge.target, activeProfiles,
                replacedProfileUuids, marked, priorLists, firstRemoteRestore,
                pull.full, completeLocal, localWatchTimes, remoteWatchTimes, watchNow)

            // New locally discovered settings can expand beyond the initial
            // selected SQLite keys. Read only those additional keys and replan
            // with their actual prior values BEFORE any GitHub publication.
            // Never relax SyncBaselineStore's destructive-write verification.
            if (!completeLocal) {
                var selectionPass = 0
                while (true) {
                    val selected = priorBaseline?.selectedKeys ?: break
                    val additional = (planned.next.keys + versions.keys) - selected
                    if (additional.isEmpty()) break
                    check(++selectionPass <= 3) {
                        "SyncCS incremental key selection did not converge"
                    }
                    val previousState = priorBaseline.state
                    val widened = SyncBaselineStore.snapshot(
                        context, startedUser, selected + additional
                    ) ?: error("SyncCS baseline unavailable during incremental selection")
                    check(widened.state == previousState) {
                        "SyncCS baseline changed during incremental selection"
                    }
                    priorBaseline = widened
                    base = widened.hashes
                    // Incoming Git versions override stored local versions.
                    val incomingVersions = versions.toMap()
                    versions.clear()
                    versions.putAll(widened.versions)
                    versions.putAll(incomingVersions)
                    planned = SyncPreferencePlanner.reconcile(
                        remoteValues, local, base, profileMerge.target, activeProfiles,
                        replacedProfileUuids, marked, priorLists, firstRemoteRestore,
                        pull.full, completeLocal, localWatchTimes, remoteWatchTimes, watchNow)
                }
            }
            SyncData.excludeUnreferencedHeaderRestores(local, planned.apply, planned.upload)
            val apply = planned.apply
            val upload = planned.upload
            val next = planned.next
            val conflicts = planned.conflicts




            if (conflicts.isNotEmpty()) {
                val saved = config.preferences.getString("pending_conflicts", null)
                val retained = if (saved == null) JSONObject() else JSONObject(
                    String(LocalVault.decrypt(saved), Charsets.UTF_8)
                )
                for ((key, raw) in conflicts) retained.put(key, raw)
                check(config.preferences.edit().putString("pending_conflicts",
                    LocalVault.encrypt(retained.toString().toByteArray(Charsets.UTF_8))).commit())
            }

            stageTo("checking plugin installation and deletions")
            val inventoryBase = if (freshBaseline) null
                else config.preferences.getString("plugin_baseline", null)
            var pluginsOnServer = if (pull.full || remoteValues.containsKey("x/plugins")) {
                remoteValues["x/plugins"]
            } else config.preferences.getString("plugin_remote_snapshot", null)
            var inventoryVersion = versions["x/plugins"]
            var merge = PluginSync.merge(currentPlugins, pluginsOnServer,
                inventoryBase, SyncRuntime.pluginsLoaded)
            var pluginTarget = PluginSync.encode(merge.target)



            if (merge.changedRemote) {



            }

            // A manual local removal is only a deletion after the actual plugin
            // loader has completed; prevents empty snapshots during startup.
            // Retry a conflicting manifest with the latest server version.
            for (attempt in 0 until 3) {
                if (!merge.changedRemote) break
                verifyAccount()
                stageTo("uploading plugin archives before manifest")
                PluginInventory.uploadFiles(context, backend, pluginTarget)
                stageTo("publishing plugin manifest")
                try {
                    backend.upload(mapOf("x/plugins" to pluginTarget), cipher,
                        inventoryVersion?.let { mapOf("x/plugins" to it) } ?: emptyMap())
                    inventoryVersion = (inventoryVersion ?: 0L) + 1L
                    versions["x/plugins"] = inventoryVersion ?: 1L
                    pluginsOnServer = pluginTarget
                    break
                } catch (error: IOException) {
                    if (!isConflict(error) || attempt == 2) throw error
                    val newest = backend.getEntry("x/plugins")
                    pluginsOnServer = if (newest?.deleted == false && newest.cipher != null) {
                        cipher.decrypt("x/plugins", newest.cipher)
                    } else null
                    inventoryVersion = newest?.version
                    if (inventoryVersion != null) versions["x/plugins"] = inventoryVersion
                    merge = PluginSync.merge(currentPlugins, pluginsOnServer,
                        inventoryBase, SyncRuntime.pluginsLoaded)
                    pluginTarget = PluginSync.encode(merge.target)
                }
            }

            // Re-fetching a changed manifest is unnecessary on subsequent
            // incremental polls; cache only its current encrypted-account value.
            val serverPluginManifest = if (merge.changedRemote) pluginTarget else pluginsOnServer

            stageTo("restoring repositories")
            // Repo data must be available before installing extension packages.
            val repositories = apply.remove("d/REPOSITORIES_KEY")
            if (repositories != null && activity != null) {
                verifyAccount()
                ensureUndo()
                applying = true
                try {
                    SyncData.apply(context, mapOf("d/REPOSITORIES_KEY" to repositories))
                } finally {
                    applying = false
                }
            } else if (repositories != null) {
                apply["d/REPOSITORIES_KEY"] = repositories
            }

            stageTo("restoring plugin binaries and removals")
            var installation = ""
            val pluginActivity = activity?.takeIf { !it.isFinishing && !it.isDestroyed }
            val pluginReady = SyncRuntime.refreshLoadedState()

            if (!PluginSync.matches(PluginSync.decode(currentPlugins), merge.target)) {
                // Missing foreground access cannot block independent library and
                // playback changes. Keep plugin recovery pending for a usable Activity.
                check(config.preferences.edit()
                    .putString("pending_plugins", pluginTarget).commit())
            } else if (config.preferences.contains("pending_plugins")) {
                check(config.preferences.edit().remove("pending_plugins").commit())
            }
            val pluginInstallAllowed = SyncPluginRestorePolicy.canRestoreNow(
                pluginActivity != null, pluginReady)
            if (pluginInstallAllowed &&
                config.preferences.contains("pending_plugins")) {
                verifyAccount()
                applying = true
                try {
                    ensureUndo()
                    installation = installPending(context, pluginActivity!!, backend)
                    
                } finally {
                    applying = false
                }
            } else if (config.preferences.contains("pending_plugins")) {
                installation = "; plugins pending: foreground activity required"

            }
            // A new baseline may only be recorded for installed, verified items.
            val installedPlugins = PluginInventory.snapshot(context)
            val installed = PluginSync.matches(PluginSync.decode(installedPlugins), merge.target)

            if (installed && !config.preferences.contains("pending_plugins")) {
                check(config.preferences.edit().putString("plugin_baseline", installedPlugins).commit())
            } else if (installation.isEmpty()) {
                installation = "; plugins pending: install/remove requires foreground activity"
            }
            if (!installed && !config.preferences.contains("pending_plugins")) {
                check(config.preferences.edit()
                    .putString("pending_plugins", pluginTarget).commit())
            }
            if (!installed && !installation.contains("plugins pending:")) {
                installation = "; plugins pending: verification mismatch after install/remove"
            }

            // Commit local changes with the server CAS first. If a concurrent
            // write rejects this batch, do not overwrite local state before retry.
            stageTo("uploading settings changes")
            verifyAccount()
            (backend as GithubSyncAdapter).stageWatchChangeTimes(
                localWatchTimes.filterKeys { it in upload && upload[it] != null })
            backend.upload(upload, cipher, versions)
            for (key in upload.keys) versions[key] = (versions[key] ?: 0L) + 1L

            stageTo("restoring preferences")
            verifyAccount()
            if (apply.isNotEmpty()) ensureUndo()
            val nativeApply = ProfileIdentity.toNative(apply, profileMerge.target)
            val stremioChanged = STREMIO_LINKS in nativeApply &&
                SyncData.snapshotSelected(context, listOf(STREMIO_LINKS))[STREMIO_LINKS] != nativeApply[STREMIO_LINKS]
            fun applyAndVerify() {
                applying = true
                try {
                    SyncData.apply(context, nativeApply)
                } finally {
                    applying = false
                }
                if (nativeApply.isNotEmpty()) {
                    check(SyncApplyVerification.applied("local-apply-verified", nativeApply,
                        SyncData.snapshotSelected(context, nativeApply.keys), syncId, attempt)) {
                        "Local preference apply mismatch; transaction rolled back."
                    }
                }
            }
            val memoryApplies = nativeApply.keys.filter(SyncPlaybackMemory::isNativePath)
            if (memoryApplies.isEmpty()) applyAndVerify()
            else {
                val prefs = with(DataStore) { context.getSharedPrefs() }
                synchronized(prefs) {
                    val actual = SyncData.snapshotSelected(context, memoryApplies)
                    for (path in memoryApplies) {
                        val remoteKey = ProfileIdentity.remotePath(path, profileMerge.target)
                        check(SyncApplyVerification.equivalent(local[remoteKey], actual[path])) {
                            "Concurrent sync conflict: playback memory changed after planning."
                        }
                    }
                    applyAndVerify()
                }
            }

            // A single Git commit publishes profile, plugin inventory and
            // preferences together, only after local apply has succeeded.

            stageTo("publishing complete GitHub snapshot")
            backend.flush(cipher)
            val storage = backend as GithubSyncAdapter

            stageTo("persisting verified settings baseline")
            verifyAccount()
            val (githubRevision, githubGeneration) =
                (backend as GithubSyncAdapter).verifiedRevision()
            persistCommittedBaseline(context, config, priorBaseline, next, versions, priorLists,
                completeLocal, savedLists, local, apply, marked, remoteValues.keys,
                upload, pull.cursor, githubRevision, githubGeneration, serverPluginManifest)
            runCatching { storage.recordVerifiedRegistration() }
                .onFailure { Log.w("SyncCS", "Device registration cursor not saved", it) }


            if ((backend as GithubSyncAdapter).createdFreshBackup) {
                check(config.preferences.edit()
                    .remove("github_initial_backup_confirmed").commit())
            }

            if (undoStarted) {
                LocalSyncJournal.finish(context)
                undoStarted = false
            }
            if (completeLocal) {
                // Persist only after the verified baseline commit. A crash before this
                // write safely causes another audit on the next launch.
                config.preferences.edit()
                    .putLong(LAST_AUDIT_AT, System.currentTimeMillis())
                    .putString(LAST_AUDIT_ACCOUNT, startedUser).apply()
            }
            val cleanStats = runCatching {
                SyncDirtyMarkerCleaner.prune(
                    context, next, profileMerge.target, dirtyBarrier,
                    config.preferences.contains("pending_plugins"))
            }.onFailure {

            }.getOrNull()
            if (cleanStats != null) {

            }
            var uiRefreshFailed = false
            val libraryChanged = retiredLibraryData || nativeApply.keys.any(::isLocalLibraryKey)
            if (libraryChanged) {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        MainActivity.reloadLibraryEvent.invoke(true)
                    }

                } catch (error: Exception) {
                    uiRefreshFailed = true

                }
            }
            // Dispatch only after the journal and verified baseline are committed.
            // A failed or rolled-back restore never schedules a home reload.
            if (stremioChanged) {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        reloadStremioProviders(context)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    uiRefreshFailed = true
                    Log.w("SyncCS", "StremioC provider registration dispatch failed", error)
                } catch (error: LinkageError) {
                    uiRefreshFailed = true
                    Log.w("SyncCS", "StremioC provider registration API unavailable", error)
                }
            }
            if (nativeApply.keys.any { it.startsWith("p/${SyncData.ULTIMA_PREFS}/") }) {
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        val active = APIHolder.getApiFromNameNull(DataStoreHelper.currentHomePage)
                        if (shouldReloadEvoHome(nativeApply.keys, active?.mainUrl)) {
                            reloadEvoHome()
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    uiRefreshFailed = true
                    Log.w("SyncCS", "Evo home refresh dispatch failed", error)
                } catch (error: LinkageError) {
                    uiRefreshFailed = true
                    Log.w("SyncCS", "Evo home refresh API unavailable", error)
                }
            }
            var result = "Synced: downloaded " + apply.size + ", uploaded " +
                (upload.size + (if (merge.changedRemote) 1 else 0) +
                    (if (profileMerge.changedRemote) 1 else 0))
            result += installation
             if (installation.contains("plugins pending:") || uiRefreshFailed) {
                result = result.replaceFirst("Synced:", "Sync incomplete:")
                if (uiRefreshFailed) result += "; screen refresh dispatch failed"
            }
            lastStatus = result
            return result
        } catch (cancel: CancellationException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                undoIfNeeded()
            }
            throw cancel
        } catch (error: LinkageError) {
            val rollbackError = undoIfNeeded()

            val message = "Sync incompatible during " + stage + ": " +
                error.javaClass.simpleName + (rollbackError?.let { "; " + it } ?: "")
            Log.e("SyncCS", "SYNC_FAILED syncId=$syncId attempt=$attempt stage=$stage message=$message", error)
            lastStatus = message
            return message
        } catch (error: Exception) {
            val rollbackError = undoIfNeeded()

            if (error is SyncDeviceRevoked) {
                if (config.preferences.getString("github_account_id", null) == backend.userId() &&
                    config.deviceId == startedDevice) {
                    runCatching { config.markDeviceRevoked(backend.userId()) }
                        .onFailure { Log.w("SyncCS", "Device revocation marker not saved", it) }
                }
                lastStatus = error.message.orEmpty() +
                    (rollbackError?.let { "; " + it } ?: "")
                Log.w("SyncCS", "SYNC_FAILED syncId=$syncId reason=device-revoked")
                return lastStatus
            }
            if (error is GithubBackupStore.ApiException && error.code == 401) {
                SyncAuthGuard.reject(config, 401)
                lastStatus = SyncAuthGuard.MESSAGE +
                    (rollbackError?.let { "; $it" } ?: "")

                runCatching {
                    Log.e("SyncCS", "SYNC_FAILED syncId=$syncId attempt=$attempt stage=$stage reason=github-401 message=$lastStatus", error)
                }
                return lastStatus
            }
            val detail = (error.message ?: error.javaClass.simpleName).take(160)
            val message = if (error is IOException && isConflict(error)) {
                "Sync conflict: " + detail
            } else "Sync failed during " + stage + ": " + detail +
                (rollbackError?.let { "; " + it } ?: "")
            val event = if (message.startsWith("Sync conflict:")) "SYNC_CONFLICT" else "SYNC_FAILED"
            Log.e("SyncCS", "$event syncId=$syncId attempt=$attempt stage=$stage message=$message", error)
            lastStatus = message
            return message
        }
    }

    private fun isConflict(error: IOException): Boolean {
        val detail = error.message.orEmpty()
        return detail.contains("Sync conflict", true) ||
            detail.contains("Concurrent sync conflict", true) ||
            detail.contains("40001")
    }

    private suspend fun installPending(context: Context, activity: Activity, backend: SyncStorage): String {
        val prefs = SyncConfiguration(context).preferences
        val pending = prefs.getString("pending_plugins", null) ?: return ""
        val failures = PluginInventory.restore(context, activity, backend, pending)
        if (failures.isEmpty()) {
            prefs.edit().remove("pending_plugins").apply()
            return "; plugins restored (restart may be required)"
        }
        return "; plugins pending: " + failures.joinToString(" | ").take(220)
    }
}
