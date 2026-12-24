package com.movieking

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.nicehttp.NiceResponse
import org.jsoup.nodes.Element
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebResourceError
import android.graphics.Bitmap
import android.util.Log
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.resume

class MovieKing : MainAPI() {
    companion object {
        var currentMainUrl = "https://mvking17.org"
        var isDomainChecked = false
        private val domainMutex = Mutex()
        private const val PREFS_NAME = "MovieKing_Domain_Cache"
        private const val PREF_KEY = "current_domain"
        private val homeWebDiagnosticStarted = AtomicBoolean(false)

        fun saveDomain(newDomain: String) {
            currentMainUrl = newDomain
            CloudStreamApp.context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putString(PREF_KEY, newDomain)?.apply()
        }
    }

    override var mainUrl = currentMainUrl
    override var name = "MovieKing"
    override val hasMainPage = true
    override var lang = "ko"

    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.AsianDrama, TvType.Anime)

    private val wafMutex = Mutex()
    private val browserUserAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    @Volatile private var sessionCookies: String? = null
    @Volatile private var wafGeneration = 0
    @Volatile private var nextWafAttemptAt = 0L

    private class WafChallengeException(message: String) : Exception(message)

    private fun traceHost(url: String?): String = runCatching {
        url?.let { URI(it).host }
    }.getOrNull() ?: "-"

    private fun trace(stage: String, details: String) {
        Log.i("MovieKingTrace", "stage=$stage $details")
    }

    private fun diagnosticTitle(title: String?): String =
        title.orEmpty().take(100).replace(Regex("[\\p{Cntrl}]"), " ")

    // Bounded WebView load for an empty catalog response.
    // Observes the page and, when it detects that a Korean "browser check"
    // page was cleared, harvests its cookies into the global sessionCookies
    // so the HTTP client can reuse them. No other page data is exported.
    private fun startHomeWebDiagnostic(url: String) {
        val context = CloudStreamApp.context ?: return
        if (!homeWebDiagnosticStarted.compareAndSet(false, true)) return
        val targetUrl = url
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var webView: WebView? = null
            var finished = false
            var errorCount = 0
            var snapshots = 0
            val scheduled = mutableListOf<Runnable>()

            fun finish() {
                if (finished) return
                finished = true
                scheduled.forEach { handler.removeCallbacks(it) }
                trace("WEB_DIAG_END", "host=${traceHost(webView?.url)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt} snapshots=$snapshots")
                runCatching { webView?.stopLoading() }
                runCatching { webView?.destroy() }
                webView = null
            }

            fun snapshot(reason: String) {
                val view = webView ?: return
                if (finished) return
                val age = android.os.SystemClock.elapsedRealtime() - startedAt
                val title = diagnosticTitle(view.title)
                val host = traceHost(view.url)
                try {
                    view.evaluateJavascript(
                        """(function(){var t=document.body?document.body.innerText:'';var checking=/브라우저를 확인|잠시만 기다려|checking your browser|just a moment|please wait/i.test(t);return JSON.stringify({ready:document.readyState,cards:document.querySelectorAll('.video-card').length,bodyLength:t.length,checking:checking,checkText:checking&&t.length<=200?t:null});})()"""
                    ) { result ->
                        if (!finished) {
                            snapshots++
                            trace("WEB_DIAG_SNAPSHOT", "reason=$reason elapsedMs=$age host=$host title=$title result=${result?.take(500)}")
                        }
                    }
                } catch (e: Exception) {
                    trace("WEB_DIAG_JS_ERROR", "type=${e.javaClass.simpleName}")
                }
            }

            fun later(delay: Long, task: () -> Unit) {
                val runnable = Runnable { if (!finished) task() }
                scheduled.add(runnable)
                handler.postDelayed(runnable, delay)
            }

            trace("WEB_DIAG_START", "host=${traceHost(url)}")
            try {
                webView = WebView(context)
                webView?.apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = true
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            trace("WEB_DIAG_PAGE_START", "host=${traceHost(url)}")
                            super.onPageStarted(view, url, favicon)
                        }
                        override fun onPageFinished(view: WebView?, url: String?) {
                            trace("WEB_DIAG_PAGE_FINISHED", "host=${traceHost(url)} title=${diagnosticTitle(view?.title)}")
                            // If the diagnostic load cleared the Korean check page,
                            // harvest its cookies so the HTTP client can reuse them.
                            runCatching {
                                view?.evaluateJavascript(
                                    """(function(){var t=document.body?document.body.innerText:'';return !/브라우저를 확인|잠시만 기다려/i.test(t);})()"""
                                ) { ok ->
                                    if (ok == "true") {
                                        CookieManager.getInstance().getCookie(url)
                                            ?.takeIf { it.isNotBlank() }
                                            ?.let { sessionCookies = it }
                                    }
                                }
                            }
                            snapshot("page_finished")
                            super.onPageFinished(view, url)
                        }
                        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                            if (request?.isForMainFrame == true || errorCount++ < 8) {
                                trace("WEB_DIAG_ERROR", "host=${traceHost(request?.url?.toString())} mainFrame=${request?.isForMainFrame} code=${error?.errorCode}")
                            }
                            super.onReceivedError(view, request, error)
                        }
                        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                            if (request?.isForMainFrame == true || errorCount++ < 8) {
                                trace("WEB_DIAG_HTTP_ERROR", "host=${traceHost(request?.url?.toString())} mainFrame=${request?.isForMainFrame} code=${errorResponse?.statusCode}")
                            }
                            super.onReceivedHttpError(view, request, errorResponse)
                        }
                    }
                    loadUrl(targetUrl)
                }
                listOf(3000L, 8000L, 13000L, 18000L, 24000L).forEach { delay ->
                    later(delay) { snapshot("timer") }
                }
                later(25000L) { finish() }
            } catch (e: Exception) {
                trace("WEB_DIAG_CREATE_ERROR", "type=${e.javaClass.simpleName}")
                finish()
            }
        }
    }

    private fun traceResponse(stage: String, url: String, response: NiceResponse, startedAt: Long) {
        trace(stage, "host=${traceHost(url)} finalHost=${traceHost(response.url)} " +
            "code=${response.code} success=${response.isSuccessful} contentType=${response.headers["Content-Type"]} setCookie=${response.headers["Set-Cookie"] != null} " +
            "elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
    }

    private fun origin(url: String): String = Regex("^https?://[^/]+")
        .find(url)?.value ?: mainUrl

    private fun requestHeaders(url: String, referer: String = origin(url)): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to browserUserAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
            "Accept-Language" to "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to "${referer.trimEnd('/')}/"
        )
        if (URI(origin(url)).host.equals(URI(origin(mainUrl)).host, ignoreCase = true)) {
            sessionCookies?.let { headers["Cookie"] = it }
        }
        return headers
    }

    private fun isChallenge(html: String, code: Int): Boolean {
        val text = html.lowercase()
        val bunny = text.contains("bunny.net") &&
            (text.contains("hold tight") || text.contains("establishing a secure connection") ||
             text.contains("challenge loading"))
        val cloudflare = text.contains("window._cf_chl_opt") || text.contains("cf-challenge") ||
            text.contains("just a moment...") || text.contains("cf-turnstile")
        val otherWaf = text.contains("aws-waf") || text.contains("awswaf") ||
            text.contains("blazingweb")

        // Korean "browser check" interstitial observed on mvking*.org (HTTP 200).
        val koreanChallenge = html.contains("브라우저를 확인하고 있습니다") ||
            html.contains("잠시만 기다려 주세요")

        return bunny || cloudflare || otherWaf || koreanChallenge ||
            ((code == 202 || code == 403 || code == 503) &&
                (text.contains("security service") || text.contains("verify you are human")))
    }

    // WebView가 실제 목록까지 로드한 뒤에만 쿠키를 요청에 재사용한다.
    private suspend fun obtainBrowserCookies(url: String): Boolean = withContext(Dispatchers.Main) {
        val context = CloudStreamApp.context ?: run {
            trace("WEB_UNAVAILABLE", "reason=no_context")
            return@withContext false
        }
        val rootUrl = origin(url)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        trace("WEB_START", "host=${traceHost(rootUrl)}")
        val result = withTimeoutOrNull(25000L) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val handler = Handler(Looper.getMainLooper())
                var webView: WebView? = null
                var completed = false
                var resourceErrors = 0
                lateinit var poll: Runnable

                fun cleanup() {
                    handler.removeCallbacks(poll)
                    webView?.stopLoading()
                    webView?.destroy()
                    webView = null
                }

                fun finish(success: Boolean) {
                    if (completed) return
                    completed = true
                    trace("WEB_FINISH", "success=$success elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                    cleanup()
                    if (continuation.isActive) continuation.resume(success)
                }

                poll = object : Runnable {
                    override fun run() {
                        if (completed || !continuation.isActive) return
                        try {
                            // Ready only when the Korean check text is gone AND
                            // the catalog has rendered at least one card.
                            webView?.evaluateJavascript(
                                """(function(){
                                    var t = document.body ? document.body.innerText : '';
                                    var checking = /브라우저를 확인|잠시만 기다려|checking your browser|just a moment/i.test(t);
                                    return (!checking) && document.querySelectorAll('.video-card').length > 0;
                                })()"""
                            ) { ready ->
                                if (completed || !continuation.isActive) return@evaluateJavascript
                                val cookies = CookieManager.getInstance().getCookie(rootUrl)
                                if (ready == "true" && !cookies.isNullOrBlank()) {
                                    sessionCookies = cookies
                                    CookieManager.getInstance().flush()
                                    finish(true)
                                } else {
                                    handler.postDelayed(this, 750L)
                                }
                            }
                        } catch (e: Exception) {
                            if (resourceErrors++ < 8) trace("WEB_JS_ERROR", "type=${e.javaClass.simpleName}")
                            handler.postDelayed(this, 750L)
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    handler.post { finish(false) }
                }
                try {
                    CookieManager.getInstance().setAcceptCookie(true)
                    webView = WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.userAgentString = browserUserAgent
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                trace("WEB_PAGE_START", "host=${traceHost(url)}")
                                super.onPageStarted(view, url, favicon)
                            }
                            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                if (request?.isForMainFrame == true || resourceErrors++ < 8) {
                                    trace("WEB_ERROR", "host=${traceHost(request?.url?.toString())} mainFrame=${request?.isForMainFrame} code=${error?.errorCode}")
                                }
                                super.onReceivedError(view, request, error)
                            }
                            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                                if (request?.isForMainFrame == true || resourceErrors++ < 8) {
                                    trace("WEB_HTTP_ERROR", "host=${traceHost(request?.url?.toString())} mainFrame=${request?.isForMainFrame} code=${errorResponse?.statusCode}")
                                }
                                super.onReceivedHttpError(view, request, errorResponse)
                            }
                            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                                trace("WEB_PAGE_FINISHED", "host=${traceHost(finishedUrl)}")
                                handler.removeCallbacks(poll)
                                handler.post(poll)
                            }
                        }
                        loadUrl(rootUrl)
                    }
                    handler.postDelayed(poll, 750L)
                } catch (e: Exception) {
                    trace("WEB_CREATE_ERROR", "type=${e.javaClass.simpleName}")
                    finish(false)
                }
            }
        }
        if (result == null) trace("WEB_TIMEOUT", "elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        result ?: false
    }

    private suspend fun safeGet(url: String, timeout: Long = 15L): NiceResponse {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        trace("HTTP_START", "host=${traceHost(url)} timeoutSec=$timeout")
        var response = try {
            app.get(url, headers = requestHeaders(url), timeout = timeout)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            trace("HTTP_ERROR", "host=${traceHost(url)} type=${e.javaClass.simpleName}")
            throw e
        }
        traceResponse("HTTP_RESPONSE", url, response, startedAt)
        if (!isChallenge(response.text, response.code)) {
            trace("WEB_NOT_NEEDED", "host=${traceHost(url)} code=${response.code}")
            return response
        }
        trace("HTTP_CHALLENGE", "host=${traceHost(url)} code=${response.code}")

        val generation = wafGeneration
        wafMutex.withLock {
            if (generation == wafGeneration && System.currentTimeMillis() >= nextWafAttemptAt) {
                val obtained = obtainBrowserCookies(url)
                nextWafAttemptAt = System.currentTimeMillis() + if (obtained) 5000L else 60000L
                if (obtained) wafGeneration++
            }
        }
        val retryStartedAt = android.os.SystemClock.elapsedRealtime()
        response = try {
            app.get(url, headers = requestHeaders(url), timeout = timeout)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            trace("HTTP_ERROR", "host=${traceHost(url)} type=${e.javaClass.simpleName}")
            throw e
        }
        traceResponse("HTTP_RESPONSE", url, response, retryStartedAt)
        if (isChallenge(response.text, response.code)) {
            throw WafChallengeException("WAF 확인 화면이 계속 반환됨: ${origin(url)} (HTTP ${response.code})")
        }
        return response
    }

    private fun updateDomain(newDomain: String) {
        if (mainUrl != newDomain) {
            trace("DOMAIN_CHANGED", "previous=${traceHost(mainUrl)} current=${traceHost(newDomain)}")
            sessionCookies = null
            nextWafAttemptAt = 0L
        }
        saveDomain(newDomain)
        mainUrl = currentMainUrl
    }

    private val titleRegex = Regex("""\s*\(\d{4}\).*""")
    private val tagCleanRegex = Regex("""\s*(한국|해외)?영화\s*\(?\d{4}\)?.*""")

    override val mainPage = mainPageOf(
        "/video/%EC%98%81%ED%99%94" to "영화",
        "/video/%EB%93%9C%EB%9D%BC%EB%A7%88" to "드라마",
        "/video/TV%EC%98%88%EB%8A%A5" to "예능",
        "/video/%EC%95%A0%EB%8B%88" to "애니",
        "/video/%EC%8B%9C%EC%82%AC%EB%8B%A4%ED%81%90" to "시사/다큐"
    )

    private suspend fun checkAndUpdateDomain() {
        if (isDomainChecked) {
            trace("DOMAIN_REUSED", "host=${traceHost(mainUrl)}")
            return
        }
        domainMutex.withLock {
            if (isDomainChecked) return@withLock

            val prefs = CloudStreamApp.context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedDomain = prefs?.getString(PREF_KEY, null)

            if (cachedDomain != null) {
                currentMainUrl = cachedDomain
                mainUrl = currentMainUrl
            }

            trace("DOMAIN_CHECK", "host=${traceHost(currentMainUrl)} cached=${cachedDomain != null}")
            // 1단계: 현재/캐시된 도메인 유효성 체크
            try {
                val res = safeGet(currentMainUrl, timeout = 5L)
                val finalUrl = origin(res.url).trimEnd('/')
                if (res.isSuccessful && res.text.contains("video-card")) {
                    if (currentMainUrl != finalUrl) {
                        updateDomain(finalUrl)
                    }
                    isDomainChecked = true; return@withLock
                }

                // HTTP 200 확인 화면이 그대로 돌아온 경우 브루트포스 금지.
                // 도메인은 살아 있고 챌린지만 남은 상태이므로 isDomainChecked만 세우고 종료.
                if (isChallenge(res.text, res.code)) {
                    trace("DOMAIN_CHECK_CHALLENGE",
                        "host=${traceHost(currentMainUrl)} code=${res.code} bodyLength=${res.text.length}")
                    isDomainChecked = true; return@withLock
                }
            } catch (e: WafChallengeException) {
                trace("DOMAIN_CHECK_CHALLENGE",
                    "host=${traceHost(currentMainUrl)} type=${e.javaClass.simpleName}")
                // 확인 화면은 도메인이 사라졌다는 증거가 아니다.
                isDomainChecked = true
                return@withLock
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                trace("DOMAIN_CHECK_ERROR", "type=${e.javaClass.simpleName}")
            }

            // 2단계: TVWiki 스타일 브루트포스 순차 탐색 적용
            val match = Regex("mvking(\\d+)\\.(\\w+)").find(currentMainUrl)
            val startNum = match?.groupValues?.get(1)?.toIntOrNull() ?: 7
            val tld = match?.groupValues?.get(2) ?: "org"

            try {
                coroutineScope {
                    val candidates = (startNum..startNum + 200).map { "https://mvking$it.$tld" }
                    val chunks = candidates.chunked(5)

                    for (chunk in chunks) {
                        val deferreds = chunk.map { testDomain ->
                            async {
                                try {
                                    val res = app.get(testDomain, headers = requestHeaders(testDomain), timeout = 3L)
                                    val extractedTestUrl = origin(res.url)
                                    val testFinalUrl = extractedTestUrl.replace("http://", "https://")

                                    if (res.isSuccessful && !isChallenge(res.text, res.code) && res.text.contains("video-card")) {
                                        return@async testFinalUrl
                                    }
                                } catch (e: Exception) { if (e is CancellationException) throw e }
                                null
                            }
                        }

                        val foundDomain = deferreds.awaitAll().firstOrNull { it != null }
                        if (foundDomain != null) {
                            updateDomain(foundDomain)
                            isDomainChecked = true
                            return@coroutineScope
                        }
                    }
                }
                if (isDomainChecked) return@withLock
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }

            // 3단계: 베이스 주소 폴백 시도
            try {
                val baseRes = app.get("https://mvking7.org", headers = requestHeaders("https://mvking7.org"), timeout = 5L)
                val baseFinalUrl = origin(baseRes.url).trimEnd('/')
                if (baseRes.isSuccessful && !isChallenge(baseRes.text, baseRes.code) && baseRes.text.contains("video-card")) {
                    updateDomain(baseFinalUrl)
                    isDomainChecked = true; return@withLock
                }
            } catch (e: Exception) { if (e is CancellationException) throw e }

            isDomainChecked = true
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val qLower = query.lowercase()
        if (qLower.startsWith("!movieking ")) {
            val userDomain = query.substring(11).trim().trimEnd('/')
            if (userDomain.startsWith("http")) {
                updateDomain(userDomain)
                isDomainChecked = true
                return listOf(newMovieSearchResponse("✅ 무비킹 갱신 성공: $userDomain", userDomain, TvType.Movie) { this.posterUrl = "" })
            }
        } else if (query.startsWith("!")) { return emptyList() }

        checkAndUpdateDomain()

        return try {
            var searchUrl = "$mainUrl/search?k=$query"
            var res = safeGet(searchUrl)
            val finalUrl = res.url
            val redirectedDomain = Regex("^https?://[^/]+").find(finalUrl)?.value ?: mainUrl

            if (redirectedDomain != mainUrl || !finalUrl.contains("search")) {
                if (redirectedDomain != mainUrl) {
                    updateDomain(redirectedDomain)
                }
                searchUrl = "$mainUrl/search?k=$query"
                res = safeGet(searchUrl)
            }

            if (!res.url.contains("search")) return emptyList()

            val items = res.document.select(".video-card").mapNotNull { it.toSearchResponse() }
            items
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        trace("HOME_START", "page=$page section=${request.name}")
        checkAndUpdateDomain()
        val separator = if (request.data.contains("?")) "&" else "?"
        var url = "$mainUrl${request.data}${separator}page=$page"

        return try {
            var res = safeGet(url)
            val finalUrl = res.url
            val redirectedDomain = Regex("^https?://[^/]+").find(finalUrl)?.value ?: mainUrl

            val decodedRequestData = URLDecoder.decode(request.data, "UTF-8").substringBefore("?")
            val decodedFinalUrl = URLDecoder.decode(finalUrl, "UTF-8")

            if (redirectedDomain != mainUrl || !decodedFinalUrl.contains(decodedRequestData)) {
                if (redirectedDomain != mainUrl) {
                    updateDomain(redirectedDomain)
                }
                url = "$mainUrl${request.data}${separator}page=$page"
                res = safeGet(url)
            }

            val doc = res.document
            val cards = doc.select(".video-card")
            val list = cards.mapNotNull { it.toSearchResponse(request.name) }
            trace("HOME_RESULT", "page=$page section=${request.name} code=${res.code} cards=${cards.size} items=${list.size}")
            if (res.isSuccessful && cards.isEmpty()) {
                val visibleText = doc.body()?.text().orEmpty()
                val checking = Regex("브라우저를 확인|잠시만 기다려|checking your browser|just a moment|please wait", RegexOption.IGNORE_CASE).containsMatchIn(visibleText)
                trace("HOME_EMPTY_HTML", "section=${request.name} title=${diagnosticTitle(doc.title())} htmlLength=${res.text.length} bodyLength=${visibleText.length} checking=$checking")
                if (checking && visibleText.length in 1..200) {
                    trace("HOME_CHECK_TEXT", "section=${request.name} text=${visibleText.replace(Regex("[\\p{Cntrl}]"), " ")}")
                }
                startHomeWebDiagnostic(url)
            }
            newHomePageResponse(request.name, list, hasNext = list.isNotEmpty())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            trace("HOME_ERROR", "page=$page section=${request.name} type=${e.javaClass.simpleName}")
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun Element.toSearchResponse(categoryName: String? = null): SearchResponse? {
        val linkTag = this.selectFirst(".video-card-image a") ?: return null
        val titleTag = this.selectFirst(".video-title a") ?: return null
        val href = fixUrl(linkTag.attr("href"))
        val title = titleTag.text().trim().replace(titleRegex, "").trim()
        val imgTag = this.selectFirst("img")
        val fixedPoster = fixUrl(imgTag?.attr("src") ?: imgTag?.attr("data-src") ?: "")

        var finalHref = href
        if (fixedPoster.isNotEmpty()) {
            val separator = if (href.contains("?")) "&" else "?"
            try { finalHref = "$href${separator}poster_url=${URLEncoder.encode(fixedPoster, "UTF-8")}" } catch (e: Exception) {}
        }

        val type = if (categoryName == "영화" || href.contains("movie")) TvType.Movie else TvType.TvSeries

        return if (type == TvType.Movie) newMovieSearchResponse(title, finalHref, TvType.Movie) { this.posterUrl = fixedPoster }
               else newTvSeriesSearchResponse(title, finalHref, TvType.TvSeries) { this.posterUrl = fixedPoster }
    }

    override suspend fun load(url: String): LoadResponse {
        checkAndUpdateDomain()

        var passedPoster: String? = null
        var cleanUrl = url

        try {
            val posterRegex = Regex("""([&?])poster_url=[^&]+""")
            val match = posterRegex.find(url)
            if (match != null) {
                val param = match.value
                passedPoster = URLDecoder.decode(param.substringAfter("="), "UTF-8")
                cleanUrl = url.replace(param, "").replace("?&", "?").trimEnd('?', '&')
            }
        } catch (e: Exception) {}

        val finalUrl = if (!cleanUrl.startsWith(mainUrl) && (cleanUrl.contains("mvking") || cleanUrl.contains("movieking"))) {
            mainUrl + cleanUrl.replace(Regex("^https?://[^/]+"), "")
        } else {
            cleanUrl
        }

        val doc = safeGet(finalUrl).document
        val title = (doc.selectFirst("h3.title")?.text() ?: doc.selectFirst("h1.text-secondary")?.text() ?: "Unknown").replace(titleRegex, "").trim()
        val poster = passedPoster ?: doc.selectFirst(".single-video-left img")?.attr("src") ?: ""
        val intro = doc.selectFirst(".single-video-info-content h6:contains(소개)")?.nextElementSibling()?.text()?.trim() ?: "설명이 없습니다."

        val detailInfo = doc.select(".single-video-info-content p.text-secondary")
            .mapNotNull { element ->
                val key = element.selectFirst("b")?.text()?.trim() ?: return@mapNotNull null
                val value = element.text().substringAfter(":", "").trim()
                if (value.isBlank()) null else key to value
            }
            .toMap()

        val year = detailInfo["개봉"]
            ?.let { Regex("""\b\d{4}\b""").find(it)?.value?.toIntOrNull() }

        val tags = mutableListOf<String>().apply {
            detailInfo["장르"]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                ?.let { addAll(it) }

            detailInfo["나라"]
                ?.takeIf { it.isNotBlank() }
                ?.let { add("나라: $it") }

            detailInfo["출연"]
                ?.takeIf { it.isNotBlank() }
                ?.let { add("출연: $it") }

            detailInfo["감독"]
                ?.takeIf { it.isNotBlank() }
                ?.let { add("감독: $it") }
        }

        val episodeList = doc.select(".video-slider-right-list .eps_a").map {
            newEpisode(fixUrl(it.attr("href"))) { this.name = it.text().trim() }
        }.reversed()


        val isSeries = episodeList.size > 1 || episodeList.any {
            it.name?.contains(Regex("회|화|부|ep|episode", RegexOption.IGNORE_CASE)) == true
        }

        return if (!isSeries) {
            newMovieLoadResponse(title, finalUrl, TvType.Movie, finalUrl) {
                this.posterUrl = fixUrl(poster)
                this.year = year
                this.plot = intro
                this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(title, finalUrl, TvType.TvSeries, episodeList) {
                this.posterUrl = fixUrl(poster)
                this.year = year
                this.plot = intro
                this.tags = tags
            }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        checkAndUpdateDomain()

        var targetData = data
        if (!targetData.startsWith(mainUrl) && (targetData.contains("mvking") || targetData.contains("movieking"))) {
            targetData = mainUrl + targetData.replace(Regex("https?://[^/]+"), "")
        }

        return try {
            val detailRes = safeGet(targetData)

            val iframe = detailRes.document.selectFirst("iframe#view_iframe")
            val rawSrc = iframe?.attr("src")?.trim().orEmpty()

            if (rawSrc.isBlank()) {
                return false
            }

            val playerUrl = when {
                rawSrc.startsWith("http://") || rawSrc.startsWith("https://") -> rawSrc
                rawSrc.startsWith("//") -> "https:$rawSrc"
                else -> fixUrl(rawSrc)
            }

            var emittedLinks = 0
            val extractorMatched = loadExtractor(
                playerUrl,
                targetData,
                subtitleCallback
            ) { link ->
                emittedLinks++
                callback(link)
            }

            if (!extractorMatched) {
            } else if (emittedLinks == 0) {
            }

            emittedLinks > 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            e.printStackTrace()
            false
        }
    }
}
