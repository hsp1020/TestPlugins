package com.hsp1020.elevate

import androidx.annotation.OptIn
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleCue
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.settings.getCurrentLocale
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.getAutoSelectLanguageTagIETF
import com.lagradost.cloudstream3.utils.SubtitleHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.util.Locale

@OptIn(androidx.media3.common.util.UnstableApi::class)
internal object ElevateSummarySubtitles {
    /** Read subtitle text without selecting a track or reloading playback. Main-thread caller. */
    suspend fun read(
        target: GeneratorPlayer, vm: PlayerGeneratorViewModel,
        presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
        ownsPlayer: () -> Boolean = { true },
        visible: () -> List<SubtitleCue>? = { null },
        cached: (String) -> ElevateSubtitleLoader.Prepared? = { null },
        sourceReferer: () -> String? = { null },
        captured: suspend (SubtitleData) -> SubtitleData? = { null }
    ): List<SubtitleCue>? {
        // Only create a private reader on demand. It does not listen for index
        // events, manage offsets, or register any files in the player's options.
        val isolated = lazy(LazyThreadSafetyMode.NONE) {
            EmbeddedTextSession(waitForIndexUpdates = false).also {
                it.bind(target, vm, manage = false)
            }
        }
        try {
            return readCandidates(target, vm, presentation, ownsPlayer, visible, cached, sourceReferer) { sub ->
                captured(sub) ?: isolated.value.translationSource(target, vm, sub, analysisOnly = true)
            }
        } finally {
            if (isolated.isInitialized()) isolated.value.reset(null)
        }
    }

    private suspend fun readCandidates(
        target: GeneratorPlayer, vm: PlayerGeneratorViewModel,
        presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
        ownsPlayer: () -> Boolean, visible: () -> List<SubtitleCue>?,
        cached: (String) -> ElevateSubtitleLoader.Prepared?, sourceReferer: () -> String?,
        extract: suspend (SubtitleData) -> SubtitleData
    ): List<SubtitleCue>? {
        val ctx = target.context ?: return null
        val view = target.view ?: return null
        val player = target.playerView?.player ?: return null
        val instance = vm.state.instance
        val link = ElevateHostAccess.currentLink(target)
        val item = player.currentMediaItem
        val selected = target.player.getCurrentPreferredSubtitle()
        val offset = target.player.getSubtitleOffset()
        fun current() = ownsPlayer() && target.view === view &&
            vm.state.instance == instance && target.playerView?.player === player &&
            player.currentMediaItem == item &&
            ElevateHostAccess.currentLink(target) == link &&
            target.player.getCurrentPreferredSubtitle() == selected &&
            target.player.getSubtitleOffset() == offset
        val tracks = SubtitleLanguageNormalizer.textTracks(player.currentTracks)
        fun candidate(sub: SubtitleData): Boolean {
            val format = tracks[sub.url]?.takeIf { sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO }
                ?.let { (group, index) -> group.getTrackFormat(index) }
            val label = listOfNotNull(sub.originalName, sub.nameSuffix, format?.label).joinToString(" ")
            if (SubtitleLanguageNormalizer.embeddedFlags(format, label).second ||
                summarySignsOnly.containsMatchIn(label)) return false
            val mime = EmbeddedTextSession.originalMime(format) ?: sub.mimeType
            if (mime.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT) in summaryBitmapMimes)
                return false
            if (sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO)
                return SubtitleLanguageNormalizer.supportedEmbedded(sub, tracks) ||
                    EmbeddedTextSession.supports(sub, player)
            return ElevateSubtitleCacheHook.isLocal(sub.url) || isSubtitleRequestUrl(sub.url)
        }
        suspend fun load(sub: SubtitleData, active: Boolean): List<SubtitleCue>? {
            if (!current()) return null
            val cues = try {
                val activeCues = if (active) visible() else null
                if (!activeCues.isNullOrEmpty()) activeCues else {
                    val prepared = cached(sub.url) ?: when {
                        sub.origin == SubtitleOrigin.EMBEDDED_IN_VIDEO ->
                            if (EmbeddedTextSession.supports(sub, player)) {
                                val file = extract(sub)
                                ElevateSubtitleLoader.fromTranslation(file.url)
                            } else null
                        ElevateSubtitleCacheHook.isLocal(sub.url) ->
                            ElevateSubtitleCacheHook.localTrack(ctx, sub.url)?.let {
                                ElevateSubtitleLoader.fromTranslation(it.url)
                            }
                        sub.origin == SubtitleOrigin.DOWNLOADED_FILE ->
                            ElevateSubtitleLoader.fromTranslation(sub.url)
                        else -> ElevateSubtitleLoader.entryFor(sub)?.let {
                            ElevateSubtitleLoader.refresh(it, sourceReferer())
                        }
                    }
                    prepared?.cues?.mapNotNull { segment ->
                        val lines = segment.cues.mapNotNull { it.text?.toString()?.takeIf(String::isNotBlank) }
                        if (lines.isEmpty()) null else SubtitleCue(segment.startTimeMs,
                            (segment.endTimeMs - segment.startTimeMs).coerceAtLeast(1L), lines)
                    }.orEmpty()
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                // A shared extraction can be cancelled when the source or track changes.
                return null
            } catch (_: Exception) {
                emptyList()
            }
            if (!current()) return null
            // Native renderer history may be incomplete. Do not claim a whole-track
            // timeline if the existing file/embedded extraction could not read it.
            val shift = if (active) offset else 0L
            return cues.takeIf { it.isNotEmpty() }?.mapNotNull { cue ->
                val start = cue.startTimeMs - shift
                val end = start + cue.durationMs
                if (end <= 0L || cue.durationMs <= 0L) null
                else SubtitleCue(start.coerceAtLeast(0L), end - start.coerceAtLeast(0L), cue.text)
            }?.takeIf { it.isNotEmpty() }
        }
        if (selected != null && candidate(selected)) load(selected, active = true)?.let { return it }
        if (!current()) return null
        val generator = vm.state.generatorState
        val response = generator?.response
        val meta = generator?.meta
        val episode = meta as? ResultEpisode
        val offline = meta as? ExtractorUri
        fun language(value: String?) = value?.trim()?.replace('_', '-')?.substringBefore('-')
            ?.let { SubtitleHelper.fromCodeToLangTagIETF(it) }?.substringBefore('-')
            ?.takeUnless { it.equals("und", true) || it.equals("zxx", true) }
        val original = language(response?.let(presentation)?.sync?.get("original_language"))
            ?: language(response?.syncData?.get("original_language"))
            ?: language(runCatching {
                JSONObject(episode?.data.orEmpty()).optString("original_language")
            }.getOrNull())
            ?: language(ElevateOfflineMedia.originalLanguage(ctx, offline?.parentId))
            ?: run {
                val ids = ElevateMediaIdentity.collect(response, episode?.data)
                val movie = (episode?.tvType ?: offline?.tvType ?: response?.type) in
                    setOf(TvType.Movie, TvType.AnimeMovie)
                val tmdb = ids.tmdb ?: ids.imdb?.let { ElevateIdResolver.cachedTmdbForImdb(it, movie) }
                tmdb?.let { language(ElevateTmdbMetadata.memoryOriginalLanguage(it, movie)) }
            }
        val appLanguage = getCurrentLocale(ctx).replace('_', '-').substringBefore('-')
        val languages = listOfNotNull(getAutoSelectLanguageTagIETF(), appLanguage, original, "en")
            .map { it.trim().replace('_', '-').lowercase(Locale.ROOT) }
            .filter { it.isNotBlank() && it != "und" }.distinct()
        val ranks = SubtitleLanguageNormalizer.activeStremioRanks(vm)
        val options = vm.state.subtitles.filter { sub ->
            sub.url != selected?.url && candidate(sub) &&
                (sub.origin != SubtitleOrigin.EMBEDDED_IN_VIDEO || EmbeddedTextSession.supports(sub, player))
        }
        fun bucket(sub: SubtitleData): Int =
            languages.indexOfFirst { SubtitleLanguageNormalizer.matchesPreference(sub, it) }
                .takeIf { it >= 0 } ?: languages.size
        val ranked = options.sortedWith(
            compareBy<SubtitleData> { SubtitleLanguageNormalizer.subtitlePriority(it, null, tracks) }
                .thenBy { bucket(it) }
                .thenBy { SubtitleLanguageNormalizer.subtitlePriority(it, ranks, tracks) }
        )
        // Try every distinct URL in priority order until a readable track is found.
        // A broken preferred URL must not skip the remaining tracks in its language tier.
        for (option in ranked.distinctBy { it.url }) {
            if (!current()) return null
            load(option, active = false)?.let { return it }
        }
        return null
    }

    private val summarySignsOnly by lazy {
        Regex("""(?i)\bsigns?\s*(?:only|(?:[&+/]|and)\s*songs?)\b|\bsongs?\s*(?:[&+/]|and)\s*signs?\b""")
    }
    private val summaryBitmapMimes by lazy {
        setOf("application/pgs", "application/x-pgs", "application/vobsub", "application/x-vobsub",
            "application/dvbsubs", "application/x-dvbsubs")
    }

}
