package com.hsp1020.elevate

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

/** Work title, season and episode are independent. Nothing here reads another plugin's state. */
internal object AnissiaTitle {
    private val edition = Regex("""(?i)\s*(?:\(\s*(?:자막|더빙)\s*\)|(?:자막|더빙)판|리마스터(?:링)?|앙코르|encore)\s*$""")
    private val act = Regex("""(?i)\s+act\s*(?:II|III|IV|2|3|4)\s*[-–]?\s*$""")
    private val tokenRegex = Regex("[^\\p{L}\\p{N}]+")
    data class Parts(val base: String, val season: Int?, val cour: Int?, val conflict: Boolean, val seasonCount: Int)
    fun split(title: String): Parts {
        var base = title.trim()
        var season: Int? = null
        var cour: Int? = null
        var conflict = false
        var seasonCount = 0
        while (true) {
            val cleaned = edition.replace(base, "").trim()
            if (cleaned != base && cleaned.isNotBlank()) { base = cleaned; continue }
            val suffix = SubtitleEpisodeEvidence.suffix(base) ?: break
            suffix.part?.let { n ->
                if (cour != null && cour != n) conflict = true
                cour = cour ?: n
            }
            suffix.season?.let { n ->
                seasonCount++
                if (season != null && season != n) conflict = true
                season = season ?: n
            }
            base = suffix.base
            if (season != null) base = act.replace(base, "").trim()
        }
        return Parts(base, season, cour, conflict, seasonCount)
    }

    fun norm(title: String): String = Normalizer.normalize(title, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(tokenRegex, "")
    private fun tokens(title: String): Set<String> = Normalizer.normalize(title, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).split(tokenRegex).filter { it.length >= 2 }.toSet()
    fun similarity(a: String, b: String): Int {
        val aa = norm(a); val bb = norm(b)
        if (aa.isBlank() || bb.isBlank()) return 0
        if (aa == bb) return 100
        val x = tokens(a); val y = tokens(b)
        val hits = x.intersect(y).size
        if (hits < 2) return 0
        return (100.0 * hits / (x union y).size).toInt()
    }

    fun queries(title: String, season: Int?): List<String> {
        val p = split(title)
        val n = p.season ?: season
        return buildList {
            if (p.seasonCount < 2) add(title.trim())
            if (n != null && (n > 1 || p.seasonCount >= 2)) {
                val suffix = p.cour?.let { " ${it}쿨" }.orEmpty()
                add("${p.base} ${n}기$suffix")
                add("${p.base} 시즌 $n$suffix")
                add("${p.base} Season $n${p.cour?.let { " Part $it" }.orEmpty()}")
            }
            add(p.base)
            // Reduced spelling variants are search hints only, never identity proof.
            add(p.base.replace(" ", ""))
            add(p.base.replace(Regex("""\[[^]]*]|\([^)]*\)|「[^」]*」"""), "").trim())
            add(p.base.replace(Regex("""(?i)\s+since\s+\d{4}.*$"""), "").trim())
            add(p.base.replace(Regex("""(?i)\s*(?:몰아보기|무인편)$"""), "").trim())
            add(p.base.split(Regex("[:：~～,，]"), limit = 2).first().trim())
            add(p.base.replace(Regex("""\s+\d+$"""), "").trim())
            add(p.base.replace(Regex("""^([가-힣][가-힣\s]*)\s+[A-Za-z][A-Za-z0-9\s'&-]*$"""), "$1").trim())
        }.filter { it.isNotBlank() }.distinctBy(::norm)
    }

    fun rank(query: String, candidate: String, season: Int?, expectedYear: Int?, year: Int?, report: ((String) -> Unit)? = null): Int {
        fun reject(reason: String): Int { report?.invoke(reason); return 0 }
        val a = split(query); val b = split(candidate)
        if (a.conflict || b.conflict || (a.season != null && season != null && a.season != season)) return reject("source_conflict")
        val sn = a.season ?: season
        if (sn != null && b.season != null && sn != b.season) return reject("season")
        if (a.cour != null && b.cour != null && a.cour != b.cour) return reject("cour")
        // The main series year does not identify a later season.
        val yearMatches = expectedYear != null && expectedYear == year
        if (expectedYear != null && year != null && !yearMatches && b.season == null && (sn ?: 1) > 1) return reject("year")
        if (sn != null && sn > 1 && b.season == null && !yearMatches) return reject("missing_season")
        if (a.cour != null && b.cour == null) return reject("missing_cour")
        val baseScore = similarity(a.base, b.base)
        val exact = norm(query) == norm(candidate)
        if (!exact && baseScore < 75) return reject("similarity_$baseScore")
        report?.invoke("accepted_exact=${exact}_similarity=$baseScore")
        return (if (exact) 120 else baseScore) + (if (b.season == sn && sn != null) 20 else 0) +
            (if (yearMatches) 10 else 0)
    }

    // Compare structural evidence separately from the title score. A bare
    // series title must not outscore its explicitly matching later season.
    data class WorkRank(val season: Boolean, val part: Boolean, val year: Boolean,
        val score: Int) : Comparable<WorkRank> {
        override fun compareTo(other: WorkRank): Int =
            compareValuesBy(this, other, { it.season }, { it.part }, { it.year }, { it.score })

        fun decisiveOver(other: WorkRank): Boolean =
            this > other && (season != other.season || part != other.part ||
                year != other.year || score - other.score >= 8)

        fun canReturnEarly(wantedSeason: Int?, expectedYear: Int?): Boolean =
            score >= 120 && ((wantedSeason ?: 1) <= 1 || season) &&
                (expectedYear == null || year)
    }

    fun rankWork(query: String, title: String, original: String, season: Int?,
        expectedYear: Int?, year: Int?, report: ((String) -> Unit)? = null): WorkRank? {
        fun reject(reason: String): WorkRank? { report?.invoke(reason); return null }
        val a = split(query)
        val b = split(title)
        val c = split(original)
        val wanted = a.season ?: season
        val seasons = setOfNotNull(b.season, c.season)
        val parts = setOfNotNull(b.cour, c.cour)
        if (a.conflict || b.conflict || c.conflict || seasons.size > 1 || parts.size > 1 ||
            SubtitleEpisodeEvidence.seasons(title).size > 1 || SubtitleEpisodeEvidence.seasons(original).size > 1 ||
            SubtitleEpisodeEvidence.parts(title).size > 1 || SubtitleEpisodeEvidence.parts(original).size > 1 ||
            (wanted != null && seasons.isNotEmpty() && wanted !in seasons) ||
            (a.cour != null && parts.isNotEmpty() && a.cour !in parts)) return reject("season_or_part_conflict")
        val claimed = seasons.singleOrNull()
        val part = parts.singleOrNull()
        // The translated title and original are aliases of the SAME catalogue row.
        fun scoped(value: String): String {
            val p = split(value)
            return p.base + (claimed?.let { " Season $it" } ?: "") + (part?.let { " Part $it" } ?: "")
        }
        val score = maxOf(rank(query, scoped(title), season, expectedYear, year, report),
            rank(query, scoped(original), season, expectedYear, year, report))
        if (score == 0) return null
        return WorkRank(wanted != null && claimed == wanted, a.cour != null && part == a.cour,
            expectedYear != null && expectedYear == year, score)
    }

    fun episodeLabel(label: String): Int? = explicitEpisode(label)

    fun episodeRange(name: String): IntRange? =
        SubtitleEpisodeEvidence.spans(name).singleOrNull()?.takeIf { it.multiple }?.let { it.first..it.last }

    fun explicitEpisode(name: String): Int? =
        SubtitleEpisodeEvidence.spans(name).singleOrNull()?.takeUnless { it.multiple }?.first

    fun episodeMatch(name: String, episode: Int?, season: Int? = null): Boolean =
        SubtitleEpisodeEvidence.matchesSeason(name, season) &&
            SubtitleEpisodeEvidence.match(SubtitleEpisodeEvidence.spans(name), episode, season)

    fun sameTitle(a: String, b: String): Boolean {
        val x = split(a).base
        val y = split(b).base
        val nx = norm(x); val ny = norm(y)
        return similarity(x, y) >= 48 ||
            (nx.length >= 5 && ny.contains(nx)) ||
            (ny.length >= 5 && nx.contains(ny))
    }
}

internal object ElevateAnissiaSearch {
    const val BASE = "https://anissia.net"
    private const val API = "https://api.anissia.net"
    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    // Tistory redirects the mobile search path to a page that returns 404.
    private const val TISTORY_SEARCH_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val MAX_HTML = 2 * 1024 * 1024
    private val linkExt = Regex("""(?i)\.(ass|ssa|srt|vtt|smi|sami|zip|7z|rar)(?:[?#]|$)""")
    private val attachment = Regex("""(?i)(?:encodedAttachFileUrl|attachFileUrl)["']?\s*[:=]\s*["']([^"']+)["']""")
    private val directLink = Regex("""(?i)https?://[^\s"'<>\\]+?\.(?:ass|ssa|srt|vtt|smi|sami|zip|7z|rar)(?![\w.])(?:\?[^\s"'<>\\]*)?""")
    private val drive = Regex("""(?i)https?://(?:drive\.google\.com|drive\.usercontent\.google\.com)/[^\s"'<>\\]+""")
    data class Request(val title: String, val season: Int?, val episode: Int?, val year: Int?,
        val tmdb: String?, val movie: Boolean, val explicitYear: Boolean = false,
        val aliases: List<String> = emptyList(),
        val ids: ElevateMediaIdentity.Ids = ElevateMediaIdentity.Ids(),
        val mapping: ElevateAnimeIdResolver.Mapping? = null,
        val sourceSeason: Int? = season, val fallbackYear: Int? = null, val yearSource: String? = null,
        val preferredTitles: List<String> = emptyList(),
        val sourceNames: List<String> = emptyList(),
        val numberInput: ElevateEpisodeMapping.SubtitleNumberInput? = null,
        val numbers: SubtitleEpisodeEvidence.Numbers = SubtitleEpisodeEvidence.Numbers(),
        val numbersResolved: Boolean = false)
    data class Hit(val label: String, val creator: String, val page: String,
        val url: String?, val browser: Boolean, val previousWebsite: Hit? = null,
        val verifiedPageEpisode: Int? = null, val driveFiles: List<DriveFile> = emptyList(), val winPng: Boolean = false,
        val numbers: SubtitleEpisodeEvidence.Numbers = SubtitleEpisodeEvidence.Numbers(),
        val numbering: SubtitleEpisodeEvidence.Numbers.Scheme = SubtitleEpisodeEvidence.Numbers.Scheme.UNKNOWN,
        val workId: Long? = null, val archiveExpected: Boolean = false)
    private data class Work(val id: Long, val title: String, val original: String, val year: Int?)
    private data class Maker(val name: String, val site: String, val latest: Int?)
    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
    fun manualUrl(query: String) = "$BASE/anime?q=${enc(query.trim())}"
    private fun <T> bestEffort(action: () -> T): T? = try { action() }
        catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    fun webUrl(value: String): String? = runCatching {
        val u = URI(value.trim())
        val host = u.host?.lowercase(Locale.ROOT) ?: return null
        if (u.scheme !in setOf("http", "https") || u.userInfo != null || '.' !in host ||
            host.endsWith(".local") || host.endsWith(".localhost") ||
            host.all { it.isDigit() || it == '.' }) null else u.toString()
    }.getOrNull()
    private fun absolute(base: String, value: String): String? = bestEffort {
        val decoded = Parser.unescapeEntities(value.trim().replace("\\/", "/"), false)
        webUrl(URI(base).resolve(decoded).toString())
    }
    private fun array(data: Any?): List<JSONObject> {
        val a = when (data) {
            is JSONArray -> data
            is JSONObject -> data.optJSONArray("content")
            else -> null
        } ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }
    private fun json(url: String, referrer: String = "$BASE/", trace: AnissiaTrace): JSONObject {
        val started = System.nanoTime()
        val host = AnissiaTrace.host(url)
        return try {
            val response = Jsoup.connect(url).userAgent(UA)
                .header("Accept", "application/json").referrer(referrer)
                .timeout(8000).maxBodySize(MAX_HTML).ignoreContentType(true).execute()
            val body = response.body()
            trace.event("SEARCH_HTTP", "kind=json host=$host status=${response.statusCode()} chars=${body.length} ms=${(System.nanoTime()-started)/1000000}")
            JSONObject(body)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            trace.failure("SEARCH_HTTP_FAILED", e, "kind=json host=$host status=${(e as? org.jsoup.HttpStatusException)?.statusCode} ms=${(System.nanoTime()-started)/1000000}")
            throw e
        }
    }
    private fun document(url: String, referrer: String = url, xml: Boolean = false,
        trace: AnissiaTrace, userAgent: String = UA): Document {
        val started = System.nanoTime()
        val host = AnissiaTrace.host(url)
        val conn = Jsoup.connect(url).userAgent(userAgent).referrer(referrer)
            .timeout(8000).maxBodySize(MAX_HTML).ignoreContentType(true)
        if (xml) conn.parser(Parser.xmlParser())
        return try {
            val response = conn.execute()
            val doc = response.parse()
            trace.event("SEARCH_HTTP", "kind=${if (xml) "xml" else "html"} host=$host finalHost=${AnissiaTrace.host(doc.location())} status=${response.statusCode()} ms=${(System.nanoTime()-started)/1000000}")
            doc
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            trace.failure("SEARCH_HTTP_FAILED", e, "kind=html host=$host status=${(e as? org.jsoup.HttpStatusException)?.statusCode} ms=${(System.nanoTime()-started)/1000000}")
            throw e
        }
    }
    private fun work(item: JSONObject): Work? {
        val id = item.optLong("animeNo")
        val title = item.optString("subject").trim()
        return if (id <= 0 || title.isBlank()) null else Work(id, title, item.optString("originalSubject"),
            item.optString("startDate").take(4).toIntOrNull())
    }
    private fun works(raw: JSONObject): List<Work> = array(raw.opt("data")).mapNotNull(::work)

    private suspend fun catalogue(title: String, trace: AnissiaTrace): List<Work> {
        currentCoroutineContext().ensureActive()
        val key = title.trim()
        ElevateMetadataDiskCache.read("anissia_title", key)?.let {
            bestEffort { works(JSONObject(it.body)) }?.takeIf { it.isNotEmpty() }?.let { trace.event("CATALOGUE_CACHE", "hit=true works=${it.size}"); return it }
        }
        val data = bestEffort { json("$API/anime/list/0?q=${enc(key)}", trace = trace) }
        val list = data?.let(::works).orEmpty()
        if (list.isNotEmpty()) {
            ElevateMetadataDiskCache.write("anissia_title", key, data.toString(), 6 * 60 * 60 * 1000L)
            return list
        }
        val suggestions = bestEffort { json("$API/anime/autocorrect?q=${enc(key)}", trace = trace).optJSONArray("data") }
            ?: return emptyList()
        val resolved = JSONArray()
        for (i in 0 until minOf(suggestions.length(), 6)) {
            currentCoroutineContext().ensureActive()
            val item = suggestions.optJSONObject(i)
            val value = suggestions.optString(i)
            val id = item?.optLong("animeNo")?.takeIf { it > 0 }
                ?: Regex("""^\s*(\d+)""").find(value)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: continue
            val detail = bestEffort { json("$API/anime/animeNo/$id", trace = trace).optJSONObject("data") }
            if (detail != null && work(detail) != null) resolved.put(detail)
        }
        val fallback = JSONObject().put("data", resolved)
        return works(fallback).also {
            if (it.isNotEmpty()) ElevateMetadataDiskCache.write("anissia_title", key, fallback.toString(), 6 * 60 * 60 * 1000L)
        }
    }

    private data class EnglishCandidate(val work: Work, val names: MutableSet<String> = linkedSetOf())
    private fun latin(c: Char) = c.isLetter() &&
        (c in 'A'..'z' || c in '\u00c0'..'\u024f' || c in '\u1e00'..'\u1eff')
    private fun english(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).let {
        it.any(::latin) && it.none { c -> c.isLetter() && !latin(c) }
    }
    private fun nativeTitle(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).let {
        it.any { c ->
            c in '\uac00'..'\ud7a3' || c in '\u3040'..'\u30ff' ||
                c in '\u3400'..'\u4dbf' || c in '\u4e00'..'\u9fff'
        }
    }

    private suspend fun resolve(request: Request, query: String, trace: AnissiaTrace,
        englishCandidates: MutableMap<Long, EnglishCandidate>? = null): Work? {
        suspend fun find(names: List<String>, year: Int?): Work? {
            val seen = hashSetOf<String>()
            val candidates = linkedMapOf<Long, Pair<Work, AnissiaTitle.WorkRank>>()
            val distinct = names.filter { it.isNotBlank() }.let { supplied ->
                if (englishCandidates == null) supplied.distinct()
                else {
                    val preferred = request.preferredTitles.filter(::nativeTitle).map(AnissiaTitle::norm).toSet()
                    supplied.distinctBy(AnissiaTitle::norm).sortedBy {
                        when {
                            AnissiaTitle.norm(it) in preferred -> 0
                            nativeTitle(it) && it.none(::latin) -> 1
                            nativeTitle(it) -> 2
                            else -> 3
                        }
                    }
                }
            }
            val sources = distinct.take(12)
            distinct.forEachIndexed { i, name ->
                trace.event("TITLE_ALIAS", "index=$i used=${i < sources.size} key=${AnissiaTrace.titleKey(name)}")
            }
            val variants = sources.map { name -> AnissiaTitle.queries(name, request.season) }
            for (index in 0 until (variants.maxOfOrNull { it.size } ?: 0)) {
                for ((source, options) in variants.withIndex()) {
                    val q = options.getOrNull(index) ?: continue
                    val limit = seen.size >= 12
                    val skip = limit || !seen.add(AnissiaTitle.norm(q))
                    trace.event("TITLE_VARIANT", "source=$source variant=$index key=${AnissiaTrace.titleKey(q)} " +
                        "decision=${if (limit) "limit" else if (skip) "duplicate" else "query"} ordinal=${seen.size}")
                    if (skip) continue
                    val found = catalogue(q, trace)
                    trace.event("CATALOGUE_QUERY", "ordinal=${seen.size} length=${q.length} works=${found.size}")
                    for (w in found) {
                        trace.event("CATALOGUE_ROW", "id=${w.id} year=${w.year} title=${AnissiaTrace.titleKey(w.title)} original=${AnissiaTrace.titleKey(w.original)}")
                        if (request.explicitYear && request.year != null && w.year != request.year) {
                            trace.event("CATALOGUE_DROP", "id=${w.id} reason=explicit_year")
                            continue
                        }
                        val requested = AnissiaTitle.split(query)
                        val candidatesParts = listOf(AnissiaTitle.split(w.title), AnissiaTitle.split(w.original))
                        if (requested.cour != null && candidatesParts.none { it.cour == requested.cour }) {
                            trace.event("CATALOGUE_DROP", "id=${w.id} reason=cour")
                            continue
                        }
                        if (requested.season != null && candidatesParts.any { it.season != null && it.season != requested.season }) {
                            trace.event("CATALOGUE_DROP", "id=${w.id} reason=season")
                            continue
                        }
                        val sourceTitle = sources[source]
                        if (englishCandidates != null && english(sourceTitle) && year != null && w.year == year &&
                            nativeTitle(w.original)) {
                            var structurallyEligible = false
                            AnissiaTitle.rankWork(sourceTitle, w.title, w.original,
                                requested.season ?: request.season, year, w.year) { reason ->
                                if (reason.startsWith("similarity_") || reason.startsWith("accepted_exact="))
                                    structurallyEligible = true
                            }
                            if (structurallyEligible)
                                englishCandidates.getOrPut(w.id) { EnglishCandidate(w) }.names += sourceTitle
                        }
                        val scores = sources.mapIndexed { i, name ->
                            val reasons = mutableListOf<String>()
                            val score = if (englishCandidates != null && english(name)) {
                                reasons.add("defer_english")
                                null
                            } else AnissiaTitle.rankWork(name, w.title, w.original,
                                requested.season ?: request.season, year, w.year) { reasons.add(it) }
                            "$i=${score ?: 0}(${reasons.joinToString("/")})" to score
                        }
                        val grade = scores.mapNotNull { it.second }.maxOrNull()
                        trace.event("CATALOGUE_SCORE", "id=${w.id} best=${grade ?: 0} byAlias=${scores.joinToString { it.first }}")
                        if (grade != null && candidates[w.id]?.second?.let { grade > it } != false)
                            candidates[w.id] = w to grade
                    }
                    val ranked = candidates.values.sortedByDescending { it.second }
                    val top = ranked.firstOrNull()
                    val wantedSeason = AnissiaTitle.split(query).season ?: request.season
                    if (top != null && top.second.canReturnEarly(wantedSeason, year) &&
                        (ranked.size == 1 || top.second.decisiveOver(ranked[1].second))) {
                        trace.event("CATALOGUE_MATCH", "id=${top.first.id} year=${top.first.year} score=${top.second} candidates=${ranked.size} early=true")
                        return top.first
                    }
                }
            }
            val ranked = candidates.values.sortedByDescending { it.second }
            val top = ranked.firstOrNull() ?: return null
            return top.first.takeIf { ranked.size == 1 || top.second.decisiveOver(ranked[1].second) }.also {
                trace.event("CATALOGUE_MATCH", "accepted=${it != null} id=${top.first.id} year=${top.first.year} score=${top.second} candidates=${ranked.size} runnerUp=${ranked.getOrNull(1)?.second}")
            }
        }
        // Only already available metadata is used. Never request TMDB or another
        // metadata service merely to find an Anissia year or title.
        trace.event("TITLE_QUERY", "initial=${query == request.title} key=${AnissiaTrace.titleKey(query)} aliases=${request.aliases.size}")
        val names = if (query != request.title) listOf(query)
            else if (englishCandidates == null) listOf(query) + request.aliases
            else request.preferredTitles.filter(::nativeTitle) + query + request.aliases
        return find(names, request.year)
    }

    private fun databaseTitles(record: JSONObject): List<String> = buildList {
        val title = record.optJSONObject("title")
        for (key in listOf("native", "english", "romaji")) title?.optString(key)?.let { add(it) }
        val synonyms = record.optJSONArray("synonyms")
        if (synonyms != null) for (i in 0 until synonyms.length()) add(synonyms.optString(i))
    }

    private suspend fun verifyEnglish(request: Request, candidates: Collection<EnglishCandidate>,
        trace: AnissiaTrace): Work? {
        val year = request.year ?: return null
        val mapping = request.mapping
        val mappedId = mapping?.anilist?.toIntOrNull() ?: request.ids.anilist?.toIntOrNull()
            ?.takeIf { request.movie || request.sourceSeason == 1 }
        if (!request.movie && (request.sourceSeason ?: request.season ?: 1) > 1 && mappedId == null) {
            return null // No authoritative season-scoped record.
        }
        val eligible = candidates.filter { it.work.year == year && it.names.isNotEmpty() }
        if (eligible.isEmpty()) return null
        fun matches(work: Work, names: Set<String>, titles: List<String>): Boolean {
            val native = AnissiaTitle.norm(work.original)
            return titles.any { nativeTitle(it) && AnissiaTitle.norm(it) == native } &&
                names.any { name -> titles.any { english(it) && AnissiaTitle.norm(it) == AnissiaTitle.norm(name) } }
        }

        // Don't add a network round trip when the season mapping already ties
        // both spellings to the same independently identified anime.
        val mappedTitles = (listOfNotNull(mapping?.title) + mapping?.synonyms.orEmpty())
            .takeIf { mapping != null && mapping.animeYear == year &&
                (mapping.anilist != null || mapping.mal != null || mapping.kitsu != null) }.orEmpty()
        val cached = eligible.filter { matches(it.work, it.names, mappedTitles) }
        if (cached.isNotEmpty()) return cached.singleOrNull()?.work?.also {
            trace.event("ENGLISH_VERIFIED", "id=${it.id} catalogue=season_mapping")
        }
        if (eligible.size > 3) return null

        val fields = "seasonYear startDate { year } format title { native english romaji } synonyms"
        fun records(native: String): List<JSONObject> {
            val (query, variables) = if (mappedId != null) {
                "query (\$id:Int!) { Media(id:\$id,type:ANIME) { $fields } }" to JSONObject().put("id", mappedId)
            } else {
                "query (\$native:String!,\$year:Int!) { Page(perPage:5) { media(search:\$native,type:ANIME,seasonYear:\$year) { $fields } } }" to
                    JSONObject().put("native", native).put("year", year)
            }
            val data = bestEffort {
                val response = Jsoup.connect("https://graphql.anilist.co").userAgent(UA)
                    .header("Accept", "application/json").header("Content-Type", "application/json")
                    .requestBody(JSONObject().put("query", query).put("variables", variables).toString())
                    .method(org.jsoup.Connection.Method.POST).followRedirects(false)
                    .timeout(2500).maxBodySize(64 * 1024).ignoreContentType(true).execute()
                JSONObject(response.body()).optJSONObject("data")
            } ?: return emptyList()
            return if (mappedId != null) listOfNotNull(data.optJSONObject("Media"))
                else array(data.optJSONObject("Page")?.opt("media"))
        }
        val known = if (mappedId != null) records(eligible.first().work.original) else null
        return eligible.mapNotNull { (work, names) ->
            currentCoroutineContext().ensureActive()
            val rows = known ?: records(work.original)
            val record = rows.singleOrNull { row ->
                val rowYear = row.optInt("seasonYear").takeIf { it > 0 } ?: row.optJSONObject("startDate")?.optInt("year")
                val format = row.optString("format")
                rowYear == year && format.isNotBlank() && (format == "MOVIE") == request.movie &&
                    databaseTitles(row).any { nativeTitle(it) && AnissiaTitle.norm(it) == AnissiaTitle.norm(work.original) }
            }
            work.takeIf { record != null && matches(work, names, databaseTitles(record)) }
        }.singleOrNull()?.also { trace.event("ENGLISH_VERIFIED", "id=${it.id} catalogue=anilist") }
    }

    private fun makers(workId: Long, episode: Int?, trace: AnissiaTrace): List<Maker> {
        val endpoint = bestEffort { json("$API/anime/caption/animeNo/$workId", trace = trace).opt("data") }
        val captions = array(endpoint).ifEmpty {
            val detail = bestEffort { json("$API/anime/animeNo/$workId", trace = trace).optJSONObject("data") }
            array(detail?.opt("captions"))
        }
        return captions.mapNotNull { item ->
            val site = webUrl(item.optString("website")) ?: run {
                trace.event("MAKER_SKIP", "reason=invalid_site")
                return@mapNotNull null
            }
            val raw = item.optString("episode")
            val latest = raw.toDoubleOrNull()?.toInt() ?: AnissiaTitle.episodeLabel(raw)
            val stale = episode != null && latest != null && latest < episode
            trace.event("MAKER_CHECK", "site=${SubtitleDiagnostics.key(site)} host=${AnissiaTrace.host(site)} latest=$latest stale=$stale")
            if (stale) return@mapNotNull null
            Maker(item.optString("name").ifBlank { "Anissia" }, site, latest)
        }.distinctBy { it.site.trimEnd('/') to it.name }.also { trace.event("MAKERS_FILTER", "registered=${captions.size} accepted=${it.size} episode=$episode") }
    }


    suspend fun creatorForManualLink(workId: Long, destination: String, trace: AnissiaTrace): String? = withContext(Dispatchers.IO) {
        val key = anissiaCreatorPageKey(destination) ?: return@withContext null
        makers(workId, null, trace).asSequence()
            .filter { anissiaCreatorPageKey(it.site) == key }
            .map { it.name.trim() }.filter { it.isNotEmpty() && !it.equals("Anissia", true) && !it.equals("Unknown", true) }
            .distinct().toList().singleOrNull()
    }

    data class DriveFile(val url: String, val name: String)
    private data class DriveRef(val id: String, val folder: Boolean, val resourceKey: String?) {
        fun url(): String = "https://drive.google.com/" + (if (folder) "drive/folders/$id" else "file/d/$id/view") +
            (resourceKey?.let { "?resourcekey=$it" } ?: "")
        fun listing(): String = "https://drive.google.com/embeddedfolderview?id=$id" +
            (resourceKey?.let { "&resourcekey=$it" } ?: "")
    }
    private val driveId = Regex("[A-Za-z0-9_-]+")
    private val archiveExt = setOf("zip", "7z", "rar")
    private val folderFileExt = setOf("ass", "ssa", "srt", "vtt", "smi", "sami") + archiveExt
    private fun driveRef(value: String): DriveRef? = bestEffort {
        val u = URI(value)
        if (u.scheme !in setOf("https", "http") || u.host != "drive.google.com" || u.userInfo != null ||
            u.port !in setOf(-1, 443, 80)) return@bestEffort null
        val path = u.path.orEmpty()
        val uri = Uri.parse(value)
        val folder = Regex("""^/drive/(?:u/\d+/)?folders/([A-Za-z0-9_-]+)/?$""").matchEntire(path)
            ?.groupValues?.get(1)
            ?: if (path == "/folderview" || path == "/embeddedfolderview") uri.getQueryParameter("id") else null
        val file = Regex("""^/file/(?:u/\d+/)?d/([A-Za-z0-9_-]+)(?:/view|/edit|/preview)?/?$""").matchEntire(path)
            ?.groupValues?.get(1)
            ?: if (path == "/uc" || path == "/open") uri.getQueryParameter("id") else null
        val id = (folder ?: file)?.takeIf(driveId::matches) ?: return@bestEffort null
        val key = uri.getQueryParameter("resourcekey")?.takeIf(driveId::matches)
        DriveRef(id, folder != null, key)
    }
    private fun isDriveFolder(url: String): Boolean = driveRef(url)?.folder == true
    private fun safeDriveName(value: String): String? = value.trim().takeIf {
        it.isNotEmpty() && it != "." && it != ".." && it.none { c -> c == '/' || c == '\\' || c.isISOControl() }
    }
    private fun neutralDriveName(value: String): Boolean = Regex(
        """(?i)^(?:subtitles?|subs?|자막(?:파일)?|자막\s*모음|all|complete|완결|전체|(?:season|s|part|cour|p|시즌|파트)\s*[-_. ]*\d+|\d+\s*(?:기|화|회|쿨|부)?|(?:ep?|episode)\s*\d+|\d{3,4}p|bd(?:rip)?|web(?:-?dl)?|bluray|[0-9]+(?:\s*[-~_]\s*[0-9]+)+)$"""
    ).matches(value.trim())
    private fun numberedDriveStem(value: String): Boolean =
        Regex("""(?i)^(?:s\d{1,2}[._ -]*)?(?:e(?:p(?:isode)?)?[._ -]*|제\s*)?\d{1,4}(?:v\d+)?(?:화|회)?(?:\s*[-~_.,+]\s*\d{1,4}(?:화|회)?)*(?:[\s._-]+\p{L}[\p{L}\p{N}\s._-]*)?$""").matches(value.trim())
    private data class DriveRow(val ref: DriveRef, val name: String)
    private fun driveRows(doc: Document): List<DriveRow> = doc.select("div.flip-entry").mapNotNull { el ->
        val link = el.select("a[href]").firstOrNull { it.closest(".flip-entry") == el } ?: return@mapNotNull null
        val title = el.select(".flip-entry-title").firstOrNull { it.closest(".flip-entry") == el } ?: return@mapNotNull null
        val ref = absolute("https://drive.google.com/", link.attr("href"))?.let(::driveRef) ?: return@mapNotNull null
        val name = safeDriveName(title.text()) ?: return@mapNotNull null
        DriveRow(ref, name)
    }
    private data class DriveTreeFile(val ref: DriveRef, val path: List<String>)
    private suspend fun driveTree(root: DriveRef, deadline: Long, trace: AnissiaTrace): List<DriveTreeFile> {
        val queue = ArrayDeque<Pair<DriveRef, List<String>>>()
        queue.add(root to emptyList())
        val folders = hashSetOf<String>()
        val files = mutableListOf<DriveTreeFile>()
        var failed = 0
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val leftMs = (deadline - System.nanoTime()) / 1_000_000L
            if (leftMs <= 0) break
            val (ref, suppliedPath) = queue.removeFirst()
            if (!folders.add(ref.id)) continue
            val doc = bestEffort {
                val response = Jsoup.connect(ref.listing()).userAgent(TISTORY_SEARCH_UA)
                    .referrer(ref.url()).timeout(minOf(8000L, maxOf(1L, leftMs)).toInt())
                    .maxBodySize(MAX_HTML).followRedirects(false).ignoreHttpErrors(true).execute()
                val bytes = response.bodyAsBytes().size
                if (response.statusCode() != 200 || response.url().host != "drive.google.com" || bytes >= MAX_HTML) {
                    trace.event("DRIVE_FOLDER_HTTP", "status=${response.statusCode()} bytes=$bytes result=rejected")
                    return@bestEffort null
                }
                response.parse()
            }
            if (doc == null) { failed++; continue }
            val rootName = if (suppliedPath.isEmpty()) safeDriveName(
                doc.title().replace(Regex("""(?i)\s*[-–]\s*Google Drive$"""), "").trim())
                ?.takeUnless { it.equals("Google Drive", true) || it.equals("Embedded folder view", true) }
                else null
            val path = suppliedPath + listOfNotNull(rootName)
            val rows = driveRows(doc)
            trace.event("DRIVE_FOLDER_LIST", "folders=${folders.size} entries=${rows.size}")
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                if (System.nanoTime() >= deadline) break
                val next = path + row.name
                if (row.ref.folder) {
                    if (row.ref.id !in folders) queue.add(row.ref to next)
                } else if (row.name.substringAfterLast('.', "").lowercase(Locale.ROOT) in folderFileExt) {
                    files += DriveTreeFile(row.ref, next)
                }
            }
        }
        trace.event("DRIVE_FOLDER_RESULT", "folders=${folders.size} files=${files.size} errors=$failed remaining=${queue.size} deadline=${System.nanoTime() >= deadline}")
        return files
    }
    private suspend fun driveFolderHit(root: DriveRef, label: String, page: String, creator: String,
        work: Work, episode: Int?, season: Int?, titleOk: (String) -> Boolean, registered: Boolean,
        parentTitle: String?, deadline: Long, trace: AnissiaTrace,
        numbers: SubtitleEpisodeEvidence.Numbers, numbering: SubtitleEpisodeEvidence.Numbers.Scheme): Hit? {
        val context = listOfNotNull(label.takeIf(titleOk), parentTitle?.takeIf(titleOk), work.title.takeIf { registered })
        if (context.isEmpty()) return null
        val expectedSeasons = listOf(work.title, work.original).flatMap { SubtitleEpisodeEvidence.seasons(it) }.toSet()
        val wantedSeason = season ?: expectedSeasons.singleOrNull()
        val wantedPart = listOf(work.title, work.original).flatMap { SubtitleEpisodeEvidence.parts(it) }.toSet().singleOrNull()
        val selected = linkedMapOf<String, DriveFile>()
        var possible = false
        for (file in driveTree(root, deadline, trace)) {
            currentCoroutineContext().ensureActive()
            val path = file.path
            val leaf = path.last()
            val stem = leaf.substringBeforeLast('.')
            val archive = leaf.substringAfterLast('.').lowercase(Locale.ROOT) in archiveExt
            val folders = path.dropLast(1)
            val seasonSets = (path + context).map { SubtitleEpisodeEvidence.seasons(it) }.filter { it.isNotEmpty() }
            val partSets = (path + context).map { SubtitleEpisodeEvidence.parts(it) }.filter { it.isNotEmpty() }
            if (wantedSeason == null && seasonSets.isNotEmpty()) continue
            if (wantedSeason != null && seasonSets.any { wantedSeason !in it }) continue
            if (wantedSeason != null && seasonSets.any { it.size > 1 } && seasonSets.none { it == setOf(wantedSeason) }) continue
            if (wantedSeason != null && wantedSeason > 1 && seasonSets.none { it == setOf(wantedSeason) }) continue
            if (wantedPart == null && partSets.isNotEmpty()) continue
            if (wantedPart != null && (partSets.any { wantedPart !in it } || partSets.none { it == setOf(wantedPart) })) continue
            val titleIndex = folders.indexOfLast(titleOk)
            val inherited = (titleIndex >= 0 && folders.drop(titleIndex + 1).all(::neutralDriveName)) ||
                (context.isNotEmpty() && folders.all(::neutralDriveName))
            if (!titleOk(stem) && !(inherited && (numberedDriveStem(stem) || (archive && neutralDriveName(stem))))) continue
            val name = if (wantedSeason != null && seasonSets.any { it == setOf(wantedSeason) })
                "Season $wantedSeason/$leaf" else path.joinToString("/")
            val spans = numbers.numberingSpans(SubtitleEpisodeEvidence.fileSpans(name), name, wantedSeason)
            if (!archive && episode != null && !SubtitleEpisodeEvidence.single(spans, null, wantedSeason)) continue
            selected.putIfAbsent(file.ref.id, DriveFile(file.ref.url(), name))
            if (episode == null || (archive && spans.isEmpty()) || numbers.matches(spans, episode, wantedSeason, numbering)) possible = true
        }
        trace.event("DRIVE_FOLDER_MATCH", "accepted=${selected.size} target=$possible season=$wantedSeason part=$wantedPart")
        if (!possible || selected.isEmpty()) return null
        return Hit(work.title + " · Drive folder", creator, page, root.url(), false, driveFiles = selected.values.toList())
    }

    private fun filename(url: String): String = bestEffort {
        URLDecoder.decode(URI(url).rawPath.substringAfterLast('/'), "UTF-8")
    }.orEmpty()
    private fun isDrive(url: String): Boolean = URI(url).host in setOf("drive.google.com", "drive.usercontent.google.com") &&
        !URI(url).path.orEmpty().contains("/folders/") && !isDriveFolder(url)
    private fun isFile(url: String): Boolean = linkExt.containsMatchIn(url) || isDrive(url) ||
        URI(url).path.orEmpty().contains("/attachment/") ||
        URI(url).host.orEmpty().let { it == "blogattach.naver.com" || it == "download.blog.naver.com" }
    private fun sameSite(a: String, b: String): Boolean {
        val x = URI(a).host.orEmpty(); val y = URI(b).host.orEmpty()
        return x.equals(y, true) || (x in setOf("blog.naver.com", "m.blog.naver.com") &&
            y in setOf("blog.naver.com", "m.blog.naver.com", "rss.blog.naver.com"))
    }
    private fun naverPost(url: String): String {
        val u = Uri.parse(url)
        if (u.host !in setOf("blog.naver.com", "m.blog.naver.com")) return url
        val blog = u.getQueryParameter("blogId") ?: u.pathSegments.getOrNull(0) ?: return url
        val log = u.getQueryParameter("logNo") ?: u.pathSegments.getOrNull(1) ?: return url
        if (!log.all(Char::isDigit) || blog.isBlank()) return url
        return "https://m.blog.naver.com/${enc(blog)}/${enc(log)}"
    }

    // A Tistory result card can link to the same post from both its thumbnail and title.
    internal fun tistorySearchPosts(doc: Document): Map<String, String> = buildMap {
        val titleSelector = ".post-title, .entry-title, [itemprop=headline]"
        for (link in doc.select("a[href]")) {
            val heading = link.selectFirst(if (link.hasClass("link-article")) ".title, $titleSelector" else titleSelector)
                ?: link.takeIf { it.`is`(titleSelector) || it.parent()?.`is`(titleSelector) == true }
                ?: continue
            val text = heading.text().trim()
            val url = link.absUrl("href")
            if (url.isNotBlank() && text.isNotBlank()) putIfAbsent(url, text)
        }
    }

    // Index links are ranked before fetching full posts. The initial registered URL is always tried.
    private fun index(maker: Maker, title: String, trace: AnissiaTrace): List<Pair<String, String>> {
        val uri = Uri.parse(maker.site)
        val host = uri.host.orEmpty()
        val origin = "${uri.scheme}://${uri.encodedAuthority}"
        val links = linkedMapOf<String, String>()
        fun add(url: String?, name: String) {
            val absolute = url?.let { absolute(origin, it) } ?: return
            if (sameSite(maker.site, absolute)) links.putIfAbsent(naverPost(absolute), name)
        }
        if (host in setOf("blog.naver.com", "m.blog.naver.com")) {
            val blog = uri.getQueryParameter("blogId") ?: uri.pathSegments.firstOrNull()
            if (!blog.isNullOrBlank() && blog != "PostView.naver") {
                val root = bestEffort { json("https://m.blog.naver.com/api/blogs/${enc(blog)}/search/post?query=${enc(title)}&page=1", "https://m.blog.naver.com/${enc(blog)}", trace) }
                val items = root?.optJSONObject("result")?.let { it.optJSONArray("items") ?: it.optJSONArray("list") }
                array(items).forEach {
                    val log = it.optString("logNo").ifBlank { it.optString("logNoStr") }
                    if (log.isNotBlank()) add("https://blog.naver.com/$blog/$log",
                        Jsoup.parse(it.optString("title").ifBlank { it.optString("titleWithInspectMessage") }).text())
                }
                // The archive can contain bundled episodes absent from recent search results.
                if (links.none { AnissiaTitle.sameTitle(title, it.value) }) {
                    val recent = bestEffort { json("https://m.blog.naver.com/api/blogs/${enc(blog)}/post-list?categoryNo=0&itemCount=30&page=1",
                        "https://m.blog.naver.com/${enc(blog)}", trace) }
                    array(recent?.optJSONObject("result")?.optJSONArray("items")).forEach {
                        val log = it.optString("logNo")
                        if (log.isNotBlank()) add("https://m.blog.naver.com/$blog/$log",
                            Jsoup.parse(it.optString("titleWithInspectMessage").ifBlank { it.optString("title") }).text())
                    }
                    bestEffort {
                        document("https://rss.blog.naver.com/${enc(blog)}.xml", maker.site, true, trace)
                            .select("item").forEach { add(it.selectFirst("link")?.text(), it.selectFirst("title")?.text().orEmpty()) }
                    }
                }
            }
        } else if (host.endsWith(".tistory.com") || host.contains(".blogspot.")) {
            val tistory = host.endsWith(".tistory.com")
            val search = if (tistory) "$origin/search/${enc(title).replace("+", "%20")}"
                else "$origin/search?q=${enc(title)}"
            bestEffort {
                val doc = document(search, maker.site, trace = trace, userAgent = if (tistory) TISTORY_SEARCH_UA else UA)
                if (tistory) tistorySearchPosts(doc).forEach { (url, heading) -> add(url, heading) }
                if (links.isEmpty()) doc.select("a[href]").forEach { add(it.absUrl("href"), it.text()) }
            }
            if (links.isEmpty() && tistory) bestEffort {
                document("$origin/rss", maker.site, true, trace).select("item").forEach {
                    add(it.selectFirst("link")?.text(), it.selectFirst("title")?.text().orEmpty())
                }
            }
        }
        return links.toList().also { trace.event("MAKER_INDEX", "host=$host links=${it.size}") }
    }

    private suspend fun discover(maker: Maker, work: Work, episode: Int?, season: Int?, trace: AnissiaTrace,
        numbers: SubtitleEpisodeEvidence.Numbers): List<Hit> {
        val numbering = numbers.scheme(listOfNotNull(maker.latest))
        fun evidence(label: String) = numbers.numberingSpans(SubtitleEpisodeEvidence.spans(label), label, season)
        fun matches(spans: List<SubtitleEpisodeEvidence.Span>) = numbers.matches(spans, episode, season, numbering)
        fun episodeMatches(label: String) = SubtitleEpisodeEvidence.matchesSeason(label, season) && matches(evidence(label))
        fun possibleSingle(spans: List<SubtitleEpisodeEvidence.Span>) = numbers.possibleSingle(spans, episode, season, numbering)
        fun resultHit(hit: Hit) = hit.copy(numbers = numbers, numbering = numbering, workId = work.id)

        trace.event("MAKER_START", "host=${AnissiaTrace.host(maker.site)} creator=${maker.name.filter { it.isLetterOrDigit() || it in " _-." }.take(60)} episode=$episode latest=${maker.latest}")
        val titles = listOf(work.title, work.original).filter { it.isNotBlank() }
        fun titleOk(text: String): Boolean {
            if (!SubtitleEpisodeEvidence.matchesSeason(text, season)) return false
            val candidate = AnissiaTitle.split(SubtitleEpisodeEvidence.titleWithoutEpisode(text))
            val declaredParts = SubtitleEpisodeEvidence.parts(text)
            return titles.any {
                val expected = AnissiaTitle.split(it)
                (expected.season == null || candidate.season == null || expected.season == candidate.season) &&
                    (expected.cour == null || declaredParts.isEmpty() || expected.cour in declaredParts) &&
                    (expected.cour == null || candidate.cour == null || expected.cour == candidate.cour) &&
                    AnissiaTitle.sameTitle(it, candidate.base)
            }
        }
        fun grade(label: String): Int {
            val matches = titleOk(label)
            val ep = episodeMatches(label)
            return (if (matches) 30 else 0) + (if (ep && matches) 100 else 0)
        }
        val queue = linkedMapOf(naverPost(maker.site) to 200)
        val seen = hashSetOf<String>()
        val result = linkedMapOf<String, Hit>()
        var matchingPage: String? = null
        var matchingVerifiedEpisode: Int? = null
        var failedPages = 0
        val deadline = System.nanoTime() + 32_000_000_000L
        val expandedDrive = hashSetOf<String>()
        val directFolder = driveRef(maker.site)?.takeIf { it.folder }
        if (directFolder != null) {
            val website = Hit(work.title + " · Website", maker.name, maker.site, null, true)
            val hit = driveFolderHit(directFolder, work.title, maker.site, maker.name, work,
                episode, season, ::titleOk, true, null, deadline, trace, numbers, numbering)
            return listOf(resultHit(hit?.copy(previousWebsite = website) ?: website))
        }
        fun enqueue(url: String, label: String, forced: Int = 0) {
            if (!sameSite(maker.site, url) || isFile(url) || isDriveFolder(url)) return
            val score = maxOf(grade(label), forced)
            if (score <= 0) return
            val key = naverPost(url)
            trace.event("PAGE_QUEUE", "key=${SubtitleDiagnostics.key(key)} score=$score seen=${key in seen}")
            if (key !in seen) queue[key] = maxOf(queue[key] ?: 0, score)
        }
        var indexed = false
        while (seen.size < 24 && System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            val next = queue.maxByOrNull { it.value }?.key
            if (next == null) {
                if (indexed) break
                indexed = true
                index(maker, work.title, trace).forEach { (url, label) -> enqueue(url, label) }
                continue
            }
            queue.remove(next)
            if (!seen.add(next)) continue
            trace.event("PAGE_ENTER", "page=${seen.size} key=${SubtitleDiagnostics.key(next)} host=${AnissiaTrace.host(next)}")
            val doc = bestEffort { document(next, maker.site, trace = trace) } ?: run {
                failedPages++
                trace.event("MAKER_PAGE_RESULT", "host=${AnissiaTrace.host(next)} page=${seen.size} reason=fetch_failed")
                null
            } ?: continue
            val page = webUrl(doc.location()) ?: next
            val heading = doc.selectFirst("h1")?.text().orEmpty()
            val context = "${doc.title()} $heading"
            val postTitles = listOf(heading, doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty(), doc.title()).filter { titleOk(it) }
            val postTitle = postTitles.firstOrNull { episodeMatches(it) }
                ?: postTitles.firstOrNull().orEmpty()
            val pageMatches = postTitles.any { episodeMatches(it) }
            val bundled = postTitles.any { SubtitleEpisodeEvidence.bundled(SubtitleEpisodeEvidence.spans(it)) }
            trace.event("PAGE_TITLE", "page=${seen.size} final=${SubtitleDiagnostics.key(page)} heading=${AnissiaTrace.titleKey(heading)} " +
                "document=${AnissiaTrace.titleKey(doc.title())} matches=${postTitles.map { AnissiaTrace.titleKey(it) }} episode=$pageMatches")
            val pageEvidence = postTitles.map(::evidence).filter { it.isNotEmpty() }
            val verifiedPageEpisode = episode?.takeIf {
                pageMatches && pageEvidence.isNotEmpty() &&
                    pageEvidence.all { spans -> numbers.localEpisode(spans, season, numbering) == it }
            }
            if (pageMatches && matchingPage == null) {
                matchingPage = page
                matchingVerifiedEpisode = verifiedPageEpisode
            }
            // Accept split evidence only inside the body of the same, uniquely titled
            // article. A sidebar, comment or neighbouring post must never inherit it.
            val article = doc.select("article").singleOrNull()
            val articleTitle = article?.select(".post-title, .entry-title, [itemprop=headline], h1")?.singleOrNull()?.text()
            val verifiedBody = if (episode != null && !articleTitle.isNullOrBlank() &&
                titleOk(articleTitle) && SubtitleEpisodeEvidence.spans(articleTitle).isEmpty()) {
                article?.select(".post-body, .entry-content, [itemprop=articleBody]")?.singleOrNull()
            } else null
            var offered = 0
            var protectedOffered = 0
            var wrongEpisode = 0
            var combined = 0
            var ambiguousBundle = 0
            var unverified = 0
            val before = result.size
            fun offer(url: String, label: String, browser: Boolean = false, inPost: Boolean = false) {
                offered++
                if (browser) protectedOffered++
                val file = filename(url)
                val name = file.takeIf { linkExt.containsMatchIn(it) } ?: label.ifBlank { file.ifBlank { work.title } }
                val evidence = evidence(file).ifEmpty { evidence(label) }
                val matches = matches(evidence)
                fun decision(reason: String) {
                    trace.event("PAGE_LINK", "page=${seen.size} index=$offered key=${SubtitleDiagnostics.key(url)} host=${AnissiaTrace.host(url)} " +
                        "label=${AnissiaTrace.titleKey(label)} protected=$browser evidence=${evidence.take(6)} matches=$matches decision=$reason")
                }
                if (episode != null && evidence.isNotEmpty() && !matches) { wrongEpisode++; decision("wrongEpisode"); return }
                // A range/list in a ZIP is useful, but a combined ASS/SRT cannot be split by episode.
                val declaredArchive = file.substringBefore('?').substringAfterLast('.', "").lowercase(Locale.ROOT) in archiveExt ||
                    label.substringAfterLast('.', "").lowercase(Locale.ROOT) in archiveExt
                // Shared Drive file pages hide the file extension. A range-only
                // link in the verified article is an archive candidate, not a
                // confirmed archive; the payload resolver must prove the format.
                val opaqueArchive = !declaredArchive && !browser && inPost &&
                    driveRef(url)?.folder == false && !linkExt.containsMatchIn(file) &&
                    !linkExt.containsMatchIn(label) && matches &&
                    SubtitleEpisodeEvidence.episodeRangeOnly(label)
                val archive = declaredArchive || opaqueArchive
                val fileMatches = possibleSingle(evidence) ||
                    (archive && evidence.isNotEmpty() && matches)
                if (episode != null && SubtitleEpisodeEvidence.bundled(evidence) && !archive) { combined++; decision("combined"); return }
                if (bundled && episode != null && !fileMatches) { ambiguousBundle++; decision("ambiguousBundle"); return }
                val samePost = inPost && episode != null && fileMatches &&
                    (listOfNotNull(episode, numbers.alternate[episode]).any { candidate ->
                        SubtitleEpisodeEvidence.episodeOnly(label, candidate, season)
                    } || (archive && SubtitleEpisodeEvidence.episodeRangeOnly(label))) &&
                    SubtitleEpisodeEvidence.matchesSeason(label, season)
                val verified = pageMatches || samePost || (titleOk("$name $file") && (episode == null || fileMatches))
                if (!verified) { unverified++; decision("unverified"); return }
                decision(if (url in result) "duplicate" else if (browser) "browser" else if (opaqueArchive) "article_archive_candidate"
                    else if (samePost) "article_episode" else "direct")
                result.putIfAbsent(url, Hit(name, maker.name, page, if (browser) null else url, browser,
                    verifiedPageEpisode = verifiedPageEpisode, archiveExpected = opaqueArchive))
            }
            // The public WinPNG viewer is a distinct verified post source.
            if (pageMatches && AnissiaWinPng.publicPost(page) != null &&
                doc.select("#content img[src], #content img[data-src]").any { image ->
                    listOf(image.attr("src"), image.attr("data-src")).any { raw ->
                        runCatching { URI(raw).path?.endsWith(".png", true) == true }.getOrDefault(false)
                    }
                }) {
                val label = work.title + (verifiedPageEpisode?.let { " · E$it" } ?: "") + " · WinPNG"
                result.putIfAbsent(page, Hit(label, maker.name, page, page, false, verifiedPageEpisode = verifiedPageEpisode, winPng = true))
                trace.event("WINPNG_VIEWER", "matched=true")
            }
            // This identifies a site-provided download control, not a downloadable URL.
            // For verification/token-based buttons the user completes the site's normal flow in WebView.
            doc.select("button[data-file-url], [role=button][data-file-url]").forEach { el ->
                val label = el.selectFirst(".og-title")?.text()
                    ?: el.selectFirst("img[alt]")?.attr("alt") ?: el.text()
                val file = absolute(page, el.attr("data-file-url"))
                if (file != null && sameSite(page, file)) offer(file, label, true)
            }
            doc.select("a[href]").forEach { a ->
                val url = absolute(page, a.absUrl("href").ifBlank { a.attr("href") }) ?: return@forEach
                val text = a.text().ifBlank { a.selectFirst("img[alt]")?.attr("alt").orEmpty() }
                val folder = driveRef(url)?.takeIf { it.folder }
                if (folder != null) {
                    val inside = article != null && a.parents().contains(article) &&
                        a.closest("aside, nav, footer, .comments, .comment") == null
                    val parentTitle = articleTitle?.takeIf { inside && titleOk(it) }
                    if ((titleOk(text) || parentTitle != null) && expandedDrive.add(folder.id)) {
                        driveFolderHit(folder, text, page, maker.name, work, episode, season, ::titleOk,
                            false, parentTitle, deadline, trace, numbers, numbering)?.let { result.putIfAbsent(folder.url(), it) }
                    }
                } else if (isFile(url)) offer(url, text, inPost = verifiedBody != null &&
                    a.parents().contains(verifiedBody) && a.closest("aside, nav, footer, .comments, .comment") == null)
                else if (sameSite(maker.site, url)) {
                    // A category/search link can lead to the episode even when the caption points to the newest one.
                    val category = Uri.parse(url).path.orEmpty().contains("search", true) &&
                        (titleOk(text) || titleOk(Uri.decode(url)))
                    val collection = postTitle.isNotBlank() &&
                        Uri.parse(url).getQueryParameter("keyword")?.startsWith("coll:") == true
                    enqueue(url, text, if (collection) 80 else if (category) 60 else 0)
                }
            }
            doc.select("iframe[src], frame[src]").forEach { el ->
                absolute(page, el.absUrl("src").ifBlank { el.attr("src") })?.let {
                    enqueue(it, context, if (sameSite(page, it)) 150 else 0)
                }
            }
            if (pageMatches) {
                val html = Parser.unescapeEntities(doc.outerHtml(), false).replace("\\/", "/").replace("\\u0026", "&")
                attachment.findAll(html).forEach { absolute(page, it.groupValues[1])?.let { u -> offer(u, filename(u)) } }
                directLink.findAll(html).forEach { absolute(page, it.value)?.let { u -> offer(u, filename(u)) } }
                drive.findAll(html).forEach { absolute(page, it.value)?.let { u -> if (isDrive(u)) offer(u, "") } }
            }
            trace.event("MAKER_PAGE_RESULT", "host=${AnissiaTrace.host(page)} page=${seen.size} titleMatched=${postTitles.isNotEmpty()} episodeMatched=$pageMatches bundled=$bundled offered=$offered protected=$protectedOffered wrongEpisode=$wrongEpisode combined=$combined ambiguousBundle=$ambiguousBundle unverified=$unverified accepted=${result.size-before} queued=${queue.size}")
            if (result.isNotEmpty()) break
            // Search the author's archive before spending the entire page budget on unrelated recent posts.
            if (!indexed && seen.size == 1) {
                indexed = true
                index(maker, work.title, trace).forEach { (url, label) -> enqueue(url, label) }
            }
        }
        trace.event("MAKER_RESULT", "host=${AnissiaTrace.host(maker.site)} episode=$episode pages=${seen.size} failed=$failedPages rows=${result.size} fallback=${result.isEmpty()} verifiedPost=${matchingPage != null} deadline=${System.nanoTime() >= deadline} queued=${queue.size}")
        // A registered creator is still a valid user-selectable source when attachment extraction fails.
        // Never pretend that a file was found: open the verified post or the registered blog.
        val label = work.title + (if (matchingPage != null) episode?.let { " · E$it" }.orEmpty() else "") + " · Website"
        val website = Hit(label, maker.name, matchingPage ?: maker.site, null, true,
            verifiedPageEpisode = matchingVerifiedEpisode)
        // Older versions cached a manual download under the website result. Reuse
        // that identity only when this creator has one unambiguous candidate.
        return when (result.size) {
            0 -> listOf(website)
            1 -> listOf(result.values.first().copy(previousWebsite = website))
            else -> result.values.take(12)
        }.map(::resultHit)
    }

    private suspend fun cachedHints(request: Request): Request {
        val mapping = request.mapping?.let { existing ->
            if (existing.animeYear != null && existing.title != null) existing
            else ElevateAnimeIdResolver.supplementSeason(existing, ElevateAnimeIdResolver.cachedSubtitleMapping(
                request.ids, request.sourceSeason, request.episode))
        } ?: ElevateAnimeIdResolver.cachedSubtitleMapping(request.ids, request.sourceSeason, request.episode)
        val aliases = (request.aliases + listOfNotNull(mapping?.title) + mapping?.synonyms.orEmpty()).distinct()
        if (request.explicitYear || request.year != null) return request.copy(aliases = aliases, mapping = mapping)
        val local = request.movie || request.sourceSeason == 1 ||
            request.ids.original?.substringBefore(':') in setOf("kitsu", "mal", "anilist")
        val kitsu = mapping?.kitsu ?: request.ids.kitsu.takeIf { local }
        val simkl = mapping?.simkl ?: request.ids.simkl.takeIf { local && request.ids.simklAnime }
        val aioYear = mapping?.animeYear
        if (aioYear != null) return request.copy(year = aioYear, aliases = aliases, mapping = mapping, yearSource = "AIO_CACHE")
        val kitsuYear = ElevateAnimeIdResolver.cachedKitsuYear(kitsu, request.ids.imdb, request.sourceSeason)
        if (kitsuYear != null) return request.copy(year = kitsuYear, aliases = aliases, mapping = mapping, yearSource = "KITSU_CACHE")
        val simklYear = simkl?.let { SimklCatalog.cachedAnimeYear(it, request.sourceSeason)
            ?: ElevateIdResolver.cachedSimklAnimeYear(it, request.movie) }
        if (simklYear != null) return request.copy(year = simklYear, aliases = aliases, mapping = mapping, yearSource = "SIMKL_CACHE")
        return request.copy(year = request.fallbackYear, aliases = aliases, mapping = mapping,
            yearSource = request.fallbackYear?.let { "WORK_METADATA" })
    }

    suspend fun prepareNumbers(input: Request, trace: AnissiaTrace, online: Boolean): Request {
        if (input.movie || input.numberInput == null || input.numbersResolved) return input
        if (input.numbers.alternate.isNotEmpty()) {
            trace.event("EPISODE_NUMBERS", "source=${input.numbers.source} local=${input.episode} alternate=${input.numbers.alternate[input.episode]} mapped=${input.numbers.alternate.size}")
            return input.copy(numbersResolved = true)
        }
        val numbers = ElevateEpisodeMapping.resolveSubtitleNumbers(input.numberInput, input.mapping, online)
        trace.event("EPISODE_NUMBERS", "source=${numbers.source} local=${input.episode} alternate=${numbers.alternate[input.episode]} mapped=${numbers.alternate.size}")
        return input.copy(numbers = numbers, numbersResolved = online)
    }

    suspend fun search(input: Request, query: String, trace: AnissiaTrace = AnissiaTrace(),
        onWork: (suspend (Long, SubtitleEpisodeEvidence.Numbers) -> Unit)? = null,
        onCreators: (suspend (List<Pair<String, String>>) -> Unit)? = null): List<Hit> = withContext(Dispatchers.IO) {
        if (query.isBlank()) { trace.event("SEARCH_NO_WORK", "reason=blank_query"); return@withContext emptyList() }
        val hinted = cachedHints(input)
        val work = searchWork(hinted, query, trace) ?: return@withContext emptyList()
        val request = if (query == input.title) prepareNumbers(hinted, trace, true)
            else hinted.copy(numberInput = null, numbers = SubtitleEpisodeEvidence.Numbers(), numbersResolved = true)
        onWork?.invoke(work.id, request.numbers)
        discoverWork(request, work, trace, onCreators)
    }

    suspend fun searchAutomatic(input: Request, trace: AnissiaTrace,
        updatedRequest: suspend () -> Request?): List<Hit> = withContext(Dispatchers.IO) {
        val candidates = linkedMapOf<Long, EnglishCandidate>()
        var request = cachedHints(input)
        var work = searchWork(request, request.title, trace, candidates)
        if (work == null) {
            val refreshed = updatedRequest()
            if (refreshed != null) {
                request = cachedHints(refreshed)
                trace.event("AUTO_TITLE_RETRY", "season=${request.season} episode=${request.episode}")
                work = searchWork(request, request.title, trace.child("title-refresh"), candidates)
            }
            if (work == null) {
                trace.event("AUTO_ENGLISH_FALLBACK", "candidates=${candidates.size} retried=${refreshed != null}")
                work = verifyEnglish(request, candidates.values, trace.child("english-fallback"))
            }
        }
        work?.let { discoverWork(prepareNumbers(request, trace, true), it, trace) }.orEmpty()
    }

    private suspend fun searchWork(request: Request, query: String, trace: AnissiaTrace,
        candidates: MutableMap<Long, EnglishCandidate>? = null): Work? {
        trace.event("SEARCH_REQUEST", "season=${request.season} episode=${request.episode} year=${request.year} source=${if (request.explicitYear) "USER" else request.yearSource} aliases=${request.aliases.size}")
        return resolve(request, query, trace, candidates).also {
            if (it == null) trace.event("SEARCH_NO_WORK", "season=${request.season} episode=${request.episode} year=${request.year}")
        }
    }

    private suspend fun discoverWork(request: Request, work: Work, trace: AnissiaTrace,
        onCreators: (suspend (List<Pair<String, String>>) -> Unit)? = null): List<Hit> {
        val makers = makers(work.id, request.episode, trace).take(8)
        if (onCreators != null) onCreators(makers.map { it.site to it.name })
        trace.event("SEARCH_WORK", "id=${work.id} year=${work.year} episode=${request.episode} makers=${makers.size}")
        val permits = Semaphore(3)
        return coroutineScope {
            makers.mapIndexed { makerIndex, maker -> async {
                permits.withPermit { discover(maker, work, request.episode, request.season, trace.child("maker-$makerIndex"), request.numbers) }
            } }.awaitAll().flatten().distinctBy { Triple(it.creator, it.url ?: it.page, it.label) }.also { rows ->
                rows.forEachIndexed { i, hit ->
                    trace.event("SEARCH_ROW", "index=$i page=${SubtitleDiagnostics.key(hit.page)} link=${SubtitleDiagnostics.key(hit.url)} browser=${hit.browser}")
                }
            }
        }
    }
}
