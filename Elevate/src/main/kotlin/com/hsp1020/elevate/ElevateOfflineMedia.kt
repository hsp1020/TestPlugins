package com.hsp1020.elevate

import android.app.Application
import android.content.Context
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.services.DownloadQueueService
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.videoskip.SkipStamp
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Small durable cache, independent of provider and downloader implementation. */
internal object ElevateOfflineMedia {
    private const val PREFS = "elevate_offline_playback"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(i: ElevateSkipRepository.Identity): String {
        val base = listOf(i.imdb, i.tmdb, i.mal, i.anilist, i.kitsu,
            i.movie, i.season, i.episode)
        // Preserve old cache keys unless the original anime work or Simkl-only ID
        // changes the episode identity; never share stamps between different works.
        val independent = i.original?.substringBefore(':') in ElevateMediaIdentity.animePrefixes
        val withoutIds = listOf(i.imdb, i.tmdb, i.mal, i.anilist, i.kitsu).all { it == null }
        return (base + listOfNotNull(
            i.original.takeIf { independent },
            i.simkl.takeIf { withoutIds },
            // Keep existing keys for regular episodes; distinguish special IMDb S0.
            i.imdbSeason?.takeIf { it != i.season }?.let { "imdb:$it:${i.imdbEpisode}" }
        )).joinToString("|")
    }
    private fun JSONObject.string(name: String) =
        optString(name).takeUnless { it.isBlank() || it == "null" }

    fun anime(ctx: Context, parentId: Int?): Boolean? {
        val id = parentId ?: return null
        val p = prefs(ctx)
        return if (p.contains("anime:$id")) p.getBoolean("anime:$id", false) else null
    }
    fun putAnime(ctx: Context, parentId: Int, flag: Boolean) {
        prefs(ctx).edit().putBoolean("anime:$parentId", flag).apply()
    }
    fun originalLanguage(ctx: Context, parentId: Int?): String? = parentId?.let {
        prefs(ctx).getString("original_language:$it", null)
    }
    fun putOriginalLanguage(ctx: Context, parentId: Int, language: String) {
        prefs(ctx).edit().putString("original_language:$parentId", language).apply()
    }

    private fun readIdentity(ctx: Context, key: String): ElevateSkipRepository.Identity? {
        val raw = prefs(ctx).getString(key, null) ?: return null
        return runCatching {
            val j = JSONObject(raw)
            ElevateSkipRepository.Identity(
                j.string("imdb"), j.string("tmdb"), j.string("mal"),
                j.string("anilist"), j.string("kitsu"),
                j.optInt("season").takeIf { j.has("season") && !j.isNull("season") && it >= 0 },
                j.optInt("episode"), j.optBoolean("anime"), j.optBoolean("movie"),
                0L, null, j.string("simkl"), j.string("original"),
                j.optInt("imdbSeason").takeIf {
                    j.has("imdbSeason") && !j.isNull("imdbSeason") && it >= 0
                },
                j.optInt("imdbEpisode").takeIf { it > 0 },
                j.string("episodeMal"), j.string("episodeAniList"),
                j.optBoolean("singleSeason")
            )
        }.getOrNull()
    }
    // Legacy parent records may contain another episode. Only reuse exact matches.
    fun identity(ctx: Context, file: ExtractorUri): ElevateSkipRepository.Identity? {
        val parent = file.parentId ?: return null
        val id = file.id ?: return null
        return readIdentity(ctx, "identity_episode:$parent:$id")
            ?: readIdentity(ctx, "identity:$parent")?.takeIf {
                (it.movie && file.episode == null) ||
                    (file.episode != null && it.season == file.season && it.episode == file.episode)
            }
    }

    // A legacy anime record proves that episode-dependent identifiers exist,
    // but cannot establish them for another downloaded episode.
    fun needsLegacyEpisodeMapping(ctx: Context, file: ExtractorUri): Boolean {
        val parent = file.parentId ?: return false
        val legacy = readIdentity(ctx, "identity:$parent") ?: return false
        return legacy.anime && !legacy.movie &&
            (legacy.season != file.season || legacy.episode != file.episode) &&
            (legacy.imdbSeason != null || legacy.imdbEpisode != null ||
                legacy.episodeMal != null || legacy.episodeAniList != null)
    }

    fun titleIdentity(ctx: Context, parentId: Int?): ElevateSkipRepository.Identity? =
        parentId?.let { readIdentity(ctx, "identity_title:$it") }

    fun putTitleIdentity(ctx: Context, parentId: Int, i: ElevateSkipRepository.Identity) {
        writeIdentity(ctx, "identity_title:$parentId", i)
    }

    fun putIdentity(ctx: Context, parentId: Int, episodeId: Int, i: ElevateSkipRepository.Identity) {
        writeIdentity(ctx, "identity_episode:$parentId:$episodeId", i)
    }

    fun episodes(response: LoadResponse?): List<Episode> = ElevateMediaIdentity.episodes(response)

    fun matchingEpisode(response: LoadResponse?, file: ExtractorUri): Episode? {
        val number = file.episode ?: return null
        val candidates = episodes(response).filter { it.episode == number }
        val exact = candidates.filter { it.season == file.season }
        val compatible = exact.ifEmpty {
            candidates.filter { it.season == null || file.season == null }
                .takeIf { candidates.map { it.season }.distinct().size == 1 }.orEmpty()
        }
        return compatible.distinctBy { it.data }.singleOrNull()
    }

    private fun writeIdentity(ctx: Context, key: String, i: ElevateSkipRepository.Identity) {
        val j = JSONObject().apply {
            put("imdb", i.imdb); put("tmdb", i.tmdb); put("mal", i.mal)
            put("anilist", i.anilist); put("kitsu", i.kitsu)
            put("simkl", i.simkl); put("original", i.original)
            put("season", i.season); put("episode", i.episode)
            put("imdbSeason", i.imdbSeason); put("imdbEpisode", i.imdbEpisode)
            put("episodeMal", i.episodeMal); put("episodeAniList", i.episodeAniList)
            put("singleSeason", i.singleSeason)
            put("anime", i.anime); put("movie", i.movie)
        }
        prefs(ctx).edit().putString(key, j.toString()).apply()
    }

    fun expectedDurationMs(ctx: Context, episodeId: Int?): Long? =
        episodeId?.let { prefs(ctx).getLong("runtime:$it", 0L).takeIf { value -> value > 0L } }

    fun putExpectedDuration(ctx: Context, episodeId: Int, duration: Long?) {
        if (duration == null) return
        val p = prefs(ctx)
        val key = "runtime:$episodeId"
        if (p.getLong(key, 0L) == duration) return
        val old = p.all.keys.filter { it.startsWith("runtime:") && it != key }
        val edit = p.edit().putLong(key, duration)
        if (old.size >= 400) old.take(old.size - 399).forEach(edit::remove)
        edit.apply()
    }

    fun stamps(ctx: Context, i: ElevateSkipRepository.Identity): List<VideoSkipStamp>? {
        val raw = prefs(ctx).getString("stamps:${key(i)}", null) ?: return null
        return runCatching {
            val j = JSONObject(raw)
            val sourceDuration = j.getLong("duration")
            // Skip points from a substantially different release/runtime are unsafe.
            if (i.duration <= 0L || kotlin.math.abs(sourceDuration - i.duration) >
                maxOf(30_000L, i.duration / 10L)) return null
            val array = j.getJSONArray("items")
            (0 until array.length()).mapNotNull { n ->
                val stamp = array.getJSONObject(n)
                val start = stamp.getLong("start")
                val end = stamp.getLong("end")
                if (start < 0 || end <= start || end > i.duration) null
                else VideoSkipStamp(
                    SkipStamp(SkipType.valueOf(stamp.getString("type")), start, end),
                    stamp.optBoolean("next"), stamp.optString("source", "Elevate/Cached")
                )
            }.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
    fun putStamps(ctx: Context, i: ElevateSkipRepository.Identity, list: List<VideoSkipStamp>) {
        if (list.isEmpty() || i.duration <= 0L) return
        val items = JSONArray()
        list.forEach { stamp ->
            items.put(JSONObject().apply {
                put("type", stamp.timestamp.type.name)
                put("start", stamp.timestamp.startMs)
                put("end", stamp.timestamp.endMs)
                put("next", stamp.skipToNextEpisode)
                put("source", stamp.source)
            })
        }
        val p = prefs(ctx)
        val editor = p.edit().putString("stamps:${key(i)}",
            JSONObject().put("duration", i.duration).put("items", items).toString())
        // Bound retained episodes; the in-memory API cache remains unchanged.
        val old = p.all.keys.filter { it.startsWith("stamps:") }
        if (old.size >= 240) old.take(old.size - 200).forEach(editor::remove)
        editor.apply()
    }
}

/** Record confirmed metadata while CloudStream queues a native download. */
internal class ElevateDownloadMetadataCapture(private val application: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seen = LinkedHashSet<Int>()
    private val subtitleJobs = HashMap<com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager.EpisodeDownloadInstance, kotlinx.coroutines.Job>()
    private val subtitleLimiter = kotlinx.coroutines.sync.Semaphore(3)
    private fun schedule(item: DownloadObjects.DownloadQueueWrapper) {
        if (!ElevateFeaturePrefs.enabled(application, ElevateFeature.AUDIO_TRACKS) &&
            !ElevateFeaturePrefs.enabled(application, ElevateFeature.SKIP) &&
            !ElevateFeaturePrefs.enabled(application, ElevateFeature.WATCH_PROGRESS_SYNC) &&
            !ElevateFeaturePrefs.enabled(application, ElevateFeature.AUTO_MARK_WATCHED)) return
        val task = item.downloadItem ?: return
        synchronized(seen) {
            if (!seen.add(task.episode.id)) return
            if (seen.size > 200) seen.remove(seen.first())
        }
        scope.launch { capture(task) }
    }
    fun start() {
        scope.launch(Dispatchers.Unconfined) {
            DownloadQueueManager.queue.collect { queued -> queued.forEach(::schedule) }
        }
        scope.launch {
            DownloadQueueService.downloadInstances.collect { items ->
                val active = items.toSet()
                subtitleJobs.keys.filter { it !in active }.forEach { instance ->
                    val job = subtitleJobs.remove(instance)
                    if (!instance.isCompleted || instance.isCancelled || instance.isFailed) job?.cancel()
                }
                items.forEach { instance ->
                    schedule(instance.downloadQueueWrapper)
                    if (instance.downloadQueueWrapper.downloadItem != null &&
                        ElevateSubMakerDownloads.autoEnabled(application) &&
                        !ElevateSubMakerDownloads.externalEnabled(application) &&
                        !subtitleJobs.containsKey(instance)) {
                        subtitleJobs[instance] = scope.launch {
                            subtitleLimiter.withPermit {
                                try {
                                    ElevateSubMakerDownloads.supplement(application, instance)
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
    }
    fun stop() = scope.cancel()

    private suspend fun capture(item: DownloadObjects.DownloadQueueItem) {
        val needAudio = ElevateFeaturePrefs.enabled(application, ElevateFeature.AUDIO_TRACKS)
        val needSkip = ElevateFeaturePrefs.enabled(application, ElevateFeature.SKIP)
        val needRuntime = ElevateFeaturePrefs.enabled(application, ElevateFeature.WATCH_PROGRESS_SYNC) ||
            ElevateFeaturePrefs.enabled(application, ElevateFeature.AUTO_MARK_WATCHED)
        if (!needAudio && !needSkip && !needRuntime) return
        val episode = item.episode
        val parent = item.resultId
        val episodeExpected = ElevateWatchProgressRules.expectedDurationMs(episode.runTime)
        ElevateOfflineMedia.putExpectedDuration(application, episode.id, episodeExpected)
        if (!needAudio && !needSkip && (!item.isMovie || episodeExpected != null)) return
        val knownAnime = if (needSkip) {
            val animeTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)
            val direct = runCatching {
                val j = JSONObject(episode.data)
                if (j.has("isAnime") && !j.isNull("isAnime")) j.getBoolean("isAnime") else null
            }.getOrNull()
            direct ?: if (item.resultType in animeTypes || episode.tvType in animeTypes) true else null
        } else null
        if (needSkip && knownAnime != null) ElevateOfflineMedia.putAnime(application, parent, knownAnime)
        val response = try {
            withTimeoutOrNull(8_000L) {
                APIHolder.getApiFromNameNull(item.apiName)?.load(item.resultUrl)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { null } ?: return
        // Saved playback duration is milliseconds; episode metadata is minutes.
        val expected = ElevateWatchProgressRules.expectedDurationMs(response, episode)
        ElevateOfflineMedia.putExpectedDuration(application, episode.id, expected)
        if (!needAudio && !needSkip) return
        // A representative series runtime is only a prefetch fallback, not an
        // authoritative episode length. Never reuse a rejected saved duration.
        val prefetchExpected = expected ?: ElevateWatchProgressRules.expectedDurationMs(response.duration)
        val duration = episode.duration.takeIf {
            ElevateWatchProgressRules.approvedRuntime(it, prefetchExpected)
        } ?: prefetchExpected ?: 0L
        if (needAudio) response.syncData["original_language"]?.trim()?.takeIf(String::isNotBlank)
            ?.let { ElevateOfflineMedia.putOriginalLanguage(application, parent, it) }
        val identity = ElevateSkipRepository.identity(response, episode, duration)
        if (needSkip && knownAnime == null && identity.anime) {
            ElevateOfflineMedia.putAnime(application, parent, true)
        }
        if (listOf(identity.imdb, identity.tmdb, identity.mal,
                identity.anilist, identity.kitsu, identity.simkl).any { !it.isNullOrBlank() }) {
            ElevateOfflineMedia.putIdentity(application, parent, episode.id, identity)
            ElevateSkipRepository.titleIdentity(response, identity.movie, identity.anime)?.let {
                ElevateOfflineMedia.putTitleIdentity(application, parent, it)
            }
            if (needSkip && duration > 0L)
                ElevateSkipRepository.fetch(identity, expectedDurationMs = prefetchExpected)
        }
    }
}
