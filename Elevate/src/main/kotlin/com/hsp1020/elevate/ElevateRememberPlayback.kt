package com.hsp1020.elevate

import android.util.Log
import androidx.core.view.doOnAttach
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.media3.common.Player
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.IdentityHashMap

private typealias Identity = PlaybackSourceMemory.Identity
private typealias Remembered = PlaybackSourceMemory.Remembered
private typealias Preference = PlaybackSourceMemory.Preference
private typealias Match = PlaybackSourceMemory.Match

/** Same on-disk infrastructure as subtitles; transient URLs are never persisted. */
private object PlaybackSourceStore {
    private data class Entry(val value: Remembered, val at: Long)
    private val ram = object : LinkedHashMap<Pair<String, String>, Entry>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Entry>?) = size > 128
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = Mutex()

    private fun fresh(entry: Entry?) = entry?.takeIf {
        val age = System.currentTimeMillis() - it.at
        age in 0 until PlaybackSourceMemory.TTL
    }?.value

    suspend fun read(kind: String, key: String): Remembered? {
        val cacheKey = kind to key
        synchronized(ram) { fresh(ram[cacheKey]) }?.let { return it }
        val disk = ElevateMetadataDiskCache.read(kind, key)
        val decoded = disk?.let { decode(it.body)?.let { value -> Entry(value, it.at) } }
        return synchronized(ram) {
            fresh(ram[cacheKey]) ?: fresh(decoded)?.also { ram[cacheKey] = decoded!! }
        }
    }

    fun save(kind: String, key: String, value: Remembered) {
        val cacheKey = kind to key
        val entry = Entry(value, System.currentTimeMillis())
        synchronized(ram) { ram[cacheKey] = entry }
        scope.launch {
            writes.withLock {
                val newest = synchronized(ram) { ram[cacheKey] }
                if (newest != null && newest !== entry && newest.at >= entry.at) return@withLock
                ElevateMetadataDiskCache.write(kind, key, encode(value), PlaybackSourceMemory.TTL, entry.at)
            }
        }
    }

    private fun encode(value: Remembered): String = JSONObject().apply {
        val id = value.identity
        put("episode", value.episodeId)
        put("url", id.urlId); put("source", id.source)
        put("filename", id.filename); put("hash", id.infoHash); put("index", id.fileIdx)
        put("videoHash", id.videoHash); put("size", id.size); put("binge", id.bingeGroup)
        put("group", id.releaseGroup); put("resolution", id.resolution); put("quality", id.quality)
        put("codec", id.codec); put("generic", id.generic)
    }.toString()

    private fun decode(body: String): Remembered? = runCatching {
        val j = JSONObject(body)
        fun string(key: String) = j.optString(key, "").takeIf { it.isNotBlank() && it.length <= 512 }
        fun hash(key: String) = string(key)?.takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } }
        Remembered(j.getInt("episode"), Identity(hash("url") ?: return null, hash("source") ?: return null,
            PlaybackSourceMemory.fileName(string("filename")),
            PlaybackSourceMemory.infoHash(string("hash")),
            j.optInt("index", -1).takeIf { it >= 0 },
            PlaybackSourceMemory.videoHash(string("videoHash")),
            j.optLong("size", -1).takeIf { it > 0 },
            hash("binge"), string("group"), string("resolution"), string("quality"),
            string("codec"), j.optBoolean("generic", false)))
    }.getOrNull()
}

/**
 * Wrap only the two existing native initial-selection observers. No new observation
 * of playback positions and no global priority changes. If the host ABI or observer
 * ownership cannot be established before STARTED, leave the host untouched.
 */
internal class ElevateRememberPlayback(
    private val fragment: GeneratorPlayer,
    private val model: PlayerGeneratorViewModel
) {
    private data class Key(val account: String, val api: String, val parent: Int, val episode: Int, val series: Boolean) {
        val episodeKey get() = "$account\u0000$api\u0000$parent\u0000$episode"
        val seriesKey get() = "$account\u0000$api\u0000$parent"
    }
    private data class Target(val instance: Int, val key: Key)
    private data class Frame(val target: Target, val link: VideoLink, val media: Player)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var enabled = true
    private var installed = false
    private var attachScheduled = false
    private var target: Target? = null
    private var preference: Preference? = null
    private var readJob: Job? = null
    private var deferredLoading: (() -> Unit)? = null
    private var deferredLinks: (() -> Unit)? = null
    private var autoSelected: VideoLink? = null
    private var errorMirror: VideoLink? = null
    private var frame: Frame? = null
    private var saved: Pair<Target, VideoLink>? = null
    private val identities = IdentityHashMap<ExtractorLink, Identity>()
    private var nativeLoadingInstance: Int? = null
    private var rememberedStart = false
    private var errorDepth = 0

    private val activeField = runCatching {
        GeneratorPlayer::class.java.getDeclaredField("isPlayerActive").apply { isAccessible = true }
    }.getOrNull()
    private val metadataMethod = runCatching {
        GeneratorPlayer::class.java.getDeclaredMethod("showPlayerMetadata").apply { isAccessible = true }
    }.getOrNull()
    private val firstRenderField = runCatching {
        CS3IPlayer::class.java.getDeclaredField("hasUsedFirstRender").apply { isAccessible = true }
    }.getOrNull()

    private fun active() = runCatching { activeField?.get(fragment) as? AtomicBoolean }.getOrNull()

    private fun currentTarget(): Target? {
        val state = model.state
        val episode = state.generatorState?.meta as? ResultEpisode ?: return null
        if (episode.tvType != TvType.Movie && episode.tvType != TvType.AnimeMovie &&
            !episode.tvType.isEpisodeBased()) return null
        if (episode.apiName.isBlank()) return null
        return Target(state.instance, Key(DataStoreHelper.currentAccount, episode.apiName,
            episode.parentId, episode.id, episode.tvType.isEpisodeBased()))
    }

    fun attach() {
        if (!enabled || attachScheduled || installed || active() == null || metadataMethod == null ||
            firstRenderField == null || runCatching { ElevateHostAccess.loadLink }.getOrNull() == null ||
            ElevateHostAccess.quality == null) return
        val view = fragment.view ?: return
        attachScheduled = true
        view.doOnAttach {
            if (!enabled || fragment.view !== view) return@doOnAttach
            install()
        }
    }

    private fun install() {
        val owner = runCatching { fragment.viewLifecycleOwner }.getOrNull() ?: return
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val links = nativeObserver(model.currentLinks, owner) ?: return
        val loading = nativeObserver(model.loadingLinks, owner) ?: return
        // Both are discovered before touching either. Use the normal LiveData API
        // so observer versions, lifecycle disposal and callback order remain valid.
        val first = Observer<VideoLive<Set<VideoLink>>?> { event ->
            if (event == null || !enabled) links.onChanged(event)
            else onLinks(event) { links.onChanged(event) }
        }
        val second = Observer<VideoLive<Resource<Unit>>?> { event ->
            if (event == null || !enabled) loading.onChanged(event)
            else onLoading(event) { loading.onChanged(event) }
        }
        try {
            model.currentLinks.removeObserver(links)
            model.loadingLinks.removeObserver(loading)
            model.loadingLinks.observe(owner, second)
            model.currentLinks.observe(owner, first)
            installed = true
        } catch (e: Exception) {
            enabled = false
            runCatching {
                model.currentLinks.removeObserver(first)
                model.loadingLinks.removeObserver(second)
                model.loadingLinks.observe(owner, loading)
                model.currentLinks.observe(owner, links)
            }
            Log.w("ElevateSourceMemory", "Native observer binding unavailable: " + e.javaClass.simpleName)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> nativeObserver(live: LiveData<T>, owner: LifecycleOwner): Observer<T?>? = runCatching {
        val field = LiveData::class.java.getDeclaredField("mObservers").apply { isAccessible = true }
        val entries = field.get(live) as? Iterable<*> ?: return null
        val matches = entries.mapNotNull { value ->
            val entry = value as? Map.Entry<*, *> ?: return@mapNotNull null
            val wrapper = entry.value ?: return@mapNotNull null
            val boundOwner = runCatching {
                wrapper.javaClass.getDeclaredField("mOwner").apply { isAccessible = true }.get(wrapper)
            }.getOrNull()
            if (boundOwner === owner) entry.key as? Observer<T?> else null
        }
        matches.singleOrNull()
    }.getOrNull()

    private fun prepare(): Target? {
        val next = currentTarget()
        if (next == target) return next
        readJob?.cancel()
        deferredLoading = null; deferredLinks = null
        preference = null; autoSelected = null; errorMirror = null
        frame = null; saved = null
        identities.clear(); nativeLoadingInstance = null; rememberedStart = false
        target = next
        if (next != null) readJob = scope.launch {
            val key = next.key
            val result = try {
                supervisorScope {
                    val episode = async { PlaybackSourceStore.read(PlaybackSourceMemory.EPISODE_KIND, key.episodeKey) }
                    val series = async { if (key.series) PlaybackSourceStore.read(PlaybackSourceMemory.SERIES_KIND, key.seriesKey) else null }
                    Preference(episode.await(), series.await())
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { Preference(null, null) }
            if (!enabled || target != next || currentTarget() != next) return@launch
            preference = result
            val finish = deferredLoading
            val links = deferredLinks
            deferredLoading = null; deferredLinks = null
            if (finish != null) finish() else links?.invoke()
        }
        return next
    }

    private fun candidates(t: Target, p: Preference): Pair<VideoLink, Match>? {
        val profile = runCatching { ElevateHostAccess.quality?.getInt(fragment) }.getOrNull() ?: return null
        val state = model.state
        if (state.instance != t.instance || currentTarget() != t) return null
        val entries = state.sortLinks(profile).filter { it.shouldUseLink && it.link !in state.erroredLinks }
        val choices = entries.mapNotNull { row -> row.link.first?.let { link ->
            row.link to (identities[link] ?: identity(t.key.api, link).also { identities[link] = it })
        } }
        val best = PlaybackSourceMemory.best(p, t.key.episode, choices.map { it.second }) ?: return null
        return choices[best.first].first to best.second
    }

    private fun isAutoSkip(): Boolean {
        val profile = runCatching { ElevateHostAccess.quality?.getInt(fragment) }.getOrNull() ?: return false
        return model.state.links.any {
            QualityDataHelper.getLinkPriority(profile, it.first) >= QualityDataHelper.AUTO_SKIP_PRIORITY
        }
    }

    private fun suppressAutoStart(native: () -> Unit) {
        val gate = active()
        if (gate == null || !gate.compareAndSet(false, true)) { native(); return }
        // Native currentLinks only reads this flag to decide whether to fast-start;
        // its other UI updates still execute. Never hold it across an async boundary.
        try { native() } finally { gate.set(false) }
    }

    private fun rememberInitial(native: () -> Unit) {
        val wasActive = active()?.get() == true
        native()
        if (!wasActive && active()?.get() == true) autoSelected = ElevateHostAccess.currentLink(fragment)
    }

    private fun onLinks(event: VideoLive<Set<VideoLink>>, native: () -> Unit) {
        if (!enabled || event.instance != model.state.instance) { native(); return }
        val t = prepare()
        if (t == null || active()?.get() != false) { native(); return }
        val p = preference
        if (p != null && !p.exists) { rememberInitial(native); return }
        val canStart = runCatching { isAutoSkip() }.getOrDefault(false)
        val winner = if (canStart && nativeLoadingInstance == t.instance)
            p?.let { runCatching { candidates(t, it) }.getOrNull() } else null
        suppressAutoStart(native)
        if (winner != null && winner.second.early &&
            (p?.episode == null || winner.second == Match.EXACT) &&
            start(t, winner.first)) return
        if (p == null && canStart) deferredLinks = {
            if (currentTarget() == t && active()?.get() == false) onLinks(event, native)
        }
    }

    private fun onLoading(event: VideoLive<Resource<Unit>>, native: () -> Unit) {
        if (!enabled || event.instance != model.state.instance) { native(); return }
        val t = prepare()
        if (event.value is Resource.Loading) {
            native()
            nativeLoadingInstance = event.instance
            return
        }
        if (t == null || active()?.get() != false) { native(); return }
        val p = preference
        if (p == null) {
            deferredLoading = {
                if (currentTarget() == t) onLoading(event, native)
            }
            return
        }
        val winner = runCatching { candidates(t, p) }.getOrNull()
        if (winner != null && start(t, winner.first)) native()
        else rememberInitial(native)
    }

    private fun start(t: Target, link: VideoLink): Boolean {
        if (!enabled || currentTarget() != t || link !in model.state.links) return false
        val gate = active() ?: return false
        if (!gate.compareAndSet(false, true)) return false
        autoSelected = link
        rememberedStart = true
        try {
            // Exactly the two stock calls made by GeneratorPlayer.startPlayer().
            // No player recreation, forced seek or second source load.
            ElevateHostAccess.loadLink.invoke(fragment, link, false)
        } catch (error: Exception) {
            Log.w("ElevateSourceMemory", "Initial selection failed: " + error.javaClass.simpleName)
            if (ElevateHostAccess.currentLink(fragment) == null) {
                autoSelected = null; rememberedStart = false; gate.set(false)
                return false
            }
        }
        runCatching { metadataMethod?.invoke(fragment) }
        return true
    }

    fun playerUpdated(media: Any?) {
        if (!enabled || !installed) return
        val t = currentTarget()
        val link = ElevateHostAccess.currentLink(fragment)
        frame = if (t != null && link?.first != null && media is Player) Frame(t, link, media) else null
    }

    fun beforePlayerError() { errorDepth++ }

    fun afterPlayerError(previous: VideoLink?) {
        errorDepth = (errorDepth - 1).coerceAtLeast(0)
        val current = ElevateHostAccess.currentLink(fragment)
        if (current != null && current != previous) errorMirror = current
    }

    /** The remembered link can be below the stock first source. During the native
     * error->nextMirror call only, allow stock to try all remaining unfailed links.
     * Keep the original public sort cache and UI order unchanged. */
    fun <T> withNativeMirrorOrder(native: () -> T): T {
        if (!enabled || errorDepth == 0 || !rememberedStart) return native()
        val current = ElevateHostAccess.currentLink(fragment) ?: return native()
        val state = model.state
        val profile = runCatching { ElevateHostAccess.quality?.getInt(fragment) }.getOrNull() ?: return native()
        val sorted = state.sortLinks(profile)
        val row = sorted.firstOrNull { it.link == current } ?: return native()
        val promoted = listOf(row) + sorted.filter { it.link != current && it.link !in state.erroredLinks }
        @Suppress("UNCHECKED_CAST")
        val cache = runCatching {
            state.javaClass.getDeclaredField("sortedLinks").apply { isAccessible = true }
                .get(state) as? MutableMap<Int, List<com.lagradost.cloudstream3.ui.player.DisplayLink>>
        }.getOrNull() ?: return native()
        if (model.state !== state) return native()
        if (runCatching { cache[profile] = promoted }.isFailure) return native()
        try { return native() } finally {
            runCatching { if (cache[profile] === promoted) cache[profile] = sorted }
        }
    }

    fun rendered() {
        if (!enabled || !installed) return
        val pending = frame ?: return
        if (currentTarget() != pending.target || fragment.playerView?.player !== pending.media ||
            ElevateHostAccess.currentLink(fragment) != pending.link) return
        if (pending.media.playbackState != Player.STATE_READY || runCatching {
                firstRenderField?.getBoolean(fragment.player)
            }.getOrNull() != true) return
        frame = null
        val t = pending.target
        if (saved == (t to pending.link)) return
        val link = pending.link.first ?: return
        val value = runCatching { Remembered(t.key.episode, identity(t.key.api, link)) }.getOrNull() ?: return
        val previous = preference
        val automatic = pending.link == autoSelected || pending.link == errorMirror
        val explicit = !automatic && (saved?.first == t || autoSelected != null)
        if (explicit) rememberedStart = false
        saved = t to pending.link
        PlaybackSourceStore.save(PlaybackSourceMemory.EPISODE_KIND, t.key.episodeKey, value)
        if (t.key.series && (explicit || (previous?.series == null && previous != null))) {
            PlaybackSourceStore.save(PlaybackSourceMemory.SERIES_KIND, t.key.seriesKey, value)
        }
    }

    fun disable() {
        if (!enabled) return
        enabled = false
        readJob?.cancel()
        val finish = deferredLoading
        val links = deferredLinks
        preference = Preference(null, null)
        deferredLoading = null; deferredLinks = null; frame = null
        // Deferred closures route back through onLoading/onLinks. They now forward
        // the native result without selection. Lifecycle removes the pass-through
        // observers with the view; re-registering would replay the latest value.
        if (runCatching { fragment.viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }.getOrDefault(false)) {
            if (finish != null) finish() else links?.invoke()
        }
        scope.cancel()
    }

    private fun identity(api: String, link: ExtractorLink): Identity {
        val stremio = ElevateHostAccess.isStremio(api)
        val metadata = if (stremio) ElevateHostAccess.stremioMap("streamIdentityByLink")
            ?.get(link.url + "\u0000" + link.name) as? Map<*, *> else null
        fun field(key: String) = (metadata?.get(key) as? String)?.takeIf { it.length <= 1024 }
        val filename = PlaybackSourceMemory.fileName(field("filename") ?: ExternalDownloads.stremioFilename(link)
            ?: ExternalDownloads.filenameInDescription(link.name) ?: ExternalDownloads.filenameInUrl(link.url))
        val n = PlaybackSourceMemory::normalized
        val source = PlaybackSourceMemory.digest("$api\u0000${link.source}\u0000${field("addon").orEmpty()}\u0000${field("service").orEmpty()}")
        val group = PlaybackSourceMemory.releaseGroup(field("releaseGroup"), filename)
        val resolution = n(field("resolution"))?.let { if (it == "4k") "2160p" else it }
            ?: link.quality.takeIf { it != Qualities.Unknown.value && it > 0 && it <= 4320 }?.toString()?.plus("p")
        val quality = n(field("quality"))
        val rawCodec = n(field("encode")) ?: filename?.let {
            Regex("(?i)(?:x26[45]|h[ .]?26[45]|hevc|av1)").find(it)?.value?.lowercase(java.util.Locale.ROOT)
        }
        val codec = when (rawCodec?.replace(".", "")?.replace(" ", "")) {
            "x265", "h265", "hevc" -> "hevc"
            "x264", "h264", "avc" -> "avc"
            else -> rawCodec
        }
        return Identity(PlaybackSourceMemory.digest(link.url), source, filename,
            PlaybackSourceMemory.infoHash(field("infoHash")),
            field("fileIdx")?.toIntOrNull()?.takeIf { it >= 0 },
            PlaybackSourceMemory.videoHash(field("videoHash")),
            field("videoSize")?.toLongOrNull()?.takeIf { it > 0 },
            field("bingeGroup")?.takeIf { it.isNotBlank() }?.let(PlaybackSourceMemory::digest),
            group, resolution, quality, codec, !stremio && filename == null && group == null)
    }
}
