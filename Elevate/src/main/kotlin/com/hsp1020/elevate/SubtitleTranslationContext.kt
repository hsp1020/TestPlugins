package com.hsp1020.elevate

import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.EpisodeResponse
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Immutable prompt data only; no fetching, view ownership or translation state. */
internal object SubtitleTranslationContext {
    private const val MAX_FIELD = 5000
    private const val MAX_CHARACTERS = 50
    private val crewRoles = setOf("director", "writer", "creator", "original creator", "original story",
        "original character design", "character design", "screenplay", "producer", "executive producer",
        "author", "music", "composer", "story", "staff", "screenwriter", "series composition")
    private val horizontalSpace = Regex("""[ \t]+""")
    private val tag = Regex("""<(/?)([A-Za-z][A-Za-z0-9:-]*)(?:\s++(?:[^<>"']++|"[^"]*"|'[^']*')*+)?/?>""")

    // Android's HTML reader also consumes literal titles and item names. Only
    // expose paired markup and explicit line breaks to it, leaving prose intact.
    private fun synopsis(text: String?): String? {
        if (text == null || ('<' !in text && '&' !in text)) return text
        val open = mutableMapOf<String, MutableList<Int>>()
        val markup = hashSetOf<Int>()
        for (match in tag.findAll(text)) {
            val name = match.groupValues[2].lowercase(Locale.ROOT)
            val start = match.range.first
            when {
                name == "br" -> markup.add(start)
                match.groupValues[1].isNotEmpty() -> {
                    val opening = open[name]?.removeLastOrNull() ?: continue
                    markup.add(opening)
                    markup.add(start)
                }
                !match.value.endsWith("/>") -> open.getOrPut(name) { mutableListOf() }.add(start)
            }
        }
        if (markup.isEmpty() && '&' !in text) return text
        return buildString {
            text.forEachIndexed { index, c ->
                if (c == '<' && index !in markup) append("&lt;") else append(c)
            }
        }.html().toString()
    }

    private fun clean(value: String?): String? =
        value?.trim()?.replace(horizontalSpace, " ")?.takeIf { it.isNotEmpty() && !it.equals("null", true) }

    private fun limit(value: String): String {
        if (value.length <= MAX_FIELD) return value
        val end = if (Character.isHighSurrogate(value[MAX_FIELD - 1])) MAX_FIELD - 1 else MAX_FIELD
        return value.substring(0, end).trimEnd()
    }

    private fun crewLabel(value: String?): Boolean {
        val roles = value?.split(",")?.map { it.trim().lowercase(Locale.ROOT) }.orEmpty()
        return roles.isNotEmpty() && roles.all { it in crewRoles }
    }

    /** Unknown providers: only explicit character/role evidence, never bare actor names. */
    fun characters(rows: List<ActorData>?, people: List<ElevateActorPersonRef>? = null,
                   nativePeople: String? = null): List<String> {
        val refs = nativePeople?.let { runCatching { JSONArray(it) }.getOrNull() }
        val names = LinkedHashSet<String>()
        var length = 0
        for ((index, row) in rows.orEmpty().withIndex()) {
            val ref = people?.getOrNull(index)?.takeIf { it.name == row.actor.name }
            val native = refs?.optJSONObject(index)?.takeIf { it.optString("name") == row.actor.name }
            if (ref?.preferCrew == true || native?.optBoolean("crew") == true ||
                ref?.source == ElevateActorSource.ANILIST_STAFF || ref?.source == ElevateActorSource.ANILIST_VOICE) continue
            val role = clean(row.roleString)
            val name = when {
                ref?.source == ElevateActorSource.ANILIST_CHARACTER -> clean(row.actor.name)
                ref == null && native == null && crewLabel(role) -> null
                role != null -> role
                row.voiceActor != null -> clean(row.actor.name)
                else -> null
            } ?: continue
            if (name in names) continue
            val remaining = MAX_FIELD - length - if (names.isEmpty()) 0 else 1
            if (remaining <= 0 || names.size >= MAX_CHARACTERS) break
            if (name.length > remaining) continue
            names.add(name)
            length += name.length + if (names.size == 1) 0 else 1
        }
        return names.toList()
    }

    fun build(vm: PlayerGeneratorViewModel,
              presentation: (LoadResponse) -> ElevateMetadataSwap.PlayerPresentation?,
              cast: (LoadResponse, Int?) -> List<String>?): String {
        val state = vm.state.generatorState ?: return ""
        val response = state.response
        val row = state.meta as? ResultEpisode
        val offline = state.meta as? ExtractorUri
        val swap = response?.let(presentation)
        // For an AIO rebuild, use the actual mapped row for numbering as well as text.
        val episode = row?.let { swap?.episodes?.get(it.id to it.data) ?: it }
        val type = response?.type ?: episode?.tvType ?: offline?.tvType
        val savedMovie = if (response == null && offline != null)
            com.lagradost.cloudstream3.CloudStreamApp.context?.let { ElevateOfflineMedia.identity(it, offline)?.movie }
        else null
        val movie = if (ElevateMediaIdentity.actualMovie(type?.isMovieType() == true || savedMovie == true,
                response, row?.data, swap?.sync)) true else type?.isMovieType()
        val out = JSONObject()
        fun field(key: String, value: String?) {
            clean(value)?.let { out.put(key, limit(it)) }
        }
        if (movie != null) out.put("Type", if (movie) "Movie" else "Series")
        field("Title", swap?.title ?: response?.name ?: episode?.headerName ?: offline?.headerName)
        field("Synopsis", synopsis(swap?.text ?: response?.plot))
        if (movie == false) {
            val seasonIndex = episode?.seasonIndex ?: offline?.season
            val season = episode?.season ?: offline?.season
            val seasonData = (response as? EpisodeResponse)?.seasonNames?.firstOrNull { it.season == seasonIndex }
            val seasonLabel = when {
                season != null -> season.toString()
                seasonData?.name != null -> seasonData.name
                episode?.seasonIndex != null && swap?.specialSeasonIndex == episode.seasonIndex -> "S"
                else -> null
            }
            field("Season", seasonLabel)
            (episode?.episode ?: offline?.episode)?.takeIf { it > 0 }?.let { out.put("Episode", it) }
            field("Episode title", episode?.name ?: offline?.name)
            field("Episode synopsis", synopsis(episode?.description))
        }
        field("Genres", (swap?.genres ?: response?.tags).orEmpty().mapNotNull(::clean).distinct().sorted().joinToString(", "))
        val seasonKey = if (movie == true) null else episode?.seasonIndex ?: offline?.season
        val actorNames = response?.let { cast(it, seasonKey) }?.takeIf { it.isNotEmpty() }
            ?: swap?.characters?.takeIf { it.isNotEmpty() }
            ?: characters(response?.actors, nativePeople = response?.syncData?.get("tmdb_people"))
        field("Characters", actorNames.joinToString("\n"))
        return if (out.length() == 0) "" else out.toString()
    }
}
