package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleEntity
import com.lagradost.cloudstream3.subtitles.AbstractSubtitleEntities.SubtitleSearch
import com.lagradost.cloudstream3.syncproviders.SubtitleRepo
import com.lagradost.cloudstream3.syncproviders.providers.OpenSubtitlesApi
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.utils.SubtitleHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** Only provider transports and metadata adaptation live here. Search results are lazy aliases. */
internal object OnlineSubtitleResolver {
    private const val SOURCE = "https://api.subsource.net/v1"
    private const val SUBDL = "https://api.subdl.com/api/v1/subtitles"
    private const val OPEN = "https://api.opensubtitles.com/api/v1/subtitles"
    private val ids = listOf("subdl", "subsource", "opensubtitles")
    fun enabled(ctx: Context) = ElevateFeaturePrefs.enabled(ctx, ElevateFeature.ONLINE_SUBTITLES_ENHANCED)
    fun supported(repo: SubtitleRepo) = repo.idPrefix in ids
    fun downloadLanguages(manual: Boolean=false): List<String> =
        com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getDownloadSubsLanguageTagIETF()
            .mapNotNull { SubtitleLanguageNormalizer.normalizeLanguageCode(it) }.distinct().ifEmpty {
                if(manual) listOfNotNull(SubtitleLanguageNormalizer.normalizeLanguageCode(
                    SubtitleLanguageNormalizer.preferredSubtitleLanguage())) else emptyList()
            }

    private fun seasonCompatible(candidate: Candidate) =
        SubtitleEpisodeEvidence.matchesSeason(candidate.release, candidate.season)

    fun available(candidate: Candidate) = repo(candidate.provider)!=null && seasonCompatible(candidate) &&
        !(candidate.provider=="subsource" && candidate.data.startsWith("id:"))

    // A verified absence is not a transport or decoder failure.
    class EpisodeMismatch : IllegalStateException("No verified subtitle for episode")

    fun isEpisodeMismatch(error: Throwable): Boolean =
        generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
            .take(16).any { it is EpisodeMismatch }
    private fun repo(id: String) = GeneratorPlayer.subsProviders.firstOrNull { it.idPrefix == id && it.isAvailable }
    private fun log(stage: String, details: String) = Unit
    private fun JSONObject.string(key: String) = optString(key).takeUnless { it.isBlank() || it == "null" }
    private fun JSONObject.num(key: String) = optInt(key, -1).takeIf { it >= 0 }
    private fun JSONObject.flag(key: String) = optBoolean(key, false) || optInt(key, 0) == 1
    private fun JSONArray?.objects() = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }
    private fun JSONObject.array(key: String) = optJSONArray(key).objects()
    private fun url(base: String, params: Map<String, String?>): String = base.toHttpUrl().newBuilder().apply {
        params.forEach { (k,v) -> if (!v.isNullOrBlank()) addQueryParameter(k, v) }
    }.build().toString()
    private suspend fun json(base: String, params: Map<String,String?> = emptyMap(), headers: Map<String,String> = emptyMap()): JSONObject {
        val response = app.get(url(base, params), headers = headers, timeout = 15L)
        if (!response.isSuccessful) error("HTTP ${response.code}")
        return JSONObject(response.text)
    }
    private fun normalizedTitle(v: String) = java.text.Normalizer.normalize(v, java.text.Normalizer.Form.NFKC)
        .replace(Regex("""\s*\(\d{4}\)\s*$"""), "").lowercase(Locale.ROOT)
        .filter(Char::isLetterOrDigit)
    private fun titleMatches(name: String?, title: String) =
        !name.isNullOrBlank() && normalizedTitle(name).isNotEmpty() &&
            normalizedTitle(name) == normalizedTitle(title)
    private fun idMatches(a: String?, b: String?) = a != null && b != null &&
        a.removePrefix("tt").trimStart('0') == b.removePrefix("tt").trimStart('0')
    private fun language(raw: String?) = SubtitleLanguageNormalizer.normalizeLanguageCode(raw)
    private fun matchesLanguage(raw: String, requested: String?) = requested.isNullOrBlank() ||
        language(raw)?.let { it.equals(requested, true) || (!requested.contains('-') && it.substringBefore('-').equals(requested, true)) } == true
    private fun subtitleType(query: SubtitleSearch) = if (query.epNumber != null || query.seasonNumber != null) TvType.TvSeries else TvType.Movie

    data class Candidate(val provider: String, val data: String, val release: String, val lang: String,
        val sdh: Boolean, val ai: Boolean, val title: String, val year: Int?,
        val season: Int?, val episode: Int?, val exactEpisode: Boolean, val pack: Boolean,
        val scopeId: String? = null, val localEpisode: Int? = null) {
        val source get() = when(provider) { "opensubtitles" -> "OpenSubtitles"; "subdl" -> "SubDL"; else -> "SubSource" }
        val rank: Long get() = (if (ai) 1L shl 36 else if (sdh) 1L shl 35 else SubtitleLanguageNormalizer.ONLINE_PRIORITY) + ids.indexOf(provider).coerceAtLeast(0)
        fun entity() = SubtitleEntity(provider, release, lang, data, if (episode == null && season == null) TvType.Movie else TvType.TvSeries,
            source, episode, season, year, sdh)
        fun detail(): String {
            // Work/edition labels stay intact when the prefix does not match the verified title.
            val words = Regex("""[\p{L}\p{N}]+""").findAll(title).map { it.value }.toList()
            val prefix = words.joinToString("""[^\p{L}\p{N}]+""") { Regex.escape(it) }
            val yearPattern = year?.let { """(?:[\s._-]+\(?$it\)?)?""" }.orEmpty()
            val name = if (prefix.isEmpty()) release else release.replaceFirst(
                Regex("^"+prefix+yearPattern+"""[\s._-]+""", RegexOption.IGNORE_CASE), "")
            return (name.ifBlank { release.removeSuffix(".zip") }) + " · " + source
        }
        fun json() = JSONObject().put("provider", provider).put("data", data).put("release", release)
            .put("lang", lang).put("sdh", sdh).put("ai", ai).put("title", title).put("year", year ?: JSONObject.NULL)
            .put("season", season ?: JSONObject.NULL).put("episode", episode ?: JSONObject.NULL)
            .put("exact", exactEpisode).put("pack", pack)
            .put("scope", scopeId ?: JSONObject.NULL).put("localEpisode", localEpisode ?: JSONObject.NULL)
        companion object {
            fun parse(obj: JSONObject): Candidate? = runCatching {
                Candidate(obj.getString("provider"), obj.getString("data"), obj.getString("release"), obj.getString("lang"),
                    obj.optBoolean("sdh"), obj.optBoolean("ai"), obj.optString("title"),
                    obj.optInt("year",-1).takeIf { it >= 0 }, obj.optInt("season",-1).takeIf { it >= 0 },
                    obj.optInt("episode",-1).takeIf { it >= 0 }, obj.optBoolean("exact"), obj.optBoolean("pack"),
                    obj.optString("scope").takeIf { it.isNotBlank() && it != "null" },
                    obj.optInt("localEpisode",-1).takeIf { it >= 0 })
                    .takeIf { it.provider in ids && it.data.isNotBlank() }
            }.getOrNull()
        }
    }

    data class PackScope(val id: String, val episode: Int, val season: Int)
    data class Query(val search: SubtitleSearch, val original: String? = null,
        val tmdbSeason: Int? = search.seasonNumber, val tmdbEpisode: Int? = search.epNumber,
        val scope: PackScope? = null)
    private data class SearchKey(val query: Query, val accounts: List<Pair<String,Int?>>)
    private val searchLock = Mutex()
    private val searchCache = LinkedHashMap<SearchKey, Pair<Long,List<Candidate>>>(16, .75f, true)
    private class SearchFlight(val job: Deferred<List<Candidate>>, var users: Int=0)
    private val pending = mutableMapOf<SearchKey,SearchFlight>()
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)

    suspend fun search(ctx: Context, query: Query, reuseEmpty:Boolean = false, onWait:suspend ()->Unit = {}): List<Candidate> {
        val providers = ids.mapNotNull(::repo)
        val key=SearchKey(query, providers.map { it.idPrefix to it.authData()?.user?.id })
        var remembered: List<Candidate>? = null
        val task = searchLock.withLock {
            searchCache[key]?.takeIf {
                // Empty successful results share the stock 20-minute link-cache lifetime.
                val ttl=if(it.second.isEmpty()) 20*60_000L else 120*60_000L
                (it.second.isNotEmpty() || reuseEmpty) && System.currentTimeMillis()-it.first in 0 until ttl
            }?.let { remembered = it.second }
            if (remembered != null) return@withLock null
            pending.getOrPut(key) {
                SearchFlight(scope.async(start=CoroutineStart.LAZY) {
                    try {
                        val responses = supervisorScope {
                            providers.map { provider -> async {
                                try { searchProvider(ctx,provider,query) to true }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) {
                                    log("SEARCH_ERROR","provider=${provider.idPrefix} type=${e.javaClass.simpleName}")
                                    emptyList<Candidate>() to false
                                }
                            } }.awaitAll()
                        }
                        val result = responses.flatMap { it.first }
                            .distinctBy { listOf(it.provider,it.data,it.lang,it.season,it.episode) }
                            .map { row -> query.scope?.let { row.copy(scopeId=it.id,localEpisode=it.episode) } ?: row }
                        if (result.isNotEmpty() || responses.isNotEmpty() && responses.all { it.second }) searchLock.withLock {
                            searchCache[key]=System.currentTimeMillis() to result
                            while(searchCache.size>48) searchCache.remove(searchCache.keys.first())
                        }
                        result
                    } finally { /* caller owns flight cleanup */ }
                })
            }.also { it.users++ }
        }
        if (task == null) return withContext(Dispatchers.IO) { remembered.orEmpty().filterNot { rejected(ctx,it) } }
        try {
            onWait()
            val rows = task.job.await()
            return withContext(Dispatchers.IO) { rows.filterNot { rejected(ctx,it) } }
        }
        finally {
            val cancel=withContext(NonCancellable) { searchLock.withLock {
                if(--task.users==0) {
                    if(pending[key]===task)pending.remove(key)
                    true
                } else false
            }}
            if(cancel)task.job.cancel()
        }
    }

    private suspend fun searchProvider(ctx: Context, repo: SubtitleRepo, request: Query): List<Candidate> {
        val q=request.search
        val attempts = buildList {
            q.imdbId?.let { add(q.copy(tmdbId=null)) }
            if (repo.idPrefix != "subsource" && q.tmdbId != null)
                add(q.copy(imdbId=null, seasonNumber=request.tmdbSeason, epNumber=request.tmdbEpisode))
            for (title in listOfNotNull(q.query, request.original).filter(String::isNotBlank).distinct())
                add(q.copy(query=title, imdbId=null, tmdbId=null))
        }
        for (attempt in attempts) {
            currentCoroutineContext().ensureActive()
            val rows = when(repo.idPrefix) {
                "opensubtitles" -> openSearch(attempt)
                "subdl" -> subdlSearch(repo,attempt)
                else -> sourceSearch(attempt)
            }.filter { matchesLanguage(it.lang, q.lang) && !rejected(ctx,it) }
            log("SEARCH_RESULT","provider=${repo.idPrefix} mode=${if (attempt.imdbId!=null) "imdb" else if(attempt.tmdbId!=null) "tmdb" else "title"} count=${rows.size}")
            if(repo.idPrefix=="subdl" && attempt.epNumber!=null && rows.none { it.pack }) {
                val packs=subdlSearch(repo,attempt,seasonOnly=true).filter {
                    matchesLanguage(it.lang,q.lang) && !rejected(ctx,it)
                }
                if(packs.isNotEmpty() || rows.isNotEmpty()) return (rows+packs).distinctBy { it.data }
            }
            if(rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    private fun commonParams(q: SubtitleSearch) = linkedMapOf<String,String?>(
        "season_number" to q.seasonNumber?.toString(), "episode_number" to q.epNumber?.toString())
    private suspend fun openSearch(q: SubtitleSearch): List<Candidate> {
        val tv=subtitleType(q)==TvType.TvSeries
        val p=commonParams(q)
        p["languages"]=q.lang?.let { SubtitleHelper.fromCodeToOpenSubtitlesTag(it) ?: it }
        p["machine_translated"]="include"
        if (q.imdbId!=null) p[if(tv) "parent_imdb_id" else "imdb_id"]=q.imdbId!!.removePrefix("tt").trimStart('0')
        else if(q.tmdbId!=null) p[if(tv) "parent_tmdb_id" else "tmdb_id"]=q.tmdbId.toString()
        else { p["query"]=q.query; p["year"]=q.year?.toString() }
        val result=json(OPEN,p,OpenSubtitlesApi.headers)
        return result.array("data").flatMap { row ->
            val a=row.optJSONObject("attributes") ?: return@flatMap emptyList()
            val feature=a.optJSONObject("feature_details") ?: return@flatMap emptyList()
            if(tv && ((q.seasonNumber!=null && feature.num("season_number")!=q.seasonNumber) ||
                       (q.epNumber!=null && feature.num("episode_number")!=q.epNumber))) return@flatMap emptyList()
            if(!tv && feature.string("feature_type")?.equals("Episode",true)==true) return@flatMap emptyList()
            if(q.imdbId!=null && !idMatches(feature.string(if(tv) "parent_imdb_id" else "imdb_id"),q.imdbId)) return@flatMap emptyList()
            if(q.tmdbId!=null && !idMatches(feature.string(if(tv) "parent_tmdb_id" else "tmdb_id"),q.tmdbId.toString())) return@flatMap emptyList()
            if(q.imdbId==null && q.tmdbId==null &&
                !titleMatches(feature.string(if(tv) "parent_title" else "title"),q.query)) return@flatMap emptyList()
            val lang=language(a.string("language")) ?: return@flatMap emptyList()
            a.array("files").mapNotNull { f ->
                val id=f.string("file_id") ?: return@mapNotNull null
                val name=f.string("file_name") ?: a.string("release") ?: q.query
                Candidate("opensubtitles",id,name,lang,a.flag("hearing_impaired"),
                    a.flag("ai_translated")||a.flag("machine_translated"),feature.string(if(tv) "parent_title" else "title") ?: q.query,q.year ?: feature.num("year"),q.seasonNumber,q.epNumber,true,false)
            }
        }
    }

    private fun subdlCode(lang: String?): String? {
        val code=lang ?: return null
        return when(code.lowercase(Locale.ROOT)) {
            "pt-br" -> "BR_PT"
            "zh-hant" -> "ZH_BG"
            "en-bg" -> "BG_EN"
            "en-de" -> "EN_DE"
            "en-hu" -> "HU_EN"
            "en-nl" -> "NL_EN"
            else -> code.uppercase(Locale.ROOT)
        }
    }
    private fun subdlTag(row: JSONObject): String? {
        val code=row.string("language")
        return when(code?.uppercase(Locale.ROOT)) {
            "BR_PT" -> "pt-BR"
            "ZH_BG" -> "zh-Hant"
            "BG_EN" -> "en-bg"
            "EN_DE" -> "en-de"
            "HU_EN" -> "en-hu"
            "NL_EN" -> "en-nl"
            else -> language(code) ?: language(row.string("lang"))
        }
    }
    private suspend fun subdlSearch(repo: SubtitleRepo,q: SubtitleSearch,seasonOnly: Boolean=false): List<Candidate> {
        val key=repo.authToken()?.accessToken ?: return emptyList()
        val p=commonParams(q)
        if(seasonOnly) { p.remove("episode_number"); p["full_season"]="1" }
        p["api_key"]=key
        p["languages"]=subdlCode(q.lang)
        p["comment"]="1";p["releases"]="1";p["subs_per_page"]="30"
        p["type"]=if(subtitleType(q)==TvType.Movie) "movie" else "tv"
        if(q.imdbId!=null) p["imdb_id"]=q.imdbId
        else if(q.tmdbId!=null) p["tmdb_id"]=q.tmdbId.toString()
        else { p["film_name"]=q.query;p["year"]=q.year?.toString() }
        val results=mutableListOf<Candidate>()
        var page=1
        do {
            p["page"]=page.toString()
            val result=json(SUBDL,p)
            val work=result.array("results").firstOrNull() ?: break
            val valid=when {
                q.imdbId!=null -> idMatches(work.string("imdb_id"),q.imdbId)
                q.tmdbId!=null -> idMatches(work.string("tmdb_id"),q.tmdbId.toString())
                else -> titleMatches(work.string("name"),q.query) && (q.year==null || work.num("year")==q.year)
            }
            if(!valid) break
            val rows=result.array("subtitles").mapNotNull { a ->
                val lang=subdlTag(a) ?: return@mapNotNull null
                val path=a.string("url")?.substringBefore('?')?.takeIf { it.startsWith("/subtitle/") && !it.contains("..") } ?: return@mapNotNull null
                val name=a.string("release_name") ?: a.string("name") ?: return@mapNotNull null
                val season=a.num("season");val ep=a.num("episode")
                val from=a.num("episode_from");val end=a.num("episode_end")
                val pack=seasonOnly || a.flag("full_season") || (from!=null && end!=null && end>from)
                if(q.epNumber!=null && ((season!=null && season!=q.seasonNumber) ||
                            (!pack && ep!=null && ep!=q.epNumber) || (pack && from!=null && end!=null && end>=from && q.epNumber!! !in from..end))) return@mapNotNull null
                val comment=a.string("comment").orEmpty()
                val ai=a.string("author").equals("SUBDL AI",true) || a.num("production_type")==3 ||
                    Regex("""(?i)\b(?:ai|machine)[\s-]+(?:natural[\s-]+)?translat(?:ed|ion)\b""").containsMatchIn(comment)
                Candidate("subdl",path,name,lang,a.flag("hi"),ai,work.string("name") ?: q.query,q.year ?: work.num("year"),q.seasonNumber,q.epNumber,
                    q.epNumber==null || (!pack && ep==q.epNumber),pack)
            }
            val seen=results.map { it.data }.toSet()
            results.addAll(rows.filter { it.data !in seen })
            if(rows.isEmpty() || rows.all { it.data in seen }) break
            page++
        } while(page<=result.optInt("totalPages",1))
        return results
    }

    private suspend fun sourceSearch(q: SubtitleSearch): List<Candidate> {
        // Reuse the normal, unauthenticated native provider protocol. Do not access addon credentials.
        val response=app.post("$SOURCE/movie/search",json=mapOf("includeSeasons" to (q.seasonNumber!=null),
            "limit" to 15,"query" to (q.imdbId ?: q.query),"signal" to "{}"),timeout=15L)
        if(!response.isSuccessful) error("HTTP ${response.code}")
        val candidates=JSONObject(response.text).array("results")
        val matched=candidates.filter { (titleMatches(it.string("title"),q.query) ||
            (q.seasonNumber!=null && titleMatches(it.string("title")?.replace(Regex("""(?i)\s*[-: ]*season\s*${q.seasonNumber}(?:\s*\(\d{4}\))?\s*$"""),""),q.query))) &&
            (q.year==null || it.num("releaseYear")==q.year) }
        // An IMDb query with one result is authoritative; text queries must identify the work.
        val work=matched.singleOrNull() ?: candidates.singleOrNull()?.takeIf { q.imdbId!=null } ?: return emptyList()
        val link=work.string("link")?.takeIf { it.startsWith("/") && !it.contains("..") } ?: return emptyList()
        return json(SOURCE+link.replace("series","subtitles")).array("subtitles").mapNotNull { a ->
            val raw=a.string("language") ?: return@mapNotNull null
            val lang=language(raw) ?: return@mapNotNull null
            val name=a.string("release_info") ?: return@mapNotNull null
            if(a.string("release_type")=="trailer") return@mapNotNull null
            val spans=SubtitleEpisodeEvidence.fileSpans(name)
            val exact=SubtitleEpisodeEvidence.single(spans,q.epNumber,q.seasonNumber)
            if(q.epNumber!=null && spans.isNotEmpty() && !exact &&
                spans.none { (it.season==null || it.season==q.seasonNumber) && q.epNumber!! in it.first..it.last }) return@mapNotNull null
            val data=a.string("link")?.substringBefore('?')?.substringBefore('#')?.takeIf { it.isNotBlank() && !it.contains("..") && !it.startsWith("http") } ?: return@mapNotNull null
            Candidate("subsource",data,name,lang,a.flag("hearing_impaired"),
                a.string("production_type").equals("machine",true),q.query,q.year,q.seasonNumber,q.epNumber,
                q.epNumber==null || exact,q.epNumber!=null && !exact)
        }
    }

    fun register(ctx: Context,key: Pair<String,Int>, rows: List<Candidate>): List<SubtitleData> =
        if(!enabled(ctx)) emptyList() else rows.filterNot { rejected(ctx,it) }
            .map { ElevateSubtitleCacheHook.bindOnline(ctx,key,it) }

    /** The native download link loader and its saturated-cache fallback share this lookup. */
    suspend fun loadForDownload(ctx:Context,key:Pair<String,Int>,media:SubtitleMediaResolver.Media,
                                year:Int?,languages:List<String>,publish:suspend (List<SubtitleData>)->Unit = {},
                                onWait:suspend ()->Unit = {}):List<SubtitleData> {
        if (!enabled(ctx)) return emptyList()
        val restored=ElevateSubtitleCacheHook.registeredOnline(ctx,key,media.packScope(year))
        publish(restored)
        val result=restored.toMutableList()
        if (subtitleNetworkAvailable(ctx)) for (lang in languages.distinct()) {
            // A registered manual pack is not proof that all providers were searched.
            // search() owns the positive and confirmed-empty lookup cache.
            val rows=register(ctx,key,search(ctx,media.resolvedQuery(lang,year),reuseEmpty=true,onWait=onWait))
            result.addAll(rows)
            publish(rows)
        }
        return result.distinctBy { it.url }
    }

    private val archiveLocks=Array(16){ Mutex() }
    private fun archiveFolder(ctx:Context)=File(ctx.cacheDir,"elevate-online-subtitles").apply { mkdirs() }
    private fun archiveId(item: Candidate)=SubtitleArchiveResolver.digest((item.provider+"|"+item.data).toByteArray())
    private data class CachedBundle(val entries: List<SubtitleArchiveResolver.ArchiveEntry>, val complete: Boolean)

    private fun cachedBundle(folder: File,id: String): CachedBundle? {
        val manifest=File(folder,"$id.json")
        if(!manifest.isFile || System.currentTimeMillis()-manifest.lastModified() !in 0 until ElevateSubtitleTranslation.CACHE_TTL_MS) return null
        return runCatching {
            val manifestRows=JSONArray(manifest.readText())
            val entries=manifestRows.objects().mapNotNull { a ->
                val path=a.string("path") ?: return@mapNotNull null
                val name=a.string("file")?.takeIf { it.matches(Regex("payload-[a-f0-9]{64}\\.[a-z]+")) } ?: return@mapNotNull null
                val file=File(folder,name)
                if(!file.isFile || file.length() == 0L) null else SubtitleArchiveResolver.ArchiveEntry(path,file.extension to file)
            }
            // An evicted/incomplete archive cannot prove an episode is absent.
            entries.takeIf { it.isNotEmpty() }?.let { CachedBundle(it,it.size == manifestRows.length()) }
        }.getOrNull()
    }
    private fun matchedEntries(entries: List<SubtitleArchiveResolver.ArchiveEntry>,candidate: Candidate,
                               complete: Boolean = true): List<SubtitleArchiveResolver.ArchiveEntry> {
        if (candidate.episode == null) return entries
        val spans = entries.map { SubtitleEpisodeEvidence.fileSpans(it.path) }
        if (complete && candidate.exactEpisode && !candidate.pack && spans.all { it.isEmpty() }) return entries
        return entries.filterIndexed { index, _ ->
            SubtitleEpisodeEvidence.verifiedEpisode(spans[index],candidate.season)==candidate.episode
        }
    }
    fun cached(ctx:Context,candidate:Candidate):Boolean =
        seasonCompatible(candidate) &&
            cachedBundle(archiveFolder(ctx),archiveId(candidate))?.let { matchedEntries(it.entries,candidate,it.complete).isNotEmpty() }==true

    // No archive request here. Uncached or partially evicted packs remain unknown.
    fun rejected(ctx: Context, candidate: Candidate): Boolean {
        if (!seasonCompatible(candidate)) return true
        if (candidate.episode == null) return false
        val bundle = cachedBundle(File(ctx.cacheDir,"elevate-online-subtitles"),archiveId(candidate)) ?: return false
        return bundle.complete && matchedEntries(bundle.entries,candidate).isEmpty()
    }
    // Restore a sibling only when both file names prove their respective episode.
    // The scope comes from the displayed season's stable metadata identity, not a filename.
    fun cachedSibling(ctx: Context, candidate: Candidate, scope: PackScope): Candidate? {
        if (candidate.scopeId != scope.id || candidate.localEpisode == null ||
            candidate.episode == null || !available(candidate)) return null
        val target = candidate.episode + (scope.episode - candidate.localEpisode)
        if (target < 0 || scope.episode == candidate.localEpisode) return null
        val entries = cachedBundle(archiveFolder(ctx),archiveId(candidate))?.entries ?: return null
        val season = candidate.season ?: scope.season
        val episodes = entries.mapNotNull {
            SubtitleEpisodeEvidence.verifiedEpisode(SubtitleEpisodeEvidence.fileSpans(it.path),season)
        }.toSet()
        if (candidate.episode !in episodes || target !in episodes) return null
        return candidate.copy(season=season,episode=target,exactEpisode=false,pack=true,localEpisode=scope.episode)
            .takeIf(::seasonCompatible)
    }

    suspend fun resolve(ctx: Context, candidate: Candidate): File = withContext(Dispatchers.IO) {
        check(enabled(ctx))
        if (!seasonCompatible(candidate)) throw EpisodeMismatch()
        val folder=archiveFolder(ctx)
        val id=archiveId(candidate)
        archiveLocks[(id.hashCode() and Int.MAX_VALUE)%archiveLocks.size].withLock {
            val manifest=File(folder,"$id.json")
            val old=cachedBundle(folder,id)
            // Reuse existing verified files even if a different episode was evicted.
            // Only re-download an incomplete archive when the requested file is absent.
            val reusable=old?.takeIf { it.complete || matchedEntries(it.entries,candidate,false).isNotEmpty() }
            val entries=reusable?.entries ?: run {
                val download=when(candidate.provider) {
                    "subdl" -> "https://dl.subdl.com"+candidate.data
                    "subsource" -> {
                        check(!candidate.data.startsWith("id:")) { "Obsolete SubSource result" }
                        val info=json("$SOURCE/subtitle/"+candidate.data).optJSONObject("subtitle") ?: error("No subtitle")
                        val token=info.string("download_token") ?: error("No subtitle")
                        "$SOURCE/subtitle/download/"+java.net.URLEncoder.encode(token,"UTF-8")
                    }
                    else -> {
                        val resource=repo("opensubtitles")?.resource(candidate.entity())?.getOrNull() ?: error("Subtitle unavailable")
                        resource.getSubtitles().firstOrNull()?.url ?: error("Subtitle unavailable")
                    }
                }
                val temp=File.createTempFile("online_",".tmp",folder)
                try {
                    val headers = when {
                        candidate.provider=="subdl" -> repo("subdl")?.authToken()?.accessToken
                            ?.let { mapOf("X-API-Key" to it) }.orEmpty()
                        else -> emptyMap()
                    }
                    ElevateSubtitleLoader.readToFile(download,headers,temp,SubtitleArchiveResolver.budget(folder),
                        SubtitleArchiveResolver.reserve(folder),null)
                    val bundle=SubtitleArchiveResolver.unpack(temp,folder,candidate.release,::log) ?: error("Invalid subtitle")
                    val array=JSONArray()
                    bundle.entries.forEach { array.put(JSONObject().put("path",it.path).put("file",it.content.second.name)) }
                    SubtitleArchiveResolver.write(manifest,array.toString().toByteArray())
                    bundle.entries
                } finally { temp.delete() }
            }
            val matched=matchedEntries(entries,candidate,reusable?.complete ?: true)
            android.util.Log.i("ElevateSubReload", "ARCHIVE_MATCH provider=${candidate.provider} season=${candidate.season} episode=${candidate.episode} releaseSeasons=${SubtitleEpisodeEvidence.seasons(candidate.release)} pack=${candidate.pack} cached=${reusable != null} entries=${entries.size} matched=${matched.size}")
            if (matched.isEmpty()) throw EpisodeMismatch()
            val best=matched.getOrNull(SubtitleVariantResolver.preferredIndex(matched.map { it.name },listOf(candidate.release)))
                ?: error("No verified subtitle for episode")
            best.content.second
        }
    }
}
