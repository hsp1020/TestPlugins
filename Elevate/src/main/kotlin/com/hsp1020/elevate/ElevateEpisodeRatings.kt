package com.hsp1020.elevate

import android.content.res.Resources
import android.text.Annotation
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.View
import android.view.ViewTreeObserver
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.result.EpisodeAdapter
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/** Presentation only. The native episode score, identity and playback payload remain untouched. */
internal class ElevateEpisodeRatings(private val fragment: Fragment, private val artwork: Resources?) {
    data class Input(val data: String, val season: Int, val number: Int,
        val target: Triple<String, Int, Int>? = null, val date: String? = null,
        val sourceDate: String? = null)

    companion object {
        private val localId = Regex("^(${ElevateMediaIdentity.animePrefixPattern}):([1-9][0-9]*)(?::([0-9]+))?(?::([1-9][0-9]*))?$")
        private val imdbId = Regex("^tt[0-9]+$")
        private val imdbEpisode = Regex("^(tt[0-9]+):([0-9]+):([1-9][0-9]*)$")
        private data class Lookup(val input: Input, val key: String?, val number: Int,
            val imdb: String? = null, val season: Int? = null)

        private fun mappingKey(m: ElevateAnimeIdResolver.Mapping, kind: String): String? = when (kind) {
            "kitsu" -> m.kitsu
            "mal" -> m.mal
            "anilist" -> m.anilist
            else -> null
        }

        // A missing external ID is not a mismatch. Only bridge through an exact
        // source mapping and another matching anime-local ID, never a shared series ID alone.
        private fun matchesCatalogTitle(title: SimklCatalog.Title, kind: String, id: String,
            mapped: ElevateAnimeIdResolver.Mapping?): Boolean {
            title.ids[kind]?.let { return it == id }
            if (mapped == null || mappingKey(mapped, kind) != id || mapped.simkl != title.id)
                return false
            val anime = listOf("kitsu" to mapped.kitsu, "mal" to mapped.mal, "anilist" to mapped.anilist)
            val claims = anime + listOf("imdb" to mapped.imdb, "tmdb" to mapped.tmdb, "tvdb" to mapped.tvdb)
            return anime.any { (field, expected) -> expected != null && title.ids[field] == expected } &&
                claims.none { (field, expected) ->
                    val actual = title.ids[field]
                    expected != null && actual != null && expected != actual
                }
        }

        private fun lookup(input: Input, ids: ElevateMediaIdentity.Ids, titleId: String?): Lookup? {
            if (input.season <= 0 || input.number <= 0) return null
            val json = runCatching { JSONObject(input.data) }.getOrNull()
            fun text(key: String) = json?.optString(key)?.takeIf { it.isNotBlank() && it != "null" }
            fun number(key: String) = json?.optInt(key, -1)?.takeIf { it >= 0 }
            if (number("season") == 0 || number("imdbSeason") == 0) return null
            val raw = text("id") ?: input.data.takeIf { localId.matches(it) || imdbEpisode.matches(it) }
            // An episode's own identity outranks the page's anime title ID.
            // A numbered native ID remains title-local even if it has a stream IMDb alias.
            val local = localId.matchEntire(raw.orEmpty())
            if (local != null && local.groupValues[3].isNotEmpty()) {
                val kind = local.groupValues[1]
                val id = local.groupValues[2]
                val a = local.groupValues[3].toIntOrNull() ?: return null
                val b = local.groupValues[4].toIntOrNull()
                if (b != null && a == 0) return null
                val n = b ?: a
                if (n <= 0) return null
                return Lookup(input, "$kind:$id", n)
            }
            val explicit = listOfNotNull(raw, text("streamImdbEpisodeId"))
                .firstNotNullOfOrNull { imdbEpisode.matchEntire(it) }
            if (explicit != null) {
                val s = explicit.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
                val n = explicit.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
                return Lookup(input, null, n, explicit.groupValues[1], s)
            }
            // Resolution supplies localTitle only for a title-scoped season.
            // originalAnimeId is page-wide and cannot prove an episode's local ID.
            val scoped = localId.matchEntire(titleId.orEmpty())
            if (scoped != null && input.season == 1 &&
                (local == null || local.groupValues[1] == scoped.groupValues[1] &&
                    local.groupValues[2] == scoped.groupValues[2])) {
                return Lookup(input, "${scoped.groupValues[1]}:${scoped.groupValues[2]}", input.number)
            }
            // Without title scope, an anime title ID cannot establish IMDb S/E
            // from display numbers. Require explicit IMDb coordinates instead.
            if ((local != null || localId.matches(text("originalAnimeId").orEmpty()) ||
                    localId.matches(ids.original.orEmpty())) &&
                (number("imdbSeason") == null || number("imdbEpisode") == null)) return null
            val imdb = (text("imdbId") ?: raw?.takeIf(imdbId::matches) ?: ids.imdb)
                ?.takeIf(imdbId::matches) ?: return null
            if (raw?.startsWith("tmdb:") == true &&
                (number("imdbSeason") == null || number("imdbEpisode") == null)) return null
            val s = number("imdbSeason") ?: input.season
            val n = number("imdbEpisode") ?: input.number
            if (s <= 0 || n <= 0) return null
            return Lookup(input, null, n, imdb, s)
        }

        // Temporary rating diagnostics. Never log URLs, credentials or full playback payloads.
        private fun diag(stage: String, fields: String) = MetaTrace.log("ER_DIAG", "step=$stage $fields")
        private fun episodeKey(input: Input): String =
            "ep=${input.season}:${input.number} data=${input.data.hashCode()} target=${input.target}"

        private val graphMalUrl = Regex("""^https?://(?:www\.)?myanimelist\.net/anime/([1-9][0-9]*)(?:/[^/?#]+)?/episode/([1-9][0-9]*)/?(?:[?#].*)?$""",
            RegexOption.IGNORE_CASE)
        private data class GraphRow(val rating: Double?, val date: String?, val tmdb: Pair<Int, Int>?,
            val mal: Pair<String, Int>?)
        private data class GraphIndex(val imdb: Map<Pair<Int, Int>, GraphRow>,
            val tmdb: Map<Pair<Int, Int>, GraphRow>, val mal: Map<Pair<String, Int>, GraphRow>,
            val size: Int)
        private data class GraphCache(val at: Long, val rows: GraphIndex)
        private val graphScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val graphGate = Semaphore(3)
        private val graphCache = LinkedHashMap<String, GraphCache>(32, .75f, true)
        private val graphFlights = mutableMapOf<String, Deferred<GraphIndex?>>()

        private fun validScore(score: Double?): Boolean =
            score != null && score.isFinite() && score > 0 && score <= 10

        private suspend fun graphRows(tmdb: String): GraphIndex? {
            val task = synchronized(graphCache) {
                graphCache[tmdb]?.takeIf {
                    System.currentTimeMillis() - it.at in 0 until 1_800_000L
                }?.let { diag("GRAPH_CACHE", "tmdb=$tmdb rows=${it.rows.size}"); return it.rows }
                graphCache.remove(tmdb)
                graphFlights[tmdb] ?: graphScope.async(start = CoroutineStart.LAZY) {
                    val rows = try {
                        withTimeoutOrNull(2_000L) {
                            graphGate.withPermit {
                                val response = app.get("https://seriesgraph.com/api/shows/$tmdb/season-ratings",
                                    timeout = 2L)
                                diag("GRAPH_HTTP", "tmdb=$tmdb code=${response.code}")
                                if (response.code != 200 || response.text.length > 2 * 1024 * 1024)
                                    return@withPermit null
                                val seasons = JSONArray(response.text)
                                val rows = mutableListOf<Triple<Pair<Int, Int>, String, GraphRow>>()
                                for (i in 0 until seasons.length()) {
                                    val episodes = seasons.optJSONObject(i)?.optJSONArray("episodes") ?: continue
                                    for (j in 0 until episodes.length()) {
                                        val ep = episodes.optJSONObject(j) ?: continue
                                        val season = ep.optInt("season_number", -1)
                                        val number = ep.optInt("episode_number", -1)
                                        diag("GRAPH_RAW", "tmdb=$tmdb row=$i:$j imdb=${ep.opt("tconst")} s=$season e=$number ts=${ep.opt("tmdb_season_number")} te=${ep.opt("tmdb_episode_number")} mal=${ep.optString("mal_url").substringBefore('?').substringBefore('#').take(200)} imdbRating=${ep.opt("imdb_rating")} hasImdbRating=${ep.has("imdb_rating")} voteAverage=${ep.opt("vote_average")} date=${ep.opt("air_date")}")
                                        if (season <= 0 || number <= 0) continue
                                        val imdb = ep.optString("tconst")
                                        val tmdbSeason = ep.optInt("tmdb_season_number", -1)
                                        val tmdbEpisode = ep.optInt("tmdb_episode_number", -1)
                                        val target = (tmdbSeason to tmdbEpisode)
                                            .takeIf { tmdbSeason >= 0 && tmdbEpisode > 0 }
                                        // An explicit null IMDb rating is unrated, not a community score.
                                        val score = if (ep.has("imdb_rating")) ep.optDouble("imdb_rating", Double.NaN)
                                            else ep.optDouble("vote_average", Double.NaN)
                                        val mal = graphMalUrl.matchEntire(ep.optString("mal_url"))?.let { match ->
                                            match.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
                                                ?.let { match.groupValues[1] to it }
                                        }
                                        rows.add(Triple(season to number, imdb, GraphRow(
                                            score.takeIf { validScore(it) },
                                            ep.optString("air_date").takeIf { it.isNotBlank() && it != "null" },
                                            target, mal)))
                                    }
                                }
                                val identities = rows.groupingBy { it.second }.eachCount()
                                val imdbCounts = rows.groupingBy { it.first }.eachCount()
                                val tmdbCounts = rows.mapNotNull { it.third.tmdb }.groupingBy { it }.eachCount()
                                val byImdb = mutableMapOf<Pair<Int, Int>, GraphRow>()
                                val byTmdb = mutableMapOf<Pair<Int, Int>, GraphRow>()
                                val malCounts = rows.mapNotNull { it.third.mal }.groupingBy { it }.eachCount()
                                val byMal = mutableMapOf<Pair<String, Int>, GraphRow>()
                                for ((key, imdb, row) in rows) {
                                    diag("GRAPH_INDEX_ROW", "tmdb=$tmdb imdb=$imdb coord=$key target=${row.tmdb} mal=${row.mal} rating=${row.rating} validId=${imdbId.matches(imdb)} idCount=${identities[imdb]} imdbCount=${imdbCounts[key]} tmdbCount=${row.tmdb?.let { tmdbCounts[it] }} malCount=${row.mal?.let { malCounts[it] }}")
                                    if (!imdbId.matches(imdb) || identities[imdb] != 1) continue
                                    if (imdbCounts[key] == 1) byImdb[key] = row
                                    val target = row.tmdb
                                    if (target != null && tmdbCounts[target] == 1) byTmdb[target] = row
                                    val mal = row.mal
                                    if (mal != null && malCounts[mal] == 1) byMal[mal] = row
                                }
                                diag("GRAPH_INDEX", "tmdb=$tmdb rows=${rows.size} imdb=${byImdb.size} tmdbKeys=${byTmdb.size} mal=${byMal.size} ratedImdb=${byImdb.values.count { validScore(it.rating) }}")
                                GraphIndex(byImdb, byTmdb, byMal, rows.size)
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { diag("GRAPH_ERROR", "tmdb=$tmdb type=${e.javaClass.simpleName}"); null }
                    if (rows == null) diag("GRAPH_EMPTY", "tmdb=$tmdb")
                    if (rows != null && (rows.imdb.values.any { validScore(it.rating) } ||
                            rows.tmdb.values.any { validScore(it.rating) } ||
                            rows.mal.values.any { validScore(it.rating) })) synchronized(graphCache) {
                        graphCache[tmdb] = GraphCache(System.currentTimeMillis(), rows)
                        while (graphCache.size > 32 || graphCache.values.sumOf { it.rows.size } > 6000)
                            graphCache.remove(graphCache.keys.first())
                    }
                    rows
                }.also { pending ->
                    graphFlights[tmdb] = pending
                    pending.invokeOnCompletion {
                        synchronized(graphCache) {
                            if (graphFlights[tmdb] === pending) graphFlights.remove(tmdb)
                        }
                    }
                }
            }
            task.start()
            return task.await()
        }

        // Prefer the API's explicit TMDB coordinates. Its season_number can be
        // a synthetic ordering when several IMDb titles share one TMDB series.
        private suspend fun fetchGraph(inputs: List<Input>, ids: ElevateMediaIdentity.Ids,
            titleId: String?, mappings: List<ElevateAnimeIdResolver.Mapping>,
            sourceKitsuData: String?, result: MutableMap<String, Double?>) = coroutineScope {
            // Keep even unrated rows for identity checks; do not look up another
            // episode just because an exact TMDB match has no score.
            val indexes = mutableMapOf<String, GraphIndex?>()
            suspend fun loadTitles(titles: Set<String>) {
                val fetched = titles.filterNot { indexes.containsKey(it) }.map { tmdb ->
                    async { tmdb to graphRows(tmdb) }
                }.awaitAll()
                indexes.putAll(fetched)
            }
            fun validTmdb(id: String) = id.toLongOrNull()?.let { it > 0 } == true
            val format = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            fun accept(input: Input, row: GraphRow, route: String) {
                val score = row.rating ?: run {
                    diag("GRAPH_REJECT", "${episodeKey(input)} route=$route reason=UNRATED row=$row")
                    return
                }
                val expected = input.date?.take(10)
                val actual = row.date?.take(10)
                if (expected != null && actual != null) {
                    val days = runCatching {
                        kotlin.math.abs(format.parse(expected)!!.time - format.parse(actual)!!.time) / 86_400_000L
                    }.getOrNull()
                    if (days != null && days >= 30) {
                        diag("GRAPH_REJECT", "${episodeKey(input)} route=$route reason=DATE days=$days expected=$expected actual=$actual row=$row")
                        return
                    }
                }
                diag("GRAPH_ACCEPT", "${episodeKey(input)} route=$route rating=$score row=$row")
                result[input.data] = score
            }

            val supplied = ElevateAnimeIdResolver.sourceKitsuImdbIdentities(sourceKitsuData)
            // Reuse exact local IDs, including already verified IMDb -> local
            // mappings. No resolver or MAL network request is needed here.
            fun malCoordinate(item: Lookup): Pair<String, Int>? {
                val key = item.key
                if (key != null) {
                    val kind = key.substringBefore(':')
                    val id = key.substringAfter(':')
                    val mal = if (kind == "mal") id else
                        (mappings.filter { mappingKey(it, kind) == id }.mapNotNull { it.mal } +
                            listOfNotNull(ids.mal?.takeIf {
                                (kind == "kitsu" && ids.kitsu == id) ||
                                    (kind == "anilist" && ids.anilist == id)
                            })).distinct().singleOrNull()
                    return mal?.let { it to item.number }
                }
                val coord = imdbCoordinate(item, explicitOnly = true) ?: return null
                val source = supplied?.takeIf { it.first == coord.first }?.second
                    ?.get(coord.second to coord.third)
                val verified = ElevateAnimeIdResolver.cachedVerifiedEpisode(coord.first, coord.second, coord.third)
                val fromVerified = verified?.let { hit -> hit.mapping.mal?.let { it to hit.localEpisode } }
                val fromSource = source?.let { (kitsu, local) ->
                    val mal = (mappings.filter { it.kitsu == kitsu && (it.episodeImdb == null || it.episodeImdb == coord.first) }
                        .mapNotNull { it.mal } + listOfNotNull(ids.mal?.takeIf { ids.kitsu == kitsu }))
                        .distinct().singleOrNull()
                    mal?.let { it to local }
                }
                return listOfNotNull(fromVerified, fromSource).distinct().singleOrNull()
            }
            val allLookups = inputs.mapNotNull { input ->
                val item = lookup(input, ids, titleId)
                val json = runCatching { JSONObject(input.data) }.getOrNull()
                diag("INPUT", "${episodeKey(input)} rawId=${json?.optString("id")?.takeIf { localId.matches(it) || imdbEpisode.matches(it) || imdbId.matches(it) || it.matches(Regex("tmdb:[0-9:]+")) }} original=${json?.optString("originalAnimeId")} imdbId=${json?.optString("imdbId")} imdbSeason=${json?.opt("imdbSeason")} imdbEpisode=${json?.opt("imdbEpisode")} streamImdb=${json?.optString("streamImdbEpisodeId")} local=${item?.key} number=${item?.number} lookupImdb=${item?.imdb} lookupSeason=${item?.season} explicit=${item?.let { imdbCoordinate(it, true) }} date=${input.date} sourceDate=${input.sourceDate}")
                item
            }
            val localClaims = allLookups.mapNotNull { item ->
                malCoordinate(item)?.let { item to it }
            }
            val malCoordinates = localClaims.groupBy { it.second }.values.flatMap { claims ->
                if (claims.map { it.first.input.season to it.first.input.number }.distinct().size == 1) claims
                else emptyList()
            }.toMap()
            for ((item, mal) in localClaims) diag("MAL_CLAIM", "${episodeKey(item.input)} mal=$mal retained=${item in malCoordinates}")
            val malByData = malCoordinates.entries.associate { it.key.input.data to it.value }
            fun malBelongsToTitle(mal: Pair<String, Int>, tmdb: String): Boolean {
                val claims = (mappings.filter { it.mal == mal.first }.mapNotNull { it.tmdb } +
                    listOfNotNull(ids.tmdb?.takeIf { ids.mal == mal.first })).distinct()
                return claims.isEmpty() || tmdb in claims
            }
            val targets = inputs.filter { it.season > 0 && it.number > 0 &&
                it.target?.let { target -> validTmdb(target.first) && target.second >= 0 && target.third > 0 } == true }
                .groupBy { it.target!!.first }
            // Publish each completed title before awaiting the others so a timeout
            // cannot discard an already completed TMDB match.
            val direct = targets.map { (tmdb, items) ->
                async {
                    val index = graphRows(tmdb)
                    synchronized(indexes) {
                        indexes[tmdb] = index
                        for (input in items) {
                            val target = input.target!!
                            val row = index?.tmdb?.get(target.second to target.third)
                            val mal = malByData[input.data]
                            val local = mal?.takeIf { malBelongsToTitle(it, tmdb) }
                                ?.let { index?.mal?.get(it) }
                            // A proven local identity is independent of provider season layout.
                            diag("GRAPH_DIRECT", "${episodeKey(input)} mal=$mal malBelongs=${mal?.let { malBelongsToTitle(it, tmdb) }} localRow=$local tmdbRow=$row")
                            if (local != null) accept(input, local, "MAL_DIRECT")
                            else if (row != null && (mal == null || row.mal == null || row.mal == mal))
                                accept(input, row, "TMDB_DIRECT")
                            else diag("GRAPH_REJECT", "${episodeKey(input)} reason=${if (row == null) "NO_TMDB_ROW" else "MAL_CONFLICT"} mal=$mal row=$row")
                        }
                    }
                }
            }
            direct.awaitAll()
            val unmapped = indexes.filterValues { index ->
                index?.imdb?.values?.any { it.tmdb == null && validScore(it.rating) } == true ||
                    index?.mal?.values?.any { it.tmdb == null } == true
            }
            val lookups = allLookups.filter { item ->
                val input = item.input
                val target = input.target
                input.data !in result && (target == null ||
                    malCoordinates[item]?.let { malBelongsToTitle(it, target.first) &&
                        indexes[target.first]?.mal?.containsKey(it) == true } == true ||
                    unmapped[target.first]?.let { index ->
                        (target.second to target.third) !in index.tmdb
                    } == true)
            }

            val pendingSet = lookups.toHashSet()
            for (item in allLookups) if (item.input.data !in result)
                diag("GRAPH_PENDING", "${episodeKey(item.input)} eligible=${item in pendingSet} mal=${malCoordinates[item]} unmapped=${item.input.target?.first?.let { it in unmapped }}")
            val malGroups = lookups.mapNotNull { item ->
                val mal = malCoordinates[item] ?: return@mapNotNull null
                val target = item.input.target?.first
                val tmdb = target ?: (mappings.filter { it.mal == mal.first }.mapNotNull { it.tmdb } +
                    listOfNotNull(ids.tmdb?.takeIf { ids.mal == mal.first })).distinct().singleOrNull()
                tmdb?.takeIf { validTmdb(it) && malBelongsToTitle(mal, it) }?.let { it to item }
            }.groupBy({ it.first }, { it.second })
            loadTitles(malGroups.keys)
            val malMatched = mutableSetOf<Lookup>()
            for ((tmdb, items) in malGroups) {
                val index = indexes[tmdb] ?: continue
                for (item in items) {
                    val mal = malCoordinates[item] ?: continue
                    val row = index.mal[mal] ?: continue
                    // Even an unrated exact MAL row must not pick another IMDb row.
                    malMatched.add(item)
                    accept(item.input, row, "MAL_FALLBACK")
                }
            }
            val coordinates = mutableMapOf<Lookup, Triple<String, Int, Int>>()
            val pending = mutableMapOf<String, MutableList<Lookup>>()
            for (item in lookups) {
                if (item in malMatched) continue
                val explicit = imdbCoordinate(item, explicitOnly = true)
                if (explicit != null) {
                    coordinates[item] = explicit
                    continue
                }
                // A source explicitly addressed by IMDb uses its own episode ordering.
                val origin = ids.original
                if (item.key == null && item.imdb != null && origin == item.imdb &&
                    !item.input.data.contains("tmdb:")) {
                    imdbCoordinate(item)?.let { coordinates[item] = it }
                    continue
                }
                val key = item.key ?: continue
                val kind = key.substringBefore(':')
                val id = key.substringAfter(':')
                val candidates = mappings.filter { mappingKey(it, kind) == id }
                    .mapNotNull { it.episodeImdb }.distinct()
                val imdb = if (candidates.isEmpty()) ids.imdb else candidates.singleOrNull()
                if (imdb != null) pending.getOrPut(imdb) { mutableListOf() }.add(item)
            }
            // Reuse the same title-local reverse lookup as the SIMKL split bridge.
            val reversed = pending.map { (imdb, items) ->
                async {
                    reverseImdb(items, imdb, mappings, supplied?.takeIf { it.first == imdb }?.second)
                        .map { (item, season, episode) -> item to Triple(imdb, season, episode) }
                }
            }.awaitAll().flatten()
            reversed.forEach { (item, coordinate) -> coordinates[item] = coordinate }
            for (item in lookups) diag("GRAPH_COORD", "${episodeKey(item.input)} local=${item.key} number=${item.number} malMatched=${item in malMatched} imdb=${coordinates[item]}")

            fun title(item: Lookup, imdb: String): String? {
                val key = item.key
                val paired = mappings.filter { it.episodeImdb == imdb }
                val exact = key?.let {
                    paired.filter { m -> mappingKey(m, it.substringBefore(':')) == it.substringAfter(':') }
                }.orEmpty()
                val candidates = ((if (exact.isNotEmpty()) exact else paired).mapNotNull { it.tmdb } +
                    listOfNotNull(ids.tmdb?.takeIf { ids.imdb == imdb })).distinct()
                val target = item.input.target?.first
                // The existing verified target can disambiguate a multi-title mapping.
                val chosen = if (target != null) {
                    if (target in candidates) target
                    else if (candidates.isEmpty() && ids.imdb == imdb &&
                        mappings.none { it.tmdb == target && it.episodeImdb != null && it.episodeImdb != imdb }) target
                    else null
                } else candidates.singleOrNull()
                return chosen?.takeIf { it.toLongOrNull()?.let { n -> n > 0 } == true }
            }
            val groups = coordinates.mapNotNull { (item, coordinate) ->
                title(item, coordinate.first)?.let { it to (item to coordinate) }
            }.groupBy({ it.first }, { it.second })
            for ((item, coord) in coordinates) diag("GRAPH_TITLE", "${episodeKey(item.input)} imdb=$coord tmdb=${title(item, coord.first)}")
            loadTitles(groups.keys)
            for ((tmdb, items) in groups) {
                val index = indexes[tmdb] ?: continue
                val parents = (mappings.filter { it.tmdb == tmdb }.flatMap { listOfNotNull(it.imdb, it.episodeImdb) } +
                    listOfNotNull(ids.imdb?.takeIf { ids.tmdb == tmdb })).toSet()
                // A merged title can have several IMDb parents. Its synthetic
                // season numbers cannot safely identify an original IMDb episode.
                val conflictingParents = inputs.asSequence().filter { it.target?.first == tmdb }
                    .mapNotNull { input ->
                        val target = input.target ?: return@mapNotNull null
                        val directRow = index.tmdb[target.second to target.third] ?: return@mapNotNull null
                        val item = lookup(input, ids, titleId) ?: return@mapNotNull null
                        val coord = imdbCoordinate(item, explicitOnly = true) ?: return@mapNotNull null
                        coord.first.takeIf { index.imdb[coord.second to coord.third] !== directRow }
                    }.toSet()
                for ((item, coord) in items) {
                    val knownParent = parents.singleOrNull()
                        ?: ids.imdb?.takeIf { parents.isEmpty() && item.input.target?.first == tmdb }
                    diag("GRAPH_IMDB", "${episodeKey(item.input)} coord=$coord parent=$knownParent parents=$parents conflicting=$conflictingParents row=${index.imdb[coord.second to coord.third]} mal=${malCoordinates[item]}")
                    if (knownParent != coord.first || coord.first in conflictingParents) continue
                    val row = index.imdb[coord.second to coord.third] ?: continue
                    // Never override an explicit (including conflicting) TMDB mapping.
                    if (item.input.target != null && row.tmdb != null) continue
                    val mal = malCoordinates[item]
                    if (mal != null && row.mal != null && mal != row.mal) continue
                    accept(item.input, row, "IMDB_FALLBACK")
                }
            }
            Unit
        }

        /** Prefer SeriesGraph; keep the full legacy request for any missing score. */
        suspend fun fetch(inputs: List<Input>, ids: ElevateMediaIdentity.Ids, titleId: String?,
            mappings: List<ElevateAnimeIdResolver.Mapping>, anime: Boolean,
            sourceExactSeasons: Set<Int> = emptySet(),
            sourceKitsuData: String? = null): Map<String, Double?> {
            diag("START", "ids=$ids title=$titleId anime=$anime inputs=${inputs.size} exactSeasons=$sourceExactSeasons mappings=${mappings.size}")
            for (m in mappings) diag("MAPPING", "mal=${m.mal} kitsu=${m.kitsu} al=${m.anilist} simkl=${m.simkl} imdb=${m.imdb} episodeImdb=${m.episodeImdb} imdbSeason=${m.imdbSeason} imdbStart=${m.imdbFromEpisode} tmdb=${m.tmdb} tmdbSeason=${m.tmdbSeason} tmdbStart=${m.tmdbFromEpisode} tvdb=${m.tvdb} tvdbSeason=${m.tvdbSeason} tvdbStart=${m.tvdbFromEpisode} absolute=${m.tvdbAbsoluteOrder} tvdbRanges=${m.tvdbRanges} tmdbRanges=${m.tmdbRanges}")
            val primary = mutableMapOf<String, Double?>()
            try {
                val completed = withTimeoutOrNull(2_000L) {
                    fetchGraph(inputs, ids, titleId, mappings, sourceKitsuData, primary)
                }
                diag("GRAPH_STATUS", "tmdb=${ids.tmdb} timeout=${completed == null} rated=${primary.size}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { diag("GRAPH_ERROR", "tmdb=${ids.tmdb} type=${e.javaClass.simpleName}") }
            // A source date strictly beyond the next UTC day is unambiguously
            // future across time zones. Missing or contradictory dates retain the legacy lookup.
            val format = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val tomorrow = System.currentTimeMillis() / 86_400_000L + 1
            fun day(raw: String?): Long? = raw?.take(10)?.takeIf {
                it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
            }?.let { runCatching { format.parse(it)?.time?.div(86_400_000L) }.getOrNull() }
            if (inputs.all { input ->
                    validScore(primary[input.data]) ||
                        (day(input.sourceDate)?.let { it > tomorrow } == true &&
                            (input.date == null || day(input.date)?.let { it > tomorrow } == true))
                }) {
                diag("END", "tmdb=${ids.tmdb} requested=${inputs.size} graph=${primary.size} fallback=SKIPPED")
                for (input in inputs) diag("FINAL", "${episodeKey(input)} graph=${primary[input.data]} simkl=SKIPPED result=${primary[input.data]} sourceDate=${input.sourceDate}")
                return primary
            }
            diag("GRAPH_END", "tmdb=${ids.tmdb} requested=${inputs.size} rated=${primary.values.count { validScore(it) }} fallback=true")
            val fallback = try {
                fetchSimkl(inputs, ids, titleId, mappings, anime, sourceExactSeasons, sourceKitsuData)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { diag("SIMKL_ERROR", "tmdb=${ids.tmdb} type=${e.javaClass.simpleName}"); emptyMap() }
            for (input in inputs) diag("FINAL", "${episodeKey(input)} graph=${primary[input.data]} graphPresent=${input.data in primary} simkl=${fallback[input.data]} simklPresent=${input.data in fallback} result=${if (input.data in primary) primary[input.data] else fallback[input.data]}")
            diag("END", "tmdb=${ids.tmdb} requested=${inputs.size} graph=${primary.values.count { validScore(it) }} simkl=${fallback.values.count { validScore(it) }}")
            return fallback + primary
        }

        /** Resolve title-local rows once per distinct source title, never once per episode. */
        private suspend fun fetchSimkl(inputs: List<Input>, ids: ElevateMediaIdentity.Ids, titleId: String?,
            mappings: List<ElevateAnimeIdResolver.Mapping>, anime: Boolean,
            sourceExactSeasons: Set<Int>,
            sourceKitsuData: String?): Map<String, Double?> = coroutineScope {
            val completed = mutableMapOf<String, Double?>()
            withTimeoutOrNull(12_000L) {
                if (!anime) return@withTimeoutOrNull fetchTv(inputs, ids)
                val lookups = inputs.mapNotNull { lookup(it, ids, titleId) }
                val imdbs = lookups.mapNotNull { it.imdb }.distinct()
                if (imdbs.size > 8) return@withTimeoutOrNull emptyMap()
                val seedJob = (mappings.firstOrNull { it.simkl != null }?.simkl ?: ids.simkl)
                    ?.let { id -> async { SimklCatalog.detail(id) } }
                val supplied = ElevateAnimeIdResolver.sourceKitsuImdbIdentities(sourceKitsuData)
                val exact = imdbs.map { imdb ->
                    async {
                        val source = supplied?.takeIf { it.first == imdb }?.second
                        val identities = if (source != null && lookups.all { item ->
                                item.imdb != imdb || source.containsKey((item.season ?: 0) to item.number)
                            }) {
                            MetaTrace.log("KITSU_CACHE", "key=$imdb state=SOURCE_DATA origin=EPISODE_RATINGS")
                            source
                        } else ElevateAnimeIdResolver.kitsuApiImdbIdentities(imdb)
                        diag("KITSU_COORDS", "imdb=$imdb count=${identities.size}")
                        for ((coordinate, local) in identities)
                            diag("KITSU_ROW", "imdb=$imdb coordinate=$coordinate local=$local")
                        imdb to identities
                    }
                }.awaitAll().toMap()
                val local = lookups.mapNotNull { item ->
                    if (item.key != null) Triple(item.input.data, item.key, item.number)
                    else {
                        val imdb = item.imdb ?: return@mapNotNull null
                        val season = item.season ?: return@mapNotNull null
                        val pair = exact[imdb]?.get(season to item.number)
                            ?: ElevateAnimeIdResolver.cachedVerifiedEpisode(imdb, season, item.number)
                                ?.let { hit -> hit.mapping.kitsu?.let { it to hit.localEpisode } }
                        pair?.let { (kitsu, episode) ->
                            Triple(item.input.data, "kitsu:$kitsu", episode)
                        }
                    }
                }.groupBy { it.first }.mapNotNull { (_, rows) -> rows.distinct().singleOrNull() }
                val localByData = local.associateBy { it.first }
                for (item in lookups) {
                    val selected = localByData[item.input.data]
                    diag("SIMKL_LOCAL", "${episodeKey(item.input)} lookup=${item.key}:${item.number} imdb=${item.imdb}:${item.season} selected=${selected?.second}:${selected?.third}")
                }
                val groups = local.groupBy { it.second }
                if (groups.size > 48) {
                    seedJob?.cancel()
                    return@withTimeoutOrNull emptyMap()
                }

                val seed = seedJob?.await()
                suspend fun fetchGroups(requestedGroups: Map<String, List<Triple<String, String, Int>>>,
                    candidates: List<ElevateAnimeIdResolver.Mapping>, catalog: SimklCatalog.Detail?): Map<String, SimklCatalog.Hit> {
                    val titles = (listOfNotNull(catalog?.title) + catalog?.relations.orEmpty())
                    val gate = Semaphore(3)
                    return requestedGroups.map { (key, requested) ->
                        async {
                            gate.withPermit {
                                val kind = key.substringBefore(':')
                                val id = key.substringAfter(':')
                                val relation = titles.filter { key in it.keys }.singleOrNull()
                                val mapped = if (relation != null) null else
                                    candidates.firstOrNull { mappingKey(it, kind) == id && it.simkl != null }
                                        ?: ElevateAnimeIdResolver.resolve(kind, id)
                                val title = relation ?: mapped?.takeIf { mappingKey(it, kind) == id }
                                    ?.simkl?.let { SimklCatalog.detail(it)?.title }
                                diag("SIMKL_TITLE", "key=$key requested=${requested.size} relation=${relation?.id} mappedSimkl=${mapped?.simkl} title=${title?.ids}")
                                if (title == null || !matchesCatalogTitle(title, kind, id, mapped)) {
                                    diag("SIMKL_REJECT", "key=$key reason=TITLE_IDENTITY")
                                    return@withPermit emptyList<Pair<String, SimklCatalog.Hit>>()
                                }
                                val rows = SimklCatalog.rows(title.id).orEmpty()
                                    .groupBy { it.local }.mapNotNull { (n, matches) ->
                                        matches.singleOrNull()?.let { n to it }
                                    }.toMap()
                                val result = requested.mapNotNull { (data, _, n) ->
                                    val row = rows[n]
                                    diag("SIMKL_ROW", "key=$key data=${data.hashCode()} local=$n simkl=${title.id} row=$row")
                                    row?.let { data to SimklCatalog.Hit(title, it) }
                                }
                                result
                            }
                        }
                    }.awaitAll().flatten().toMap()
                }
                var direct = fetchGroups(groups, mappings, seed)
                direct.forEach { (data, hit) -> completed[data] = hit.row.rating }
                var ratingMappings = mappings
                if (seed != null && completed.size < lookups.size)
                    completed.putAll(franchiseRatings(lookups, direct, seed, mappings))
                if (completed.size < lookups.size && sourceExactSeasons.isNotEmpty()) {
                    // TMDB coordinates alone do not establish SIMKL/Kitsu identity.
                    // Only pending IMDb coordinates from source-complete seasons need this lookup.
                    val pendingSeasons = lookups.filter {
                        it.input.season in sourceExactSeasons && it.input.data !in completed
                    }.mapNotNull { item ->
                        imdbCoordinate(item)
                    }.groupBy { it.first to it.second }
                    val fallbackGate = Semaphore(5)
                    val extra = pendingSeasons.map { (key, rows) ->
                        async {
                            fallbackGate.withPermit {
                                val (imdb, season) = key
                                if (mappings.any { it.episodeImdb == imdb && it.imdbSeason == season &&
                                        it.simkl != null && it.tvdb != null && it.tvdbFromEpisode != null &&
                                        it.imdbFromEpisode != null }) return@withPermit null
                                val mapped = ElevateAnimeIdResolver.resolveImdbSeason(imdb, season, "EPISODE_RATINGS")
                                    ?.takeIf { it.episodeImdb == imdb && it.imdbSeason == season && it.simkl != null }
                                mapped ?: ElevateAnimeIdResolver.verifiedEpisode(imdb, season,
                                    rows.minOf { it.third }, feature = "EPISODE_RATINGS")?.mapping
                            }
                        }
                    }.awaitAll().filterNotNull()
                    ratingMappings = (mappings + extra).distinct()
                    if (extra.isNotEmpty()) {
                        val ratingSeed = seed ?: extra.firstOrNull { it.simkl != null }?.simkl
                            ?.let { SimklCatalog.detail(it) }
                        // verifiedEpisode can discover a local coordinate missing from the first Kitsu table.
                        // Feed that confirmed coordinate through the same direct rating route.
                        val recoveredGroups = lookups.mapNotNull { item ->
                            if (item.input.data in completed || item.input.season !in sourceExactSeasons ||
                                item.key != null) return@mapNotNull null
                            val imdb = item.imdb ?: return@mapNotNull null
                            val season = item.season ?: return@mapNotNull null
                            val hit = ElevateAnimeIdResolver.cachedVerifiedEpisode(imdb, season, item.number)
                                ?: return@mapNotNull null
                            val kitsu = hit.mapping.kitsu ?: return@mapNotNull null
                            Triple(item.input.data, "kitsu:$kitsu", hit.localEpisode)
                        }.groupBy { it.second }
                        if (recoveredGroups.isNotEmpty()) {
                            val recovered = fetchGroups(recoveredGroups, ratingMappings, ratingSeed)
                            direct = direct + recovered
                            recovered.forEach { (data, hit) -> completed[data] = hit.row.rating }
                        }
                        if (ratingSeed != null && completed.size < lookups.size) {
                            val remaining = lookups.filter { it.input.data in direct || it.input.data !in completed }
                            completed.putAll(franchiseRatings(remaining, direct, ratingSeed, ratingMappings))
                        }
                    }
                }
                if (completed.size < lookups.size) {
                    val pending = lookups.filter { it.key?.substringBefore(':') in ElevateMediaIdentity.animePrefixes &&
                        it.input.data !in completed }.mapNotNull { item ->
                        val key = item.key ?: return@mapNotNull null
                        val parents = ratingMappings.filter { mappingKey(it, key.substringBefore(':')) == key.substringAfter(':') }
                            .mapNotNull { it.episodeImdb }.distinct()
                        val parent = if (parents.isEmpty()) ids.imdb else parents.singleOrNull()
                        parent?.let { it to item }
                    }.groupBy({ it.first }, { it.second })
                    for ((parent, items) in pending) {
                        val bridge = splitRatings(items, parent, ratingMappings,
                            exact[parent] ?: supplied?.takeIf { it.first == parent }?.second)
                        completed.putAll(bridge)
                    }
                }
                completed
            } ?: completed.also { diag("SIMKL_TIMEOUT", "tmdb=${ids.tmdb} completed=${it.size}") }
        }

        // Preserve the source identity; use the Kitsu API's own ID only for its episode table.
        private suspend fun reverseImdb(pending: List<Lookup>, imdb: String,
            mappings: List<ElevateAnimeIdResolver.Mapping>,
            supplied: Map<Pair<Int, Int>, Pair<String, Int>>?): List<Triple<Lookup, Int, Int>> {
            val sourceIds = mutableMapOf<String, String?>()
            for (key in pending.mapNotNull { it.key }.distinct()) {
                val kind = key.substringBefore(':')
                val id = key.substringAfter(':')
                if (kind !in ElevateMediaIdentity.animePrefixes) continue
                sourceIds[key] = if (kind == "kitsu") id else {
                    fun matches(m: ElevateAnimeIdResolver.Mapping) =
                        mappingKey(m, kind) == id && (m.episodeImdb == null || m.episodeImdb == imdb)
                    mappings.filter(::matches).mapNotNull { it.kitsu }.distinct().singleOrNull()
                        ?: ElevateAnimeIdResolver.resolve(kind, id)?.takeIf(::matches)?.kitsu
                }
            }
            val sourceReverse = supplied?.entries?.groupBy({ it.value }, { it.key })
            val reverse = if (sourceReverse != null && pending.all { item ->
                    val kitsu = item.key?.let { sourceIds[it] }
                    kitsu == null || sourceReverse[kitsu to item.number]?.distinct()?.singleOrNull() != null
                }) sourceReverse
                else ElevateAnimeIdResolver.kitsuApiImdbIdentities(imdb).entries
                    .groupBy({ it.value }, { it.key })
            return pending.mapNotNull { item ->
                val key = item.key ?: return@mapNotNull null
                val kitsu = sourceIds[key] ?: return@mapNotNull null
                val coords = reverse[kitsu to item.number]?.distinct()
                diag("REVERSE", "${episodeKey(item.input)} imdb=$imdb key=$key kitsu=$kitsu local=${item.number} coords=$coords")
                val coord = coords?.singleOrNull() ?: return@mapNotNull null
                Triple(item, coord.first, coord.second)
            }
        }

        // Presentation-only reverse lookup for a local anime title not listed by Simkl.
        private suspend fun splitRatings(pending: List<Lookup>, imdb: String,
            mappings: List<ElevateAnimeIdResolver.Mapping>,
            supplied: Map<Pair<Int, Int>, Pair<String, Int>>?): Map<String, Double?> {
            val groups = reverseImdb(pending, imdb, mappings, supplied)
                .groupBy { it.first.key to it.second }
            val result = mutableMapOf<String, Double?>()
            for ((key, items) in groups) {
                val first = items.minOf { it.third }
                val candidateMapping = ElevateAnimeIdResolver.resolveImdbCatalogEpisode(imdb, key.second, first)
                diag("SPLIT_MAPPING", "imdb=$imdb key=$key first=$first mapping=$candidateMapping")
                val mapping = candidateMapping ?: continue
                val simkl = mapping.simkl ?: continue
                val parent = mapping.tvdb ?: continue
                val tvdbSeason = mapping.tvdbSeason ?: continue
                val imdbStart = mapping.imdbFromEpisode ?: continue
                val tvdbStart = mapping.tvdbFromEpisode ?: continue
                val title = SimklCatalog.detail(simkl)?.title?.takeIf {
                    it.ids["tvdb"] == parent && (it.ids["imdb"] == imdb ||
                        mapping.episodeImdb == imdb && key.first?.let { local ->
                            matchesCatalogTitle(it, local.substringBefore(':'), local.substringAfter(':'), mapping)
                        } == true)
                } ?: continue
                val rows = SimklCatalog.rows(title.id)?.groupBy { it.season to it.episode }
                    ?: continue
                for ((item, season, episode) in items) {
                    if (season != mapping.imdbSeason || episode < imdbStart) continue
                    val number = tvdbStart.toLong() + episode - imdbStart
                    if (number !in 1L..Int.MAX_VALUE.toLong()) continue
                    val row = rows[tvdbSeason to number.toInt()]?.singleOrNull()
                    diag("SPLIT_ROW", "${episodeKey(item.input)} simkl=$simkl tvdb=$parent:$tvdbSeason:$number row=$row")
                    if (row == null) continue
                    result[item.input.data] = row.rating
                }
            }
            return result
        }

        private data class Coordinate(val tvdb: String, val imdb: String, val season: Int, val episode: Int)
        private data class Anchor(val tvdb: String, val season: Int, val offset: Int, val catalogImdb: String)

        private fun imdbCoordinate(item: Lookup, explicitOnly: Boolean = false): Triple<String, Int, Int>? {
            if (!explicitOnly && item.imdb != null && item.season != null)
                return Triple(item.imdb, item.season, item.number)
            val json = runCatching { JSONObject(item.input.data) }.getOrNull()
            val explicit = listOfNotNull(json?.optString("id"), json?.optString("streamImdbEpisodeId"),
                item.input.data.takeIf { explicitOnly })
                .firstNotNullOfOrNull { imdbEpisode.matchEntire(it) }
            if (explicit != null) {
                val season = explicit.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
                val number = explicit.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
                return Triple(explicit.groupValues[1], season, number)
            }
            if (json == null) return null
            val imdb = json.optString("imdbId").takeIf(imdbId::matches) ?: return null
            val season = json.optInt("imdbSeason").takeIf { it > 0 } ?: return null
            val number = json.optInt("imdbEpisode").takeIf { it > 0 } ?: return null
            return Triple(imdb, season, number)
        }

        private suspend fun franchiseRatings(
            lookups: List<Lookup>, direct: Map<String, SimklCatalog.Hit>,
            seed: SimklCatalog.Detail, mappings: List<ElevateAnimeIdResolver.Mapping>
        ): Map<String, Double?> {
            // Independent IMDb -> TVDB anchors from already resolved, title-local rows.
            // Never interpret an app season or TMDB episode as a TVDB coordinate.
            val anchors = mutableMapOf<Pair<String, Int>, MutableSet<Anchor>>()
            for (item in lookups) {
                val source = imdbCoordinate(item) ?: continue
                val hit = direct[item.input.data] ?: continue
                val tvdb = hit.title.ids["tvdb"] ?: continue
                if (hit.title.ids["imdb"] != source.first) continue
                val season = hit.row.season?.takeIf { it > 0 } ?: continue
                val number = hit.row.episode ?: continue
                anchors.getOrPut(source.first to source.second) { mutableSetOf() }
                    .add(Anchor(tvdb, season, number - source.third, source.first))
            }
            fun coordinate(item: Lookup): Coordinate? {
                val source = imdbCoordinate(item)
                if (source != null) {
                    val observed = anchors[source.first to source.second].orEmpty()
                    if (observed.size > 1) return null
                    val anchor = observed.singleOrNull() ?: mappings.mapNotNull { mapping ->
                        if (mapping.episodeImdb != source.first || mapping.imdbSeason != source.second ||
                            mapping.tvdbAbsoluteOrder != false) return@mapNotNull null
                        val parent = mapping.tvdb ?: return@mapNotNull null
                        val season = mapping.tvdbSeason ?: return@mapNotNull null
                        val imdbStart = mapping.imdbFromEpisode ?: return@mapNotNull null
                        val tvdbStart = mapping.tvdbFromEpisode ?: return@mapNotNull null
                        Anchor(parent, season, tvdbStart - imdbStart, mapping.imdb ?: source.first)
                    }.distinct().singleOrNull()
                    if (anchor != null) {
                        val n = source.third.toLong() + anchor.offset
                        if (n in 1L..Int.MAX_VALUE.toLong())
                            return Coordinate(anchor.tvdb, anchor.catalogImdb, anchor.season, n.toInt())
                    }
                }
                val key = item.key ?: return null
                // A title-local mapping with explicit TVDB start may also bridge
                // a split Kitsu title absent from the Simkl title ID list.
                return mappings.mapNotNull { mapping ->
                    val id = mappingKey(mapping, key.substringBefore(':'))
                    if (id != key.substringAfter(':') || mapping.tvdbAbsoluteOrder != false)
                        return@mapNotNull null
                    val parent = mapping.tvdb ?: return@mapNotNull null
                    val imdb = mapping.imdb ?: return@mapNotNull null
                    val season = mapping.tvdbSeason ?: return@mapNotNull null
                    val first = mapping.tvdbFromEpisode ?: return@mapNotNull null
                    val number = first.toLong() + item.number - 1
                    if (number !in 1L..Int.MAX_VALUE.toLong()) return@mapNotNull null
                    val target = item.input.target
                    if (target != null && target.first == mapping.tmdb &&
                        target.second == mapping.tmdbSeason && mapping.tmdbFromEpisode != null &&
                        target.third.toLong() != mapping.tmdbFromEpisode.toLong() + item.number - 1)
                        return@mapNotNull null
                    Coordinate(parent, imdb, season, number.toInt())
                }.distinct().singleOrNull()
            }
            diag("SIMKL_ANCHORS", "seed=${seed.title.id} anchors=$anchors")
            val pending = lookups.filter { it.input.data !in direct }.mapNotNull { item ->
                val coord = coordinate(item)
                diag("SIMKL_COORD", "${episodeKey(item.input)} imdb=${imdbCoordinate(item)} local=${item.key}:${item.number} coordinate=$coord")
                coord?.let { item.input.data to it }
            }.groupBy { it.second.tvdb to it.second.imdb }
            val result = mutableMapOf<String, Double?>()
            val dates = lookups.associate { it.input.data to it.input.date }
            val format = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val parsedDays = mutableMapOf<String, Long?>()
            fun day(raw: String?): Long? {
                val value = raw?.take(10) ?: return null
                if (value in parsedDays) return parsedDays[value]
                return runCatching { format.parse(value)?.time?.div(86_400_000L) }
                    .getOrNull().also { parsedDays[value] = it }
            }
            for ((parent, items) in pending) {
                val wanted = items.map { it.second.season to it.second.episode }.toSet()
                val index = SimklCatalog.ratingIndex(seed, parent.first, parent.second, wanted)
                for ((data, key) in items) {
                    val hit = index[key.season to key.episode]
                    diag("SIMKL_FRANCHISE", "data=${data.hashCode()} coord=$key hit=$hit")
                    if (hit == null) continue
                    val expected = day(dates[data])
                    val actual = day(hit.row.date)
                    if (expected != null && actual != null &&
                        kotlin.math.abs(expected - actual) >= 30L) {
                        diag("SIMKL_REJECT", "data=${data.hashCode()} reason=DATE expected=$expected actual=$actual")
                        continue
                    }
                    result[data] = hit.row.rating
                }
            }
            return result
        }

        private suspend fun fetchTv(inputs: List<Input>, ids: ElevateMediaIdentity.Ids): Map<String, Double?> {
            val groups = inputs.filter { it.target != null && it.target.second > 0 }
                .groupBy { it.target!!.first }
            val result = mutableMapOf<String, Double?>()
            val format = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply {
                isLenient = false
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            for ((tmdb, items) in groups) {
                val imdb = ids.imdb.takeIf { ids.tmdb == null || ids.tmdb == tmdb }
                val known = ids.simkl.takeIf { ids.tmdb == tmdb }
                val checked = mutableMapOf<String, Map<String, Double?>>()
                suspend fun match(simkl: String): Map<String, Double?> {
                    checked[simkl]?.let { return it }
                    val rows = SimklCatalog.rows(simkl, tv = true).orEmpty()
                        .filter { it.season != null && it.episode != null }
                        .groupBy { it.season to it.episode }
                    val matched = mutableMapOf<String, Double?>()
                    for (input in items) {
                        val target = input.target ?: continue
                        val row = rows[target.second to target.third]?.singleOrNull() ?: continue
                        // Dates catch obvious differences in provider season ordering.
                        val expected = input.date?.take(10)
                        val actual = row.date?.take(10)
                        if (expected != null && actual != null) {
                            val days = runCatching {
                                kotlin.math.abs(format.parse(expected)!!.time - format.parse(actual)!!.time) / 86_400_000L
                            }.getOrNull()
                            if (days != null && days >= 30) continue
                        }
                        matched[input.data] = row.rating
                    }
                    MetaTrace.log("RATINGS_TV_MATCH", "tmdb=$tmdb simkl=$simkl requested=${items.size} matched=${matched.size} rated=${matched.values.count { it != null }}")
                    checked[simkl] = matched
                    return matched
                }
                val simkl = SimklCatalog.tvId(tmdb, imdb, known) { match(it).isNotEmpty() } ?: continue
                result.putAll(match(simkl))
            }
            return result
        }
    }

    private data class Owned(val original: CharSequence, val visibility: Int, val data: String,
        val imdb: Double?, val other: Float?, val tmdb: Boolean, val size: Float)
    private val owned = mutableMapOf<TextView, Owned>()
    private var scores = emptyMap<String, Double?>()
    private var tmdbScores = emptyMap<String, Double>()
    private var tree: ViewTreeObserver? = null
    private var list: RecyclerView? = null
    private var adapter: RecyclerView.Adapter<*>? = null
    private var pendingTree: ViewTreeObserver? = null

    private fun owns(view: TextView): Boolean = (view.text as? Spanned)
        ?.getSpans(0, view.text.length, Annotation::class.java)
        ?.any { it.key == "elevate_episode_ratings" } == true

    private fun restore(view: TextView) {
        val state = owned.remove(view) ?: return
        if (owns(view)) {
            view.text = state.original
            view.visibility = state.visibility
        }
    }
    private val children = object : RecyclerView.OnChildAttachStateChangeListener {
        override fun onChildViewAttachedToWindow(view: View) = schedule()
        override fun onChildViewDetachedFromWindow(view: View) {
            view.findViewById<TextView>(R.id.episode_rating)?.let(::restore)
        }
    }

    private fun draw(view: TextView, imdb: Double?, other: Float?, tmdb: Boolean): CharSequence {
        val text = SpannableStringBuilder()
        val height = (view.textSize * .92f).roundToInt().coerceAtLeast(12)
        fun append(asset: String?, label: String, value: Number) {
            if (text.isNotEmpty()) text.append("  ")
            val start = text.length
            text.append(label)
            val drawable = if (asset == null) runCatching {
                view.context.getDrawable(android.R.drawable.star_on)?.mutate()
            }.getOrNull() else runCatching {
                val id = artwork?.getIdentifier(asset, "drawable", "com.example") ?: 0
                if (id != 0) artwork?.getDrawable(id, null)?.mutate() else null
            }.getOrNull()
            if (drawable != null) {
                val width = (height.toFloat() * drawable.intrinsicWidth.coerceAtLeast(1) /
                    drawable.intrinsicHeight.coerceAtLeast(1)).roundToInt().coerceIn(height / 2, height * 3)
                drawable.setBounds(0, 0, width, height)
                text.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BOTTOM), start, text.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            text.append(" ")
            val valueStart = text.length
            text.append(String.format(Locale.getDefault(), "%.1f", value.toDouble()))
            ElevateRatingStyle.apply(text, asset, valueStart, text.length, episode = true)
        }
        if (imdb != null) append("rating_imdb", "IMDb", imdb)
        if (other != null) append(if (tmdb) "rating_tmdb" else null, if (tmdb) "TMDB" else "★", other)
        text.setSpan(Annotation("elevate_episode_ratings", "1"), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    private val observer = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() = schedule()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = schedule()
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) = schedule()
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = schedule()
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = schedule()
        override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = schedule()
    }
    private val globalLayout = ViewTreeObserver.OnGlobalLayoutListener { syncList() }

    private fun syncList() {
        val target = fragment.view?.findViewById<RecyclerView>(R.id.result_episodes)
        val next = target?.adapter
        if (target !== list || next !== adapter) {
            list?.removeOnChildAttachStateChangeListener(children)
            adapter?.unregisterAdapterDataObserver(observer)
            owned.keys.toList().forEach(::restore)
            list = target
            adapter = next
            target?.addOnChildAttachStateChangeListener(children)
            next?.registerAdapterDataObserver(observer)
            schedule()
        }
    }

    private fun cancelDraw() {
        pendingTree?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        pendingTree = null
    }

    private fun schedule() {
        if (pendingTree != null) return
        pendingTree = fragment.view?.viewTreeObserver?.takeIf { it.isAlive }?.also {
            it.addOnPreDrawListener(preDraw)
        }
        fragment.view?.invalidate()
    }

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        cancelDraw()
        val target = list
        val adapter = adapter as? EpisodeAdapter
        if (target != null && adapter != null) {
            for (i in 0 until target.childCount) {
                val row = target.getChildAt(i)
                val view = row.findViewById<TextView>(R.id.episode_rating) ?: continue
                val position = target.getChildViewHolder(row).bindingAdapterPosition
                val item = if (position == RecyclerView.NO_POSITION) null
                    else adapter.getItemOrNull(position - adapter.headers)
                if (item == null || (item.data !in scores && item.data !in tmdbScores)) {
                    restore(view); continue
                }
                val imdb = scores[item.data]
                val nativeScore = item.score?.toFloat(10)?.takeIf { it.isFinite() && it > 0.1f && it <= 10f }
                val other = tmdbScores[item.data]?.toFloat() ?: nativeScore
                if (imdb == null && other == null) { restore(view); continue }
                val tmdb = item.data in tmdbScores
                val previous = owned[view]
                val wasOwned = owns(view)
                if (wasOwned && previous != null && previous.data == item.data &&
                    previous.imdb == imdb && previous.other == other && previous.tmdb == tmdb &&
                    previous.size == view.textSize) continue
                val original = if (!wasOwned) view.text else if (previous != null && previous.data == item.data)
                    previous.original else nativeScore?.let { view.context.getString(R.string.rated_format).format(it) }.orEmpty()
                val visibility = if (!wasOwned) view.visibility else if (previous != null && previous.data == item.data)
                    previous.visibility else if (nativeScore == null) View.GONE else View.VISIBLE
                owned[view] = Owned(original, visibility, item.data, imdb, other, tmdb, view.textSize)
                view.text = draw(view, imdb, other, tmdb)
                view.visibility = View.VISIBLE
            }
        } else owned.keys.toList().forEach(::restore)
        true
    }

    fun show(values: Map<String, Double?>, verifiedTmdb: Map<String, Double>) {
        if (values.isEmpty() && verifiedTmdb.isEmpty()) { clear(); return }
        val currentTree = fragment.view?.viewTreeObserver?.takeIf { it.isAlive }
        if (tree !== currentTree) {
            clear()
            tree = currentTree?.also { it.addOnGlobalLayoutListener(globalLayout) }
        }
        scores = values
        tmdbScores = verifiedTmdb

        syncList()
        schedule()
    }

    fun clear() {

        tree?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(globalLayout)
        tree = null
        cancelDraw()
        list?.removeOnChildAttachStateChangeListener(children)
        adapter?.unregisterAdapterDataObserver(observer)
        adapter = null
        list = null
        owned.keys.toList().forEach(::restore)
        scores = emptyMap()
        tmdbScores = emptyMap()
    }
}
