package com.hsp1020

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/** Public catalog only. Never use a user's token or cache personal history here. */
internal object SimklAnimeCatalog {
    data class Title(val ids: Map<String, String>, val name: String, val type: String,
        val relation: String, val year: Int?, val poster: String?) {
        val id: String get() = ids.getValue("simkl")
        val keys: Set<String> get() = listOf("simkl", "mal", "anilist", "kitsu")
            .mapNotNull { kind -> ids[kind]?.let { "$kind:$it" } }.toSet()
        val animeKey: String? get() = listOf("kitsu", "mal", "anilist")
            .firstNotNullOfOrNull { kind -> ids[kind]?.let { "$kind:$it" } }
        val mediaType: String get() = if (type == "movie") "movie" else "series"
    }
    data class Detail(val title: Title, val relations: List<Title>)
    data class Row(val id: String, val local: Int, val season: Int?, val episode: Int?)
    data class Hit(val title: Title, val row: Row)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(3)
    private const val TTL = 600_000L
    private class Cache<T>(private val limit: Int, private val weight: (T) -> Int) {
        val values = LinkedHashMap<String, Pair<Long, T>>(32, .75f, true)
        val flights = mutableMapOf<String, Deferred<T?>>()
        suspend fun get(key: String, load: suspend () -> T?): T? {
            val task = synchronized(values) {
                values[key]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }
                    ?.let { return it.second }
                flights[key] ?: scope.async(start = CoroutineStart.LAZY) {
                    val value = load()
                    if (value != null) synchronized(values) {
                        values[key] = System.currentTimeMillis() to value
                        while (values.size > 32 || values.values.sumOf { weight(it.second) } > limit)
                            values.remove(values.keys.first())
                    }
                    value
                }.also { pending ->
                    flights[key] = pending
                    pending.invokeOnCompletion {
                        synchronized(values) { if (flights[key] === pending) flights.remove(key) }
                    }
                }
            }
            task.start()
            return task.await()
        }
    }
    private val details = Cache<Detail>(1024) { 1 + it.relations.size }
    private val episodes = Cache<List<Row>>(6000) { 1 + it.size }
    private fun positive(value: String?): String? = value?.toLongOrNull()
        ?.takeIf { it > 0 }?.toString()
    private fun JSONObject.text(field: String): String? = optString(field)
        .takeUnless { it.isBlank() || it == "null" }
    private fun title(row: JSONObject): Title? {
        val ids = row.optJSONObject("ids") ?: return null
        val values = listOf("simkl", "mal", "anilist", "kitsu", "tmdb", "tvdb")
            .mapNotNull { k -> positive(ids.text(k))?.let { k to it } }.toMap().toMutableMap()
        if ("simkl" !in values) return null
        ids.text("imdb")?.takeIf { it.matches(Regex("tt[0-9]+")) }?.let { values["imdb"] = it }
        return Title(values, row.text("en_title") ?: row.text("title").orEmpty(),
            row.text("anime_type")?.lowercase().orEmpty(),
            row.text("relation_type")?.lowercase().orEmpty(),
            row.optInt("year").takeIf { it > 0 },
            row.text("poster")?.takeIf { it.matches(Regex("[A-Za-z0-9_/-]{1,160}")) }
                ?.let { "https://wsrv.nl/?url=https://simkl.in/posters/" + it + "_m.webp" })
    }

    private fun clientId(): String? = runCatching {
        SimklApi::class.java.getDeclaredField("CLIENT_ID").apply { isAccessible = true }
            .get(null) as? String
    }.getOrNull()?.takeIf(String::isNotBlank) ?: runCatching {
        Class.forName("com.lagradost.cloudstream3.BuildConfig")
            .getField("SIMKL_CLIENT_ID").get(null) as? String
    }.getOrNull()?.takeIf(String::isNotBlank) ?: runCatching {
        AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }?.authData()
            ?.let { SimklApi.getHeaders(it.token)["simkl-api-key"] }
    }.getOrNull()

    private suspend fun body(path: String): String? {
        val key = clientId() ?: return null
        return try {
            withTimeoutOrNull(6_000L) {
                gate.withPermit {
                    val response = app.get("https://api.simkl.com/$path",
                        params = mapOf("client_id" to key),
                        headers = mapOf("simkl-api-key" to key), timeout = 5L)
                    if (response.code == 200) response.text.takeIf { it.length <= 2 * 1024 * 1024 }
                    else null
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    suspend fun detail(id: String?): Detail? {
        val key = positive(id) ?: return null
        return details.get(key) {
            val raw = body("anime/$key") ?: return@get null
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@get null
            val current = title(root)?.takeIf { it.id == key && root.text("type") == "anime" }
                ?: return@get null
            val array = root.optJSONArray("relations")
            Detail(current, (0 until (array?.length() ?: 0)).mapNotNull { i ->
                array?.optJSONObject(i)?.let(::title)
            }.filter { it.id != key }.distinctBy { it.id })
        }
    }

    suspend fun rows(id: String?): List<Row>? {
        val key = positive(id) ?: return null
        return episodes.get(key) {
            val raw = body("anime/episodes/$key") ?: return@get null
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return@get null
            if (array.length() > 5000) return@get null
            (0 until array.length()).mapNotNull { i ->
                val ep = array.optJSONObject(i) ?: return@mapNotNull null
                if (ep.text("type") != "episode") return@mapNotNull null
                val local = ep.optInt("episode").takeIf { it > 0 } ?: return@mapNotNull null
                val rowId = positive(ep.optJSONObject("ids")?.text("simkl_id")) ?: return@mapNotNull null
                val tvdb = ep.optJSONObject("tvdb")
                Row(rowId, local, tvdb?.optInt("season", -1)?.takeIf { it >= 0 },
                    tvdb?.optInt("episode")?.takeIf { it > 0 })
            }
        }
    }

    /** Do not infer identity from a shared IMDb/TMDB id, or choose among duplicate coordinates. */
    suspend fun find(seed: String?, tvdb: String?, season: Int, episode: Int): Hit? {
        if (tvdb == null || season <= 0 || episode <= 0) return null
        val detail = detail(seed)?.takeIf { it.title.ids["tvdb"] == tvdb } ?: return null
        val candidates = (listOf(detail.title) + detail.relations)
            .filter { it.ids["tvdb"] == tvdb && it.type != "movie" }.distinctBy { it.id }
        if (candidates.size > 24) return null
        val matches = ArrayList<Hit>()
        for (batch in candidates.chunked(3)) {
            val results = coroutineScope { batch.map { candidate ->
                async { candidate to rows(candidate.id) }
            }.awaitAll() }
            for ((candidate, rows) in results) {
                if (rows == null) return null
                for (row in rows) if (row.season == season && row.episode == episode) {
                    matches.add(Hit(candidate, row))
                    if (matches.size > 1) return null
                }
            }
        }
        return matches.singleOrNull()
    }

    /** Replacement is all-or-nothing if any existing link matches a strong typed id. */
    fun sequence(detail: Detail, existing: Set<String>): List<Title>? {
        if (existing.isEmpty()) return null
        val current = detail.title
        val candidates = detail.relations.mapNotNull { row ->
            when {
                row.keys.any { it in current.keys } -> null
                row.relation in setOf("prequel", "sequel") -> row
                row.relation == "season 1" && current.ids["tvdb"] != null &&
                    row.ids["tvdb"] == current.ids["tvdb"] -> row.copy(relation = "prequel")
                else -> null
            }
        }
        if (candidates.none { it.keys.any(existing::contains) }) return null
        val seen = HashSet<String>()
        val result = candidates.sortedWith(compareBy<Title> { if (it.relation == "prequel") 0 else 1 }
            .thenBy { it.year ?: Int.MAX_VALUE }).filter { item ->
            if (item.keys.any(seen::contains)) false else { seen.addAll(item.keys); true }
        }
        // Keep the old list if a replacement cannot use an existing supported anime route.
        return result.takeIf { it.isNotEmpty() && it.all { row ->
            row.name.isNotBlank() && row.animeKey != null &&
                row.type in setOf("tv", "movie", "ova", "ona", "special", "music video")
        } }
    }
}
