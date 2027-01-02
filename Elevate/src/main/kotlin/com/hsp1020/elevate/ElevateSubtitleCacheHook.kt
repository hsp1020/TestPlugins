package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.fragment.app.Fragment
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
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
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.utils.AtomicList
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.jvm.internal.CoroutineStackFrame

internal object ElevateSubtitleCacheHook {
    @Volatile private var context: Context? = null
    private val main = Handler(Looper.getMainLooper())
    private val plugins: (Boolean) -> Unit = { main.post { install() } }
    fun watch(fragment: Fragment) {
        install()
        if (fragment is ResultFragmentPhone || fragment is ResultFragmentTv) {
            ElevateHttpCallHooks.ensureInstalled()
            context?.let { pruneEmbedded(it); pruneAnissia(it); pruneLocalPack(it) }
        }
    }

    fun start(app: Context) {
        context = app.applicationContext
        MainActivity.afterPluginsLoadedEvent += plugins
        install()
        ElevateSubtitleDownloads.start(app.applicationContext)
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
        context?.let { pruneEmbedded(it, include = false); pruneAnissia(it, include = false); pruneOnline(it,false); pruneLocalPack(it, include = false) }
        context = null
        MainActivity.afterPluginsLoadedEvent -= plugins
        APIHolder.allProviders.withLock {
            val current = APIHolder.apis
            current.withLock {
                if (current is Lookup && current === APIHolder.apis) APIHolder.apis = current.original
            }
        }
        ElevateSubtitleDownloads.stop()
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
                                    val changed = prior != null && changedLocalRow(prior, row)
                                    if (isEmbedded(row.url)) Unit
                                    if (changed && prior != null) captured.subtitleCache.remove(prior)
                                    if (prior == null || changed) captured.subtitleCache.add(row)
                                    if (prior == null || prior == row || changed) output(row)
                                }
                            }
                        } else for (row in rows) {
                            ensureActive()
                            if (!seen.add(row.url)) continue
                            if (isEmbedded(row.url)) Unit
                            subtitleCallback(newSubtitleFile(row.originalName, row.url) { headers = row.headers })
                        }
                    }
                    if (!isCasting) {
                        val rows = registered(ctx, key)

                        publish(if(gen.page==null) rows else rows.filterNot { isOnline(it.url) })
                        if (gen.page == null && OnlineSubtitleResolver.enabled(ctx)) {
                            val resolved=SourcePickerPresentationHook.mediaForDownload(ep)
                            if(resolved!=null) OnlineSubtitleResolver.loadForDownload(ctx,key,resolved.first,
                                resolved.second,OnlineSubtitleResolver.downloadLanguages(),::publish)
                            else SubtitleMediaResolver.resolve(ep,null,null,null,ctx)?.let { media ->
                                OnlineSubtitleResolver.loadForDownload(ctx,key,media,null,
                                    OnlineSubtitleResolver.downloadLanguages(),::publish)
                            }
                        }
                        // ResultViewModel uses a page-less temporary generator for native
                        // download requests. Playback already uses the same auto search
                        // through its model observer, so do not start a second player job.
                        if (gen.page == null && anissiaEnabled(ctx) && rows.none { isAnissia(it.url) }) {
                            val request = SourcePickerPresentationHook.anissiaForDownload(ep)
                            if (request != null) {
                                val trace = AnissiaTrace().child("download-${ep.id}")
                                AnissiaDownloadLookup.load(ctx, key, request, trace,
                                    updated = { SourcePickerPresentationHook.anissiaForDownload(ep)
                                        ?.takeIf { it.title != request.title || it.preferredTitles != request.preferredTitles } },
                                    publish = ::publish)
                            }
                        }
                    }
                } catch (e: CancellationException) {

                    throw e
                }
                catch (e: Exception) {
                    Unit
                }
            }
            source.loadLinks(data, isCasting, subtitleCallback, callback)
        }
    }

    private fun changedLocalRow(prior: SubtitleData, row: SubtitleData): Boolean =
        isLocal(row.url) && (prior.mimeType != row.mimeType ||
            isAnissia(row.url) && prior.nameSuffix != row.nameSuffix ||
            isLocalPack(row.url) && (prior.originalName != row.originalName ||
                prior.nameSuffix != row.nameSuffix || prior.languageCode != row.languageCode))

    private fun addToCache(key: Pair<String, Int>, rows: List<SubtitleData>) {
        val current = cache(key)
        if (current == null) {
            for (row in rows) if (isEmbedded(row.url))
                Unit
            return
        }
        synchronized(current) {
            val existing = current.subtitleCache.associateBy { it.url }.toMutableMap()
            for (row in rows) {
                val prior = existing[row.url]
                if (isEmbedded(row.url)) Unit
                if (prior == null) {
                    current.subtitleCache.add(row)
                    existing[row.url] = row
                } else if (changedLocalRow(prior, row)) {
                    current.subtitleCache.remove(prior)
                    current.subtitleCache.add(row)
                    existing[row.url] = row
                }
            }
        }
    }

    private const val LOCAL = "https://elevate-subtitles.invalid/"
    private const val EMBEDDED = "embedded/"
    private const val ANISSIA = "anissia/"
    private const val ONLINE = "online/"
    private const val LOCAL_PACK = "local-pack/"
    fun isLocalPack(url: String) = url.startsWith(LOCAL + LOCAL_PACK)
    fun localPackEnabled(ctx: Context) = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.PLAYER_PANEL)
    fun isOnline(url: String) = url.startsWith(LOCAL + ONLINE)
    fun isLocal(url: String) = url.startsWith(LOCAL)
    fun isEmbedded(url: String) = url.startsWith(LOCAL + EMBEDDED)
    fun isAnissia(url: String) = url.startsWith(LOCAL + ANISSIA)
    fun anissiaEnabled(ctx: Context) = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ANISSIA_SUBTITLES)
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

    fun onlineInfo(ctx: Context, url: String): OnlineSubtitleResolver.Candidate? {
        if (!isOnline(url)) return null
        val name = url.removePrefix(LOCAL)
        return runCatching { JSONObject(index(ctx).getString(name, null) ?: return null)
            .optJSONObject("online")?.let(OnlineSubtitleResolver.Candidate::parse) }.getOrNull()
    }

    @Synchronized
    fun bindOnline(ctx: Context, key: Pair<String,Int>, item: OnlineSubtitleResolver.Candidate): SubtitleData {
        val hash = SubtitleArchiveResolver.digest((key.toString() + "|" + item.provider + "|" + item.data +
            "|" + item.season + "|" + item.episode + "|" + item.lang).toByteArray())
        val name = ONLINE + hash + ".srt"
        val row = SubtitleData(com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToEnglishLanguageName(item.lang)
            ?: item.lang, item.detail(), LOCAL + name, SubtitleOrigin.URL, "application/x-subrip", emptyMap(), item.lang)
        val meta = runCatching { JSONObject(index(ctx).getString(name,null) ?: "{}") }.getOrDefault(JSONObject())
        meta.put("online",item.json()).put("at",System.currentTimeMillis())
        return bindCached(ctx,key,name,row,meta)
    }

    fun pruneOnline(ctx:Context,include:Boolean=OnlineSubtitleResolver.enabled(ctx)) {
        // Expired lazy aliases cannot compete with real provider results.
        val caches=synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache.values.toList() }
        caches.forEach { cache ->
            synchronized(cache) { cache.subtitleCache.removeAll { row ->
                isOnline(row.url) && (!include || onlineInfo(ctx,row.url)?.let(OnlineSubtitleResolver::available)!=true)
            } }
        }
    }

    // A failed online candidate is removed by its exact alias; the archive and
    // other episode bindings remain untouched.
    fun removeOnline(ctx: Context, vm: PlayerGeneratorViewModel, url: String) {
        if (!isOnline(url)) return
        index(ctx).edit().remove(url.removePrefix(LOCAL)).apply()
        val caches = synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache.values.toList() }
        caches.forEach { cache ->
            synchronized(cache) { cache.subtitleCache.removeAll { it.url == url } }
        }
        vm.modifyState {
            val kept = subtitles.filterNot { it.url == url }
            if (kept.size == subtitles.size) this else set(kept)
        }
    }

    fun registeredOnline(ctx: Context,key: Pair<String,Int>,
                         scope: OnlineSubtitleResolver.PackScope? = null): List<SubtitleData> {
        if (!OnlineSubtitleResolver.enabled(ctx)) return emptyList()
        val direct = registered(ctx,key,onlyOnline=true)
        if (scope == null) return direct
        // Work from the same persistent alias index; do not re-fetch the pack or
        // guess other episode IDs. Only verified files are bound to this episode.
        val candidates = index(ctx).all.values.asSequence().mapNotNull { raw ->
            val meta = runCatching { JSONObject(raw as String) }.getOrNull() ?: return@mapNotNull null
            if (System.currentTimeMillis()-meta.optLong("at") !in 0 until ElevateSubtitleTranslation.CACHE_TTL_MS)
                return@mapNotNull null
            meta.optJSONObject("online")?.let(OnlineSubtitleResolver.Candidate::parse)
                ?.takeIf { it.scopeId == scope.id }
        }.distinctBy { listOf(it.provider,it.data,it.lang,it.season,
            it.episode?.let { ep -> it.localEpisode?.let { local -> ep-local } }) }
            .mapNotNull { OnlineSubtitleResolver.cachedSibling(ctx,it,scope) }.toList()
        val rows = candidates.map { bindOnline(ctx,key,it) }

        return (direct+rows).distinctBy { it.url }
    }

    private fun onlineRow(ctx: Context,name: String,meta: JSONObject): SubtitleData? {
        if (System.currentTimeMillis()-meta.optLong("at") !in 0 until ElevateSubtitleTranslation.CACHE_TTL_MS) return null
        val item = meta.optJSONObject("online")?.let(OnlineSubtitleResolver.Candidate::parse) ?: return null
        if(!OnlineSubtitleResolver.available(item)) return null
        return SubtitleData(com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToEnglishLanguageName(item.lang)
            ?: item.lang,item.detail(),LOCAL+name,SubtitleOrigin.URL,"application/x-subrip",emptyMap(),item.lang)
    }
    private fun index(ctx: Context) = ctx.getSharedPreferences("ElevateSubtitleIndex", Context.MODE_PRIVATE)

    fun forgetTranslation(ctx: Context, name: String) = index(ctx).edit().remove(name).apply()

    /** Existing cache metadata, never the file contents or URL. */
    fun rememberedTranslationConfig(ctx: Context, url: String): String? = runCatching {
        val name = if (isLocal(url)) url.substringAfterLast('/') else java.net.URI(url).path?.substringAfterLast('/')
            ?: return null
        if (!ElevateSubtitleTranslation.isTranslationFileName(name)) return null
        val meta = JSONObject(index(ctx).getString(name, null) ?: return null)
        meta.optString("config").takeIf(ElevateSubtitleTranslation::validConfig)
    }.getOrNull()

    fun translationSuffix(ctx: Context, name: String): String? = runCatching {
        index(ctx).getString(name, null)?.let { JSONObject(it).optString("suffix") }
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun bindCached(ctx: Context, key: Pair<String, Int>, name: String,
                           track: SubtitleData, meta: JSONObject): SubtitleData {
        meta.put("target", track.originalName).put("suffix", track.nameSuffix)
            .put("lang", track.languageCode).put(key.toString(), true)
        index(ctx).edit().putString(name, meta.toString()).apply()
        val row = track.copy(url = LOCAL + name, origin = SubtitleOrigin.URL)
        if (isEmbedded(row.url)) Unit
        addToCache(key, listOf(row))
        return row
    }

    @Synchronized
    fun bindTranslation(ctx: Context, key: Pair<String, Int>, track: SubtitleData, config: String) {
        val name = File(java.net.URI(track.url)).name
        val meta = JSONObject(index(ctx).getString(name, null) ?: "{}").put("config", config)
        bindCached(ctx, key, name, track, meta)
    }

    private fun embeddedSourceTrack(suffix: String): Pair<String, Int>? {
        val track = suffix.substringAfterLast(" · ").toIntOrNull() ?: return null
        val label = suffix.substringBeforeLast(" · ")
        val filename = PlaybackSourceMemory.namedFile(ExternalDownloads.filenameInDescription(label))
        return (filename ?: label) to track
    }

    // Called on the extraction's existing IO path. Only inspect candidates for
    // this episode, the same file label, track, language, format and byte size.
    // Exact content equality is required; leave different releases/tracks intact.
    private fun duplicateEmbeddedBindings(ctx: Context, key: Pair<String, Int>, hash: String,
                                  extension: String, suffix: String, language: String?,
                                  asset: String?, bytes: ByteArray): List<String> {
        val sourceTrack = embeddedSourceTrack(suffix) ?: return emptyList()
        val canonical = EMBEDDED + hash + ".srt"
        return index(ctx).all.mapNotNull { (name, raw) ->
            if (name == canonical || !name.startsWith(EMBEDDED)) return@mapNotNull null
            val meta = runCatching { JSONObject(raw as String) }.getOrNull() ?: return@mapNotNull null
            if (!meta.optBoolean(key.toString()) || meta.optString("extension") != extension ||
                meta.optString("lang") != language.orEmpty()) return@mapNotNull null
            val otherTrack = embeddedSourceTrack(meta.optString("suffix")) ?: return@mapNotNull null
            if (otherTrack.second != sourceTrack.second) return@mapNotNull null
            val otherAsset = meta.optString("asset").takeIf(String::isNotBlank)
            if (asset != null && otherAsset != null) {
                if (asset != otherAsset) return@mapNotNull null
            } else if (otherTrack.first != sourceTrack.first) return@mapNotNull null
            val file = embeddedFile(ctx, name, meta) ?: return@mapNotNull null
            if (file.length() != bytes.size.toLong()) return@mapNotNull null
            name.takeIf { runCatching { bytes.contentEquals(file.readBytes()) }.getOrDefault(false) }
        }
    }

    @Synchronized
    fun bindEmbedded(ctx: Context, key: Pair<String, Int>, hash: String, extension: String, track: SubtitleData,
                     asset: String?, bytes: ByteArray) {
        if (!embeddedEnabled(ctx) || EmbeddedTextSession.cachedFile(ctx, hash, extension) == null) {
            Unit
            return
        }
        // The host downloader chooses only srt/vtt from the URL. The actual
        // cached file and HTTP payload retain the native format.
        val name = EMBEDDED + hash + ".srt"
        // Compare and bind under the same lock so simultaneous mirror results
        // cannot both register an identical subtitle.
        val duplicates = duplicateEmbeddedBindings(ctx, key, hash, extension,
            track.nameSuffix, track.languageCode, asset, bytes)
        val meta = JSONObject(index(ctx).getString(name, null) ?: "{}").put("extension", extension)
        asset?.let { meta.put("asset", it) }

        bindCached(ctx, key, name, track, meta)
        // Keep old files/metadata readable for an active or remembered URL.
        // Unbind only this episode; the existing expiry policy removes the files.
        val prefs = index(ctx)
        val removed = hashSetOf<String>()
        val edit = prefs.edit()
        for (duplicate in duplicates) {
            if (duplicate == name || !duplicate.startsWith(EMBEDDED)) continue
            val old = runCatching { JSONObject(prefs.getString(duplicate, null) ?: return@runCatching null) }
                .getOrNull() ?: continue
            if (!old.optBoolean(key.toString())) continue
            old.remove(key.toString())
            edit.putString(duplicate, old.toString())
            removed.add(LOCAL + duplicate)
        }
        if (removed.isNotEmpty()) {
            edit.apply()
            cache(key)?.let { entry -> synchronized(entry) {
                entry.subtitleCache.removeAll { it.url in removed }
            } }
        }
    }

    // The user's explicit Apply All uses the same persistent index and native
    // link cache as other subtitle packs, with its own source identity.
    @Synchronized
    fun bindLocalPack(ctx: Context, key: Pair<String, Int>, path: String, track: SubtitleData): SubtitleData? {
        if (!localPackEnabled(ctx)) return null
        val fileName = Uri.parse(track.url).lastPathSegment ?: return null
        val file = LocalSubtitleImport.cachedFile(File(ctx.cacheDir, LocalSubtitleImport.CACHE_DIRECTORY), fileName) ?: return null
        if (Uri.fromFile(file).toString() != track.url) return null
        val hash = SubtitleArchiveResolver.digest("$key|$path|$fileName".toByteArray())
        val name = LOCAL_PACK + hash + "." + file.extension
        val meta = runCatching { JSONObject(index(ctx).getString(name, null) ?: "{}") }.getOrDefault(JSONObject())
        meta.put("file", fileName)
        return bindCached(ctx, key, name, track, meta)
    }

    fun registeredLocalPack(ctx: Context, key: Pair<String, Int>): List<SubtitleData> =
        if (!localPackEnabled(ctx)) emptyList() else registered(ctx, key, onlyLocalPack = true)

    private fun localPackFile(ctx: Context, meta: JSONObject): File? =
        LocalSubtitleImport.cachedFile(File(ctx.cacheDir, LocalSubtitleImport.CACHE_DIRECTORY), meta.optString("file"))

    // The original filename is already stored in the shared episode index.
    // Do not derive it from the content-addressed payload or numbered UI row.
    fun localPackLabel(ctx: Context, url: String): String? {
        if (!isLocalPack(url)) return null
        return runCatching {
            index(ctx).getString(url.removePrefix(LOCAL), null)?.let {
                val meta = JSONObject(it)
                meta.optString("suffix").takeIf { !meta.isNull("suffix") && it.isNotBlank() }
                    ?: meta.optString("target").takeIf { !meta.isNull("target") && it.isNotBlank() }
            }
        }.getOrNull()
    }

    fun pruneLocalPack(ctx: Context, include: Boolean = localPackEnabled(ctx)) =
        pruneOriginalBindings(ctx, LOCAL_PACK, include) { _, meta -> localPackFile(ctx, meta) != null }

    /** Register the same downloaded original for player, native and external downloaders. */
    @Synchronized
    fun bindAnissia(ctx: Context, key: Pair<String, Int>, track: SubtitleData): SubtitleData? {
        if (!anissiaEnabled(ctx)) return null
        val local = if (isAnissia(track.url)) localTrack(ctx, track.url) ?: return null else track
        if (!isAnissiaDownloadedSubtitle(ctx, local)) return null
        val fileName = Uri.parse(local.url).lastPathSegment ?: return null
        val file = freshAnissiaFile(ctx, fileName) ?: return null
        if (Uri.fromFile(file).toString() != local.url) return null
        val name = ANISSIA + file.name + ".srt"
        val meta = runCatching { JSONObject(index(ctx).getString(name, null) ?: "{}") }.getOrDefault(JSONObject())
        if (meta.optBoolean(key.toString())) {
            val row = runCatching { localTrack(ctx, LOCAL + name, meta) }.getOrNull()
                ?.copy(url = LOCAL + name, origin = SubtitleOrigin.URL)
            if (row != null) {
                val incoming = canonicalAnissiaLabel(local.nameSuffix)
                val old = row.nameSuffix
                val known = incoming.substringAfterLast(" · ") != "Unknown"
                val episode = Regex(""" · E\d+ · """)
                if (known && incoming != old && (old.substringAfterLast(" · ") == "Unknown" ||
                        episode.containsMatchIn(incoming) && !episode.containsMatchIn(old)))
                    return bindCached(ctx, key, name, local.copy(nameSuffix = incoming), meta)
                addToCache(key, listOf(row))
                return row
            }
        }
        return bindCached(ctx, key, name, local, meta)
    }

    @Synchronized
    fun unbindAnissia(ctx: Context, key: Pair<String, Int>, url: String) {
        if (!isAnissia(url)) return
        val name = url.removePrefix(LOCAL)
        val prefs = index(ctx)
        val meta = runCatching { JSONObject(prefs.getString(name, null) ?: "{}") }.getOrNull() ?: return
        meta.remove(key.toString())
        val edit = prefs.edit()
        if (meta.keys().asSequence().any { it.startsWith("(") && meta.optBoolean(it) })
            edit.putString(name, meta.toString())
        else edit.remove(name)
        edit.apply()
        cache(key)?.let { synchronized(it) { it.subtitleCache.removeAll { row -> row.url == url } } }
    }

    private fun anissiaFile(ctx: Context, name: String): File? =
        name.takeIf { it.startsWith(ANISSIA) && it.endsWith(".srt") }
            ?.removePrefix(ANISSIA)?.removeSuffix(".srt")?.let { freshAnissiaFile(ctx, it) }

    /** Same cache lifetime as the original file; no copies or TTL extension. */
    fun pruneAnissia(ctx: Context, include: Boolean = anissiaEnabled(ctx)) =
        pruneOriginalBindings(ctx, ANISSIA, include) { name, _ -> anissiaFile(ctx, name) != null }

    @Synchronized
    private fun pruneOriginalBindings(ctx: Context, prefix: String, include: Boolean,
                                      available: (String, JSONObject) -> Boolean) {
        val prefs = index(ctx)
        val valid = hashSetOf<String>()
        val edit = prefs.edit()
        var changed = false
        for ((name, raw) in prefs.all) {
            if (!name.startsWith(prefix)) continue
            val meta = runCatching { JSONObject(raw as String) }.getOrNull()
            if (meta == null || !available(name, meta)) {
                edit.remove(name); changed = true
            } else if (include) valid.add(LOCAL + name)
        }
        if (changed) edit.apply()
        val caches = synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache.values.toList() }
        for (cache in caches) synchronized(cache) {
            cache.subtitleCache.removeAll { it.url.startsWith(LOCAL + prefix) && it.url !in valid }
        }
    }

    fun hasAnissiaBinding(ctx: Context, key: Pair<String, Int>): Boolean =
        anissiaEnabled(ctx) && index(ctx).all.any { (name, raw) ->
            name.startsWith(ANISSIA) && runCatching {
                JSONObject(raw as String).optBoolean(key.toString()) && anissiaFile(ctx, name) != null
            }.getOrDefault(false)
        }

    fun registeredAnissia(ctx: Context, key: Pair<String, Int>): List<SubtitleData> =
        if (!anissiaEnabled(ctx)) emptyList() else registered(ctx, key, onlyAnissia = true)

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
                Unit
                edit.remove(name)
                changed = true
            } else if (include) valid.add(LOCAL + name)
        }
        if (changed) edit.apply()
        val caches = synchronized(RepoLinkGenerator.cache) { RepoLinkGenerator.cache.values.toList() }
        for (cache in caches) synchronized(cache) {
            cache.subtitleCache.removeAll {
                val remove = isEmbedded(it.url) && it.url !in valid
                if (remove) Unit
                remove
            }
        }
    }

    internal fun registered(ctx: Context, key: Pair<String, Int>, onlyAnissia: Boolean = false, onlyOnline: Boolean = false,
                           onlyLocalPack: Boolean = false): List<SubtitleData> {
        val original = embeddedEnabled(ctx)
        val translate = ElevateSubtitleTranslation.translationEnabled(ctx)
        val anissia = anissiaEnabled(ctx)
        val online = OnlineSubtitleResolver.enabled(ctx)
        val localPack = localPackEnabled(ctx)
        if (!original && !translate && !anissia && !online && !localPack) return emptyList()
        return index(ctx).all.mapNotNull { (name, raw) ->
            if (onlyAnissia && !name.startsWith(ANISSIA)) return@mapNotNull null
            if (onlyOnline && !name.startsWith(ONLINE)) return@mapNotNull null
            if (onlyLocalPack && !name.startsWith(LOCAL_PACK)) return@mapNotNull null
            val meta = runCatching { JSONObject(raw as String) }.getOrNull() ?: return@mapNotNull null
            if (!meta.optBoolean(key.toString())) return@mapNotNull null
            if (name.startsWith(ONLINE)) return@mapNotNull if (online) onlineRow(ctx,name,meta) else null
            if (name.startsWith(EMBEDDED)) {
                if (!original) return@mapNotNull null
            } else if (name.startsWith(ANISSIA)) {
                if (!anissia) return@mapNotNull null
            } else if (name.startsWith(LOCAL_PACK)) {
                if (!localPack) return@mapNotNull null
            } else if (!translate || !ElevateSubtitleTranslation.validConfig(meta.optString("config"))) return@mapNotNull null
            val row = localTrack(ctx, LOCAL + name, meta)?.copy(url = LOCAL + name, origin = SubtitleOrigin.URL)
            if (name.startsWith(EMBEDDED)) Unit
            row
        }
    }

    // Resolve synthetic URLs once at the common file boundary. All consumers
    // retain the existing per-feature cache validity and provider resolution.
    internal suspend fun resolveAliasFile(ctx: Context, url: String): File? {
        if (!isLocal(url)) return null
        val file = if (isOnline(url)) {
            val item = onlineInfo(ctx, url) ?: return null
            OnlineSubtitleResolver.resolve(ctx, item)
        } else {
            val row = localTrack(ctx, url) ?: return null
            File(java.net.URI(row.url))
        }
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun localTrack(ctx: Context, url: String, saved: JSONObject? = null): SubtitleData? {
        if (!isLocal(url)) return null
        val name = url.removePrefix(LOCAL)
        if (isAnissia(url) || isLocalPack(url)) {
            val anissia = isAnissia(url)
            if (anissia && !anissiaEnabled(ctx) || !anissia && !localPackEnabled(ctx)) return null
            val meta = saved ?: index(ctx).getString(name, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
            val file = (if (anissia) anissiaFile(ctx, name) else localPackFile(ctx, meta)) ?: return null
            val mime = SubtitleFormat.playbackMime(file)
            val suffix = meta.getString("suffix").let { if (anissia) canonicalAnissiaLabel(it) else it }
            val row = SubtitleData(meta.getString("target"), suffix, Uri.fromFile(file).toString(),
                SubtitleOrigin.DOWNLOADED_FILE, mime, emptyMap(), meta.optString("lang"))
            // Old local imports stored the filename as their language label.
            // Restore that label in memory only; keep the index and payload unchanged.
            return if (!anissia && (meta.isNull("lang") || row.languageCode.isNullOrBlank()))
                SubtitleLanguageNormalizer.localImportLanguage(row) else row
        }
        if (isEmbedded(url)) {
            if (!embeddedEnabled(ctx)) return null
            val meta = saved ?: index(ctx).getString(name, null)?.let { JSONObject(it) } ?: return null
            val file = embeddedFile(ctx, name, meta) ?: return null
            return SubtitleData(meta.getString("target"), meta.getString("suffix"), Uri.fromFile(file).toString(),
                SubtitleOrigin.DOWNLOADED_FILE, SubtitleFormat.playbackMime(file), emptyMap(), meta.optString("lang"))
        }
        if (!ElevateSubtitleTranslation.translationEnabled(ctx)) return null
        if (!ElevateSubtitleTranslation.isTranslationFileName(name)) return null
        val meta = saved ?: index(ctx).getString(name, null)?.let { JSONObject(it) } ?: return null
        if (!ElevateSubtitleTranslation.validConfig(meta.optString("config"))) return null
        val file = File(ctx.cacheDir, "elevate-gemini-subtitles/$name")
        val local = Uri.fromFile(file).toString()
        val marker = File(file.path + ".complete")
        if (!file.isFile || !marker.isFile || System.currentTimeMillis() - marker.lastModified() >= ElevateSubtitleTranslation.CACHE_TTL_MS) return null
        return SubtitleData(meta.getString("target"), meta.getString("suffix"), local,
            SubtitleOrigin.DOWNLOADED_FILE, SubtitleFormat.playbackMime(file), emptyMap(), meta.optString("lang"))
    }
}
