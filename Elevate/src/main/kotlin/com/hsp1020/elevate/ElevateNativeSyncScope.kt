package com.hsp1020.elevate

import android.os.SystemClock
import androidx.fragment.app.Fragment
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.syncproviders.AuthData
import com.lagradost.cloudstream3.syncproviders.AuthToken
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.syncproviders.SyncRepo
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only this Fragment's ViewModel is changed. AccountManager and its repos stay untouched. */
internal class ElevateNativeSyncScope private constructor(
    private val model: SyncViewModel,
    private val original: Array<SyncRepo>,
    private var installed: Array<SyncRepo>,
    private val readers: Map<String, StatusReader>,
    private val player: Boolean,
    private var history: Boolean,
    private var progress: Boolean,
    private var initialPending: Boolean
) {
    companion object {
        private val reposField = runCatching {
            SyncViewModel::class.java.getDeclaredField("repos").apply { isAccessible = true }
        }.getOrNull()

        fun install(fragment: Fragment, player: Boolean, history: Boolean = true,
            progress: Boolean = false, initial: Boolean = true): ElevateNativeSyncScope? = runCatching {
            val field = reposField ?: error("SyncViewModel.repos missing")
            val model = ViewModelProvider(fragment)[SyncViewModel::class.java]
            @Suppress("UNCHECKED_CAST")
            val original = field.get(model) as? Array<SyncRepo> ?: error("Invalid repos field")
            val readers = if (player) emptyMap() else original
                .filter { it.idPrefix in ElevateWatchHistoryRules.animePrefixes || it.idPrefix == "simkl" }
                .associate { it.idPrefix to StatusReader(it.api) }
            // Player updateUserData() is independent of modifyMaxEpisode(), which
            // reads status again before writing progress. Only block the owned phase.
            val installed: Array<SyncRepo> = if (player) {
                if (if (initial) history else progress) emptyArray() else original
            } else original.map { repo ->
                readers[repo.idPrefix]?.let { SyncRepo(it) } ?: repo
            }.toTypedArray()
            field.set(model, installed)
            check(field.get(model) === installed)
            ElevateAniListAudit.event("NATIVE_SYNC_SCOPE", "mode=${if (player) "player" else "detail"} action=install")
            ElevateNativeSyncScope(model, original, installed, readers, player, history, progress, initial)
                .also { if (player) it.observeInitialStatus() }
        }.getOrElse {
            ElevateAniListAudit.event("NATIVE_SYNC_SCOPE", "mode=${if (player) "player" else "detail"} action=failed")
            null
        }
    }

    private var initialObserver: Observer<Resource<SyncAPI.AbstractSyncStatus>?>? = null

    private fun observeInitialStatus() {
        // Ignore a previously delivered value if this ViewModel survived view recreation.
        var registered = false
        val observer = Observer<Resource<SyncAPI.AbstractSyncStatus>?> { value ->
            if (registered && initialPending &&
                (value is Resource.Success || value is Resource.Failure)) {
                initialPending = false
                applyPlayerPolicy()
                ElevateAniListAudit.event("NATIVE_PLAYER_INITIAL_DONE",
                    "history=$history progress=$progress")
            }
        }
        initialObserver = observer
        model.userData.observeForever(observer)
        registered = true
    }

    private fun applyPlayerPolicy() {
        if (!player) return
        val field = reposField ?: return
        if (field.get(model) !== installed) return
        val blocked = if (initialPending) history else progress
        val next = if (blocked) {
            if (installed.isEmpty()) installed else emptyArray()
        } else original
        if (next !== installed) {
            field.set(model, next)
            installed = next
        }
    }

    fun configurePlayer(history: Boolean, progress: Boolean) {
        this.history = history
        this.progress = progress
        applyPlayerPolicy()
    }

    fun resetPlayerView() {
        if (!player) return
        initialPending = true
        applyPlayerPolicy()
    }

    // A detail scope is installed only while History Sync owns the screen.
    suspend fun statusForElevate(repo: SyncRepo, id: String): Result<SyncAPI.AbstractSyncStatus?> =
        readers[repo.idPrefix]?.statusForElevate(repo, id) ?: repo.status(id)

    fun invalidate(prefix: String? = null) {
        if (prefix == null) readers.values.forEach { it.invalidate() }
        else readers[prefix]?.invalidate(statusOnly = true)
    }

    fun restore(refresh: Boolean = false) {
        initialObserver?.let { model.userData.removeObserver(it) }
        initialObserver = null
        readers.values.forEach { it.managed = false }
        invalidate()
        val restored = runCatching {
            val field = reposField ?: return
            if (field.get(model) !== installed) return
            field.set(model, original)
            field.get(model) === original
        }.getOrDefault(false)
        if (restored) {
            ElevateAniListAudit.event("NATIVE_SYNC_SCOPE", "action=restore")
            if (refresh) {
                model.updateUserData()
                model.updateSynced()
            }
        }
    }

    /** A small screen-local read window; return copies because native UI edits status in-place. */
    private class StatusReader(private val source: SyncAPI) : SyncAPI() {
        override val idPrefix get() = source.idPrefix
        override val name get() = source.name
        override val icon get() = source.icon
        override val requiresLogin get() = source.requiresLogin
        override val syncIdName get() = source.syncIdName
        override val mainUrl get() = source.mainUrl
        override val supportedWatchTypes get() = source.supportedWatchTypes
        override var requireLibraryRefresh: Boolean
            get() = source.requireLibraryRefresh
            set(value) { source.requireLibraryRefresh = value }

        private data class Read(val account: Int, val id: String, val at: Long,
            val value: AbstractSyncStatus)
        private val gate = Mutex()
        private val metaGate = Mutex()
        private data class MetaRead(val account: Int?, val id: String, val at: Long, val value: SyncResult)
        @Volatile private var lastMeta: MetaRead? = null
        @Volatile private var last: Read? = null
        private var epoch = 0
        @Volatile var managed = true
        fun invalidate(statusOnly: Boolean = false) = synchronized(this) {
            epoch++
            last = null
            if (!statusOnly) lastMeta = null
        }

        private fun copyStatus(value: AbstractSyncStatus): AbstractSyncStatus? = when (value) {
            is SyncStatus -> value.copy()
            is SimklApi.SimklSyncStatus -> SimklApi.SimklSyncStatus(
                status = value.status, score = value.score, oldScore = value.oldScore,
                watchedEpisodes = value.watchedEpisodes, episodeConstructor = value.episodeConstructor,
                isFavorite = value.isFavorite, maxEpisodes = value.maxEpisodes,
                oldEpisodes = value.oldEpisodes, oldStatus = value.oldStatus)
            else -> null
        }

        private suspend fun readStatus(
            account: Int, id: String, fetch: suspend () -> AbstractSyncStatus?
        ): AbstractSyncStatus? = gate.withLock {
            last?.takeIf { it.account == account && it.id == id &&
                SystemClock.elapsedRealtime() - it.at < 8_000L }?.let {
                copyStatus(it.value)?.let { value ->
                    ElevateAniListAudit.event("NATIVE_STATUS_REUSE", "provider=$idPrefix")
                    return@withLock value
                }
            }
            val startEpoch = synchronized(this) { epoch }
            val value = fetch()
            val snapshot = value?.let(::copyStatus)
            synchronized(this) {
                if (snapshot != null && epoch == startEpoch)
                    last = Read(account, id, SystemClock.elapsedRealtime(), snapshot)
            }
            value
        }

        override suspend fun status(auth: AuthData?, id: String): AbstractSyncStatus? {
            if (managed) {
                ElevateAniListAudit.event("NATIVE_STATUS_DELEGATED", "provider=$idPrefix")
                return null
            }
            return source.status(auth, id)
        }

        suspend fun statusForElevate(repo: SyncRepo, id: String): Result<AbstractSyncStatus?> {
            val account = repo.authUser()?.id ?: return repo.status(id)
            return runCatching {
                readStatus(account, id) { repo.status(id).getOrThrow() }
            }
        }

        override suspend fun load(auth: AuthData?, id: String): SyncResult? = metaGate.withLock {
            val account = auth?.user?.id
            lastMeta?.takeIf { it.account == account && it.id == id &&
                SystemClock.elapsedRealtime() - it.at < 8_000L }?.let {
                ElevateAniListAudit.event("NATIVE_META_REUSE", "provider=$idPrefix")
                return@withLock it.value.copy()
            }
            val startEpoch = synchronized(this) { epoch }
            val value = source.load(auth, id)
            synchronized(this) {
                if (value != null && epoch == startEpoch)
                    lastMeta = MetaRead(account, id, SystemClock.elapsedRealtime(), value.copy())
            }
            value
        }
        override suspend fun updateStatus(auth: AuthData?, id: String, newStatus: AbstractSyncStatus): Boolean {
            invalidate(statusOnly = true)
            return try { source.updateStatus(auth, id, newStatus) } finally { invalidate(statusOnly = true) }
        }
        override suspend fun refreshToken(token: AuthToken) = source.refreshToken(token)
        override suspend fun library(auth: AuthData?) = source.library(auth)
        override suspend fun search(auth: AuthData?, query: String) = source.search(auth, query)
        override fun urlToId(url: String) = source.urlToId(url)
    }
}
