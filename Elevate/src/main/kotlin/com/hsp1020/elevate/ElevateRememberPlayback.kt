package com.hsp1020.elevate

import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.media3.common.Player
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoLive
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.IdentityHashMap

private typealias Identity = PlaybackSourceMemory.Identity
private typealias Remembered = PlaybackSourceMemory.Remembered
private typealias Preference = PlaybackSourceMemory.Preference
private typealias Match = PlaybackSourceMemory.Match

/** Profile-scoped native preferences; one record per media identity and kind.
 * SyncCS can transport these opaque records without calling Elevate.
 * The host SharedPreferences map is the sole authority (no stale RAM cache). */
internal object PlaybackSourceStore {
    private const val ROOT = "elevate_playback_memory"
    private const val MAX_RECORD_CHARS = 8192
    private const val CLOCK_SKEW_MS = 5 * 60 * 1000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val limits = mapOf(PlaybackSourceMemory.EPISODE_KIND to 1000,
        PlaybackSourceMemory.SERIES_KIND to 300,
        PlaybackSubtitleMemory.EPISODE_KIND to 1000,
        PlaybackSubtitleMemory.SERIES_KIND to 300)

    // Exclude the local account slot from the digest: SyncCS remaps only the
    // leading numeric namespace to the stable profile UUID.
    internal fun storageKey(kind: String, key: String): String? {
        if (kind !in limits) return null
        val account = key.substringBefore('\u0000').toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val media = key.substringAfter('\u0000', "")
        if (media.isBlank()) return null
        return "$account/$ROOT/$kind/${PlaybackSourceMemory.digest(media)}"
    }

    private fun record(raw: String?): JSONObject? = raw?.takeIf { it.length <= MAX_RECORD_CHARS }
        ?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun fresh(at: Long, now: Long): Boolean =
        at > 0 && at <= now + CLOCK_SKEW_MS && now - at < PlaybackSourceMemory.TTL

    suspend fun read(kind: String, key: String): Remembered? = readBody(kind, key)?.let(::decode)

    suspend fun readBody(kind: String, key: String): String? = withContext(Dispatchers.IO) {
        val path = storageKey(kind, key) ?: return@withContext null
        val prefs = CloudStreamApp.context?.getSharedPrefs() ?: return@withContext null
        val row = record(runCatching { prefs.getString(path, null) }.getOrNull())
            ?: return@withContext null
        if (!fresh(row.optLong("at"), System.currentTimeMillis())) return@withContext null
        row.optJSONObject("body")?.toString()
    }

    fun save(kind: String, key: String, value: Remembered) = saveBody(kind, key, encode(value))

    fun saveBody(kind: String, key: String, value: String) {
        val path = storageKey(kind, key) ?: return
        val prefs = CloudStreamApp.context?.getSharedPrefs() ?: return
        val account = path.substringBefore('/')
        // Do not write a stale player callback into another active profile.
        if (account != DataStoreHelper.currentAccount) return
        val raw = runCatching {
            JSONObject().put("at", System.currentTimeMillis()).put("body", JSONObject(value)).toString()
        }.getOrNull()?.takeIf { it.length <= MAX_RECORD_CHARS } ?: return
        try {
            val added = synchronized(prefs) {
                val newKey = !prefs.contains(path)
                // apply publishes the value immediately; Android writes it on its
                // existing background queue, so replay never waits for disk.
                prefs.edit().putString(path, raw).apply()
                newKey
            }
            if (added) scope.launch { prune(prefs, path.substringBeforeLast('/') + "/", limits.getValue(kind)) }
        } catch (error: Exception) {
            Log.w("ElevateSourceMemory", "Remembered preference write failed", error)
        }
    }

    // Only on a newly recorded item, never on the playback thread. Compare
    // against the live value before eviction so a restore or a newer selection
    // cannot be deleted by an older snapshot.
    private fun prune(prefs: android.content.SharedPreferences, prefix: String, limit: Int) {
        runCatching {
            val now = System.currentTimeMillis()
            val rows = prefs.all.mapNotNull { (key, value) ->
                if (!key.startsWith(prefix) || value !is String) null
                else Triple(key, value, record(value)?.optLong("at") ?: 0L)
            }
            val expired = rows.filterNot { fresh(it.third, now) }
            val excess = rows.filter { fresh(it.third, now) }
                .sortedWith(compareByDescending<Triple<String, String, Long>> { it.third }.thenBy { it.first })
                .drop(limit)
            if (expired.isEmpty() && excess.isEmpty()) return
            synchronized(prefs) {
                val editor = prefs.edit()
                for ((key, value, _) in expired + excess) {
                    if (prefs.getString(key, null) == value) editor.remove(key)
                }
                editor.apply()
            }
        }.onFailure { Log.w("ElevateSourceMemory", "Remembered preference quota check failed", it) }
    }

    private fun encode(value: Remembered): String = JSONObject().apply {
        val id = value.identity
        put("episode", value.episodeId)
        put("url", id.urlId); put("source", id.source)
        put("filename", id.filename); put("hash", id.infoHash); put("index", id.fileIdx)
        put("videoHash", id.videoHash); put("size", id.size); put("binge", id.bingeGroup)
        put("group", id.releaseGroup); put("resolution", id.resolution); put("quality", id.quality)
        put("codec", id.codec); put("generic", id.generic)
        put("displayFilename", id.displayFilename)
        put("sourceLabel", id.sourceLabel)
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
            string("codec"), j.optBoolean("generic", false),
            PlaybackSourceMemory.fileName(string("displayFilename")), hash("sourceLabel")))
    }.getOrNull()
}

/**
 * Intercept the registration of the two native initial-selection observers before
 * the fragment creates its view. A player window may attach after RESUMED, when
 * LiveData.observe immediately dispatches the cached links. Leaving this until
 * doOnAttach or onResume therefore misses the initial selection.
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
    private var restoreFields: (() -> Unit)? = null
    private var releaseViewObservers: (() -> Unit)? = null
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
    private var metadataReader: ((String, String) -> Map<String, String>?)? = null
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

    /**
     * Facade delegates all observers and values to the original LiveData. Only
     * native player observers in the current fragment/view lifecycle are wrapped.
     * The ViewModel's private MutableLiveData producers remain untouched.
     */
    private class SelectionLiveData<T>(
        private val backing: LiveData<T>,
        private val interceptOwner: (LifecycleOwner, Observer<in T>) -> Boolean,
        private val intercept: (T?, () -> Unit) -> Unit
    ) : LiveData<T>() {
        private data class Bound<T>(val owner: LifecycleOwner, val wrapper: Observer<T?>)
        private val wrapped = HashMap<Observer<in T>, Bound<T>>()

        override fun observe(owner: LifecycleOwner, observer: Observer<in T>) {
            if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED ||
                !interceptOwner(owner, observer)) {
                backing.observe(owner, observer)
                return
            }
            val previous = wrapped[observer]
            if (previous != null) {
                backing.observe(owner, previous.wrapper)
                return
            }
            @Suppress("UNCHECKED_CAST")
            val original = observer as Observer<T?>
            val wrapper = Observer<T?> { value -> intercept(value) { original.onChanged(value) } }
            wrapped[observer] = Bound(owner, wrapper)
            try { backing.observe(owner, wrapper) }
            catch (error: Exception) { wrapped.remove(observer); throw error }
        }

        override fun observeForever(observer: Observer<in T>) = backing.observeForever(observer)
        override fun removeObserver(observer: Observer<in T>) {
            val bound = wrapped.remove(observer)
            if (bound != null) backing.removeObserver(bound.wrapper) else backing.removeObserver(observer)
        }
        override fun removeObservers(owner: LifecycleOwner) {
            backing.removeObservers(owner)
            wrapped.entries.removeAll { it.value.owner === owner }
        }
        override fun getValue(): T? = backing.value
        override fun isInitialized(): Boolean = backing.isInitialized
        override fun hasObservers(): Boolean = backing.hasObservers()
        override fun hasActiveObservers(): Boolean = backing.hasActiveObservers()

        fun releaseDestroyedOwners() {
            wrapped.entries.removeAll { it.value.owner.lifecycle.currentState == Lifecycle.State.DESTROYED }
        }
    }

    private fun nativeOwner(owner: LifecycleOwner, observer: Observer<*>): Boolean {
        if (!enabled || observer.javaClass.classLoader !== GeneratorPlayer::class.java.classLoader) return false
        return owner === fragment || runCatching { fragment.viewLifecycleOwner === owner }.getOrDefault(false)
    }

    /** Called from onFragmentCreated, before GeneratorPlayer.onBindingCreated. */
    fun installBeforeView(): Boolean {
        if (installed) return true
        if (!enabled || fragment.view != null || active() == null || metadataMethod == null ||
            firstRenderField == null || runCatching { ElevateHostAccess.loadLink }.getOrNull() == null ||
            ElevateHostAccess.quality == null) return false
        val links = model.currentLinks
        val loading = model.loadingLinks
        val linksGate = SelectionLiveData(links, ::nativeOwner) { event, native ->
            if (event == null || !enabled) native() else onLinks(event, native)
        }
        val loadingGate = SelectionLiveData(loading, ::nativeOwner) { event, native ->
            if (event == null || !enabled) native() else onLoading(event, native)
        }
        var restore: (() -> Unit)? = null
        try {
            val cls = PlayerGeneratorViewModel::class.java
            val linksField = cls.getDeclaredField("currentLinks").apply { isAccessible = true }
            val loadingField = cls.getDeclaredField("loadingLinks").apply { isAccessible = true }
            restore = {
                runCatching { if (linksField.get(model) === linksGate) linksField.set(model, links) }
                runCatching { if (loadingField.get(model) === loadingGate) loadingField.set(model, loading) }
                Unit
            }
            linksField.set(model, linksGate)
            loadingField.set(model, loadingGate)
            check(model.currentLinks === linksGate && model.loadingLinks === loadingGate)
            restoreFields = restore
            releaseViewObservers = {
                linksGate.releaseDestroyedOwners(); loadingGate.releaseDestroyedOwners()
            }
            installed = true
            Log.i("ElevateSourceMemory", "BIND before_view=true")
            return true
        } catch (error: Exception) {
            runCatching { restore?.invoke() }
            enabled = false
            scope.cancel()
            Log.w("ElevateSourceMemory", "BIND unavailable: " + error.javaClass.simpleName)
            return false
        }
    }

    /** On rotation the model remains; the next view registers its own native observers. */
    fun viewDestroyed() {
        readJob?.cancel(); readJob = null
        target = null; preference = null; deferredLoading = null; deferredLinks = null
        frame = null; saved = null; autoSelected = null; errorMirror = null
        identities.clear(); metadataReader = null; nativeLoadingInstance = null; rememberedStart = false
        releaseViewObservers?.invoke()
    }

    private fun prepare(): Target? {
        val next = currentTarget()
        if (next == target) return next
        readJob?.cancel()
        deferredLoading = null; deferredLinks = null
        preference = null; autoSelected = null; errorMirror = null
        frame = null; saved = null
        identities.clear(); metadataReader = null; nativeLoadingInstance = null; rememberedStart = false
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
            Log.i("ElevateSourceMemory", "READ episode=${next.key.episode} file=${result.episode != null} series=${result.series != null}")
            val finish = deferredLoading
            val links = deferredLinks
            deferredLoading = null; deferredLinks = null
            if (finish != null) finish() else links?.invoke()
        }
        return next
    }

    private fun candidates(t: Target, p: Preference, early: Boolean = false): Pair<VideoLink, Match>? {
        val profile = runCatching { ElevateHostAccess.quality?.getInt(fragment) }.getOrNull() ?: return null
        val state = model.state
        if (state.instance != t.instance || currentTarget() != t) return null
        val entries = state.sortLinks(profile).filter { it.shouldUseLink && it.link !in state.erroredLinks }
        val choices = entries.mapNotNull { row -> row.link.first?.let { link ->
            row.link to (identities[link] ?: identity(t.key.api, link).also { identities[link] = it })
        } }
        val best = PlaybackSourceMemory.best(p, t.key.episode, choices.map { it.second }) ?: return null
        val choice = choices[best.first]
        if (early && !PlaybackSourceMemory.canStartEarly(p, t.key.episode, choice.second, best.second)) return null
        return choice.first to best.second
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
        if (!wasActive && active()?.get() == true) {
            autoSelected = ElevateHostAccess.currentLink(fragment)
            target?.let { Log.i("ElevateSourceMemory", "PICK episode=${it.key.episode} match=STOCK") }
        }
    }

    private fun onLinks(event: VideoLive<Set<VideoLink>>, native: () -> Unit) {
        if (!enabled || event.instance != model.state.instance) { native(); return }
        val t = prepare()
        if (t == null || active()?.get() != false) { native(); return }
        val p = preference
        // Cached links may arrive before the native Loading callback. If native
        // starts now, that callback releases the new player and starts it again.
        if (nativeLoadingInstance != t.instance) {
            suppressAutoStart(native)
            deferLinks(t, event, native)
            return
        }
        if (p != null && !p.exists) { rememberInitial(native); return }
        // Remembered identity is independent of the stock auto-skip threshold.
        // Visible/usable and unfailed sources remain the only candidates.
        val winner = p?.let { runCatching { candidates(t, it, early = true) }.getOrNull() }
        suppressAutoStart(native)
        if (winner != null && start(t, winner.first, winner.second)) return
        if (p == null) deferLinks(t, event, native)
    }

    private fun deferLinks(t: Target, event: VideoLive<Set<VideoLink>>, native: () -> Unit) {
        deferredLinks = {
            if (currentTarget() == t && active()?.get() == false) onLinks(event, native)
        }
    }

    private fun onLoading(event: VideoLive<Resource<Unit>>, native: () -> Unit) {
        if (!enabled || event.instance != model.state.instance) { native(); return }
        val t = prepare()
        if (event.value is Resource.Loading) {
            native()
            nativeLoadingInstance = event.instance
            if (preference != null) {
                val pending = deferredLinks
                deferredLinks = null
                pending?.invoke()
            }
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
        deferredLinks = null
        if (winner != null && start(t, winner.first, winner.second)) native()
        else rememberInitial(native)
    }

    private fun start(t: Target, link: VideoLink, match: Match): Boolean {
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
        Log.i("ElevateSourceMemory", "PICK episode=${t.key.episode} match=$match")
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
        val automatic = pending.link == autoSelected || pending.link == errorMirror
        val explicit = !automatic && (saved?.first == t || autoSelected != null)
        if (explicit) rememberedStart = false
        saved = t to pending.link
        PlaybackSourceStore.save(PlaybackSourceMemory.EPISODE_KIND, t.key.episodeKey, value)
        // Remember what actually rendered, including a successful automatic mirror.
        // A failed launch without a rendered first frame never reaches this store.
        val updateSeries = t.key.series
        Log.i("ElevateSourceMemory", "SAVE episode=${t.key.episode} explicit=$explicit series=$updateSeries")
        if (updateSeries) {
            PlaybackSourceStore.save(PlaybackSourceMemory.SERIES_KIND, t.key.seriesKey, value)
        }
    }

    fun disable() {
        if (!enabled) return
        enabled = false
        runCatching { restoreFields?.invoke() }
        restoreFields = null
        releaseViewObservers?.invoke()
        releaseViewObservers = null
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
        val reader = metadataReader ?: ElevateHostAccess.playbackMetadataReader().also { metadataReader = it }
        val metadata = reader(link.url, link.name)
        fun field(key: String) = metadata?.get(key)?.takeIf { it.length <= 1024 }
        val descriptionFile = ExternalDownloads.filenameInDescription(link.name)
        val displayed = PlaybackSourceMemory.namedFile(descriptionFile)
        // Validate each fallback independently; an unusable behaviorHints filename
        // must not mask the real filename in the source description. Generic names
        // remain available to the existing final-list fallback, not early playback.
        val filenames = listOfNotNull(
            PlaybackSourceMemory.fileName(field("filename")),
            PlaybackSourceMemory.fileName(descriptionFile),
            PlaybackSourceMemory.fileName(ExternalDownloads.filenameInUrl(link.url))
        )
        val filename = filenames.firstOrNull { PlaybackSourceMemory.namedFile(it) != null }
            ?: filenames.firstOrNull()
        val n = PlaybackSourceMemory::normalized
        val source = PlaybackSourceMemory.digest("$api\u0000${link.source}\u0000${field("addon").orEmpty()}\u0000${field("service").orEmpty()}")
        val group = PlaybackSourceMemory.releaseGroup(field("releaseGroup"), displayed ?: filename)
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
        val magnet = PlaybackSourceMemory.magnetIdentity(link.url)
        val providedHash = PlaybackSourceMemory.infoHash(field("infoHash"))
        val hash = magnet.infoHash ?: providedHash
        val index = magnet.fileIdx ?: field("fileIdx")?.toIntOrNull()?.takeIf {
            it >= 0 && (magnet.infoHash == null || providedHash == null || magnet.infoHash == providedHash)
        }
        val videoHash = PlaybackSourceMemory.videoHash(field("videoHash"))
        val generic = PlaybackSourceMemory.genericSource(filename, displayed, hash, index, videoHash, group)
        return Identity(PlaybackSourceMemory.digest(link.url), source, filename,
            hash, index, videoHash,
            field("videoSize")?.toLongOrNull()?.takeIf { it > 0 },
            field("bingeGroup")?.takeIf { it.isNotBlank() }?.let(PlaybackSourceMemory::digest),
            group, resolution, quality, codec, generic, displayed,
            if (generic) PlaybackSourceMemory.sourceLabel(link.name) else null)
    }
}
