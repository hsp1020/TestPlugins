package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.player.Cache
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.utils.AtomicList
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.jvm.internal.CoroutineStackFrame

internal object ElevateSubMakerHook {
    @Volatile private var context: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val plugins: (Boolean) -> Unit = { main.post { install() } }
    private val responseField get() = ElevateHostAccess.response
    @Volatile private var detail = WeakReference<ResultViewModel2>(null)

    // Download generators omit page. The detail screen may already be showing another title.
    private val pageCache by lazy {
        runCatching { APIRepository::class.java.getDeclaredField("cache").apply { isAccessible = true } }.getOrNull()
    }

    private fun pageFor(ep: ResultEpisode): LoadResponse? {
        fun matches(r: LoadResponse) = r.apiName == ep.apiName && r.getId() == ep.parentId
        val current = runCatching { responseField?.get(detail.get()) as? LoadResponse }.getOrNull()
        if (current != null && matches(current)) return current
        return runCatching {
            val list = pageCache?.get(null) as? AtomicList<*> ?: return@runCatching null
            list.withLock { list.toList() }.filterIsInstance<APIRepository.Companion.SavedLoadResponse>()
                .filter { APIHolder.unixTime - it.unixTime < 600 && matches(it.response) }
                .maxByOrNull { it.unixTime }?.response
        }.getOrNull()
    }

    fun watch(fragment: Fragment) {
        install()
        if (fragment is ResultFragmentPhone || fragment is ResultFragmentTv) {
            ElevateHttpCallHooks.ensureInstalled()
            detail = WeakReference(ViewModelProvider(fragment)[ResultViewModel2::class.java])
            context?.let { pruneEmbedded(it) }
        }
    }

    fun start(app: Context) {
        context = app.applicationContext
        MainActivity.afterPluginsLoadedEvent += plugins
        install()
        ElevateSubMakerDownloads.start(app.applicationContext)
    }

    fun install() {
        if (context == null) return
        if (APIHolder.apis is Lookup) return
        APIHolder.allProviders.withLock {
            val current = APIHolder.apis
            current.withLock {
                if (context != null && current === APIHolder.apis && current !is Lookup)
                    APIHolder.apis = Lookup(current)
            }
        }
    }

    fun stop() {
        context?.let { pruneEmbedded(it, include = false) }
        context = null
        MainActivity.afterPluginsLoadedEvent -= plugins
        APIHolder.allProviders.withLock {
            val current = APIHolder.apis
            current.withLock {
                if (current is Lookup && current === APIHolder.apis) APIHolder.apis = current.original
            }
        }
        detail.clear()
        scope.coroutineContext.cancelChildren()
        ElevateSubMakerDownloads.stop()
    }

    // Keep iteration, provider settings, searches and nested provider lookups on the original objects.
    private class Lookup(val original: AtomicList<MainAPI>) : AtomicList<MainAPI>(original.toList()) {
        override fun get(index: Int): MainAPI {
            val api = super.get(index)
            val ctx = context ?: return api
            val stack = Thread.currentThread().stackTrace
            val i = stack.indexOfFirst { it.className == APIHolder::class.java.name && it.methodName == "getApiFromNameNull" }
            val caller = if (i >= 0) stack.getOrNull(i + 1) else null
            return if (caller?.className == RepoLinkGenerator::class.java.name && caller.methodName == "generateLinks")
                Wrapper(api, ctx) else api
        }
    }

    private suspend fun generator(): RepoLinkGenerator? = suspendCoroutineUninterceptedOrReturn { k ->
        var cursor = k as? CoroutineStackFrame
        repeat(12) {
            val frame = cursor ?: return@suspendCoroutineUninterceptedOrReturn null
            if (frame.javaClass.name.startsWith(RepoLinkGenerator::class.java.name + "$")) {
                val field = frame.javaClass.declaredFields.singleOrNull { it.type == RepoLinkGenerator::class.java }
                field?.isAccessible = true
                return@suspendCoroutineUninterceptedOrReturn field?.get(frame) as? RepoLinkGenerator
            }
            cursor = frame.callerFrame
        }
        null
    }

    private fun cache(key: Pair<String, Int>) = synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache[key] }

    private class Wrapper(val source: MainAPI, val ctx: Context) : MainAPI() {
        override val loadLinksTimeoutMs get() = source.loadLinksTimeoutMs

        @Suppress("UNCHECKED_CAST")
        override suspend fun loadLinks(data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit
        ): Boolean = coroutineScope {
            // No provider-specific parsing. A cache identity disambiguates repeated episode payloads.
            // A new async child no longer has the original coroutine caller chain.
            val gen = runCatching { generator() }.getOrNull()
                ?: return@coroutineScope source.loadLinks(data, isCasting, subtitleCallback, callback)
            launch(Dispatchers.IO) {
                try {
                    val fields = subtitleCallback.javaClass.declaredFields
                    val captured = fields.singleOrNull { it.type == Cache::class.java }
                        ?.apply { isAccessible = true }?.get(subtitleCallback) as? Cache
                    val ep = gen.videos.singleOrNull { it.data == data && it.apiName == source.name }
                        ?: gen.videos.singleOrNull { captured != null && it.data == data &&
                            cache(it.apiName to it.id) === captured } ?: return@launch
                    val key = ep.apiName to ep.id
                    val output = fields.singleOrNull { it.type == Function1::class.java }
                        ?.apply { isAccessible = true }?.get(subtitleCallback) as? ((SubtitleData) -> Unit)
                    // RepoLinkGenerator serializes both native callbacks on this cache.
                    // Publish each route before a skip can cancel the remaining requests.
                    val seen = HashSet<String>()
                    suspend fun publish(rows: List<SubtitleData>) {
                        if (context !== ctx) return
                        if (captured != null && output != null) {
                            synchronized(captured) {
                                val existing = captured.subtitleCache.associateBy { it.url }
                                for (row in rows) {
                                    ensureActive()
                                    if (!seen.add(row.url)) continue
                                    val prior = existing[row.url]
                                    val changed = prior != null && isLocal(row.url) && prior.mimeType != row.mimeType
                                    if (isEmbedded(row.url)) SubtitleSwitchDiagnostics.log("DL_RESTORE_ROW",
                                        "episode=$key direct=true output=${prior == null || prior == row || changed} changed=$changed old=[${SubtitleSwitchDiagnostics.dlRow(prior)}] new=[${SubtitleSwitchDiagnostics.dlRow(row)}]")
                                    if (changed && prior != null) captured.subtitleCache.remove(prior)
                                    if (prior == null || changed) captured.subtitleCache.add(row)
                                    if (prior == null || prior == row || changed) output(row)
                                }
                            }
                        } else for (row in rows) {
                            ensureActive()
                            if (!seen.add(row.url)) continue
                            // RepoLinkGenerator decodes one layer before caching SubtitleFile.
                            val label = if (ElevateSubMaker.isTranslationAction(row))
                                row.originalName.replace("&#", "&amp;#") else row.originalName
                            if (isEmbedded(row.url)) SubtitleSwitchDiagnostics.log("DL_RESTORE_ROW",
                                "episode=$key direct=false ${SubtitleSwitchDiagnostics.dlRow(row)}")
                            subtitleCallback(newSubtitleFile(label, row.url) { headers = row.headers })
                        }
                    }
                    if (!isCasting) {
                        val rows = registered(ctx, key)
                        SubtitleSwitchDiagnostics.log("DL_RESTORE", "episode=$key rows=${rows.size} embedded=${rows.count { isEmbedded(it.url) }} captured=${captured != null} output=${output != null}")
                        publish(rows)
                    }
                    if (ElevateSubMaker.searchEnabled(ctx)) collect(ctx, ep, gen.page) { publish(it) }
                } catch (e: CancellationException) {
                    SubtitleSwitchDiagnostics.log("DL_RESTORE_CANCEL", "provider=${source.name}")
                    throw e
                }
                catch (e: Exception) {
                    SubtitleSwitchDiagnostics.log("DL_RESTORE_ERROR", "provider=${source.name} type=${e.javaClass.simpleName}")
                }
            }
            source.loadLinks(data, isCasting, { file ->
                // Other providers can publish the same action before our own search.
                if (ElevateSubMaker.isTranslationUrl(file.url) && !file.lang.startsWith("&amp;#")) {
                    val label = SubtitleLanguageNormalizer.displayName(file.lang)
                    subtitleCallback(file.copy(lang = ElevateSubMaker.manualGroup(label).replace("&#", "&amp;#")))
                } else subtitleCallback(file)
            }, callback)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class Flight {
        val state = MutableStateFlow(emptyList<SubtitleData>() to false)
        lateinit var job: Job
        var users = 0
    }
    private val flights = mutableMapOf<Triple<String, Int, String>, Flight>()

    // A skipped search can leave usable rows in the host cache without finishing all routes.
    private val completed = android.util.LruCache<Triple<String, Int, String>, Int>(256)

    // Both the player and the wrapper can start first. Replay each completed route to late joiners.
    suspend fun collect(ctx: Context, ep: ResultEpisode, page: LoadResponse?,
                        emit: suspend (List<SubtitleData>) -> Unit) {
        val config = ElevateSubMaker.configId(ctx) ?: return
        val media = ep.apiName to ep.id
        val key = Triple(ep.apiName, ep.id, config)
        if (synchronized(flights) { key !in flights }) {
            val cached = cache(media)?.let { c -> synchronized(c) {
                if (APIHolder.unixTime - c.lastCachedTimestamp > 1200) emptyList()
                else c.subtitleCache.filter { ElevateSubMaker.searchLabel(it.url) != null }
            } }.orEmpty()
            if (cached.isNotEmpty() && completed.get(key) == cached.size) { emit(cached); return }
        }
        val flight = synchronized(flights) {
            flights.getOrPut(key) {
                Flight().also { f ->
                    f.job = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val response = page ?: pageFor(ep)
                            ElevateSubMaker.search(ctx.applicationContext, response, ep) { rows ->
                                if (ElevateSubMaker.searchEnabled(ctx) && config == ElevateSubMaker.configId(ctx))
                                    f.state.update { (it.first + rows).distinctBy { sub -> sub.url } to false }
                            }
                            completed.put(key, f.state.value.first.size)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { }
                    }
                    f.job.invokeOnCompletion { f.state.update { it.first to true } }
                }
            }.also { it.users++ }
        }
        try {
            flight.job.start()
            var count = 0
            flight.state.first { (rows, done) ->
                if (rows.size > count && config == ElevateSubMaker.configId(ctx) && ElevateSubMaker.searchEnabled(ctx)) {
                    emit(rows.drop(count))
                    count = rows.size
                }
                done
            }
        } finally {
            synchronized(flights) {
                if (--flight.users == 0) { flights.remove(key); flight.job.cancel() }
            }
        }
    }

    fun addToCache(key: Pair<String, Int>, rows: List<SubtitleData>) {
        val current = cache(key)
        if (current == null) {
            for (row in rows) if (isEmbedded(row.url))
                SubtitleSwitchDiagnostics.log("DL_RAM", "episode=$key action=NO_CACHE ${SubtitleSwitchDiagnostics.dlRow(row)}")
            return
        }
        synchronized(current) {
            val existing = current.subtitleCache.associateBy { it.url }.toMutableMap()
            for (row in rows) {
                val prior = existing[row.url]
                if (isEmbedded(row.url)) SubtitleSwitchDiagnostics.log("DL_RAM",
                    "episode=$key saturated=${current.saturated} size=${current.subtitleCache.size} action=${if (prior == null) "ADD" else if (prior.mimeType != row.mimeType) "REPLACE" else "KEEP"} old=[${SubtitleSwitchDiagnostics.dlRow(prior)}] new=[${SubtitleSwitchDiagnostics.dlRow(row)}]")
                if (prior == null) {
                    current.subtitleCache.add(row)
                    existing[row.url] = row
                } else if (isLocal(row.url) && prior.mimeType != row.mimeType) {
                    current.subtitleCache.remove(prior)
                    current.subtitleCache.add(row)
                    existing[row.url] = row
                }
            }
        }
    }

    private const val LOCAL = "https://elevate-submaker.invalid/"
    private const val EMBEDDED = "embedded/"
    fun isLocal(url: String) = url.startsWith(LOCAL)
    fun isEmbedded(url: String) = url.startsWith(LOCAL + EMBEDDED)
    fun embeddedEnabled(ctx: Context) = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.EMBEDDED_SUBTITLES)

    fun mediaKey(ctx: Context, vm: PlayerGeneratorViewModel): Pair<String, Int>? {
        val media = vm.state.generatorState
        val episode = media?.meta as? ResultEpisode
        val offline = media?.meta as? ExtractorUri
        return episode?.let { it.apiName to it.id } ?: offline?.parentId?.let { parent ->
            val header = ctx.getKey<DownloadObjects.DownloadHeaderCached>(DOWNLOAD_HEADER_CACHE, parent.toString())
            val id = media?.id
            if (header != null && id != null) header.apiName to id else null
        }
    }
    // Only call with a generated translation, never an arbitrary subtitle path.
    fun aliasForUrl(url: String) = LOCAL + url.substringAfterLast('/')
    fun aliasFor(track: SubtitleData) = aliasForUrl(track.url)
    fun isProtectedAlias(name: String, urls: Set<String>) = LOCAL + name in urls
    private fun index(ctx: Context) = ctx.getSharedPreferences("ElevateSubMakerIndex", Context.MODE_PRIVATE)

    fun forgetTranslation(ctx: Context, name: String) = index(ctx).edit().remove(name).apply()

    // Old entries have no source format. Retire only a matching legacy content
    // key for this episode; other translations and the shared file stay intact.
    @Synchronized
    fun forgetLegacyBinding(ctx: Context, key: Pair<String, Int>, name: String, config: String) {
        val prefs = index(ctx)
        val meta = prefs.getString(name, null)?.let { JSONObject(it) } ?: return
        if (meta.optString("config") != config || !meta.optBoolean(key.toString())) return
        meta.remove(key.toString())
        prefs.edit().putString(name, meta.toString()).apply()
        cache(key)?.let { current ->
            synchronized(current) { current.subtitleCache.removeAll { it.url == LOCAL + name } }
        }
    }

    private fun bindCached(ctx: Context, key: Pair<String, Int>, name: String,
                           track: SubtitleData, meta: JSONObject) {
        meta.put("target", track.originalName).put("suffix", track.nameSuffix)
            .put("lang", track.languageCode).put(key.toString(), true)
        index(ctx).edit().putString(name, meta.toString()).apply()
        val row = track.copy(url = LOCAL + name, origin = SubtitleOrigin.URL)
        if (isEmbedded(row.url)) SubtitleSwitchDiagnostics.log("DL_INDEX_WRITE",
            "episode=$key extension=${meta.optString("extension")} ${SubtitleSwitchDiagnostics.dlRow(row)}")
        addToCache(key, listOf(row))
    }

    @Synchronized
    fun bindTranslation(ctx: Context, key: Pair<String, Int>, track: SubtitleData, config: String) {
        val name = File(java.net.URI(track.url)).name
        val meta = JSONObject(index(ctx).getString(name, null) ?: "{}").put("config", config)
        bindCached(ctx, key, name, track, meta)
    }

    @Synchronized
    fun bindEmbedded(ctx: Context, key: Pair<String, Int>, hash: String, extension: String, track: SubtitleData) {
        if (!embeddedEnabled(ctx) || EmbeddedTextSession.cachedFile(ctx, hash, extension) == null) {
            SubtitleSwitchDiagnostics.log("DL_BIND_SKIP", "episode=$key enabled=${embeddedEnabled(ctx)} extension=$extension hash=${hash.take(12)} reason=DISABLED_OR_FILE_MISSING")
            return
        }
        // The host downloader chooses only srt/vtt from the URL. The actual
        // cached file and HTTP payload retain the native format.
        val name = EMBEDDED + hash + ".srt"
        val meta = JSONObject(index(ctx).getString(name, null) ?: "{}").put("extension", extension)
        SubtitleSwitchDiagnostics.log("DL_BIND_INPUT", "episode=$key alias=${SubtitleSwitchDiagnostics.key(LOCAL + name)} extension=$extension oldName=[${SubtitleSwitchDiagnostics.dlText(meta.optString("target"))}] oldSuffix=[${SubtitleSwitchDiagnostics.dlText(meta.optString("suffix"))}] ${SubtitleSwitchDiagnostics.dlRow(track)}")
        bindCached(ctx, key, name, track, meta)
    }

    private fun embeddedFile(ctx: Context, name: String, meta: JSONObject): File? {
        if (!name.startsWith(EMBEDDED) || !name.endsWith(".srt")) return null
        return EmbeddedTextSession.cachedFile(ctx, name.removePrefix(EMBEDDED).removeSuffix(".srt"),
            meta.optString("extension"))
    }

    // Remove expired/evicted originals before the native generator replays its
    // cache. Keep valid bindings when the feature is temporarily disabled.
    @Synchronized
    fun pruneEmbedded(ctx: Context, include: Boolean = embeddedEnabled(ctx)) {
        val prefs = index(ctx)
        val valid = hashSetOf<String>()
        val edit = prefs.edit()
        var changed = false
        for ((name, raw) in prefs.all) {
            if (!name.startsWith(EMBEDDED)) continue
            val meta = runCatching { JSONObject(raw as String) }.getOrNull()
            if (meta == null || embeddedFile(ctx, name, meta) == null) {
                SubtitleSwitchDiagnostics.log("DL_PRUNE_INDEX", "alias=${SubtitleSwitchDiagnostics.key(LOCAL + name)} reason=${if (meta == null) "INVALID_META" else "EXPIRED_OR_MISSING"}")
                edit.remove(name)
                changed = true
            } else if (include) valid.add(LOCAL + name)
        }
        if (changed) edit.apply()
        val caches = synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache.values.toList() }
        for (cache in caches) synchronized(cache) {
            cache.subtitleCache.removeAll {
                val remove = isEmbedded(it.url) && it.url !in valid
                if (remove) SubtitleSwitchDiagnostics.log("DL_PRUNE_RAM", "include=$include ${SubtitleSwitchDiagnostics.dlRow(it)}")
                remove
            }
        }
    }

    private fun registered(ctx: Context, key: Pair<String, Int>): List<SubtitleData> {
        val original = embeddedEnabled(ctx)
        val config = if (ElevateSubMaker.translationEnabled(ctx)) ElevateSubMaker.configId(ctx) else null
        if (!original && config == null) return emptyList()
        return index(ctx).all.mapNotNull { (name, raw) ->
            val meta = runCatching { JSONObject(raw as String) }.getOrNull() ?: return@mapNotNull null
            if (!meta.optBoolean(key.toString())) return@mapNotNull null
            if (name.startsWith(EMBEDDED)) {
                if (!original) return@mapNotNull null
            } else if (config == null || meta.optString("config") != config) return@mapNotNull null
            val row = localTrack(ctx, LOCAL + name, meta)?.copy(url = LOCAL + name, origin = SubtitleOrigin.URL)
            if (name.startsWith(EMBEDDED)) SubtitleSwitchDiagnostics.log("DL_INDEX_READ",
                "episode=$key alias=${SubtitleSwitchDiagnostics.key(LOCAL + name)} restored=${row != null} name=[${SubtitleSwitchDiagnostics.dlText(meta.optString("target"))}] suffix=[${SubtitleSwitchDiagnostics.dlText(meta.optString("suffix"))}] ${SubtitleSwitchDiagnostics.dlRow(row)}")
            row
        }
    }

    fun localTrack(ctx: Context, url: String, saved: JSONObject? = null): SubtitleData? {
        if (!isLocal(url)) return null
        val name = url.removePrefix(LOCAL)
        if (isEmbedded(url)) {
            if (!embeddedEnabled(ctx)) return null
            val meta = saved ?: index(ctx).getString(name, null)?.let { JSONObject(it) } ?: return null
            val file = embeddedFile(ctx, name, meta) ?: return null
            return SubtitleData(meta.getString("target"), meta.getString("suffix"), Uri.fromFile(file).toString(),
                SubtitleOrigin.DOWNLOADED_FILE, ElevateSubMaker.subtitleMime(file), emptyMap(), meta.optString("lang"))
        }
        if (!ElevateSubMaker.translationEnabled(ctx)) return null
        if (!name.matches(Regex("[a-f0-9]{64}\\.srt"))) return null
        val meta = saved ?: index(ctx).getString(name, null)?.let { JSONObject(it) } ?: return null
        if (meta.optString("config") != ElevateSubMaker.configId(ctx)) return null
        val file = File(ctx.cacheDir, "elevate-submaker/$name")
        val local = Uri.fromFile(file).toString()
        val marker = File(file.path + ".complete")
        if (!file.isFile || (!marker.isFile || System.currentTimeMillis() - marker.lastModified() >= 7L * 86_400_000L)
            && ElevateSubtitleRefreshRegistry.find(local)?.bridge != true) return null
        return SubtitleData(meta.getString("target"), meta.getString("suffix"), local,
            SubtitleOrigin.DOWNLOADED_FILE, ElevateSubMaker.subtitleMime(file), emptyMap(), meta.optString("lang"))
    }
}
