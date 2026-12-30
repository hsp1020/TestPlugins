package com.kktv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import javax.crypto.spec.SecretKeySpec

class KKTVProvider : MainAPI() {
    override var mainUrl = "https://www.goli.tv"
    override var name = "KKTV"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "ko"
    override val hasMainPage = true

    override val mainPage = mainPageOf(
        "live_matches" to "실시간 스포츠 중계"
    )

    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val playerReferer = "https://player.fkwdsvop.com/"
    private val cdnHost = "scdn.mkoitr.com"
    private val matchDateFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
        .withResolverStyle(ResolverStyle.STRICT)
    private val matchZone = ZoneId.of("Asia/Seoul")

    private fun matchTimestamp(date: String): Long? =
        try {
            LocalDateTime.parse(date, matchDateFormat).atZone(matchZone).toEpochSecond()
        } catch (_: java.time.DateTimeException) {
            null
        }

    private suspend fun selectStream(path: String): String? = coroutineScope {
        val candidates = listOf("wcdn", "scdn", "kcdn").map { "https://$it.${cdnHost.substringAfter('.')}$path" }
        val results = Channel<String?>(candidates.size)
        val jobs = candidates.map { url ->
            launch {
                val valid = try {
                    withTimeoutOrNull(4000L) {
                        val response = app.get(url, headers = mapOf(
                            "Referer" to playerReferer,
                            "User-Agent" to userAgent
                        ))
                        val body = response.text.trimStart()
                        response.code == 200 && body.startsWith("#EXTM3U") &&
                            (body.contains("#EXT-X-STREAM-INF:") || body.contains("#EXTINF:"))
                    } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                results.send(if (valid) url else null)
            }
        }
        try {
            repeat(candidates.size) {
                results.receive()?.let { return@coroutineScope it }
            }
            null
        } finally {
            jobs.forEach { it.cancel() }
            results.cancel()
        }
    }

    private data class HighlightedMatch(val league: String, val time: String, val title: String)

    private fun titleKey(title: String): String =
        title.trim().lowercase(Locale.ROOT).split(Regex("""\s+vs\.?\s+"""))
            .map { it.replace(Regex("""\s+"""), "") }.sorted().joinToString(" vs ")

    private fun sameEventTitle(first: String, second: String): Boolean {
        if (first == second) return true
        if (" vs " in first || " vs " in second) return false
        // Single-event titles can differ by a trailing session number.
        val suffix = Regex("""\d+$""")
        return first.replace(suffix, "") == second || second.replace(suffix, "") == first
    }

    private suspend fun fetchHighlightedMatches(): List<HighlightedMatch> =
        try {
            withTimeoutOrNull(2000L) {
                val pageUrl = "$mainUrl/live/sportstv"
                val headers = mapOf("User-Agent" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                val main = app.get(pageUrl, headers = headers)
                if (main.code != 200) return@withTimeoutOrNull emptyList<HighlightedMatch>()
                val frameUrl = Jsoup.parse(main.text, pageUrl).select("iframe[src]")
                    .map { it.absUrl("src") }
                    .firstOrNull { it.startsWith("https://kktv.goststream.com/kktv/") }
                    ?: return@withTimeoutOrNull emptyList<HighlightedMatch>()
                val frame = app.get(frameUrl, headers = headers + ("Referer" to pageUrl))
                if (frame.code != 200) return@withTimeoutOrNull emptyList<HighlightedMatch>()
                val ticket = Regex("""encodeURIComponent\("([^"]+)"\)""").find(frame.text)?.groupValues?.get(1)
                    ?: return@withTimeoutOrNull emptyList<HighlightedMatch>()
                val response = app.post(frameUrl, data = mapOf("frame_ticket" to ticket), headers = headers + mapOf(
                    "Referer" to frameUrl,
                    "Origin" to "https://kktv.goststream.com",
                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                    "X-Broadcast-Frame-Check" to "1"
                ), cookies = frame.cookies)
                if (response.code != 200 || response.headers["X-Broadcast-Frame-Response"] != "1")
                    return@withTimeoutOrNull emptyList<HighlightedMatch>()
                Jsoup.parse(response.text).select("tr[data-media-row]").mapNotNull { row ->
                    row.selectFirst(".media-title.is-highlighted") ?: return@mapNotNull null
                    val title = row.selectFirst("button[data-action=select-channel][data-title]")?.attr("data-title")
                        ?: return@mapNotNull null
                    val league = row.selectFirst(".media-league")?.text()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val time = row.selectFirst(".media-time")?.text()?.trim().orEmpty()
                    val key = titleKey(title)
                    if (league.isBlank() || time.isBlank() || key.isBlank()) null else HighlightedMatch(league, time, key)
                }
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

    private fun isBlockedMatch(league: String, title: String): Boolean =
        league.contains("bigwin24", ignoreCase = true) ||
            title.contains("bigwin24", ignoreCase = true)

    // 해독된 알고리즘을 기반으로 로컬에서 최신 auToken을 0.001초 만에 구워내는 자체 엔진
    private fun generateAuToken(): String {
        val basePlaintext = "https://fkwdsvop.com/KingKong/livescore/livescore/@${System.currentTimeMillis()}@"
        val hexChars = "abcdef0123456789"
        val random = SecureRandom()
        
        // 1. 전체 평문 길이가 정확히 80자가 될 때까지 무작위 Hex(난수) 패딩
        var plaintext = basePlaintext
        while (plaintext.length < 80) {
            plaintext += hexChars[random.nextInt(hexChars.length)]
        }
        
        // 2. 무작위 AES 키(16자) 및 무작위 솔트(16자) 생성
        val keyStr = (1..16).map { hexChars[random.nextInt(hexChars.length)] }.joinToString("")
        val saltStr = (1..16).map { hexChars[random.nextInt(hexChars.length)] }.joinToString("")
        
        // 3. AES-128-ECB 암호화 연산 수행
        val keyBytes = keyStr.toByteArray(Charsets.UTF_8)
        val secretKey = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        
        val ciphertextBytes = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val ciphertextHex = ciphertextBytes.joinToString("") { String.format("%02x", it) }
        
        // 4. 최종 auToken 조립 규칙 구현 [솔트(16자) + 키(16자) + 암호문]
        return saltStr + keyStr + ciphertextHex
    }

    private fun getNoMatchesResponse(requestName: String, msg: String): HomePageResponse {
        val errorItem = newLiveSearchResponse(name = msg, url = mainUrl) {
            this.posterUrl = "" 
        }
        return newHomePageResponse(
            list = listOf(HomePageList(requestName, listOf(errorItem), isHorizontalImages = true)),
            hasNext = false
        )
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        getMatches(request, prioritize = true)

    private suspend fun getMatches(request: MainPageRequest, prioritize: Boolean): HomePageResponse = coroutineScope {
        val highlighted = if (prioritize) async { fetchHighlightedMatches() } else null
        
        val items = mutableListOf<SearchResponse>()
        val iframeUrl = "https://fkwdsvop.com/KingKong/livescore/livescore/"
        val apiUrl = "https://fkwdsvop.com/ajax/getLivescoreListV3"

        try {
            val iframeResponse = app.get(iframeUrl, headers = mapOf("Referer" to mainUrl, "User-Agent" to userAgent))
            val iframeHtml = iframeResponse.text
            

            // 1. targetId 추출 (var targetId=469; 매칭)
            val targetIdRegex = Regex("""targetId\s*=\s*(\d+)""")
            val parsedTargetId = targetIdRegex.find(iframeHtml)?.groupValues?.get(1)

            // 2. 자체 토큰 생성기 연동 (지연 시간 0ms, 무한 보장)
            val dynamicToken = generateAuToken()
            val dynamicTargetId = parsedTargetId ?: "469"
            

            val postData = mapOf(
                "sportsType" to "all",
                "status" to "",
                "c_targetId" to dynamicTargetId,
                "auToken" to dynamicToken
            )

            val postHeaders = mapOf(
                "Accept" to "application/json, text/javascript, */*; q=0.01",
                "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
                "Origin" to "https://fkwdsvop.com",
                "Referer" to iframeUrl,
                "X-Requested-With" to "XMLHttpRequest",
                "User-Agent" to userAgent
            )

            val response = app.post(apiUrl, headers = postHeaders, data = postData)

            if (response.code != 200) {
                return@coroutineScope getNoMatchesResponse(request.name, "API 통신 에러 (HTTP ${response.code})")
            }

            val responseText = response.text
            
            if (!responseText.trim().startsWith("{") && !responseText.trim().startsWith("[")) {
                return@coroutineScope getNoMatchesResponse(request.name, "잘못된 응답 데이터 (JSON이 아님)")
            }

            val jsonTree = mapper.readTree(responseText)
            val dataArray = jsonTree.get("data")

            if (dataArray != null && dataArray.isArray) {
                
                val matchList = dataArray.toList().filterNot { match ->
                    isBlockedMatch(
                        match.get("leagueName")?.asText().orEmpty(),
                        match.get("title")?.asText().orEmpty()
                    )
                }
                
                val liveMatches = matchList.filter { it.get("states")?.asText() == "ING" }
                val priority = highlighted?.await().orEmpty().mapNotNull { event ->
                    val candidates = liveMatches.filter { match ->
                        match.get("leagueName")?.asText()?.trim()?.lowercase(Locale.ROOT) == event.league &&
                            match.get("time")?.asText()?.trim() == event.time
                    }.map { match ->
                        match to titleKey(Jsoup.parse(match.get("title")?.asText().orEmpty()).text())
                    }
                    val exact = candidates.filter { it.second == event.title }
                    if (exact.isNotEmpty()) exact.singleOrNull()?.first
                    else candidates.filter { sameEventTitle(it.second, event.title) }.singleOrNull()?.first
                }.toSet()
                val sortedMatches = liveMatches.sortedBy { it !in priority }

                sortedMatches.forEach { match ->
                    val states = match.get("states")?.asText() ?: ""
                    
                    if (states == "ING") {
                        val rawTitle = match.get("title")?.asText() ?: ""
                        val cleanTitle = Jsoup.parse(rawTitle).text().ifEmpty {
                            val home = match.get("home_name")?.asText() ?: "홈"
                            val away = match.get("away_name")?.asText() ?: "원정"
                            "$home vs $away"
                        }
                        
                        val league = match.get("leagueName")?.asText() ?: "스포츠"
                        val displayTitle = "[$league] $cleanTitle"

                        val thumbnail = match.get("thumbnail")?.asText() ?: ""
                        
                        // [개선] 캐시 우회 기법(Cache Busting)을 위해 썸네일 URL 뒤에 분단위 타임스탬프를 덧붙여 전송합니다.
                        val currentTimestamp = System.currentTimeMillis() / 60000
                        val posterUrlFromJson = if (thumbnail.isNotBlank()) {
                            val cleanThumb = if (thumbnail.startsWith("//")) "https:$thumbnail" else thumbnail
                            "$cleanThumb?t=$currentTimestamp"
                        } else {
                            ""
                        }

                        val channelId = thumbnail.substringBefore("?").substringAfterLast("/")
                        val seq = match.get("seq")?.asText().orEmpty()
                        val timestamp = matchTimestamp(match.get("date")?.asText().orEmpty())
                        if (!channelId.matches(Regex("""\d+""")) ||
                            !seq.matches(Regex("""\d+""")) || timestamp == null) return@forEach
                        val m3u8Url = "https://$cdnHost/bigwinsoft/$channelId/playlist.m3u8?t=$timestamp&ds=$seq"

                        val encodedTitle = URLEncoder.encode(displayTitle, "UTF-8")
                        val encodedPoster = URLEncoder.encode(posterUrlFromJson, "UTF-8")
                        val fakeUrl = "$m3u8Url&kktv_title=$encodedTitle&kktv_poster=$encodedPoster"

                        items.add(
                            newLiveSearchResponse(name = displayTitle, url = fakeUrl) {
                                this.posterUrl = posterUrlFromJson
                            }
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            return@coroutineScope getNoMatchesResponse(request.name, "파싱 중 치명적 오류 발생")
        } finally {
            highlighted?.cancel()
        }

        if (items.isEmpty()) {
            return@coroutineScope getNoMatchesResponse(request.name, "현재 진행중인 중계가 없습니다")
        }

        return@coroutineScope newHomePageResponse(
            list = listOf(HomePageList(request.name, items, isHorizontalImages = true)),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val homeResponse = getMatches(MainPageRequest("live_matches", "main", false), prioritize = false)
        val allMatches = homeResponse.items.flatMap { it.list }
        return allMatches.filter { it.name.contains(query, ignoreCase = true) }
    }

    override suspend fun load(url: String): LoadResponse {
        val titleParam = Regex("""&kktv_title=([^&]+)""").find(url)?.groupValues?.get(1)
        val posterParam = Regex("""&kktv_poster=([^&]+)""").find(url)?.groupValues?.get(1)

        val title = if (titleParam != null) URLDecoder.decode(titleParam, "UTF-8") else "스포츠 실시간 중계"
        require(!isBlockedMatch("", title)) { "Filtered KKTV match" }
        val poster = if (posterParam != null) URLDecoder.decode(posterParam, "UTF-8") else ""

        val cleanUrl = url.substringBefore("&kktv_title=")

        return newLiveStreamLoadResponse(
            name = title,
            url = url,
            dataUrl = cleanUrl
        ) {
            this.posterUrl = poster
            this.plot = title
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Old cached CDN links with match parameters can be migrated to the current endpoints.
        val match = Regex("""^https://[ksw]cdn\.(?:krelxo|ehfkdowl|mkoitr)\.com/bigwinsoft/(\d+)/(?:playlist|chunklist)\.m3u8\?t=(\d+)&ds=(\d+)$""")
            .matchEntire(data) ?: return false
        val (channel, timestamp, seq) = match.destructured
        val streamUrl = selectStream("/bigwinsoft/$channel/playlist.m3u8?t=$timestamp&ds=$seq") ?: return false

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = this.name,
                url = streamUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = playerReferer
                this.headers = mapOf("User-Agent" to userAgent)
            }
        )
        return true
    }
}
