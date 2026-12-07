package com.hsp1020.elevate

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.ActorRole
import com.lagradost.cloudstream3.app
import android.os.SystemClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal enum class ElevateActorSource { TMDB, ANILIST_STAFF, ANILIST_CHARACTER, ANILIST_VOICE }

/** AniList IDs are kept separate from TMDB IDs, including the secondary voice actor. */
internal object ElevateAniListActors {
    private const val PERSON = "id name { userPreferred full native } image { large medium }"
    private const val MEDIA = "id type format title { userPreferred romaji english native } coverImage { large medium } startDate { year month day } popularity status"
    private const val STAFF = "edges { role node { $PERSON } }"
    private val crewRoles = listOf("Original Creator", "Original Story", "Original Character Design", "Director")

    private fun JSONObject.string(key: String): String? =
        optString(key).takeIf { it.isNotBlank() && it != "null" }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.name(): String? = optJSONObject("name")?.let {
        it.string("userPreferred") ?: it.string("full") ?: it.string("native")
    }

    private fun JSONObject.photo(): String? = optJSONObject("image")?.let {
        it.string("large") ?: it.string("medium")
    }

    private val requestMutex = Mutex()
    @Volatile private var blockedUntil = 0L
    internal class RateLimited(seconds: Long) :
        IllegalStateException("AniList rate limit reached (429). Retry in $seconds s")

    fun isLimited(): Boolean = SystemClock.elapsedRealtime() < blockedUntil

    fun remainingLimitSeconds(): Long =
        ((blockedUntil - SystemClock.elapsedRealtime() + 999L) / 1000L).coerceAtLeast(0L)

    private suspend fun query(query: String): JSONObject = MetaTrace.timed("ANILIST_TOTAL", query.hashCode().toString()) { requestMutex.withLock {
        MetaTrace.log("ANILIST_LOCK", "key=${query.hashCode()} event=ACQUIRED blockedSeconds=${remainingLimitSeconds()}")
        fun limitError() = RateLimited(remainingLimitSeconds().coerceAtLeast(1L))
        if (isLimited()) throw limitError()
        val response = app.post("https://graphql.anilist.co", data = mapOf("query" to query),
            cacheTime = 0, timeout = 15L)
        val body = response.text
        if (response.code == 429 || response.headers["X-RateLimit-Remaining"]?.toIntOrNull() == 0) {
            val retry = response.headers["Retry-After"]?.toLongOrNull()?.takeIf { it >= 0 }
            val reset = response.headers["X-RateLimit-Reset"]?.toLongOrNull()?.let {
                (it - System.currentTimeMillis() / 1000L).coerceAtLeast(0L)
            }
            val seconds = maxOf(retry ?: 0L, reset ?: 0L)
                .takeIf { it > 0L } ?: 60L
            blockedUntil = SystemClock.elapsedRealtime() + seconds * 1000L
        }
        if (response.code == 429) throw limitError()
        check(response.code in 200..299) { "AniList HTTP ${response.code}" }
        val root = MetaTrace.timed("ANILIST_JSON", query.hashCode().toString()) { JSONObject(body) }
        root.optJSONObject("data") ?: error(
            root.optJSONArray("errors")?.optJSONObject(0)?.string("message") ?: "AniList data unavailable")
    } }

    private fun JSONObject.ref(source: ElevateActorSource, crew: Boolean = false): ElevateActorPersonRef? {
        val id = optInt("id").takeIf { it > 0 } ?: return null
        return ElevateActorPersonRef(id, name() ?: return null, photo(), crew, source)
    }

    suspend fun cast(id: Int): List<Pair<ActorData, ElevateActorPersonRef>> {
        val media = query("{ Media(id: $id, type: ANIME) { characters(sort: ROLE, page: 1, perPage: 25) { edges { role node { $PERSON } voiceActors(language: JAPANESE) { $PERSON } } } staff(sort: RELEVANCE, page: 1, perPage: 25) { $STAFF } } }")
            .optJSONObject("Media") ?: return emptyList()
        val characters = media.optJSONObject("characters")?.optJSONArray("edges").objects().mapNotNull { edge ->
            val ref = edge.optJSONObject("node")?.ref(ElevateActorSource.ANILIST_CHARACTER)
                ?: return@mapNotNull null
            val voice = edge.optJSONArray("voiceActors").objects().firstNotNullOfOrNull {
                it.ref(ElevateActorSource.ANILIST_VOICE)
            }
            val role = when (edge.string("role")) {
                "MAIN" -> ActorRole.Main
                "SUPPORTING" -> ActorRole.Supporting
                "BACKGROUND" -> ActorRole.Background
                else -> null
            }
            ActorData(Actor(ref.name, ref.photo), role = role,
                voiceActor = voice?.let { Actor(it.name, it.photo) }) to ref.copy(voiceId = voice?.id)
        }
        val crew = linkedMapOf<Int, Pair<ElevateActorPersonRef, MutableSet<String>>>()
        for (edge in media.optJSONObject("staff")?.optJSONArray("edges").objects()) {
            val role = edge.string("role") ?: continue
            if (role !in crewRoles) continue
            val ref = edge.optJSONObject("node")?.ref(ElevateActorSource.ANILIST_STAFF, true) ?: continue
            crew.getOrPut(ref.id ?: continue) { ref to linkedSetOf() }.second.add(role)
        }
        val creators = crew.values.sortedBy { (_, roles) ->
            crewRoles.indexOfFirst { it in roles }
        }.map { (ref, roles) ->
            ActorData(Actor(ref.name, ref.photo),
                roleString = crewRoles.first { it in roles }) to ref
        }
        return creators + characters
    }

    private fun date(obj: JSONObject?): String? {
        if (obj == null) return null
        val y = obj.optInt("year").takeIf { it > 0 }
        val m = obj.optInt("month").takeIf { it in 1..12 }
        val d = obj.optInt("day").takeIf { it in 1..31 }
        return when {
            y != null && m != null && d != null -> "%04d-%02d-%02d".format(java.util.Locale.US, y, m, d)
            y != null && m != null -> "%04d-%02d".format(java.util.Locale.US, y, m)
            y != null -> y.toString()
            m != null && d != null -> "%02d-%02d".format(java.util.Locale.US, m, d)
            else -> null
        }
    }

    private fun root(source: ElevateActorSource) =
        if (source == ElevateActorSource.ANILIST_CHARACTER) "Character" else "Staff"

    private fun profileFields(source: ElevateActorSource): String {
        val extra = if (root(source) == "Staff")
            "dateOfDeath { year month day } homeTown primaryOccupations yearsActive" else ""
        return "id name { userPreferred full native alternative } image { large medium } description(asHtml: true) dateOfBirth { year month day } age bloodType $extra"
    }

    suspend fun profile(id: Int, source: ElevateActorSource): JSONObject {
        val root = root(source)
        val node = query("{ $root(id: $id) { ${profileFields(source)} } }")
            .optJSONObject(root) ?: error("AniList profile unavailable")
        return parseProfile(node)
    }

    private fun parseProfile(node: JSONObject): JSONObject {
        check(node.optInt("id") > 0 && node.name() != null) { "AniList profile unavailable" }
        val jobs = node.optJSONArray("primaryOccupations")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() && s != "null" } }
                .joinToString(", ")
        }
        val years = node.optJSONArray("yearsActive")?.let { a ->
            (0 until a.length()).mapNotNull { a.optInt(it).takeIf { y -> y > 0 } }.joinToString("–")
        }
        return JSONObject().apply {
            put("name", node.name())
            val aliases = JSONArray()
            node.optJSONObject("name")?.let { names ->
                for (key in listOf("userPreferred", "full", "native"))
                    names.string(key)?.let { aliases.put(it) }
                names.optJSONArray("alternative")?.let { values ->
                    for (i in 0 until values.length()) aliases.put(values.optString(i))
                }
            }
            put("also_known_as", aliases)
            put("photo", node.photo())
            put("biography", node.string("description"))
            put("birthday", date(node.optJSONObject("dateOfBirth")))
            put("deathday", date(node.optJSONObject("dateOfDeath")))
            put("place_of_birth", node.string("homeTown"))
            put("known_for_department", jobs?.takeIf(String::isNotBlank))
            put("age", node.string("age"))
            put("blood_type", node.string("bloodType"))
            put("years_active", years?.takeIf(String::isNotBlank))
        }
    }

    suspend fun media(id: Int): JSONObject {
        val node = query("{ Media(id: $id, type: ANIME) { $MEDIA } }")
            .optJSONObject("Media") ?: error("AniList anime unavailable")
        val title = node.optJSONObject("title")?.let {
            it.string("userPreferred") ?: it.string("romaji") ?: it.string("english") ?: it.string("native")
        } ?: error("AniList title unavailable")
        return JSONObject().apply {
            put("id", id)
            put("title", title)
            put("movie", node.string("format") == "MOVIE")
            put("poster", node.optJSONObject("coverImage")?.let {
                it.string("large") ?: it.string("medium")
            })
        }
    }

    private fun creditFields(source: ElevateActorSource) = when (source) {
        ElevateActorSource.ANILIST_STAFF -> listOf("staffMedia" to "staffRole")
        ElevateActorSource.ANILIST_VOICE -> listOf("characterMedia" to "characters { id name { userPreferred full native } }")
        else -> listOf("media" to "characterRole voiceActors(language: JAPANESE) { id name { userPreferred full native } }")
    }

    private fun creditSelection(source: ElevateActorSource, page: Int, onlyOrder: Int? = null): String =
        creditFields(source).flatMapIndexed { index, (field, edgeFields) ->
            listOf("POPULARITY_DESC", "START_DATE_DESC").mapIndexedNotNull { order, sort ->
                if (onlyOrder != null && onlyOrder != order) return@mapIndexedNotNull null
                val type = if (field == "characterMedia") "" else ", type: ANIME"
                "c${index}_$order: $field(page: $page, perPage: 25, sort: $sort$type) { pageInfo { hasNextPage } edges { $edgeFields node { $MEDIA } } }"
            }
        }.joinToString(" ")

    /** Profile and first credit page share a single HTTP request on a cold open. */
    suspend fun initial(id: Int, source: ElevateActorSource): JSONObject {
        val root = root(source)
        val data = query("{ profile: $root(id: $id) { ${profileFields(source)} } credits: $root(id: $id) { ${creditSelection(source, 1)} } }")
        return JSONObject().apply {
            data.optJSONObject("profile")?.let { node ->
                runCatching { parseProfile(node) }.getOrNull()?.let { put("profile", it) }
            }
            data.optJSONObject("credits")?.let { node ->
                runCatching { parseCredits(node, source) }.getOrNull()?.let { put("credits", it) }
            }
        }
    }

    suspend fun credits(id: Int, source: ElevateActorSource, page: Int, order: Int? = null): JSONObject {
        val root = root(source)
        val node = query("{ $root(id: $id) { ${creditSelection(source, page, order)} } }")
            .optJSONObject(root) ?: error("AniList credits unavailable")
        return parseCredits(node, source, order)
    }

    private fun parseCredits(node: JSONObject, source: ElevateActorSource, onlyOrder: Int? = null): JSONObject {
        val items = JSONArray()
        val more = BooleanArray(2)
        for (index in creditFields(source).indices) for (order in 0..1) {
            if (onlyOrder != null && onlyOrder != order) continue
            val connection = node.optJSONObject("c${index}_$order")
                ?: error("AniList credits unavailable")
            more[order] = more[order] || connection.optJSONObject("pageInfo")?.optBoolean("hasNextPage") == true
            for (edge in connection.optJSONArray("edges").objects()) {
                val media = edge.optJSONObject("node") ?: continue
                if (media.string("type") != "ANIME") continue
                val title = media.optJSONObject("title")?.let {
                    it.string("userPreferred") ?: it.string("romaji") ?: it.string("english") ?: it.string("native")
                } ?: continue
                val movie = media.string("format") == "MOVIE"
                val role = edge.string("staffRole") ?: edge.string("characterRole")
                val people = JSONArray()
                val field = if (source == ElevateActorSource.ANILIST_VOICE) "characters" else "voiceActors"
                for (person in edge.optJSONArray(field).objects()) {
                    val personId = person.optInt("id").takeIf { it > 0 } ?: continue
                    val name = person.name() ?: continue
                    people.put(JSONObject().put("id", personId).put("name", name))
                }
                items.put(JSONObject().apply {
                    put("id", media.optInt("id"))
                    put("media_type", if (movie) "movie" else "tv")
                    put(if (movie) "title" else "name", title)
                    put("poster_path", media.optJSONObject("coverImage")?.let {
                        it.string("large") ?: it.string("medium")
                    })
                    put(if (movie) "release_date" else "first_air_date", date(media.optJSONObject("startDate")))
                    put("popularity", media.optInt("popularity"))
                    put("status", media.string("status"))
                    put("credit_role", role)
                    put("credit_order", order)
                    if (people.length() > 0) put("credit_people", people)
                })
            }
        }
        return JSONObject().put("cast", items).put("hasNextPage", more.any { it })
            .put("popularHasNext", more[0]).put("latestHasNext", more[1])
    }
}
