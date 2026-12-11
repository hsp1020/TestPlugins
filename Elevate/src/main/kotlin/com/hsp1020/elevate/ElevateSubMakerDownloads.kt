package com.hsp1020.elevate

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.getFolderPrefix
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.services.DownloadQueueService
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.SubtitleHelper
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.safefile.SafeFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Download-side adapter. Does not change the host queue, video links, or playback. */
internal object ElevateSubMakerDownloads {
    private val saveGate = Mutex()

    fun autoEnabled(context: Context): Boolean = ElevateSubMaker.searchEnabled(context) &&
        SubtitlesFragment.getDownloadSubsLanguageTagIETF().isNotEmpty()

    fun externalEnabled(context: Context): Boolean =
        ElevateFeaturePrefs.enabled(context, ElevateFeature.EXTERNAL_DOWNLOADS) &&
            ExternalDownloads.selected(context) != null

    suspend fun collect(context: Context, episode: ResultEpisode, response: LoadResponse? = null,
                        resultUrl: String? = null): List<SubtitleData> {
        if (!ElevateSubMaker.searchEnabled(context)) return emptyList()
        val manifest = context.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
            .getString(ElevateFeaturePrefs.SUBMAKER_URL, null)
        fun current() = ElevateSubMaker.searchEnabled(context) &&
            context.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
                .getString(ElevateFeaturePrefs.SUBMAKER_URL, null) == manifest
        val rows = java.util.Collections.synchronizedMap(LinkedHashMap<String, SubtitleData>())
        return try {
            val ids = ElevateMediaIdentity.collect(response, episode.data,
                urls = listOfNotNull(resultUrl), episodeFirst = true)
            val page = response ?: if (ids.asMap().isEmpty() && !resultUrl.isNullOrBlank()) {
                withTimeoutOrNull(15_000L) {
                    APIHolder.getApiFromNameNull(episode.apiName)?.let { api ->
                        (APIRepository(api).load(resultUrl) as? Resource.Success)?.value
                    }
                }
            } else null
            ElevateSubMaker.search(context, page, episode, SystemClock.elapsedRealtime(), resultUrl = resultUrl) { found ->
                if (current()) found.filter { SubtitleLanguageNormalizer.isSelectable(it) }.forEach { rows[it.url] = it }
            }
            if (current()) synchronized(rows) { rows.values.toList() } else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SM_SEARCH_HTTP", "download search error=${e.javaClass.simpleName}")
            if (current()) synchronized(rows) { rows.values.toList() } else emptyList()
        }
    }

    private fun nativeName(raw: String): String {
        var name = raw
        for (c in "|\\?*<\":>+[]/'") name = name.replace(c, ' ')
        return name.replace("  ", " ").trim(' ')
    }

    private data class Destination(val base: SafeFile, val folder: String?, val stem: String)

    private fun base(context: Context, path: String?): SafeFile =
        (when {
            path.isNullOrBlank() -> DownloadFileManagement.getDefaultDir(context)
            path.startsWith("content://") -> SafeFile.fromUri(context, android.net.Uri.parse(path))
            else -> SafeFile.fromFilePath(context, path)
        }) ?: error("Download directory unavailable")

    private fun destination(context: Context, id: Int?, title: String, type: TvType?,
                            name: String?, season: Int?, number: Int?): Destination {
        val existing = id?.let {
            context.getKey<DownloadObjects.DownloadedFileInfo>(
                VideoDownloadManager.KEY_DOWNLOAD_INFO, it.toString())
        }
        val configured = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(context.getString(R.string.download_path_key), null)
        if (existing != null && existing.displayName.isNotBlank()) {
            val stem = id?.let { ExternalDownloads.existingSubtitleStem(it, existing.displayName) }
                ?: existing.displayName.substringBeforeLast('.')
            return Destination(base(context, existing.basePath), existing.relativePath, stem)
        }
        if (id != null && externalEnabled(context)) {
            return Destination(base(context, configured), null,
                ExternalDownloads.subtitleStorageStem(context, id, title, season, number))
        }
        val movie = type?.isMovieType() == true
        val ep = number.takeUnless { movie }
        val sn = season.takeUnless { movie }
        val prefix = when {
            ep == null -> name ?: title
            sn != null -> "${context.getString(R.string.season)} $sn ${context.getString(R.string.episode)} $ep" +
                (name?.let { " - $it" } ?: "")
            else -> "${context.getString(R.string.episode)} $ep" + (name?.let { " - $it" } ?: "")
        }
        val folder = type?.let { kind ->
            if (kind.isEpisodeBased()) "${kind.getFolderPrefix()}/${nativeName(title)}"
            else kind.getFolderPrefix()
        }
        return Destination(base(context, configured), folder, nativeName(prefix).ifBlank { "Subtitle" })
    }

    suspend fun save(context: Context, sub: SubtitleData, id: Int?, title: String,
                     type: TvType?, name: String?, season: Int?, number: Int?,
                     allowed: () -> Boolean = { true }): String = withContext(Dispatchers.IO) {
        val bytes = if (ElevateSubMaker.canSaveTranslation(context, sub))
            ElevateSubMaker.completedBytes(context, sub)
        else ElevateSubtitleRefreshRegistry.readBytes(sub.getFixedUrl(), sub.headers, 4 * 1024 * 1024)
        ensureActive()
        check(allowed()) { "Download context changed" }
        check(bytes.isNotEmpty()) { "Empty subtitle" }
        val head = bytes.copyOfRange(0, minOf(bytes.size, 256)).toString(Charsets.UTF_8)
        check(!head.contains("<html", true) && !head.contains("<!doctype", true)) { "Invalid subtitle" }
        val extension = ElevateSubMaker.subtitleExtension(bytes, sub)
        saveGate.withLock {
            ensureActive()
            check(allowed()) { "Download context changed" }
            val target = destination(context, id, title, type, name, season, number)
            val dir = target.base.gotoDirectory(target.folder, createMissingDirectories = true)
                ?: error("Download folder unavailable")
            val stem = target.stem
            val capacity = (255 - stem.toByteArray(Charsets.UTF_8).size -
                extension.toByteArray(Charsets.UTF_8).size - 14).coerceAtLeast(1)
            val label = ExternalDownloads.safeSubtitlePart(
                sub.originalName + " " + sub.nameSuffix, capacity)
            var fileName = "$stem $label.$extension"
            var index = 2
            // Never overwrite a previously saved track or a native download.
            while (dir.findFile(fileName)?.exists() == true) {
                fileName = "$stem $label ($index).$extension"
                index++
            }
            val file = dir.createFileOrThrow(fileName)
            try {
                file.openOutputStreamOrThrow(false).use { it.write(bytes) }
                ensureActive()
                check(allowed()) { "Download context changed" }
            } catch (e: Exception) {
                runCatching { file.delete() }
                throw e
            }
            fileName
        }
    }

    fun matchesDownloadLanguage(sub: SubtitleData): Boolean =
        SubtitlesFragment.getDownloadSubsLanguageTagIETF().any { tag ->
            sub.languageCode == tag || sub.getIETF_tag() == tag ||
                sub.originalName.contains(SubtitleHelper.fromTagToEnglishLanguageName(tag) ?: tag)
        }

    fun ordinaryForAuto(rows: List<SubtitleData>): List<SubtitleData> =
        rows.filter { !ElevateSubMaker.isGenerated(it) && matchesDownloadLanguage(it) }

    private fun nativeSubtitles(item: DownloadObjects.DownloadQueueItem): List<SubtitleData>? {
        if (!item.links.isNullOrEmpty()) return item.subs.orEmpty()
        val cache = synchronized(RepoLinkGenerator.cache) {
            RepoLinkGenerator.cache[item.episode.apiName to item.episode.id]
        } ?: return null
        return synchronized(cache) {
            if (cache.saturated) cache.subtitleCache.toList() else null
        }
    }

    suspend fun supplement(context: Context, instance: VideoDownloadManager.EpisodeDownloadInstance) {
        val item = instance.downloadQueueWrapper.downloadItem ?: return
        if (!autoEnabled(context) || externalEnabled(context)) return
        val manifest = context.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
            .getString(ElevateFeaturePrefs.SUBMAKER_URL, null)
        fun allowed() = autoEnabled(context) && !externalEnabled(context) &&
            context.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
                .getString(ElevateFeaturePrefs.SUBMAKER_URL, null) == manifest &&
            !instance.isCancelled && !instance.isFailed
        val rows = ordinaryForAuto(collect(context, item.episode, resultUrl = item.resultUrl))
        if (rows.isEmpty() || !allowed()) return
        // Native has its own max-3 automatic subtitle policy. Fill only unused slots
        // after the native collection is settled, without replacing or relaunching it.
        val native = withTimeoutOrNull(120_000L) {
            var list: List<SubtitleData>? = null
            while (allowed() && list == null) {
                list = nativeSubtitles(item)
                if (list == null) delay(500L)
            }
            list
        } ?: return
        val existing = native.mapTo(HashSet<String>()) { it.url }
        val slots = (3 - native.count(::matchesDownloadLanguage)).coerceAtLeast(0)
        if (slots == 0) return
        // The native video must have reached its actual destination. Do not
        // create sidecars for a failed or never-started video.
        val ready = withTimeoutOrNull(120_000L) {
            while (allowed()) {
                val info = context.getKey<DownloadObjects.DownloadedFileInfo>(
                    VideoDownloadManager.KEY_DOWNLOAD_INFO, item.episode.id.toString())
                if (info != null) return@withTimeoutOrNull true
                delay(500L)
            }
            false
        } ?: false
        if (!ready || !allowed()) return
        for (sub in rows.filter { existing.add(it.url) }.take(slots)) {
            if (!allowed()) break
            try {
                save(context, sub, item.episode.id, item.resultName, item.resultType,
                    item.episode.name, item.episode.season, item.episode.episode, ::allowed)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("SM_DOWNLOAD", "native sidecar error=${e.javaClass.simpleName}")
            }
        }
    }
}

/** Observe the native instance lifecycle; never consume or rewrite its queue. */
internal class ElevateSubMakerDownloadHook(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val limiter = Semaphore(3)
    private val jobs = HashMap<VideoDownloadManager.EpisodeDownloadInstance, Job>()

    fun start() {
        scope.launch {
            DownloadQueueService.downloadInstances.collect { instances ->
                val active = instances.toSet()
                jobs.keys.filter { it !in active }.forEach { instance ->
                    val job = jobs.remove(instance)
                    if (!instance.isCompleted || instance.isCancelled || instance.isFailed) job?.cancel()
                }
                if (!ElevateSubMakerDownloads.autoEnabled(app) || ElevateSubMakerDownloads.externalEnabled(app))
                    return@collect
                for (instance in instances) {
                    if (instance.downloadQueueWrapper.downloadItem == null || jobs.containsKey(instance)) continue
                    jobs[instance] = scope.launch(Dispatchers.IO) {
                        limiter.withPermit {
                            try {
                                ElevateSubMakerDownloads.supplement(app, instance)
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                android.util.Log.w("SM_DOWNLOAD", "native search error=${e.javaClass.simpleName}")
                            }
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        scope.cancel()
        jobs.clear()
    }
}
