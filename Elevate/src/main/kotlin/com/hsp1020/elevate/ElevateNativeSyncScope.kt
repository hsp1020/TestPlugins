package com.hsp1020.elevate

import android.os.SystemClock
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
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
    private val installed: Array<SyncRepo>,
    private val readers: Map<String, StatusReader>
) {
    companion object {
        private val reposField = runCatching {
            SyncViewModel::class.java.getDeclaredField("repos").apply { isAccessible = true }
        }.getOrNull()

        fun install(fragment: Fragment, player: Boolean): ElevateNativeSyncScope? = runCatching {
            val field = reposField ?: error("SyncViewModel.repos missing")
            val model = ViewModelProvider(fragment)[SyncViewModel::class.java]
            @Suppress("UNCHECKED_CAST")
            val original = field.get(model) as? Array<SyncRepo> ?: error("Invalid repos field")
            val readers = if (player) emptyMap() else original
                .filter { it.idPrefix in ElevateWatchHistoryRules.animePrefixes || it.idPrefix == "simkl" }
                .associate { it.idPrefix to StatusReader(it.api) }
            // The player has no status/metadata observers. Progress Sync owns its
            // external writes, so no native external repository is needed there.
            val installed: Array<SyncRepo> = if (player) emptyArray() else original.map { repo ->
                readers[repo.idPrefix]?.let { SyncRepo(it) } ?: repo
            }.toTypedArray()
            field.set(model, installed)
            check(field.get(model) === installed)
            ElevateAniListAudit.event("NATIVE_SYNC_SCOPE", "mode=${if (player) "player" else "detail"} action=install")
            ElevateNativeSyncScope(model, original, installed, readers)
        }.getOrElse {
            ElevateAniListAudit.event("NATIVE_SYNC_SCOPE", "mode=${if (player) "player" else "detail"} action=failed")
            null
        }
    }

    fun readRepo(repo: SyncRepo): SyncRepo =
        installed.firstOrNull { it.idPrefix == repo.idPrefix } ?: repo

    fun invalidate() = readers.values.forEach { it.invalidate() }

    fun restore(refresh: Boolean = false) {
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
        fun invalidate() = synchronized(this) {
            epoch++
            last = null
            lastMeta = null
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

        override suspend fun status(auth: AuthData?, id: String): AbstractSyncStatus? {
            val account = auth?.user?.id ?: return source.status(auth, id)
            return gate.withLock {
                last?.takeIf { it.account == account && it.id == id &&
                    SystemClock.elapsedRealtime() - it.at < 8_000L }?.let {
                    copyStatus(it.value)?.let { value ->
                        ElevateAniListAudit.event("NATIVE_STATUS_REUSE", "provider=$idPrefix")
                        return@withLock value
                    }
                }
                val startEpoch = synchronized(this) { epoch }
                val value = source.status(auth, id)
                val snapshot = value?.let(::copyStatus)
                synchronized(this) {
                    if (snapshot != null && epoch == startEpoch)
                        last = Read(account, id, SystemClock.elapsedRealtime(), snapshot)
                }
                value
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
            invalidate()
            return try { source.updateStatus(auth, id, newStatus) } finally { invalidate() }
        }
        override suspend fun refreshToken(token: AuthToken) = source.refreshToken(token)
        override suspend fun library(auth: AuthData?) = source.library(auth)
        override suspend fun search(auth: AuthData?, query: String) = source.search(auth, query)
        override fun urlToId(url: String) = source.urlToId(url)
    }
}
