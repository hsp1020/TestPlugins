package com.movieking

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.json.JSONObject
import org.json.JSONTokener
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.graphics.Bitmap
import android.util.Log
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.coroutines.resume

// Accept only an HTTPS redirect between numbered domains in the same MovieKing family.
private val movieKingNumberedOrigin = Regex(
    """^(https://mvking[0-9]+\.([a-z0-9-]+))(?=[/?#]|$)""", RegexOption.IGNORE_CASE
)

private fun numberedRedirectTarget(actual: String, expected: String): String? {
    val from = movieKingNumberedOrigin.find(expected) ?: return null
    val to = movieKingNumberedOrigin.find(actual) ?: return null
    if (!from.groupValues[2].equals(to.groupValues[2], true) ||
        from.groupValues[1].equals(to.groupValues[1], true)) return null
    // Only the origin may change. The existing page/path/query checks still apply.
    return to.groupValues[1] + expected.substring(from.value.length)
}

class MovieKing : MainAPI() {
    companion object {
        @Volatile var currentMainUrl = "https://mvking17.org"
        @Volatile var isDomainChecked = false
        private val domainMutex = Mutex()
        private val domainStateLock = Any()
        private const val PREFS_NAME = "MovieKing_Domain_Cache"
        private const val PREF_KEY = "current_domain"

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

    private val browserUserAgent = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private class WafChallengeException(message: String) : Exception(message)

    data class FetchedPage(
        val url: String,
        val code: Int,
        val text: String
    ) {
        val isSuccessful: Boolean get() = code in 200..299
        val document: org.jsoup.nodes.Document by lazy { Jsoup.parse(text, url) }
    }

    sealed class SessionResult {
        data class Success(val page: FetchedPage) : SessionResult()
        object ChallengeStuck : SessionResult()
        object UrlMismatch : SessionResult()
        object LoadFailed : SessionResult()
    }

    private fun parseJsJsonObject(raw: String?): JSONObject? {
        if (raw == null) return null
        return try {
            when (val parsed = JSONTokener(raw).nextValue()) {
                is JSONObject -> parsed
                is String -> JSONObject(parsed)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    // Strict URL match (ignores trailing slash, fragment, encoding differences).
    private fun isMatchingUrl(currentUrl: String, expectedUrl: String): Boolean {
        val curNoFrag = currentUrl.substringBefore("#").trimEnd('/')
        val expNoFrag = expectedUrl.substringBefore("#").trimEnd('/')
        if (curNoFrag == expNoFrag) return true
        return try {
            URLDecoder.decode(curNoFrag, "UTF-8") == URLDecoder.decode(expNoFrag, "UTF-8")
        } catch (e: Exception) {
            false
        }
    }

    // A numbered domain can redirect to its successor, but the page must still
    // be the requested page (or the existing same-work detail/episode redirect).
    private fun matchesRequestedPage(actual: String, expected: String, operation: String): Boolean {
        if (isMatchingUrl(actual, expected)) return true
        val redirected = numberedRedirectTarget(actual, expected)
        if (redirected != null && isMatchingUrl(actual, redirected)) return true
        if (operation != "detail" && operation != "links") return false
        return runCatching {
            val a = android.net.Uri.parse(actual)
            val b = android.net.Uri.parse(redirected ?: expected)
            val ap = a.pathSegments
            val bp = b.pathSegments
            a.scheme == b.scheme && a.host == b.host && a.port == b.port &&
                a.encodedQuery == b.encodedQuery &&
                bp.size == 2 && bp[0] == "video" &&
                ap.size == bp.size + 1 && ap.take(bp.size) == bp &&
                ap.last().isNotBlank() && ap.last() != "." && ap.last() != ".."
        }.getOrDefault(false)
    }

    private inner class WebViewSession(val slot: Int) {
        private val mutex = Mutex()
        private val handler = Handler(Looper.getMainLooper())
        private var webView: WebView? = null
        @Volatile private var destroyed = false

        private fun ensureWebView(requestId: Int): WebView? {
            if (destroyed) return null
            val context = CloudStreamApp.context ?: return null
            if (webView == null) {
                runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                webView = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = browserUserAgent
                }
                trace("WEB_CREATE", "id=$requestId slot=$slot activeRefs=${liveWebViews.incrementAndGet()}")
            }
            return webView
        }

        suspend fun load(url: String, timeoutMs: Long = 25000L, requestId: Int, operation: String): SessionResult {
            val queuedAt = android.os.SystemClock.elapsedRealtime()
            fun traceRequest(stage: String, details: String) =
                trace(stage, "id=$requestId slot=$slot op=$operation $details")
            traceRequest("WEB_QUEUE", "requested=${traceUrl(url)}")
            if (destroyed) return SessionResult.LoadFailed
            return mutex.withLock {
                if (destroyed) return@withLock SessionResult.LoadFailed
                withContext(Dispatchers.Main) {
                    val view = ensureWebView(requestId) ?: return@withContext SessionResult.LoadFailed
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    traceRequest("WEB_START", "requested=${traceUrl(url)} previous=${traceUrl(view.url)} queueMs=${startedAt - queuedAt}")

                    val result = withTimeoutOrNull(timeoutMs) {
                        suspendCancellableCoroutine<SessionResult> { cont ->
                            var completed = false
                            // Do not read previous DOM before the requested navigation finishes.
                            var pageStarted = false
                            var pageFinished = false
                            var waitLogged = false
                            lateinit var poll: Runnable

                            fun finish(r: SessionResult) {
                                if (completed) return
                                completed = true
                                handler.removeCallbacks(poll)
                                if (cont.isActive) cont.resume(r)
                            }

                            fun extractHtmlAndFinish() {
                                val curUrl = view.url
                                if (curUrl == null || !matchesRequestedPage(curUrl, url, operation)) {
                                    traceRequest("WEB_EXTRACT_WRONG_URL", "current=${traceUrl(curUrl)} expected=${traceUrl(url)}")
                                    finish(SessionResult.UrlMismatch)
                                    return
                                }
                                try {
                                    view.evaluateJavascript("JSON.stringify({location:location.href,html:document.documentElement.outerHTML})") { htmlJson ->
                                        if (completed || !cont.isActive) return@evaluateJavascript
                                        val snapshot = parseJsJsonObject(htmlJson)
                                        val actualUrl = snapshot?.optString("location").orEmpty()
                                        if (!matchesRequestedPage(actualUrl, url, operation) || !isMatchingUrl(actualUrl, curUrl)) {
                                            traceRequest("WEB_EXTRACT_WRONG_DOM", "current=${traceUrl(actualUrl)} expected=${traceUrl(curUrl)}")
                                            handler.postDelayed(poll, 750L)
                                            return@evaluateJavascript
                                        }
                                        val html = snapshot?.optString("html").orEmpty()
                                        if (html.isNotBlank()) {
                                            traceRequest("WEB_HTML_OK", "current=${traceUrl(curUrl)} length=${html.length}")
                                            finish(SessionResult.Success(FetchedPage(
                                                url = curUrl,
                                                code = 200,
                                                text = html
                                            )))
                                        } else {
                                            traceRequest("WEB_HTML_EMPTY", "host=${traceHost(curUrl)}")
                                            finish(SessionResult.LoadFailed)
                                        }
                                    }
                                } catch (e: Exception) {
                                    traceRequest("WEB_HTML_ERR", "type=${e.javaClass.simpleName}")
                                    finish(SessionResult.LoadFailed)
                                }
                            }

                            poll = object : Runnable {
                                override fun run() {
                                    if (completed || !cont.isActive) return
                                    // Gate 1: target URL must have started loading.
                                    if (!pageStarted || !pageFinished) {
                                        if (!waitLogged) {
                                            traceRequest("WEB_POLL_WAIT_START", "current=${traceUrl(view.url)} expected=${traceUrl(url)}")
                                            waitLogged = true
                                        }
                                        handler.postDelayed(this, 200L)
                                        return
                                    }
                                    // Gate 2: verify the WebView is actually displaying the
                                    // target URL before trusting the DOM.
                                    val curUrl = view.url
                                    if (curUrl == null || !matchesRequestedPage(curUrl, url, operation)) {
                                        handler.postDelayed(this, 300L)
                                        return
                                    }
                                    try {
                                        view.evaluateJavascript(
                                            """(function(){
                                                var t = document.body ? document.body.innerText : '';
                                                var checking = /브라우저를 확인|잠시만 기다려/i.test(t);
                                                var cards = document.querySelectorAll('.video-card').length;
                                                var hasDetail = document.querySelector('#bo_v_movinfo') !== null
                                                    || document.querySelector('iframe#view_iframe') !== null
                                                    || document.querySelector('.single-video-left') !== null;
                                                var hasContent = cards > 0 || hasDetail || (t.length > 500 && !checking);
                                                return JSON.stringify({
                                                    location: location.href,
                                                    detailTitle: !!document.querySelector("h3.title, h1.text-secondary"),
                                                    checking: checking,
                                                    cards: cards,
                                                    hasDetail: hasDetail,
                                                    bodyLen: t.length,
                                                    hasContent: hasContent
                                                });
                                            })()"""
                                        ) { jsonRaw ->
                                            if (completed || !cont.isActive) return@evaluateJavascript
                                            val obj = parseJsJsonObject(jsonRaw)
                                            if (obj == null) {
                                                traceRequest("WEB_POLL_ERR", "resultLength=${jsonRaw?.length ?: 0}")
                                                handler.postDelayed(this, 750L)
                                                return@evaluateJavascript
                                            }
                                            val checking = obj.optBoolean("checking")
                                            val hasContent = obj.optBoolean("hasContent")
                                            val bodyLen = obj.optInt("bodyLen")
                                            val cards = obj.optInt("cards")
                                            val hasDetail = obj.optBoolean("hasDetail")
                                            val actualUrl = obj.optString("location")
                                            val pageMatches = matchesRequestedPage(actualUrl, url, operation)
                                            val readyForType = when {
                                                operation.startsWith("home:") || operation == "search" -> !hasDetail && cards > 0
                                                operation == "detail" -> hasDetail && obj.optBoolean("detailTitle")
                                                operation == "links" -> hasDetail
                                                else -> hasContent
                                            }
                                            traceRequest("WEB_POLL_OK", "current=${traceUrl(view.url)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt} checking=$checking hasContent=$hasContent pageMatches=$pageMatches readyForType=$readyForType cards=$cards hasDetail=$hasDetail bodyLen=$bodyLen")
                                            if (!checking && pageMatches && readyForType) {
                                                extractHtmlAndFinish()
                                            } else {
                                                handler.postDelayed(this, 750L)
                                            }
                                        }
                                    } catch (e: Exception) {
                                        traceRequest("WEB_POLL_ERR", "type=${e.javaClass.simpleName}")
                                        handler.postDelayed(this, 750L)
                                    }
                                }
                            }

                            cont.invokeOnCancellation {
                                handler.post {
                                    if (!completed) {
                                        completed = true
                                        handler.removeCallbacks(poll)
                                        runCatching { view.stopLoading() }
                                    }
                                }
                            }

                            view.webViewClient = object : WebViewClient() {
                                override fun onPageStarted(v: WebView?, startedUrl: String?, favicon: Bitmap?) {
                                    traceRequest("WEB_PAGE_STARTED", "current=${traceUrl(startedUrl)} expected=${traceUrl(url)} match=${startedUrl?.let { matchesRequestedPage(it, url, operation) }} ${traceUrlDifference(startedUrl, url)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                                    // Only accept a page-start that matches the target URL.
                                    pageStarted = startedUrl?.let { matchesRequestedPage(it, url, operation) } ?: false
                                    pageFinished = false
                                    super.onPageStarted(v, startedUrl, favicon)
                                }
                                override fun onPageFinished(v: WebView?, finishedUrl: String?) {
                                    traceRequest("WEB_PAGE_FINISHED", "current=${traceUrl(finishedUrl)} expected=${traceUrl(url)} match=${finishedUrl?.let { matchesRequestedPage(it, url, operation) }} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                                    pageFinished = pageStarted && (finishedUrl?.let { matchesRequestedPage(it, url, operation) } == true)
                                    if (pageFinished) {
                                        handler.removeCallbacks(poll)
                                        handler.post(poll)
                                    }
                                }
                                override fun onReceivedError(v: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    if (request?.isForMainFrame == true) {
                                        traceRequest("WEB_ERROR", "host=${traceHost(request.url?.toString())} code=${error?.errorCode}")
                                        finish(SessionResult.LoadFailed)
                                    }
                                }
                            }
                            view.loadUrl(url)
                            handler.postDelayed(poll, 300L)
                        }
                    }

                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    if (result != null) {
                        traceRequest("WEB_END", "host=${traceHost(url)} result=${result.javaClass.simpleName} elapsedMs=$elapsed")
                        return@withContext result
                    }

                    traceRequest("WEB_TIMEOUT", "current=${traceUrl(view.url)} expected=${traceUrl(url)} elapsedMs=$elapsed")
                    val fallback = withTimeoutOrNull(3000L) {
                        suspendCancellableCoroutine<SessionResult> { cont2 ->
                            // Fallback must ALSO verify URL match — otherwise we'd
                            // extract stale HTML from a previous page and return
                            // wrong content.
                            val curUrl = view.url
                            if (curUrl == null || curUrl.isBlank() || curUrl == "about:blank") {
                                traceRequest("WEB_FALLBACK_NO_URL", "host=${traceHost(url)}")
                                cont2.resume(SessionResult.LoadFailed)
                                return@suspendCancellableCoroutine
                            }
                            if (!matchesRequestedPage(curUrl, url, operation)) {
                                traceRequest("WEB_FALLBACK_WRONG_URL", "current=${traceUrl(curUrl)} expected=${traceUrl(url)} ${traceUrlDifference(curUrl, url)}")
                                cont2.resume(SessionResult.UrlMismatch)
                                return@suspendCancellableCoroutine
                            }
                            try {
                                view.evaluateJavascript(
                                    """(function(){
                                        var t = document.body ? document.body.innerText : '';
                                        var checking = /브라우저를 확인|잠시만 기다려/i.test(t);
                                        return JSON.stringify({checking: checking, bodyLen: t.length});
                                    })()"""
                                ) { jsonRaw ->
                                    if (!cont2.isActive) return@evaluateJavascript
                                    val obj = parseJsJsonObject(jsonRaw)
                                    if (obj == null) {
                                        traceRequest("WEB_FALLBACK_PARSE_ERR", "resultLength=${jsonRaw?.length ?: 0}")
                                        if (cont2.isActive) cont2.resume(SessionResult.ChallengeStuck)
                                        return@evaluateJavascript
                                    }
                                    if (obj.optBoolean("checking")) {
                                        traceRequest("WEB_FALLBACK_STILL_CHALLENGE", "bodyLen=${obj.optInt("bodyLen")}")
                                        if (cont2.isActive) cont2.resume(SessionResult.ChallengeStuck)
                                        return@evaluateJavascript
                                    }
                                    if (operation == "detail" || operation == "links" || operation.startsWith("home:") || operation == "search") {
                                        traceRequest("WEB_FALLBACK_UNVERIFIED_DOM", "current=${traceUrl(curUrl)}")
                                        cont2.resume(SessionResult.LoadFailed)
                                        return@evaluateJavascript
                                    }
                                    view.evaluateJavascript("document.documentElement.outerHTML") { htmlJson ->
                                        if (!cont2.isActive) return@evaluateJavascript
                                        val html = try {
                                            JSONTokener(htmlJson).nextValue() as? String ?: ""
                                        } catch (e: Exception) { "" }
                                        if (html.isNotBlank()) {
                                            traceRequest("WEB_FALLBACK_OK", "host=${traceHost(curUrl)} length=${html.length}")
                                            cont2.resume(SessionResult.Success(FetchedPage(
                                                url = curUrl, code = 200, text = html
                                            )))
                                        } else {
                                            cont2.resume(SessionResult.LoadFailed)
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                if (cont2.isActive) cont2.resume(SessionResult.LoadFailed)
                            }
                        }
                    }
                    traceRequest("WEB_FALLBACK", "host=${traceHost(url)} result=${fallback?.javaClass?.simpleName}")
                    fallback ?: SessionResult.ChallengeStuck
                }
            }
        }

        // The pool retains only lightweight slots. Each completed request
        // releases its actual WebView before returning the slot to the pool.
        private fun releaseWebView(requestId: Int?, reason: String) {
            val view = webView ?: return
            webView = null
            handler.removeCallbacksAndMessages(null)
            runCatching { view.webViewClient = WebViewClient() }
            runCatching { view.stopLoading() }
            val released = runCatching { view.destroy() }.isSuccess
            trace("WEB_DESTROY", "id=${requestId ?: "-"} slot=$slot reason=$reason destroyed=$released activeRefs=${liveWebViews.decrementAndGet()}")
        }

        suspend fun release(requestId: Int) = withContext(NonCancellable + Dispatchers.Main) {
            releaseWebView(requestId, "request_end")
        }

        fun destroy() {
            destroyed = true
            handler.post { releaseWebView(null, "domain_change") }
        }
    }

    private val sessionPoolSize = 5
    private val liveWebViews = AtomicInteger(0)
    private inner class SessionPool {
        val sessions = List(sessionPoolSize) { WebViewSession(it + 1) }
        val permits = Semaphore(sessionPoolSize)
        val available = ConcurrentLinkedQueue(sessions)
        fun destroy() { sessions.forEach { it.destroy() } }
    }
    @Volatile private var sessionPool: SessionPool? = null
    private val sessionLock = Mutex()
    private val requestSequence = AtomicInteger(0)

    private suspend fun getOrCreatePool(): SessionPool {
        sessionPool?.let { return it }
        sessionLock.withLock {
            sessionPool?.let { return it }
            val pool = SessionPool()
            sessionPool = pool
            return pool
        }
    }

    private fun destroyPool() {
        sessionPool?.destroy()
        sessionPool = null
    }

    private fun traceHost(url: String?): String = runCatching {
        url?.let { URI(it).host }
    }.getOrNull() ?: "-"

    // Diagnostic metadata only: never log query values except public page numbers.
    private fun traceUrl(url: String?): String = runCatching {
        if (url.isNullOrBlank()) return@runCatching "-"
        val uri = android.net.Uri.parse(url)
        val path = uri.encodedPath.orEmpty()
        val safePath = when {
            path == "/" || path.isEmpty() -> "/"
            path == "/search" || path == "/search/" -> path
            path.startsWith("/video/") -> path.take(240)
            else -> "/[other-path]"
        }
        val keys = uri.queryParameterNames.sorted().joinToString(",") { it.take(40) }
        val page = uri.getQueryParameter("page")?.toIntOrNull()
        "${uri.host ?: "-"}$safePath keys=[$keys] page=${page ?: "-"}"
    }.getOrDefault("[invalid-url]")

    private fun traceUrlDifference(actual: String?, expected: String): String = runCatching {
        val a = android.net.Uri.parse(actual.orEmpty())
        val b = android.net.Uri.parse(expected)
        "schemeMatch=${a.scheme == b.scheme} hostMatch=${a.host == b.host} pathMatch=${a.encodedPath == b.encodedPath} decodedPathMatch=${a.path == b.path} queryMatch=${a.encodedQuery == b.encodedQuery} fragmentMatch=${a.fragment == b.fragment}"
    }.getOrDefault("urlCompareUnavailable=true")

    private fun trace(stage: String, details: String) {
        Log.i("MovieKingTrace", "stage=$stage $details")
    }

    private fun origin(url: String): String = Regex("^https?://[^/]+")
        .find(url)?.value ?: mainUrl

    private fun requestHeaders(url: String, referer: String = origin(url)): Map<String, String> = mapOf(
        "User-Agent" to browserUserAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "${referer.trimEnd('/')}/"
    )

    private fun isChallenge(html: String, code: Int): Boolean {
        val text = html.lowercase()
        val bunny = text.contains("bunny.net") &&
            (text.contains("hold tight") || text.contains("establishing a secure connection") ||
             text.contains("challenge loading"))
        val cloudflare = text.contains("window._cf_chl_opt") || text.contains("cf-challenge") ||
            text.contains("just a moment...") || text.contains("cf-turnstile")
        val otherWaf = text.contains("aws-waf") || text.contains("awswaf") ||
            text.contains("blazingweb")
        val koreanChallenge = html.contains("브라우저를 확인하고 있습니다") ||
            html.contains("잠시만 기다려 주세요")
        return bunny || cloudflare || otherWaf || koreanChallenge ||
            ((code == 202 || code == 403 || code == 503) &&
                (text.contains("security service") || text.contains("verify you are human")))
    }

    private suspend fun safeGet(url: String, timeout: Long = 25L, operation: String = "unspecified"): FetchedPage {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val requestId = requestSequence.incrementAndGet()
        trace("HTTP_START", "id=$requestId op=$operation requested=${traceUrl(url)} timeoutSec=$timeout")
        val pool = getOrCreatePool()
        pool.permits.acquire()
        val result = try {
            val session = checkNotNull(pool.available.poll())
            try {
                trace("POOL_ACQUIRED", "id=$requestId op=$operation slot=${session.slot} queueMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                session.load(url, timeout * 1000L, requestId, operation)
            } finally {
                try {
                    session.release(requestId)
                } finally {
                    pool.available.offer(session)
                }
            }
        } finally {
            pool.permits.release()
        }

        return when (result) {
            is SessionResult.Success -> {
                val page = result.page
                trace("HTTP_PAGE_OK", "id=$requestId op=$operation requested=${traceUrl(url)} final=${traceUrl(page.url)} length=${page.text.length} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                if (isChallenge(page.text, page.code)) {
                    throw WafChallengeException("WAF 확인 화면이 계속 반환됨: ${origin(url)}")
                }
                // Domain discovery validates its landing page separately. Other operations
                // already require their corresponding DOM and exact page match.
                if (operation != "domain" && page.isSuccessful && matchesRequestedPage(page.url, url, operation)) {
                    adoptVerifiedRedirect(url, page.url)
                }
                page
            }
            SessionResult.ChallengeStuck -> {
                trace("HTTP_CHALLENGE_STUCK", "id=$requestId op=$operation requested=${traceUrl(url)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                throw WafChallengeException("WAF 확인 화면이 계속 반환됨: ${origin(url)}")
            }
            SessionResult.UrlMismatch -> {
                trace("HTTP_URL_MISMATCH", "id=$requestId op=$operation requested=${traceUrl(url)}")
                throw IllegalStateException("요청한 페이지와 실제 이동 경로가 일치하지 않음")
            }
            SessionResult.LoadFailed -> {
                trace("HTTP_LOAD_FAILED", "id=$requestId op=$operation requested=${traceUrl(url)} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
                throw Exception("WebView 로드 실패: $url")
            }
        }
    }

    private fun updateDomain(newDomain: String) = synchronized(domainStateLock) {
        if (mainUrl != newDomain) {
            trace("DOMAIN_CHANGED", "previous=${traceHost(mainUrl)} current=${traceHost(newDomain)}")
            destroyPool()
        }
        saveDomain(newDomain)
        mainUrl = currentMainUrl
    }

    private fun adoptVerifiedRedirect(requested: String, actual: String) {
        if (numberedRedirectTarget(actual, requested) == null) return
        val from = origin(requested).trimEnd('/')
        val to = origin(actual).trimEnd('/')
        synchronized(domainStateLock) {
            // Do not let a late result from an older domain overwrite a newer choice.
            if (currentMainUrl == from) {
                trace("DOMAIN_CHANGED", "previous=${traceHost(from)} current=${traceHost(to)}")
                saveDomain(to)
                // Completed requests release their WebViews; keep other in-flight slots alive.
            }
            mainUrl = currentMainUrl
        }
    }

    private val titleRegex = Regex("""\s*\(\d{4}\).*""")

    override val mainPage = mainPageOf(
        "/video/%EC%98%81%ED%99%94" to "영화",
        "/video/%EB%93%9C%EB%9D%BC%EB%A7%88" to "드라마",
        "/video/TV%EC%98%88%EB%8A%A5" to "예능",
        "/video/%EC%95%A0%EB%8B%88" to "애니",
        "/video/%EC%8B%9C%EC%82%AC%EB%8B%A4%ED%81%90" to "시사/다큐"
    )

    private suspend fun checkAndUpdateDomain() {
        if (isDomainChecked) {
            mainUrl = currentMainUrl
            trace("DOMAIN_REUSED", "host=${traceHost(mainUrl)}")
            return
        }
        domainMutex.withLock {
            if (isDomainChecked) {
                mainUrl = currentMainUrl
                return@withLock
            }
            val prefs = CloudStreamApp.context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cachedDomain = prefs?.getString(PREF_KEY, null)
            if (cachedDomain != null) {
                currentMainUrl = cachedDomain
                mainUrl = currentMainUrl
            }
            trace("DOMAIN_CHECK", "host=${traceHost(currentMainUrl)} cached=${cachedDomain != null}")
            try {
                val res = safeGet(currentMainUrl, timeout = 15L, operation = "domain")
                val finalUrl = origin(res.url).trimEnd('/')
                if (res.text.contains("video-card")) {
                    if (currentMainUrl != finalUrl) updateDomain(finalUrl)
                    isDomainChecked = true; return@withLock
                }
                trace("DOMAIN_CHECK_EMPTY", "host=${traceHost(currentMainUrl)} length=${res.text.length}")
                isDomainChecked = true; return@withLock
            } catch (e: WafChallengeException) {
                trace("DOMAIN_CHECK_CHALLENGE", "host=${traceHost(currentMainUrl)} type=${e.javaClass.simpleName}")
                isDomainChecked = true; return@withLock
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                trace("DOMAIN_CHECK_ERROR", "type=${e.javaClass.simpleName}")
            }

            val match = Regex("mvking(\\d+)\\.(\\w+)").find(currentMainUrl)
            val startNum = match?.groupValues?.get(1)?.toIntOrNull() ?: 7
            val tld = match?.groupValues?.get(2) ?: "org"
            try {
                coroutineScope {
                    val candidates = (startNum..startNum + 200).map { "https://mvking$it.$tld" }
                    for (chunk in candidates.chunked(5)) {
                        val deferreds = chunk.map { testDomain ->
                            async {
                                try {
                                    val res = app.get(testDomain, headers = requestHeaders(testDomain), timeout = 3L)
                                    val testFinalUrl = origin(res.url).replace("http://", "https://")
                                    if (res.isSuccessful && matchesRequestedPage(res.url, testDomain, "domain") &&
                                        !isChallenge(res.text, res.code) && res.text.contains("video-card")) {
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
            } catch (e: Exception) { if (e is CancellationException) throw e }

            try {
                val baseRes = app.get("https://mvking7.org", headers = requestHeaders("https://mvking7.org"), timeout = 5L)
                val baseFinalUrl = origin(baseRes.url).trimEnd('/')
                if (baseRes.isSuccessful && matchesRequestedPage(baseRes.url, "https://mvking7.org", "domain") &&
                    !isChallenge(baseRes.text, baseRes.code) && baseRes.text.contains("video-card")) {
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
            val searchUrl = "$mainUrl/search?k=$query"
            val res = safeGet(searchUrl, operation = "search")
            if (!matchesRequestedPage(res.url, searchUrl, "search")) return emptyList()
            res.document.select(".video-card").mapNotNull { it.toSearchResponse() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val homeStarted = android.os.SystemClock.elapsedRealtime()
        trace("HOME_START", "page=$page section=${request.name}")
        checkAndUpdateDomain()
        trace("HOME_DOMAIN_READY", "page=$page section=${request.name} elapsedMs=${android.os.SystemClock.elapsedRealtime() - homeStarted}")
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = "$mainUrl${request.data}${separator}page=$page"
        return try {
            val res = safeGet(url, operation = "home:${request.name}:$page")
            val doc = res.document
            val cards = doc.select(".video-card")
            val list = cards.mapNotNull { it.toSearchResponse(request.name) }
            trace("HOME_RESULT", "page=$page section=${request.name} code=${res.code} requested=${traceUrl(url)} final=${traceUrl(res.url)} cards=${cards.size} items=${list.size} totalMs=${android.os.SystemClock.elapsedRealtime() - homeStarted}")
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
        } else cleanUrl
        trace("DETAIL_REQUEST", "original=${traceUrl(url)} requested=${traceUrl(finalUrl)} posterParamRemoved=${passedPoster != null}")
        val detailPage = safeGet(finalUrl, operation = "detail")
        val doc = detailPage.document
        trace("DETAIL_DOM", "requested=${traceUrl(finalUrl)} final=${traceUrl(detailPage.url)} detailTitle=${doc.selectFirst("h3.title") != null || doc.selectFirst("h1.text-secondary") != null} detailInfo=${doc.select(".single-video-info-content p.text-secondary").size} episodeNodes=${doc.select(".video-slider-right-list .eps_a").size} cards=${doc.select(".video-card").size}")
        val title = (doc.selectFirst("h3.title")?.text() ?: doc.selectFirst("h1.text-secondary")?.text() ?: "Unknown").replace(titleRegex, "").trim()
        val poster = passedPoster ?: doc.selectFirst(".single-video-left img")?.attr("src") ?: ""
        val intro = doc.selectFirst(".single-video-info-content h6:contains(소개)")?.nextElementSibling()?.text()?.trim() ?: "설명이 없습니다."
        val detailInfo = doc.select(".single-video-info-content p.text-secondary")
            .mapNotNull { element ->
                val key = element.selectFirst("b")?.text()?.trim() ?: return@mapNotNull null
                val value = element.text().substringAfter(":", "").trim()
                if (value.isBlank()) null else key to value
            }.toMap()
        val year = detailInfo["개봉"]?.let { Regex("""\b\d{4}\b""").find(it)?.value?.toIntOrNull() }
        val tags = mutableListOf<String>().apply {
            detailInfo["장르"]?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.let { addAll(it) }
            detailInfo["나라"]?.takeIf { it.isNotBlank() }?.let { add("나라: $it") }
            detailInfo["출연"]?.takeIf { it.isNotBlank() }?.let { add("출연: $it") }
            detailInfo["감독"]?.takeIf { it.isNotBlank() }?.let { add("감독: $it") }
        }
        val episodeList = doc.select(".video-slider-right-list .eps_a").map {
            newEpisode(fixUrl(it.attr("href"))) { this.name = it.text().trim() }
        }.reversed()
        val isSeries = episodeList.size > 1 || episodeList.any {
            it.name?.contains(Regex("회|화|부|ep|episode", RegexOption.IGNORE_CASE)) == true
        }
        trace("DETAIL_RESULT", "requested=${traceUrl(finalUrl)} titlePresent=${title.isNotBlank() && title != "Unknown"} episodes=${episodeList.size} series=$isSeries hasYear=${year != null} tags=${tags.size}")
        return if (!isSeries) {
            newMovieLoadResponse(title, finalUrl, TvType.Movie, finalUrl) {
                this.posterUrl = fixUrl(poster); this.year = year; this.plot = intro; this.tags = tags
            }
        } else {
            newTvSeriesLoadResponse(title, finalUrl, TvType.TvSeries, episodeList) {
                this.posterUrl = fixUrl(poster); this.year = year; this.plot = intro; this.tags = tags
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
            val detailRes = safeGet(targetData, operation = "links")
            val iframe = detailRes.document.selectFirst("iframe#view_iframe")
            val rawSrc = iframe?.attr("src")?.trim().orEmpty()
            if (rawSrc.isBlank()) return false
            val playerUrl = when {
                rawSrc.startsWith("http://") || rawSrc.startsWith("https://") -> rawSrc
                rawSrc.startsWith("//") -> "https:$rawSrc"
                else -> fixUrl(rawSrc)
            }
            var emittedLinks = 0
            loadExtractor(playerUrl, targetData, subtitleCallback) { link ->
                emittedLinks++; callback(link)
            }
            emittedLinks > 0
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            e.printStackTrace(); false
        }
    }
}
