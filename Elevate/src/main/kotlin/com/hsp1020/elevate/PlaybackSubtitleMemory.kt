package com.hsp1020.elevate

import android.content.Context
import androidx.media3.common.Player
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.*
import org.json.JSONObject

/** A subtitle preference is independent of the chosen video's successful-write lifecycle.
 * Both records use the existing playback store, media keys, eviction and TTL. */
internal object PlaybackSubtitleMemory {
    const val EPISODE_KIND = "playback_subtitle_episode"
    const val SERIES_KIND = "playback_subtitle_series"

    data class Row(val type: String, val exact: String, val family: String?,
                   val language: String?, val video: String?, val flags: String? = null, val manual: Boolean = false) {
        fun encode() = JSONObject().put("type", type).put("exact", exact).put("family", family)
            .put("language", language).put("video", video).put("flags", flags).put("manual", manual).toString()
        companion object {
            fun decode(body: String): Row? = runCatching {
                val json = JSONObject(body)
                fun value(key: String) = json.optString(key, "").takeIf { !json.isNull(key) && it.isNotBlank() }
                Row(value("type") ?: return null, value("exact") ?: return null,
                    value("family"), value("language"), value("video"), value("flags"), json.optBoolean("manual"))
            }.getOrNull()
        }
    }

    val off = Row("off", "off", null, null, null)

    /** Exact URLs or IDs are hashes only. No tokens, authentication headers or subtitle text on disk. */
    private fun digest(vararg parts: String?) =
        PlaybackSourceMemory.digest(parts.joinToString("\u0000") { it.orEmpty() })

    // Release labels must show more evidence than a language name, episode number or positional index.
    private fun label(raw: String?): String? = PlaybackSourceMemory.normalized(raw)
        ?.takeIf { it.length >= 3 && it.any(Char::isLetter) &&
            !it.matches(Regex("(?i)(?:unknown|default|subtitle|subtitles|track|auto|none|[a-z]{2,3})[ ._-]*\\d*")) }

    private fun videoIdentity(player: GeneratorPlayer): String? {
        val link = ElevateHostAccess.currentLink(player)?.first ?: return null
        val meta = runCatching { ElevateHostAccess.playbackMetadataReader()(link.url, link.name) }.getOrNull()
        return meta?.get("videoHash")?.let(PlaybackSourceMemory::videoHash)?.let { digest(it) }
            ?: meta?.get("infoHash")?.let(PlaybackSourceMemory::infoHash)?.let { hash ->
                meta?.get("fileIdx")?.toIntOrNull()?.takeIf { it >= 0 }?.let { digest(hash, it.toString()) }
            } ?: digest(link.url)
    }

    private class IdentityBatch(player: GeneratorPlayer) {
        val tracks by lazy { SubtitleLanguageNormalizer.textTracks(player.playerView?.player?.currentTracks) }
        val video by lazy { videoIdentity(player) }
    }

    fun identity(ctx: Context, player: GeneratorPlayer, sub: SubtitleData): Row? =
        identity(ctx, sub, IdentityBatch(player), null)

    private fun identity(ctx: Context, sub: SubtitleData, batch: IdentityBatch, expectedType: String?): Row? {
        fun accepts(type: String) = expectedType == null || expectedType == type
        val lang by lazy { SubtitleLanguageNormalizer.languageTag(sub) }
        val track by lazy { batch.tracks[sub.url] ?: batch.tracks[sub.getId()] }
        val format by lazy { track?.let { (group, i) -> group.getTrackFormat(i) } }
        val flags by lazy {
            val (sdh, forced) = SubtitleLanguageNormalizer.embeddedFlags(format, "${sub.originalName} ${sub.nameSuffix}")
            "${sdh}:${forced}"
        }
        if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) {
            if (!accepts("embedded")) return null
            val video = batch.video ?: return null
            val id = format?.id ?: sub.url
            return Row("embedded", digest(video, id, lang, flags), lang?.let { digest(it, flags) },
                lang, video, flags)
        }
        if (expectedType == "embedded") return null
        if (isAnissiaDownloadedSubtitle(ctx, sub)) {
            if (!accepts("anissia")) return null
            val maker = canonicalAnissiaLabel(sub.nameSuffix).split(" · ").lastOrNull()?.let(::label)
            val original = if (ElevateSubtitleCacheHook.isAnissia(sub.url)) ElevateSubtitleCacheHook.localTrack(ctx, sub.url)?.url ?: sub.url else sub.url
            return Row("anissia", digest(original.substringAfterLast('/')), maker?.let { digest(it, lang) }, lang, null, flags)
        }
        if (expectedType == "anissia") return null
        if (ElevateSubtitleCacheHook.isOnline(sub.url)) {
            if (!accepts("online")) return null
            val item = ElevateSubtitleCacheHook.onlineInfo(ctx, sub.url) ?: return null
            val release = label(item.release)?.replace(Regex("(?i)\\bs?\\d{1,2}[ ._-]*e\\d{1,3}\\b|\\b(?:ep|episode)[ ._-]*\\d{1,3}\\b"), "")
            return Row("online", digest(item.provider, item.data, item.season?.toString(), item.episode?.toString(), lang),
                release?.takeIf { it.isNotBlank() }?.let { digest(item.provider, it, lang, flags) }, lang, null, flags)
        }
        if (expectedType == "online") return null
        val local = ElevateSubtitleCacheHook.isLocal(sub.url) || sub.origin == SubtitleOrigin.DOWNLOADED_FILE
        if ((expectedType == "local" && !local) || (expectedType == "external" && local)) return null
        val translation = ElevateSubtitleCacheHook.rememberedTranslationConfig(ctx, sub.url)
        if (translation != null) {
            if (!accepts("translation")) return null
            val cacheName = if (ElevateSubtitleCacheHook.isLocal(sub.url)) sub.url.substringAfterLast('/')
                else runCatching { java.net.URI(sub.url).path.substringAfterLast('/') }.getOrNull()
            return Row("translation", digest(cacheName ?: sub.url, translation, lang),
                lang?.let { digest(translation, it) }, lang, null, flags)
        }
        if (local) {
            if (!accepts("local")) return null
            // A local/translated file belongs to this episode. Never select a previous episode's file.
            return Row("local", digest(sub.url), null, lang, null, flags)
        }
        if (!accepts("external")) return null
        val host = runCatching { java.net.URI(sub.url).host }.getOrNull()
        val suffix = label(sub.nameSuffix)?.takeUnless { it == label(sub.originalName) ||
            SubtitleLanguageNormalizer.normalizeLanguageCode(it) != null }
        // A generic addon may expose distinct named releases. Bare URL/language/index
        // offers exact matching only; no speculative same-language cross-episode choice.
        val family = if (host != null && suffix != null) digest(host.lowercase(java.util.Locale.ROOT), suffix, lang, flags) else null
        return Row("external", digest(sub.url), family, lang, null, flags)
    }

    fun candidates(ctx: Context, player: GeneratorPlayer, subtitles: Iterable<SubtitleData>,
                   saved: Row, sameEpisode: Boolean): List<Pair<SubtitleData, Row>> {
        if (!sameEpisode && saved.family == null) return emptyList()
        val batch = IdentityBatch(player)
        // Exact local/external IDs are URL digests, irrespective of the language label.
        // These types never use a weaker family match within the same episode.
        val exactUrlOnly = sameEpisode && (saved.type == "local" || saved.type == "external")
        return subtitles.asSequence()
            .filter { (it.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO) == (saved.type == "embedded") }
            .filter { !exactUrlOnly || digest(it.url) == saved.exact }
            .mapNotNull { sub -> identity(ctx, sub, batch, saved.type)?.let { sub to it } }
            .distinctBy { (sub, row) -> sub.url to row }
            .toList()
    }

    /** Ambiguous matches never override the native ranking. */
    fun <T> choose(saved: Row, sameEpisode: Boolean, candidates: List<Pair<T, Row>>): T? {
        if (saved.type == "off") return null
        val exact = if (sameEpisode) candidates.filter { (_, row) -> row.type == saved.type && row.exact == saved.exact } else emptyList()
        if (exact.isNotEmpty()) return exact.singleOrNull()?.first
        if (saved.family == null) return null
        // Embedded IDs are only valid for the same physical file; across releases
        // match the language+forced/SDH identity only if unique. Other files must
        // never use a weaker family match within the same episode.
        if (sameEpisode && saved.type != "embedded") return null
        return candidates.filter { (_, row) -> row.type == saved.type && row.family == saved.family &&
            row.language == saved.language && row.flags == saved.flags &&
            (!sameEpisode || row.video != saved.video) }.singleOrNull()?.first
    }
}

/** Owned by the existing subtitle controller; called from current track/list/render events. */
internal class RememberSubtitleSession(private val scope: CoroutineScope) {
    private data class Key(val account: String, val api: String, val parent: Int, val episode: Int, val series: Boolean) {
        val episodeKey get() = "$account\u0000$api\u0000$parent\u0000$episode"
        val seriesKey get() = "$account\u0000$api\u0000$parent"
    }
    private data class Target(val player: GeneratorPlayer, val instance: Int, val key: Key)
    private var target: Target? = null
    private var loaded = false
    private var read: Job? = null
    private var preference: PlaybackSubtitleMemory.Row? = null
    private var sameEpisode = false
    private var explicit = false
    private var pending: SubtitleData? = null
    private var requestedOff = false
    private var restoring: String? = null
    private var prior: SubtitleData? = null
    private val attempted = mutableSetOf<String>()
    private var source: String? = null
    private var confirmed: Pair<String?, String?>? = null
    private var waitingLogged = false

    private fun sourceKey(player: GeneratorPlayer) = ElevateHostAccess.currentLink(player)?.first?.let {
        PlaybackSourceMemory.digest(it.url + "\u0000" + it.name)
    }

    private fun key(player: GeneratorPlayer, vm: PlayerGeneratorViewModel): Target? {
        val ctx = player.context ?: return null
        if (!ElevateFeaturePrefs.enabled(ctx, ElevateFeature.REMEMBER_PLAYBACK_SOURCE)) return null
        val ep = vm.state.generatorState?.meta as? ResultEpisode ?: return null
        if (ep.tvType != TvType.Movie && ep.tvType != TvType.AnimeMovie && !ep.tvType.isEpisodeBased()) return null
        if (ep.apiName.isBlank()) return null
        return Target(player, vm.state.instance, Key(DataStoreHelper.currentAccount, ep.apiName,
            ep.parentId, ep.id, ep.tvType.isEpisodeBased()))
    }

    private fun reset(next: Target?) {
        read?.cancel(); read = null
        target = next; loaded = false; preference = null; sameEpisode = false
        explicit = false; pending = null; requestedOff = false; restoring = null; prior = null; attempted.clear(); source = null; confirmed = null; waitingLogged = false
    }

    fun clear() = reset(null)

    fun explicit(player: GeneratorPlayer, vm: PlayerGeneratorViewModel, sub: SubtitleData?) {
        val next = key(player, vm)
        if (next != target) reset(next)
        if (next == null) return
        explicit = true; restoring = null; prior = null
        pending = sub; requestedOff = sub == null; confirmed = null
    }

    fun owns(player: GeneratorPlayer, vm: PlayerGeneratorViewModel, url: String): Boolean =
        key(player, vm) == target && restoring == url

    fun failed(player: GeneratorPlayer, vm: PlayerGeneratorViewModel, url: String): SubtitleData? {
        if (!owns(player, vm, url)) return null
        restoring = null
        return prior.also { prior = null }
    }

    fun confirm(player: GeneratorPlayer, vm: PlayerGeneratorViewModel, decodedUrl: String? = null) {
        val next = key(player, vm) ?: return
        if (target != next) return
        val media = player.playerView?.player ?: return
        if (media.playbackState != Player.STATE_READY) return
        val chosen = player.player.getCurrentPreferredSubtitle()
        val explicitlyPending = explicit && (pending != null || requestedOff)
        val restored = restoring != null && restoring == (chosen?.url ?: "off")
        // Never replace an existing preference with a temporary automatic fallback.
        // Initial successful auto-selection with no preference becomes the baseline.
        if (!explicitlyPending && (!loaded || preference != null && !restored)) return
        val signature = (sourceKey(player) ?: return) to chosen?.url
        if (confirmed == signature) return
        val row = if (chosen == null && (requestedOff || restored && preference?.type == "off")) {
            if (media.currentTracks.groups.any { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT &&
                    (0 until it.length).any(it::isTrackSelected) }) return
            PlaybackSubtitleMemory.off
        } else {
            val wanted = if (explicitlyPending) pending ?: return else chosen ?: return
            if (chosen?.url != wanted.url) return
            val tracks = SubtitleLanguageNormalizer.textTracks(media.currentTracks)
            val track = tracks[wanted.url] ?: tracks[wanted.getId()]
            val nativeSelected = track?.let { (group, index) -> group.isTrackSelected(index) && group.isTrackSupported(index) } == true
            if (decodedUrl != wanted.url && (!nativeSelected || media.currentCues.cues.isEmpty())) return
            PlaybackSubtitleMemory.identity(player.requireContext(), player, wanted) ?: return
        }.copy(manual = explicitlyPending || restored && preference?.manual == true)
        confirmed = signature
        pending = null; requestedOff = false
        preference = row; sameEpisode = true; loaded = true
        source = signature.first
        val k = next.key
        PlaybackSourceStore.saveBody(PlaybackSubtitleMemory.EPISODE_KIND, k.episodeKey, row.encode())
        if (k.series) PlaybackSourceStore.saveBody(PlaybackSubtitleMemory.SERIES_KIND, k.seriesKey, row.encode())
        android.util.Log.i("ElevateSubtitleMemory", "SAVE episode=${k.episode} type=${row.type} manual=${row.manual}")
    }

    fun consider(player: GeneratorPlayer, vm: PlayerGeneratorViewModel,
                 ready: (SubtitleData?) -> Boolean = { true },
                 restore: (SubtitleData?) -> Boolean) {
        val next = key(player, vm)
        if (next != target) reset(next)
        if (next == null) return
        val nextSource = sourceKey(player)
        if (source != null && nextSource != null && source != nextSource) {
            if (restoring != null || explicit) SubtitleLanguageNormalizer.restoreAutomatic(player)
            explicit = false; pending = null; requestedOff = false
            restoring = null; prior = null; attempted.clear(); confirmed = null; waitingLogged = false
        }
        if (nextSource != null) source = nextSource
        if (explicit || restoring != null) return
        if (!loaded) {
            if (read == null) read = scope.launch {
                val k = next.key
                suspend fun readPreference(kind: String, key: String): PlaybackSubtitleMemory.Row? = try {
                    PlaybackSourceStore.readBody(kind, key)?.let { PlaybackSubtitleMemory.Row.decode(it) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    android.util.Log.w("ElevateSubtitleMemory", "Remembered cache read failed", error)
                    null
                }
                val ep = readPreference(PlaybackSubtitleMemory.EPISODE_KIND, k.episodeKey)
                val series = if (ep == null && k.series)
                    readPreference(PlaybackSubtitleMemory.SERIES_KIND, k.seriesKey) else null
                if (target != next || key(player, vm) != next || explicit) return@launch
                preference = ep ?: series; sameEpisode = ep != null; loaded = true
                android.util.Log.i("ElevateSubtitleMemory", "READ episode=${k.episode} episodeType=${ep?.type} seriesType=${series?.type}")
                runCatching {
                    if (preference == null) confirm(player, vm)
                    consider(player, vm, ready, restore)
                }.onFailure { android.util.Log.w("ElevateSubtitleMemory", "Remembered cache apply failed", it) }
            }
            return
        }
        val saved = preference ?: return
        val media = player.playerView?.player ?: return
        if (media.playbackState != Player.STATE_READY || !player.isResumed ||
            (ElevateHostAccess.subtitleDialog?.get(player) as? android.app.Dialog)?.isShowing == true) return
        val ctx = player.context ?: return
        val off = saved.type == "off"
        val chosen = if (off) null else PlaybackSubtitleMemory.choose(saved, sameEpisode,
            PlaybackSubtitleMemory.candidates(ctx, player, vm.state.subtitles, saved, sameEpisode))
        if (!off && chosen == null) {
            if (!waitingLogged) {
                waitingLogged = true
                android.util.Log.i("ElevateSubtitleMemory", "WAIT episode=${next.key.episode} type=${saved.type} sameEpisode=$sameEpisode candidates=${vm.state.subtitles.size}")
            }
            return
        }
        val url = chosen?.url ?: "off"
        // Choose from all candidates. Only suppress repeated automatic requests,
        // and never count a row until it is actually published to the native helper.
        if (url in attempted || !ready(chosen)) return
        if (!attempted.add(url)) return
        prior = player.player.getCurrentPreferredSubtitle()
        restoring = url
        val applied = try {
            restore(chosen)
        } catch (error: Exception) {
            android.util.Log.w("ElevateSubtitleMemory", "Remembered track apply failed", error)
            false
        }
        android.util.Log.i("ElevateSubtitleMemory", "RESTORE episode=${next.key.episode} type=${saved.type} sameEpisode=$sameEpisode applied=$applied")
        if (!applied) { restoring = null; prior = null }
    }
}
