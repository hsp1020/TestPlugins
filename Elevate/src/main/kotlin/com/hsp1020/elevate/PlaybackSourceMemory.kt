package com.hsp1020.elevate

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Pure identity/ranking rules. Never constructs a playback URL or changes provider priorities. */
internal object PlaybackSourceMemory {
    const val EPISODE_KIND = "playback_source_episode"
    const val SERIES_KIND = "playback_source_series"
    const val TTL = 90L * 24 * 60 * 60 * 1000

    data class Identity(
        val urlId: String,
        val source: String,
        val filename: String? = null,
        val infoHash: String? = null,
        val fileIdx: Int? = null,
        val videoHash: String? = null,
        val size: Long? = null,
        val bingeGroup: String? = null,
        val releaseGroup: String? = null,
        val resolution: String? = null,
        val quality: String? = null,
        val codec: String? = null,
        val generic: Boolean = false,
        // A formatter can expose the real file even when behaviorHints supplies
        // a synthetic filename. Keep both; never treat opaque URL tokens as names.
        val displayFilename: String? = null
    )

    data class Remembered(val episodeId: Int, val identity: Identity)
    data class Preference(val episode: Remembered?, val series: Remembered?) {
        val exists get() = episode != null || series != null
    }

    enum class Match(val strength: Int) {
        NONE(0), SOURCE(10), BINGE(20), GROUP(30), GROUP_FORMAT(40),
        RELEASE_FILENAME(50), PACK(60), FILE_NAME(70), EXACT(80)
    }

    fun digest(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        return String(CharArray(bytes.size * 2) { i ->
            val b = bytes[i / 2].toInt() and 255
            hex[if (i % 2 == 0) b ushr 4 else b and 15]
        })
    }

    fun normalized(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 }
        ?.let { Normalizer.normalize(it, Normalizer.Form.NFKC).lowercase(Locale.ROOT) }

    fun fileName(value: String?): String? {
        if (value == null || "://" in value || value.any { it.isISOControl() }) return null
        return normalized(value.substringAfterLast('/').substringAfterLast('\\'))
            ?.takeIf { it.substringAfterLast('.', "") in setOf("mkv", "mp4", "webm", "avi", "mov", "ts", "m4v") }
    }

    private val genericFilename = Regex(
        "(?i)^(?:index|playlist|master|manifest|stream|video|download|playback|file|movie|episode|track|output|media)(?:[-_. ]?\\d+)?$"
    )
    private val opaqueFilename = Regex("[a-f0-9_-]{16,}")
    fun namedFile(value: String?): String? = fileName(value)?.takeIf {
        val stem = it.substringBeforeLast('.')
        stem.length >= 5 && stem.any(Char::isLetter) && !genericFilename.matches(stem) &&
            !opaqueFilename.matches(stem)
    }

    private fun names(id: Identity): Set<String> =
        setOfNotNull(namedFile(id.filename), namedFile(id.displayFilename))

    private fun sameNamedFile(old: Identity, new: Identity): Boolean {
        val candidate = names(new)
        return names(old).any { it in candidate }
    }

    private val hash40 = Regex("[a-f0-9]{40}")
    private val hash16 = Regex("[a-f0-9]{16}")
    fun infoHash(value: String?): String? = normalized(value)?.takeIf(hash40::matches)
    fun videoHash(value: String?): String? = normalized(value)?.takeIf(hash16::matches)

    private val tech = Regex("(?i)(?:2160p|1080p|720p|480p|web[ ._-]?dl|webrip|bluray|x26[45]|h[ .]?26[45]|hevc|av1)")
    private val trailingGroup = Regex("-([a-z0-9][a-z0-9._]{1,39})$")
    private val prefixGroup = Regex("^\\[([a-z0-9][a-z0-9 ._-]{1,39})\\]")
    private val technicalGroup = Regex("(?i)^(?:e?p?\\d+|s\\d+e\\d+|\\d+p|x26[45]|h26[45]|hevc|av1|aac|flac|web[ ._-]?dl|webrip|bluray|proper|repack|v\\d+)$")
    fun releaseGroup(explicit: String?, filename: String?): String? {
        val supplied = normalized(explicit)?.takeIf { it.length <= 80 && it.any(Char::isLetter) &&
            it.none { ch -> ch.isISOControl() || ch in "/\\:" } }
        if (supplied != null) return supplied
        val stem = filename?.substringBeforeLast('.') ?: return null
        val suffix = trailingGroup.find(stem)?.groupValues?.get(1)
            ?.takeIf { tech.containsMatchIn(stem) && !technicalGroup.matches(it) && it.any(Char::isLetter) }
        return suffix ?: prefixGroup.find(stem)?.groupValues?.get(1)
            ?.takeIf { !technicalGroup.matches(it) && it.any(Char::isLetter) }
    }

    private val episodeToken = Regex("(?i)(?<![a-z0-9])(?:s\\d{1,3}[ ._-]*e\\d{1,4}|\\d{1,3}x\\d{1,4}|ep?[ ._-]*\\d{1,4})(?![a-z0-9])")
    private fun releaseFilename(filename: String?): String? {
        val name = filename ?: return null
        val matches = episodeToken.findAll(name).toList()
        return if (matches.size == 1) name.replaceRange(matches[0].range, "#episode#") else null
    }

    private fun equal(a: String?, b: String?) = a != null && a == b
    private fun conflict(a: String?, b: String?) = a != null && b != null && a != b

    private fun exact(old: Identity, new: Identity): Match {
        if (conflict(old.infoHash, new.infoHash) || conflict(old.videoHash, new.videoHash)) return Match.NONE
        if (equal(old.infoHash, new.infoHash) && old.fileIdx != null && new.fileIdx != null)
            return if (old.fileIdx == new.fileIdx) Match.EXACT else Match.NONE
        if (old.urlId.isNotEmpty() && old.urlId == new.urlId) return Match.EXACT
        if (equal(old.infoHash, new.infoHash) && sameNamedFile(old, new)) return Match.EXACT
        if (equal(old.videoHash, new.videoHash) && old.size != null && old.size == new.size) return Match.EXACT
        if ((sameNamedFile(old, new) || equal(old.filename, new.filename)) &&
            (old.size == null || new.size == null || old.size == new.size)) {
            // Filename-only identity requires matching source or a matching file size.
            // A fresh signed URL does not invalidate this evidence.
            if (old.source == new.source || (old.size != null && old.size == new.size)) return Match.FILE_NAME
        }
        return Match.NONE
    }

    private val explicitEpisode = Regex("(?i)(?<![a-z0-9])s(\\d{1,3})[ ._-]*e(\\d{1,4})(?![a-z0-9])")
    private fun coordinates(filename: String?): Pair<Int, Int>? {
        val values = filename?.let { explicitEpisode.find(it)?.groupValues } ?: return null
        return (values[1].toIntOrNull() ?: return null) to (values[2].toIntOrNull() ?: return null)
    }

    private fun continuation(old: Identity, new: Identity, sameEpisode: Boolean): Match {
        if (!sameEpisode) {
            val previous = coordinates(old.displayFilename ?: old.filename)
            if (previous != null && previous == coordinates(new.displayFilename ?: new.filename)) return Match.NONE
        }
        if (!sameEpisode && equal(old.infoHash, new.infoHash)) {
            // This is a newly returned candidate for the target episode. Never carry
            // across the previous file's index or accept the same known file.
            val sameIndex = old.fileIdx != null && new.fileIdx != null && old.fileIdx == new.fileIdx
            val sameFile = sameNamedFile(old, new) || equal(old.filename, new.filename) || old.urlId == new.urlId ||
                (equal(old.videoHash, new.videoHash) && old.size != null && old.size == new.size)
            val differentIndex = old.fileIdx != null && new.fileIdx != null && old.fileIdx != new.fileIdx
            val differentFile = names(old).isNotEmpty() && names(new).isNotEmpty() && !sameFile
            if (!sameIndex && !sameFile && (differentIndex || differentFile)) return Match.PACK
            // Same known pack but ambiguous or previous file: do not auto-select it
            // as a group match either.
            return Match.NONE
        }
        if (!sameEpisode && (old.urlId == new.urlId || sameNamedFile(old, new) || equal(old.filename, new.filename))) return Match.NONE
        val oldPatterns = names(old).mapNotNull(::releaseFilename)
        val newPatterns = names(new).mapNotNull(::releaseFilename)
        if (!sameEpisode && oldPatterns.any { it in newPatterns } && !conflict(old.releaseGroup, new.releaseGroup))
            return Match.RELEASE_FILENAME
        if (equal(old.releaseGroup, new.releaseGroup)) {
            val matchingFormat = (equal(old.resolution, new.resolution) || equal(old.codec, new.codec) ||
                equal(old.quality, new.quality)) && !conflict(old.resolution, new.resolution) &&
                !conflict(old.quality, new.quality) && !conflict(old.codec, new.codec)
            return if (matchingFormat) Match.GROUP_FORMAT else Match.GROUP
        }
        if (equal(old.bingeGroup, new.bingeGroup) && !conflict(old.releaseGroup, new.releaseGroup))
            return Match.BINGE
        if (old.generic && new.generic && old.source == new.source &&
            !conflict(old.resolution, new.resolution)) return Match.SOURCE
        return Match.NONE
    }

    fun match(preference: Preference, episodeId: Int, candidate: Identity): Match {
        preference.episode?.takeIf { it.episodeId == episodeId }?.let {
            val matched = exact(it.identity, candidate)
            if (matched != Match.NONE) return matched
        }
        val series = preference.series ?: preference.episode ?: return Match.NONE
        val same = series.episodeId == episodeId
        if (same) exact(series.identity, candidate).takeIf { it != Match.NONE }?.let { return it }
        return continuation(series.identity, candidate, same)
    }

    /** Only strong evidence can start before the final native list. A same-episode
     * preference outranks any series continuation. Do not choose a release pattern
     * while an identifiable pack might still arrive. */
    fun canStartEarly(preference: Preference, episodeId: Int, candidate: Identity, matched: Match): Boolean {
        val episode = preference.episode?.takeIf { it.episodeId == episodeId }
        val prior = episode ?: preference.series ?: preference.episode ?: return false
        val sameEpisode = prior.episodeId == episodeId
        return when (matched) {
            Match.EXACT -> sameEpisode && exact(prior.identity, candidate) == Match.EXACT
            Match.FILE_NAME -> sameEpisode && sameNamedFile(prior.identity, candidate) &&
                exact(prior.identity, candidate) == Match.FILE_NAME
            Match.PACK -> episode == null && !sameEpisode
            Match.RELEASE_FILENAME -> episode == null && !sameEpisode && prior.identity.infoHash == null
            else -> false
        }
    }

    /** Native order resolves ties. Same source only breaks ties between equal matches. */
    fun best(preference: Preference, episodeId: Int, candidates: List<Identity>): Pair<Int, Match>? {
        var best: Pair<Int, Match>? = null
        var bestSource = false
        val source = (preference.episode ?: preference.series)?.identity?.source
        candidates.forEachIndexed { index, candidate ->
            val match = match(preference, episodeId, candidate)
            if (match == Match.NONE) return@forEachIndexed
            val sourceMatch = candidate.source == source
            val previous = best
            if (previous == null || match.strength > previous.second.strength ||
                (match == previous.second && sourceMatch && !bestSource)) {
                best = index to match
                bestSource = sourceMatch
            }
        }
        return best
    }
}
