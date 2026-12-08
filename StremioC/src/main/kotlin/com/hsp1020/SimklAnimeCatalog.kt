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
        val relation: String, val year: Int?, val poster: String?, val firstAired: String? = null) {
        val id: String get() = ids.getValue("simkl")
        val keys: Set<String> get() = ids.map { (kind, value) ->
            if (kind == "imdb") value else "$kind:$value"
        }.toSet()
        val mediaType: String get() = if (type == "movie") "movie" else "series"
    }
    /** Preserve the namespace and syntax of the actual addon entry ID. */
    data class EntryId(val kind: String, val value: String, val prefix: String,
        val qualifier: String? = null) {
        fun format(value: String, mediaType: String): String {
            val middle = when (qualifier) {
                "tv", "series" -> if (mediaType == "movie") "movie:" else "$qualifier:"
                "movie" -> if (mediaType == "movie") "movie:" else "tv:"
                else -> ""
            }
            return prefix + middle + value
        }
    }

    fun entryId(raw: String?): EntryId? {
        if (raw.isNullOrBlank()) return null
        if (raw.matches(Regex("tt[0-9]+"))) return EntryId("imdb", raw, "")
        val parts = raw.split(':')
        if (parts.size !in 2..3 || !parts[0].matches(Regex("[A-Za-z][A-Za-z0-9_-]*")))
            return null
        val kind = parts[0].lowercase()
        val qualifier = if (parts.size == 3)
            parts[1].takeIf { it in setOf("tv", "series", "movie") } ?: return null else null
        val value = parts.last()
        val normalized = if (kind == "imdb") value.takeIf { it.matches(Regex("tt[0-9]+")) }
            else positive(value)
        return normalized?.let { EntryId(kind, it, parts[0] + ":", qualifier) }
    }

    data class Detail(val title: Title, val relations: List<Title>)
    data class Row(val id: String, val local: Int, val season: Int?, val episode: Int?,
        val date: String? = null)
    data class Hit(val title: Title, val row: Row)

    // Temporary diagnostics: catalog IDs only, no auth headers or playback URLs.
    private fun audit(message: String) = android.util.Log.d("StremioSimklAudit", message)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(3)
    private const val TTL = 600_000L
    private class Cache<T>(private val limit: Int, private val weight: (T) -> Int) {
        val values = LinkedHashMap<String, Pair<Long, T>>(32, .75f, true)
        val flights = mutableMapOf<String, Deferred<T?>>()
        fun peek(key: String): T? = synchronized(values) {
            values[key]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }?.second
        }
        suspend fun get(key: String, load: suspend () -> T?): T? {
            val task = synchronized(values) {
                values[key]?.takeIf { System.currentTimeMillis() - it.first in 0 until TTL }
                    ?.let { audit("CATALOG cache key=$key"); return it.second }
                flights[key]?.also { if (key.startsWith("franchise/")) audit("FRANCHISE join key=$key") }
                    ?: scope.async(start = CoroutineStart.LAZY) {
                    val started = android.os.SystemClock.elapsedRealtime()
                    val value = load()
                    audit("CATALOG key=$key success=${value != null} ms=${android.os.SystemClock.elapsedRealtime() - started}")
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
    private val franchiseHits = Cache<Hit>(32) { 1 }
    private fun positive(value: String?): String? = value?.toLongOrNull()
        ?.takeIf { it > 0 }?.toString()
    private fun JSONObject.text(field: String): String? = optString(field)
        .takeUnless { it.isBlank() || it == "null" }
    private fun title(row: JSONObject): Title? {
        val ids = row.optJSONObject("ids") ?: return null
        val values = ids.keys().asSequence().mapNotNull { k ->
            positive(ids.text(k))?.let { k.lowercase() to it }
        }.toMap().toMutableMap()
        if ("simkl" !in values) return null
        ids.text("imdb")?.takeIf { it.matches(Regex("tt[0-9]+")) }?.let { values["imdb"] = it }
        return Title(values, row.text("en_title") ?: row.text("title").orEmpty(),
            row.text("anime_type")?.lowercase().orEmpty(),
            row.text("relation_type")?.lowercase().orEmpty(),
            row.optInt("year").takeIf { it > 0 },
            row.text("poster")?.takeIf { it.matches(Regex("[A-Za-z0-9_/-]{1,160}")) }
                ?.let { "https://wsrv.nl/?url=https://simkl.in/posters/" + it + "_m.webp" },
            row.text("first_aired"))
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
        val key = clientId()
        return try {
            withTimeoutOrNull(6_000L) {
                gate.withPermit {
                    val response = app.get("https://api.simkl.com/$path",
                        params = key?.let { mapOf("client_id" to it) } ?: emptyMap(),
                        headers = key?.let { mapOf("simkl-api-key" to it) } ?: emptyMap(), timeout = 5L)
                    audit("HTTP path=$path code=${response.code}")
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
                    tvdb?.optInt("episode")?.takeIf { it > 0 }, ep.text("date"))
            }
        }
    }

    /** Do not infer identity from a shared IMDb/TMDB id, or choose among duplicate coordinates. */
    suspend fun find(seed: String?, tvdb: String?, season: Int, episode: Int): Hit? {
        val id = positive(seed) ?: return null
        if (tvdb == null || season <= 0 || episode <= 0) return null
        return franchiseHits.get("franchise/$id/$tvdb/$season/$episode") {
            findUncached(id, tvdb, season, episode)
        }
    }

    private suspend fun findUncached(seed: String, tvdb: String, season: Int, episode: Int): Hit? {
        val started = android.os.SystemClock.elapsedRealtime()
        audit("FRANCHISE begin seed=$seed tvdb=$tvdb S${season}E$episode")
        val detail = detail(seed)?.takeIf { it.title.ids["tvdb"] == tvdb } ?: run {
            audit("FRANCHISE no verified detail seed=$seed tvdb=$tvdb")
            return null
        }
        val candidates = (listOf(detail.title) + detail.relations)
            .filter { it.ids["tvdb"] == tvdb && it.type != "movie" }.distinctBy { it.id }
        audit("FRANCHISE relations=${detail.relations.size} depth=1 candidates=${candidates.map { it.id }}")
        if (candidates.size > 24) return null
        val matches = ArrayList<Hit>()
        for (batch in candidates.chunked(3)) {
            val results = coroutineScope { batch.map { candidate ->
                async { candidate to rows(candidate.id) }
            }.awaitAll() }
            for ((candidate, rows) in results) {
                if (rows == null) {
                    audit("FRANCHISE episode list missing id=${candidate.id}")
                    return null
                }
                audit("FRANCHISE candidate=${candidate.id} rows=${rows.size}")
                for (row in rows) if (row.season == season && row.episode == episode) {
                    matches.add(Hit(candidate, row))
                    if (matches.size > 1) {
                        audit("FRANCHISE ambiguous ids=${matches.map { it.title.id }}")
                        return null
                    }
                }
            }
        }
        return matches.singleOrNull().also {
            audit("FRANCHISE result=${it?.title?.id} local=${it?.row?.local} kitsu=${it?.title?.ids?.get("kitsu")} ms=${android.os.SystemClock.elapsedRealtime() - started}")
        }
    }

    /** Compare only the original namespace; shared series IDs cannot address individual cours. */
    fun sequence(detail: Detail, source: EntryId, sourceType: String,
        existing: Set<Pair<String, String>>, splitRootRelation: String? = null): List<Title>? {
        audit("RELATION compare source=${source.kind}:${source.value} type=$sourceType current=${detail.title.ids[source.kind]} currentType=${detail.title.mediaType} links=$existing")
        if (existing.isEmpty() || detail.title.mediaType != sourceType ||
            (detail.title.ids[source.kind] != source.value && splitRootRelation == null)) {
            audit("RELATION source mismatch")
            return null
        }
        val current = detail.title
        val relations = if (splitRootRelation != null)
            detail.relations + current.copy(relation = splitRootRelation) else detail.relations
        val candidates = relations.mapNotNull { row ->
            val value = row.ids[source.kind] ?: return@mapNotNull null
            if (row.mediaType == sourceType && value == source.value) return@mapNotNull null
            if (row.name.isBlank() || row.type !in setOf("tv", "movie", "ova", "ona", "special", "music video"))
                return@mapNotNull null
            when {
                row.relation in setOf("prequel", "sequel") -> row
                row.relation == "season 1" && current.ids["tvdb"] != null &&
                    row.ids["tvdb"] == current.ids["tvdb"] -> row.copy(relation = "prequel")
                else -> null
            }
        }
        audit("RELATION raw=${detail.relations.map { "${it.relation}:${it.id}:${it.ids[source.kind]}" }} candidates=${candidates.map { it.ids[source.kind] }}")
        if (candidates.none { (it.mediaType to it.ids.getValue(source.kind)) in existing }) {
            audit("RELATION no overlap")
            return null
        }
        return candidates.distinctBy { it.mediaType to it.ids.getValue(source.kind) }
    }

    data class SeasonHint(val tvdb: String, val season: Int, val episode: Int?)
    data class RelationOrder<T>(val value: T, val label: String, val group: Int,
        val year: Int, val date: String?, val start: Pair<Int, Int>?)

    // Cache-only classification; an actual season-zero mapping overrides the TV heuristic.
    fun <T> order(value: T, label: String, row: Title?, parent: String?, relation: String,
        hint: SeasonHint?): RelationOrder<T> {
        fun day(value: String?): String? = value?.take(10)?.takeIf {
            it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
        }
        val cached = row?.let { episodes.peek(it.id) }.orEmpty()
        val detailDate = row?.let { details.peek(it.id)?.title?.firstAired }
        val regular = cached.filter { (it.season ?: 0) > 0 && it.episode != null }
        val sameParent = parent != null && (row?.ids?.get("tvdb") ?: hint?.tvdb) == parent
        val mapped = hint?.takeIf { it.tvdb == parent && it.season > 0 }
        val main = sameParent && when {
            regular.isNotEmpty() -> true
            cached.any { it.season != null } -> false
            mapped != null -> true
            else -> row?.type == "tv"
        }
        val group = (if (main) 0 else 2) + (if (relation == "prequel") 0 else 1)
        val date = day(row?.firstAired) ?: day(detailDate)
            ?: regular.mapNotNull { day(it.date) }.minOrNull()
        val start = regular.minWithOrNull(compareBy<Row> { it.season }.thenBy { it.episode })
            ?.let { it.season!! to it.episode!! }
            ?: mapped?.episode?.let { mapped.season to it }
        return RelationOrder(value, label, group,
            date?.take(4)?.toIntOrNull() ?: row?.year ?: Int.MAX_VALUE, date, start)
    }

    fun <T> sortRelations(order: List<RelationOrder<T>>): List<T> {
        val sorted = order.groupBy { it.group }.toSortedMap().values.flatMap { group ->
            // Unknown years retain chronology by known coordinates when every item has one.
            if (group.first().group < 2 && group.any { it.year == Int.MAX_VALUE } &&
                group.all { it.start != null }) {
                group.sortedWith(compareBy<RelationOrder<T>> { it.start!!.first }
                    .thenBy { it.start!!.second })
            } else group.groupBy { it.year }.toSortedMap().values.flatMap { items ->
                when {
                    items.all { it.date != null } -> items.sortedWith(compareBy<RelationOrder<T>> { it.date }
                        .thenBy { it.start?.first ?: Int.MAX_VALUE }.thenBy { it.start?.second ?: Int.MAX_VALUE })
                    items.first().group < 2 && items.all { it.start != null } ->
                        items.sortedWith(compareBy<RelationOrder<T>> { it.start!!.first }.thenBy { it.start!!.second })
                    else -> items.sortedWith(compareBy<RelationOrder<T>> { it.date ?: "9999-99-99" })
                }
            }
        }
        audit("RELATION SORT " + sorted.joinToString { "${it.group}:${it.label}:${it.year}:${it.date}:${it.start}" })
        return sorted.map { it.value }
    }
}
