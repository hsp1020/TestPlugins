package com.hsp1020.youtube

import org.json.JSONObject
import android.content.SharedPreferences
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonToken
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.DataStoreHelper.getResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper.setResultEpisode
import com.lagradost.cloudstream3.ui.settings.Globals
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import okhttp3.Interceptor
import okhttp3.Response
import java.net.URLEncoder
import java.net.URLDecoder
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import com.lagradost.cloudstream3.CloudStreamApp
import androidx.preference.PreferenceManager
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

fun String.stripWhitespace(): String {
    if (this.isEmpty()) return this
    val sb = java.lang.StringBuilder(this.length)
    for (i in 0 until this.length) {
        val c = this[i]
        if (c != '\r' && c != '\n') {
            sb.append(c)
        }
    }
    return sb.toString().trim()
}

class YoutubeProvider(
    private val sharedPref: SharedPreferences? = null
) : MainAPI() {

    val appPrefs: SharedPreferences?
        get() = sharedPref ?: CloudStreamApp.context?.let { PreferenceManager.getDefaultSharedPreferences(it) }

    data class CachedChip(
        @JsonProperty("name") val name: String,
        @JsonProperty("token") val token: String
    )

    private data class ChipBootstrapSnapshot(
        val locale: Loc.RequestLocale,
        val apiKey: String,
        val clientVersion: String,
        val visitorData: String?,
        val chips: Map<String, String>,
        val createdAtMs: Long
    )

    private data class PreparedHomePage(
        val locale: Loc.RequestLocale,
        val items: List<SearchResponse>,
        val nextToken: String?,
        val createdAtMs: Long
    )

    private data class HomeBootstrapPayload(
        val apiKey: String,
        val clientVersion: String,
        val visitorData: String?,
        val chips: LinkedHashMap<String, String>,
        val homeItems: List<SearchResponse>,
        val homeNextToken: String?
    )

    private data class ProcessedChipPayload(
        val items: List<SearchResponse>,
        val nextToken: String?
    )

    private data class DirectPageResult(
        val items: List<SearchResponse>,
        val nextToken: String?
    )

    private data class ChipCatalogSession(
        val bootstrap: ChipBootstrapSnapshot,
        val pageTokens: ConcurrentHashMap<Int, String> = ConcurrentHashMap()
    )

    private val chipCatalogSessions = ConcurrentHashMap<String, ChipCatalogSession>()
    private val chipBootstrapTtlMs = 30 * 60_000L
    private val chipBootstrapStaleFallbackMs = 120_000L

    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override val hasMainPage = true
    
    override var lang: String
        get() = Loc.currentLanguage()
        set(value) {}
        
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    internal enum class ChannelSortMode {
        POPULAR, LATEST, DATE
    }

    companion object {
        private fun normalizedChannelUrl(url: String): String {
            var normalized = url.substringBefore("?").removeSuffix("/")
            for (suffix in listOf("/videos", "/shorts", "/streams", "/featured", "/playlists", "/community", "/about")) {
                if (normalized.endsWith(suffix)) normalized = normalized.removeSuffix(suffix)
            }
            return normalized
        }

        private val channelSortModes = ConcurrentHashMap<String, ChannelSortMode>()
        private val channelSortLabels = ConcurrentHashMap<String, List<String>>()

        internal fun channelSortLabels(url: String, lang: String): List<String>? =
            channelSortLabels["${normalizedChannelUrl(url)}|$lang"]
        internal fun channelSortMode(url: String): ChannelSortMode =
            channelSortModes[normalizedChannelUrl(url)] ?: ChannelSortMode.LATEST

        internal fun setChannelSortMode(url: String, mode: ChannelSortMode) {
            channelSortModes[normalizedChannelUrl(url)] = mode
        }

        private fun channelCacheKey(channel: String, tab: String, lang: String): String =
            "${normalizedChannelUrl(channel)}/$tab|$lang|${channelSortMode(channel).name}"

        internal fun channelLoadedPages(url: String, tab: String, lang: String): Int =
            synchronized(channelTabCache) {
                channelTabCache[channelCacheKey(url, tab, lang)]?.pagesFetched ?: 0
            }

        internal fun channelHasMorePages(url: String, tab: String, lang: String): Boolean =
            synchronized(channelTabCache) {
                val cached = channelTabCache[channelCacheKey(url, tab, lang)]
                cached != null && !cached.nextToken.isNullOrBlank()
            }

        private val providerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        private const val YOUTUBE_PAYLOAD_CONCURRENCY = 5
        private val youtubePayloadSemaphore = Semaphore(YOUTUBE_PAYLOAD_CONCURRENCY)

        private const val PREPARED_HOME_REUSE_MS = 30 * 60_000L
        private data class CachedDirectMainPage(val result: DirectPageResult, val savedAt: Long)
        private val directMainPageLock = Any()
        private val directMainPageCache = LinkedHashMap<String, CachedDirectMainPage>(8, 0.75f, true)

        // Short-lived channel tab snapshots avoid repeating all continuation requests on re-entry.
        private const val CHANNEL_TAB_REUSE_MS = 2 * 60_000L
        private const val CHANNEL_HEADER_REUSE_MS = 30 * 60_000L
        private data class CachedChannelHeader(
            val title: String,
            val poster: String?,
            val description: String,
            val subscriberCount: String,
            val videoCount: String,
            val videosTitle: String?,
            val shortsTitle: String?,
            val apiKey: String?,
            val clientVersion: String,
            val visitorData: String?,
            val savedAtMs: Long
        )
        private val channelHeaderCache = Collections.synchronizedMap(
            object : LinkedHashMap<String, CachedChannelHeader>(12, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, CachedChannelHeader>?
                ): Boolean = size > 12
            }
        )
        private data class CachedChannelTab(
            val episodes: List<Episode>,
            val savedAtMs: Long,
            val pagesFetched: Int,
            val nextToken: String?,
            val recentTokens: Set<String>
        )
        private val channelTabCache = Collections.synchronizedMap(
            object : LinkedHashMap<String, CachedChannelTab>(12, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<String, CachedChannelTab>?
                ): Boolean = size > 12
            }
        )

        private const val STARTUP_DIRECT_REQUEST_SETTLE_MS = 200L
        private val startupGateLock = Any()
        @Volatile
        private var startupFirstDirectRequestAtMs: Long = 0L

        private data class ChipBootstrapInFlight(
            val locale: Loc.RequestLocale,
            val deferred: kotlinx.coroutines.Deferred<ChipBootstrapSnapshot?>
        )

        private val chipBootstrapCoordinatorLock = Any()
        @Volatile
        private var sharedChipBootstrapSnapshot: ChipBootstrapSnapshot? = null
        @Volatile
        private var sharedPreparedHomePage: PreparedHomePage? = null
        @Volatile
        private var sharedChipBootstrapInFlight: ChipBootstrapInFlight? = null

        private val mainPageCacheLock = Any()
        @Volatile
        private var sharedCachedMainPageList: List<MainPageData>? = null
        @Volatile
        private var sharedLastLang: String? = null
        @Volatile
        private var sharedLastCustomSectionsJson: String? = null

        internal data class ChannelLink(val name: String, val url: String)

        private val channelLinks = Collections.synchronizedMap(
            object : LinkedHashMap<String, ChannelLink>(128, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChannelLink>?): Boolean =
                    size > 128
            }
        )

        internal fun channelForUrl(pageUrl: String): ChannelLink? = channelLinks[pageUrl]

        private fun rememberChannel(pageUrl: String, name: String, id: String) {
            if (name.isBlank() || id.isBlank()) return
            val target = when {
                id.startsWith("https://www.youtube.com/") -> id
                id.startsWith("/") -> "https://www.youtube.com$id"
                id.startsWith("@") -> "https://www.youtube.com/$id"
                id.startsWith("UC") -> "https://www.youtube.com/channel/$id"
                else -> "https://www.youtube.com/$id"
            }
            channelLinks[pageUrl] = ChannelLink(name, target)
        }

        private val homeShorts = Collections.synchronizedList(mutableListOf<Episode>())

        // Retain card references on Home click; create Episodes only for actual playback.
        // The same Episode objects are reused by the later detail response.
        private class HomeShortsSelection(
            var cards: List<SearchResponse>?,
            var episodes: List<Episode>? = null
        )
        @Volatile private var clickedHomeShorts: HomeShortsSelection? = null

        internal fun rememberVisibleHomeShorts(url: String, cards: List<SearchResponse>) {
            val videoId = YoutubeUtils.extractYoutubeId(url) ?: return
            if (cards.any { YoutubeUtils.extractYoutubeId(it.url) == videoId }) {
                clickedHomeShorts = HomeShortsSelection(cards)
            }
        }

        internal fun homeShortIndex(url: String): Int? {
            if (!url.contains("/shorts/") || !url.contains("ctx=home")) return null
            val videoId = YoutubeUtils.extractYoutubeId(url) ?: return null
            val selected = clickedHomeShorts
            if (selected != null) synchronized(selected) {
                val index = selected.episodes?.indexOfFirst {
                    YoutubeUtils.extractYoutubeId(it.data) == videoId
                } ?: selected.cards?.indexOfFirst {
                    YoutubeUtils.extractYoutubeId(it.url) == videoId
                } ?: -1
                if (index >= 0) return index
            }
            return synchronized(homeShorts) {
                homeShorts.indexOfFirst {
                    YoutubeUtils.extractYoutubeId(it.data) == videoId
                }.takeIf { it >= 0 }
            }
        }

        private val searchShorts = Collections.synchronizedList(mutableListOf<Episode>())

        private val continuationTokenCache: MutableMap<String, String> = Collections.synchronizedMap(
            object : LinkedHashMap<String, String>(128, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
                    return size > 500
                }
            }
        )

        internal data class CardMetadata(val duration: String = "", val views: String = "", val date: String = "", val channel: String = "") {
            fun description(): String = listOf(duration, views, date, channel).filter { it.isNotBlank() && it != "N/A" }.joinToString(" • ")
            fun hasInfo(): Boolean = duration.isNotBlank() || views.isNotBlank() || date.isNotBlank() || channel.isNotBlank()
        }

        /** CloudStream copies SearchResponse.url by reference into ImmutableSearchResponse.
         * Bind metadata to that exact URL object, not its value or a global video-ID LRU.
         * Each card has its own URL object (same text); no entry strongly retains it.
         * Native rows, request results and existing cached lists keep their own records alive.
         * A discarded/cancelled result is collectible without a listener or polling. */
        private class MetadataOwner(url: String, val id: String, val locale: String,
            var metadata: CardMetadata, var card: Boolean, queue: ReferenceQueue<String>) : WeakReference<String>(url, queue)
        private val metadataQueue = ReferenceQueue<String>()
        private val metadataLock = Any()
        private var metadataOwners = HashMap<String, MutableList<MetadataOwner>>()
        @Volatile private var cardMetadataLocale: String? = null
        private fun prepareMetadataLocale(locale: Loc.RequestLocale) { cardMetadataLocale = locale.key }

        // Only called with the registry lock held; purge exactly the dead identity.
        private fun drainMetadataOwners() {
            var removed = false
            while (true) {
                val dead = metadataQueue.poll() as? MetadataOwner ?: break
                val owners = metadataOwners[dead.id] ?: continue
                removed = owners.remove(dead) || removed
                if (owners.isEmpty()) metadataOwners.remove(dead.id)
            }
            // Release the hash table's peak capacity too when no video objects remain.
            if (removed && metadataOwners.isEmpty()) metadataOwners = HashMap()
        }

        private fun bindCardMetadata(url: String, meta: CardMetadata, locale: String, card: Boolean) {
            val id = YoutubeUtils.extractYoutubeId(url) ?: return
            if (!meta.hasInfo()) return
            synchronized(metadataLock) {
                drainMetadataOwners()
                val owners = metadataOwners.getOrPut(id) { ArrayList(1) }
                val existing = owners.firstOrNull { it.get() === url }
                if (existing != null) {
                    // A retained result belongs to its original response locale. A later
                    // detail request in another locale must not overwrite that result.
                    if (existing.locale == locale) {
                        existing.metadata = meta
                        existing.card = existing.card || card
                    }
                } else owners.add(MetadataOwner(url, id, locale, meta, card, metadataQueue))
            }
        }

        private fun boundCardMetadata(url: String, resumeLocale: String? = null, expectedLocale: String? = null,
            id: String? = YoutubeUtils.extractYoutubeId(url)): CardMetadata? {
            if (id == null) return null
            return synchronized(metadataLock) {
                drainMetadataOwners()
                val owners = metadataOwners[id] ?: return@synchronized null
                // Same card (including native immutable conversion or Episode.copy) always wins.
                owners.firstOrNull { it.get() === url && (expectedLocale == null || it.locale == expectedLocale) }?.metadata ?: if (resumeLocale != null) {
                    // Resume is reconstructed from the existing host history; only reuse a
                    // currently retained card in the current locale, never an evicted history.
                    owners.lastOrNull { it.card && it.locale == resumeLocale && it.get() != null }?.metadata
                } else null
            }
        }

        private fun updateBoundCardMetadata(url: String, locale: String, transform: (CardMetadata) -> CardMetadata) {
            val id = YoutubeUtils.extractYoutubeId(url) ?: return
            synchronized(metadataLock) {
                drainMetadataOwners()
                metadataOwners[id]?.firstOrNull { it.get() === url && it.locale == locale }?.let {
                    it.metadata = transform(it.metadata)
                }
            }
        }

        internal fun badgeDuration(seconds: Long?): String {
            val value = seconds?.takeIf { it > 0 } ?: return ""
            val minutes = value / 60
            val second = (value % 60).toString().padStart(2, '0')
            return if (minutes >= 60) "${minutes / 60}:${(minutes % 60).toString().padStart(2, '0')}:$second" else "$minutes:$second"
        }

        internal data class CardPresentation(val title: String, val topLeft: String, val topRight: String, val bottomLeft: String, val bottomRight: String, val preferLeft: Boolean = false) {
            val hasBadges: Boolean get() = topLeft.isNotBlank() || topRight.isNotBlank() || bottomLeft.isNotBlank() || bottomRight.isNotBlank()
        }
        private val shortCardPrefix = Regex("^(?:#(\\d+) )?\\[Shorts(?: \\| (.*?))?\\] ")

        internal fun cardPresentation(name: String, url: String, resume: Boolean = false, resumeEpisode: Int? = null, resumeSeconds: Long? = null): CardPresentation? {
            val short = url.contains("/shorts/")
            if (!short && !url.contains("/watch?v=")) return null
            val id = YoutubeUtils.extractYoutubeId(url) ?: return null
            val meta = boundCardMetadata(url, if (resume) cardMetadataLocale ?: Loc.requestLocale().key else null, id = id) ?: CardMetadata()
            // Number belongs to the specific result, never another list's matching ID.
            val prefix = if (short) shortCardPrefix.find(name) else null
            val number = prefix?.groupValues?.getOrNull(1).orEmpty().ifBlank {
                if (resume && short) resumeEpisode?.takeIf { it > 0 }?.toString().orEmpty() else ""
            }
            val legacyViews = prefix?.groupValues?.getOrNull(2).orEmpty().takeUnless { it == "N/A" }.orEmpty()
            val displayTitle = if (prefix != null) name.substring(prefix.range.last + 1)
                else if (short && resume && number.isNotBlank()) name.removePrefix("#$number ") else name
            val views = meta.views.ifBlank { legacyViews }
            val duration = meta.duration.ifBlank { if (resume) badgeDuration(resumeSeconds) else "" }
            val left = if (number.isNotBlank()) "Short#$number" else meta.channel
            // Shorts have two primary rows with full available width. Optional age/time
            // are only drawn when they fit alongside the primary number/view label.
            return if (short) CardPresentation(displayTitle, left, meta.date, views, duration, preferLeft = true)
            else CardPresentation(displayTitle, left, views, meta.date, duration)
        }

        @Volatile
        private var savedVisitorData: String? = null
        @Volatile
        private var savedApiKey: String? = null
        @Volatile
        private var savedClientVersion: String? = null

        private val API_KEY_EXTRACT_REGEX = Regex(""""INNERTUBE_API_KEY":"([^"]+)"""")
        
        private val DURATION_REGEX = Regex("""(\d{1,2}:)?\d{1,2}:\d{2}""")
        private val BY_CHANNEL_REGEX = Regex("(?:by)\\s+(.*?)\\s+(?:\\d|view)", RegexOption.IGNORE_CASE)
        private val LENGTH_SECONDS_REGEX = Regex(""""lengthSeconds"\s*:\s*"?(\d+)"""")
        private val VIEW_COUNT_REGEX = Regex(""""viewCount"\s*:\s*"?(\d+)"""")
        private val PUBLISH_DATE_REGEX = Regex(""""publishDate"\s*:\s*"?([^"]+)"""")

        private val KEYS_TO_CHECK = listOf(
            "contents", "items", "continuationItems", "onResponseReceivedActions",
            "onResponseReceivedEndpoints", "appendContinuationItemsAction", "onResponseReceivedCommands",
            "gridShelfViewModel", "verticalListRenderer", "horizontalListRenderer", "shelfRenderer",
            "itemSectionRenderer", "richShelfRenderer", "reelShelfRenderer", "richGridRenderer"
        )

        private val TARGET_RENDERER_KEYS = setOf(
            "videoRenderer", "gridVideoRenderer", "compactVideoRenderer",
            "shortsVideoRenderer", "reelItemRenderer", "shortsLockupViewModel",
            "videoViewModel", "lockupViewModel",
            "videoPrimaryInfoRenderer", "videoViewCountRenderer"
        )

        private fun addToShortsList(list: MutableList<Episode>, ep: Episode) {
            synchronized(list) {
                if (list.none { it.data == ep.data }) {
                    list.add(ep)
                    if (list.size > 200) {
                        list.removeAt(0)
                    }
                }
            }
        }
    }

    private var isSearchContext = false

    class YouTubeInterceptor(
        private val provider: YoutubeProvider,
        private val locale: Loc.RequestLocale? = null
    ) : Interceptor {
        private val prefs get() = provider.appPrefs

        override fun intercept(chain: Interceptor.Chain): Response {
            val requestLocale = locale ?: Loc.requestLocale()
            val request = chain.request()
            val urlStr = request.url.toString()
            val isSearchRequest = urlStr.contains("/results") || urlStr.contains("/v1/search")

            val requestBuilder = request.newBuilder()
                .header("User-Agent", YoutubeUtils.CHROME_USER_AGENT)

            val origReferer = request.header("Referer")
            if (origReferer != null && (origReferer.contains("/results") || origReferer.contains("/v1/search"))) {
                requestBuilder.header("Referer", "https://www.youtube.com/")
            }

            if (!isSearchRequest) {
                val (cookies, sapisidVal) = YoutubeUtils.buildCookiesAndExtractSapisid(prefs, requestLocale.language, "_Mk3UVhY40g", isSearch = false, country = requestLocale.country)
                requestBuilder.addHeader("Cookie", cookies)
                requestBuilder.addHeader("Accept-Language", "${requestLocale.key},${requestLocale.language};q=0.9,en;q=0.8")

                if (!sapisidVal.isNullOrBlank()) {
                    try {
                        val authHeader = YoutubeUtils.getSapisidHash(sapisidVal)
                        requestBuilder.addHeader("Authorization", authHeader)
                        requestBuilder.addHeader("X-Origin", "https://www.youtube.com")
                        requestBuilder.addHeader("X-Goog-AuthUser", "0")
                    } catch (e: Exception) {
                        logError(e)
                    }
                }
            } else {
                val (cookies, _) = YoutubeUtils.buildCookiesAndExtractSapisid(prefs, requestLocale.language, "_Mk3UVhY40g", isSearch = true, country = requestLocale.country)
                requestBuilder.addHeader("Cookie", cookies)
                requestBuilder.addHeader("Accept-Language", "${requestLocale.key},${requestLocale.language};q=0.9,en;q=0.8")
            }

            if (!request.url.encodedPath.startsWith("/youtubei/") &&
                !request.url.encodedPath.startsWith("/api/") && request.method == "GET" &&
                (request.url.host == "www.youtube.com" || request.url.host == "youtube.com")) {
                requestBuilder.url(request.url.newBuilder()
                    .setQueryParameter("hl", requestLocale.language)
                    .setQueryParameter("gl", requestLocale.country).build())
            }
            return chain.proceed(requestBuilder.build())
        }
    }
    
    private val ytInterceptor = YouTubeInterceptor(this)

    private var savedContinuationToken: String? = null

    @Suppress("PropertyName")
    private data class PlayerResponse(
        @JsonProperty("streamingData") val streamingData: StreamingData?,
        @JsonProperty("playbackTracking") val playbackTracking: PlaybackTracking? 
    )
    private data class StreamingData(
        @JsonProperty("hlsManifestUrl") val hlsManifestUrl: String?
    )

    private data class PlaybackTracking(
        @JsonProperty("videostatsPlaybackUrl") val videostatsPlaybackUrl: TrackingUrl?,
        @JsonProperty("videostatsWatchtimeUrl") val videostatsWatchtimeUrl: TrackingUrl?
    )
    private data class TrackingUrl(
        @JsonProperty("baseUrl") val baseUrl: String?
    )

    private fun generateCpn(): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
        return (1..16).map { alphabet.random() }.joinToString("")
    }

    private fun buildTrackingUrl(base: String, cpn: String, cmt: String, state: String?, realTime: String? = null): String {
        val uri = android.net.Uri.parse(base).buildUpon()
        uri.appendQueryParameter("cpn", cpn)
        uri.appendQueryParameter("cmt", cmt)
        uri.appendQueryParameter("ver", "2")
        if (state != null) {
            uri.appendQueryParameter("state", state)
            uri.appendQueryParameter("st", "0.000")
            uri.appendQueryParameter("et", cmt)
        }
        if (realTime != null) {
            uri.appendQueryParameter("rt", realTime)
        }
        return uri.build().toString()
    }

    private suspend fun triggerPlaybackTracking(playbackTracking: PlaybackTracking?, videoId: String, isShort: Boolean = false) {
        val playbackBaseUrl = playbackTracking?.videostatsPlaybackUrl?.baseUrl
        val watchtimeBaseUrl = playbackTracking?.videostatsWatchtimeUrl?.baseUrl

        if (playbackBaseUrl.isNullOrBlank() || watchtimeBaseUrl.isNullOrBlank()) {
            return
        }

        val cpn = generateCpn()

        try {
            var playbackUrl = buildTrackingUrl(playbackBaseUrl, cpn, cmt = "0.000", state = null, realTime = "0")
            var watchtimeUrl = buildTrackingUrl(watchtimeBaseUrl, cpn, cmt = "10.000", state = "playing", realTime = "10")

            playbackUrl = playbackUrl.replace(Regex("([&?])c=[^&]+"), "$1c=WEB")
                .replace(Regex("([&?])cver=[^&]+"), "$1cver=2.20240101.00")
            watchtimeUrl = watchtimeUrl.replace(Regex("([&?])c=[^&]+"), "$1c=WEB")
                .replace(Regex("([&?])cver=[^&]+"), "$1cver=2.20240101.00")

            if (isShort) {
                playbackUrl = playbackUrl.replace("el=detailpage", "el=shortspage").replace("el=embedded", "el=shortspage")
                if (!playbackUrl.contains("el=shortspage")) playbackUrl = "$playbackUrl&el=shortspage"
                
                watchtimeUrl = watchtimeUrl.replace("el=detailpage", "el=shortspage").replace("el=embedded", "el=shortspage")
                if (!watchtimeUrl.contains("el=shortspage")) watchtimeUrl = "$watchtimeUrl&el=shortspage"
            }

            providerScope.launch {
                try {
                    val pRes = app.get(playbackUrl, interceptor = ytInterceptor)
                    kotlinx.coroutines.delay(2500L)
                    val wRes = app.get(watchtimeUrl, interceptor = ytInterceptor)
                } catch (e: Exception) {
                    logError(e)
                }
            }
        } catch (e: Exception) {
            logError(e)
        }
    }

    private fun getSavedContinuationToken(key: String): String? {
        return getSavedContinuationToken(key, 0)
    }

    private fun getSavedContinuationToken(key: String, page: Int): String? {
        val pageKey = if (page > 0) "${key}_page_$page" else key
        
        return continuationTokenCache[pageKey]
    }

    private fun saveContinuationToken(key: String, token: String?) {
        saveContinuationToken(key, 0, token)
    }

    private fun saveContinuationToken(key: String, page: Int, token: String?) {
        val pageKey = if (page > 0) "${key}_page_$page" else key
        
        if (token.isNullOrBlank()) {
            continuationTokenCache.remove(pageKey)
        } else {
            continuationTokenCache[pageKey] = token
        }
    }

    private fun clearContinuationTokens(key: String) {
        for (p in 0..100) {
            val pageKey = if (p > 0) "${key}_page_$p" else key
            continuationTokenCache.remove(pageKey)
        }
    }

    private fun extractChipTokens(initialData: Any?): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val chipBar = safeGet(
            initialData,
            "contents", "twoColumnBrowseResultsRenderer", "tabs", 0,
            "tabRenderer", "content", "richGridRenderer", "header",
            "feedFilterChipBarRenderer", "contents"
        ) as? List<*> ?: return out

        for (chipItem in chipBar) {
            val chipMap = (chipItem as? Map<*, *>)
                ?.get("chipCloudChipRenderer") as? Map<*, *> ?: continue
            val text = getText(chipMap["text"])
            val token = safeGet(
                chipMap,
                "navigationEndpoint", "continuationCommand", "token"
            ) as? String
            if (text.isNotBlank() && !token.isNullOrBlank()) {
                out[text] = token
            }
        }
        return out
    }

    private fun readPersistedChips(locale: Loc.RequestLocale): List<CachedChip> {
        val cachedJson = appPrefs?.getString(YoutubeSectionStore.regionalChipsKey(locale), "[]") ?: "[]"
        return try {
            mapper.readValue<List<CachedChip>>(cachedJson)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchAndPrepareHomeBootstrap(requestLocale: Loc.RequestLocale): HomeBootstrapPayload? {
        return youtubePayloadSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            val freshUrl = "$mainUrl/?t=${System.currentTimeMillis()}"
            val html = app.get(
                freshUrl,
                interceptor = YouTubeInterceptor(this, requestLocale),
                headers = mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
            ).textLarge
            currentCoroutineContext().ensureActive()

            val apiKey = YoutubeUtils.findConfig(html, "INNERTUBE_API_KEY")
                ?: savedApiKey
                ?: appPrefs?.getString("yt_api_key", null)
            val visitorData = YoutubeUtils.findConfig(html, "VISITOR_DATA")
                ?: savedVisitorData
                ?: appPrefs?.getString("yt_visitor_data", null)
            val clientVersion = YoutubeUtils.findConfig(html, "INNERTUBE_CLIENT_VERSION")
                ?: savedClientVersion
                ?: appPrefs?.getString("yt_client_version", YoutubeUtils.DEFAULT_CLIENT_VERSION)
                ?: YoutubeUtils.DEFAULT_CLIENT_VERSION

            val initialData = extractHomeInitialData(html) ?: return@withPermit null

            val freshChips = extractChipTokens(initialData)
            val homeResults = mutableListOf<SearchResponse>()
            val homeSeenIds = mutableSetOf<String>()
            processRecursive(
                initialData,
                homeResults,
                homeSeenIds,
                playlistMode = false,
                isSearch = false,
                metadataLocale = requestLocale.key
            )
            val homeNextToken = findTokenRecursive(initialData)

            HomeBootstrapPayload(
                apiKey = apiKey ?: return@withPermit null,
                clientVersion = clientVersion,
                visitorData = visitorData,
                chips = freshChips,
                homeItems = homeResults.toList(),
                homeNextToken = homeNextToken
            )
        }
    }

    private suspend fun refreshChipBootstrap(requestLocale: Loc.RequestLocale): ChipBootstrapSnapshot? {
        val now = System.currentTimeMillis()
        val current = sharedChipBootstrapSnapshot
        val fallback = current?.takeIf {
            it.locale == requestLocale && now - it.createdAtMs <= chipBootstrapStaleFallbackMs
        }

        try {
            val payload = fetchAndPrepareHomeBootstrap(requestLocale)
            if (payload == null || payload.apiKey.isBlank() || payload.chips.isEmpty()) {
                return fallback
            }

            savedApiKey = payload.apiKey
            savedVisitorData = payload.visitorData
            savedClientVersion = payload.clientVersion
            appPrefs?.edit()
                ?.putString("yt_api_key", payload.apiKey)
                ?.putString("yt_visitor_data", payload.visitorData)
                ?.putString("yt_client_version", payload.clientVersion)
                ?.apply()

            mergeAndSaveChips(payload.chips.map { CachedChip(it.key, it.value) }, requestLocale)

            val mergedFreshChips = LinkedHashMap<String, String>()
            val previous = sharedChipBootstrapSnapshot
            if (previous != null &&
                previous.locale == requestLocale &&
                System.currentTimeMillis() - previous.createdAtMs <= chipBootstrapStaleFallbackMs
            ) {
                mergedFreshChips.putAll(previous.chips)
            }
            mergedFreshChips.putAll(payload.chips)

            val createdAt = System.currentTimeMillis()
            val snapshot = ChipBootstrapSnapshot(
                locale = requestLocale,
                apiKey = payload.apiKey,
                clientVersion = payload.clientVersion,
                visitorData = payload.visitorData,
                chips = mergedFreshChips,
                createdAtMs = createdAt
            )
            sharedPreparedHomePage = PreparedHomePage(
                locale = requestLocale,
                items = payload.homeItems,
                nextToken = payload.homeNextToken,
                createdAtMs = createdAt
            )
            sharedChipBootstrapSnapshot = snapshot
            return snapshot
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("YoutubeUtils", "[CHIP_BOOTSTRAP] REFRESH_FAILED fallback=${fallback != null}", e)
            return fallback
        }
    }

    private suspend fun ensureChipBootstrap(requestLocale: Loc.RequestLocale): ChipBootstrapSnapshot? {
        val now = System.currentTimeMillis()
        val cached = sharedChipBootstrapSnapshot
        if (cached != null &&
            cached.locale == requestLocale &&
            now - cached.createdAtMs <= chipBootstrapTtlMs
        ) {
            return cached
        }

        val deferred = synchronized(chipBootstrapCoordinatorLock) {
            val lockedNow = System.currentTimeMillis()
            val lockedCached = sharedChipBootstrapSnapshot
            if (lockedCached != null &&
                lockedCached.locale == requestLocale &&
                lockedNow - lockedCached.createdAtMs <= chipBootstrapTtlMs
            ) {
                return@synchronized null
            }

            val existing = sharedChipBootstrapInFlight
            if (existing != null &&
                existing.locale == requestLocale &&
                existing.deferred.isActive
            ) {
                existing.deferred
            } else {
                val created = providerScope.async {
                    refreshChipBootstrap(requestLocale)
                }
                sharedChipBootstrapInFlight = ChipBootstrapInFlight(requestLocale, created)
                created.invokeOnCompletion {
                    synchronized(chipBootstrapCoordinatorLock) {
                        if (sharedChipBootstrapInFlight?.deferred === created) {
                            sharedChipBootstrapInFlight = null
                        }
                    }
                }
                created
            }
        }

        if (deferred == null) {
            return sharedChipBootstrapSnapshot?.takeIf {
                it.locale == requestLocale &&
                    System.currentTimeMillis() - it.createdAtMs <= chipBootstrapTtlMs
            }
        }

        return deferred.await()
    }

    private fun publishChipBootstrapFromHome(
        apiKey: String?,
        clientVersion: String?,
        visitorData: String?,
        chips: Map<String, String>,
        requestLocale: Loc.RequestLocale
    ) {
        if (apiKey.isNullOrBlank() || clientVersion.isNullOrBlank() || chips.isEmpty()) return

        val merged = LinkedHashMap<String, String>()
        val previous = sharedChipBootstrapSnapshot
        if (previous != null &&
            previous.locale == requestLocale &&
            System.currentTimeMillis() - previous.createdAtMs <= chipBootstrapStaleFallbackMs
        ) {
            merged.putAll(previous.chips)
        }
        merged.putAll(chips)

        sharedChipBootstrapSnapshot = ChipBootstrapSnapshot(
            locale = requestLocale,
            apiKey = apiKey,
            clientVersion = clientVersion,
            visitorData = visitorData,
            chips = merged,
            createdAtMs = System.currentTimeMillis()
        )
    }

    private data class ContinuationCandidate(
        val token: String,
        val score: Int,
        val depth: Int
    )

    private data class ContinuationFallbackResult(
        val recursiveToken: String? = null,
        val genericCandidate: ContinuationCandidate? = null
    )

    private fun continuationPathFlag(key: String): Int = when {
        key == "appendContinuationItemsAction" -> 1 shl 0
        key == "reloadContinuationItemsCommand" -> 1 shl 1
        key == "continuationItems" -> 1 shl 2
        key.contains("richGrid") -> 1 shl 3
        key == "continuationItemRenderer" -> 1 shl 4
        key == "buttonRenderer" -> 1 shl 5
        key.contains("loadMore", ignoreCase = true) -> 1 shl 6
        key == "contents" -> 1 shl 7
        key.contains("shelf", ignoreCase = true) -> 1 shl 8
        key.contains("reel", ignoreCase = true) -> 1 shl 9
        key.contains("engagementPanel", ignoreCase = true) -> 1 shl 10
        else -> 0
    }

    private fun continuationCandidateScore(mask: Int): Int {
        var score = 0
        if ((mask and (1 shl 0)) != 0) score += 120
        if ((mask and (1 shl 1)) != 0) score += 120
        if ((mask and (1 shl 2)) != 0) score += 110
        if ((mask and (1 shl 3)) != 0) score += 100
        if ((mask and (1 shl 4)) != 0) score += 90
        if ((mask and (1 shl 5)) != 0) score += 60
        if ((mask and (1 shl 6)) != 0) score += 50
        if ((mask and (1 shl 7)) != 0) score += 20
        if ((mask and (1 shl 8)) != 0) score -= 25
        if ((mask and (1 shl 9)) != 0) score -= 25
        if ((mask and (1 shl 10)) != 0) score -= 50
        return score
    }

    private fun isExcludedContinuationKey(key: String): Boolean = when (key) {
        "header",
        "feedFilterChipBarRenderer",
        "chipCloudRenderer",
        "relatedChipCloudRenderer",
        "chipCloudChipRenderer",
        "chipViewModel",
        "chipCloud" -> true
        else -> false
    }

    private fun preferGenericCandidate(
        current: ContinuationCandidate?,
        candidate: ContinuationCandidate?
    ): ContinuationCandidate? {
        if (candidate == null) return current
        if (current == null) return candidate
        return when {
            candidate.score > current.score -> candidate
            candidate.score < current.score -> current
            candidate.depth > current.depth -> candidate
            else -> current
        }
    }

    private fun extractContinuationRendererToken(renderer: Map<*, *>?): String? {
        if (renderer == null) return null

        val endpoint = renderer["continuationEndpoint"] as? Map<*, *>
        if (endpoint != null) {
            val token = (endpoint["continuationCommand"] as? Map<*, *>)?.get("token") as? String
                ?: (endpoint["browseContinuationEndpoint"] as? Map<*, *>)?.get("token") as? String
                ?: (endpoint["searchContinuationEndpoint"] as? Map<*, *>)?.get("token") as? String
                ?: (endpoint["command"] as? Map<*, *>)?.get("token") as? String
                ?: endpoint["token"] as? String
            if (!token.isNullOrBlank()) return token
        }

        return (renderer["continuationCommand"] as? Map<*, *>)?.get("token") as? String
            ?: (renderer["browseContinuationEndpoint"] as? Map<*, *>)?.get("token") as? String
            ?: (renderer["searchContinuationEndpoint"] as? Map<*, *>)?.get("token") as? String
            ?: renderer["token"] as? String
    }

    private data class FallbackAccumulator(
        var recursiveToken: String? = null,
        var genericCandidate: ContinuationCandidate? = null
    )

    private val recursiveContinuationDataKeys = setOf(
        "nextContinuationData",
        "reloadContinuationData",
        "timedContinuationData",
        "invalidationContinuationData"
    )

    private val genericContinuationContainerKeys = setOf(
        "continuationCommand",
        "browseContinuationEndpoint",
        "searchContinuationEndpoint",
        "command"
    )

    /**
     * Streaming tier-2/3 scanner. No JSON subtree is materialized here.
     *
     * Priority is identical to the legacy walk:
     *   recursive continuationItemRenderer / *ContinuationData
     *   -> best-scoring generic continuation command.
     */
    private fun streamScanFallbackNode(
        parser: com.fasterxml.jackson.core.JsonParser,
        accumulator: FallbackAccumulator,
        pathMask: Int = 0,
        depth: Int = 0,
        containerKey: String? = null,
        inContinuationRenderer: Boolean = false
    ) {
        if (depth > 48 || !accumulator.recursiveToken.isNullOrBlank()) {
            parser.skipChildren()
            return
        }

        when (parser.currentToken) {
            JsonToken.START_ARRAY -> {
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    if (!accumulator.recursiveToken.isNullOrBlank()) {
                        parser.skipChildren()
                        continue
                    }
                    streamScanFallbackNode(
                        parser,
                        accumulator,
                        pathMask,
                        depth + 1,
                        containerKey,
                        inContinuationRenderer
                    )
                }
            }

            JsonToken.START_OBJECT -> {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (!accumulator.recursiveToken.isNullOrBlank()) {
                        parser.skipChildren()
                        continue
                    }
                    if (parser.currentToken != JsonToken.FIELD_NAME) {
                        parser.skipChildren()
                        continue
                    }

                    val field = parser.currentName
                    parser.nextToken()
                    if (isExcludedContinuationKey(field)) {
                        parser.skipChildren()
                        continue
                    }

                    val nextMask = pathMask or continuationPathFlag(field)
                    val nextInContinuationRenderer =
                        inContinuationRenderer || field == "continuationItemRenderer"

                    if (field == "token" &&
                        parser.currentToken == JsonToken.VALUE_STRING &&
                        nextInContinuationRenderer
                    ) {
                        val parentIsAllowed = containerKey == "continuationItemRenderer" ||
                            containerKey == "continuationEndpoint" ||
                            (containerKey != null && containerKey in genericContinuationContainerKeys)
                        if (parentIsAllowed) {
                            val token = parser.valueAsString
                            if (!token.isNullOrBlank()) {
                                accumulator.recursiveToken = token
                                accumulator.genericCandidate = null
                                continue
                            }
                        }
                    }

                    if ((field == "continuation" || field == "token") &&
                        parser.currentToken == JsonToken.VALUE_STRING &&
                        containerKey != null && containerKey in recursiveContinuationDataKeys
                    ) {
                        val token = parser.valueAsString
                        if (!token.isNullOrBlank()) {
                            accumulator.recursiveToken = token
                            accumulator.genericCandidate = null
                            continue
                        }
                    }

                    if (field == "token" &&
                        parser.currentToken == JsonToken.VALUE_STRING &&
                        containerKey != null && containerKey in genericContinuationContainerKeys &&
                        accumulator.recursiveToken.isNullOrBlank()
                    ) {
                        val token = parser.valueAsString
                        if (!token.isNullOrBlank()) {
                            val candidate = ContinuationCandidate(
                                token = token,
                                score = continuationCandidateScore(pathMask),
                                depth = depth
                            )
                            accumulator.genericCandidate =
                                preferGenericCandidate(accumulator.genericCandidate, candidate)
                        }
                    }

                    if (parser.currentToken == JsonToken.START_OBJECT ||
                        parser.currentToken == JsonToken.START_ARRAY
                    ) {
                        streamScanFallbackNode(
                            parser,
                            accumulator,
                            nextMask,
                            depth + 1,
                            field,
                            nextInContinuationRenderer
                        )
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * Tier 2/3 pass. Invoked only if pass 1 found no authoritative page-level cursor.
     * This pass creates no renderer Map/List objects and never materializes contents branches.
     */
    private fun streamFindFallbackContinuation(body: String): ContinuationFallbackResult {
        val accumulator = FallbackAccumulator()
        try {
            mapper.factory.createParser(body).use { parser ->
                if (parser.nextToken() != JsonToken.START_OBJECT) return@use
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (!accumulator.recursiveToken.isNullOrBlank()) break
                    if (parser.currentToken != JsonToken.FIELD_NAME) {
                        parser.skipChildren()
                        continue
                    }

                    val field = parser.currentName
                    parser.nextToken()
                    if (isExcludedContinuationKey(field)) {
                        parser.skipChildren()
                        continue
                    }

                    if (parser.currentToken == JsonToken.START_OBJECT ||
                        parser.currentToken == JsonToken.START_ARRAY
                    ) {
                        streamScanFallbackNode(
                            parser = parser,
                            accumulator = accumulator,
                            pathMask = continuationPathFlag(field),
                            depth = 1,
                            containerKey = field,
                            inContinuationRenderer = field == "continuationItemRenderer"
                        )
                    }
                }
            }
        } catch (_: Exception) {
            return ContinuationFallbackResult()
        }

        return ContinuationFallbackResult(
            recursiveToken = accumulator.recursiveToken,
            genericCandidate = if (accumulator.recursiveToken.isNullOrBlank()) {
                accumulator.genericCandidate
            } else {
                null
            }
        )
    }

    private data class StreamingChipState(
        val metadataLocale: String,
        val results: MutableList<SearchResponse> = mutableListOf(),
        val seenIds: MutableSet<String> = mutableSetOf(),
        var pageLevelNextToken: String? = null,
        var processedAny: Boolean = false
    )

    private val chipResultRendererKeys = setOf(
        "videoRenderer",
        "compactVideoRenderer",
        "gridVideoRenderer",
        "playlistVideoRenderer",
        "playlistPanelVideoRenderer",
        "richItemRenderer",
        "reelItemRenderer",
        "shortsLockupViewModel",
        "lockupViewModel",
        "channelRenderer"
    )

    private fun processStreamedRenderer(
        field: String,
        parser: com.fasterxml.jackson.core.JsonParser,
        state: StreamingChipState
    ) {
        val rendererValue = mapper.readValue(parser, Any::class.java) ?: return
        state.processedAny = true
        if (rendererValue is Map<*, *>) {
            val result = collectFromRenderer(
                rendererValue, state.seenIds, isSearch = false, rendererField = field, metadataLocale = state.metadataLocale
            )
            if (result != null) {
                state.results.add(result)
                return
            }
            // A synthetic wrapper would recurse into its renderer after a miss.
            processRecursive(rendererValue, state.results, state.seenIds, false, depth = 1, metadataLocale = state.metadataLocale)
        } else {
            processRecursive(mapOf(field to rendererValue), state.results, state.seenIds, false, metadataLocale = state.metadataLocale)
        }
    }

    private fun streamContinuationRendererToken(
        parser: com.fasterxml.jackson.core.JsonParser
    ): String? {
        if (parser.currentToken != JsonToken.START_OBJECT) {
            parser.skipChildren()
            return null
        }

        var bestToken: String? = null
        var bestPriority = Int.MAX_VALUE

        fun priorityFor(containerKey: String?): Int = when (containerKey) {
            "continuationCommand" -> 1
            "browseContinuationEndpoint" -> 2
            "searchContinuationEndpoint" -> 3
            "command" -> 4
            "continuationEndpoint" -> 5
            null -> 6 // defensive renderer-level token
            else -> Int.MAX_VALUE
        }

        fun walkObject(containerKey: String?, depth: Int) {
            if (depth > 10 || parser.currentToken != JsonToken.START_OBJECT) {
                parser.skipChildren()
                return
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken != JsonToken.FIELD_NAME) {
                    parser.skipChildren()
                    continue
                }
                val field = parser.currentName
                parser.nextToken()

                if (field == "token" && parser.currentToken == JsonToken.VALUE_STRING) {
                    val token = parser.valueAsString
                    val priority = priorityFor(containerKey)
                    if (!token.isNullOrBlank() && priority < bestPriority) {
                        bestToken = token
                        bestPriority = priority
                    }
                } else if (parser.currentToken == JsonToken.START_OBJECT) {
                    val shouldDescend = field == "continuationEndpoint" ||
                        field in genericContinuationContainerKeys
                    if (shouldDescend) walkObject(field, depth + 1) else parser.skipChildren()
                } else {
                    parser.skipChildren()
                }
            }
        }

        walkObject(null, 0)
        return bestToken
    }

    private fun streamResultTree(
        parser: com.fasterxml.jackson.core.JsonParser,
        state: StreamingChipState,
        depth: Int = 0
    ) {
        if (depth > 48) {
            parser.skipChildren()
            return
        }

        when (parser.currentToken) {
            JsonToken.START_ARRAY -> {
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    streamResultTree(parser, state, depth + 1)
                }
            }

            JsonToken.START_OBJECT -> {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken != JsonToken.FIELD_NAME) {
                        parser.skipChildren()
                        continue
                    }

                    val field = parser.currentName
                    parser.nextToken()
                    when {
                        field == "continuationItems" &&
                            parser.currentToken == JsonToken.START_ARRAY ->
                            streamContinuationItems(parser, state)

                        field in chipResultRendererKeys ->
                            processStreamedRenderer(field, parser, state)

                        parser.currentToken == JsonToken.START_OBJECT ||
                            parser.currentToken == JsonToken.START_ARRAY ->
                            streamResultTree(parser, state, depth + 1)

                        else -> Unit
                    }
                }
            }

            else -> Unit
        }
    }

    private fun streamContinuationItems(
        parser: com.fasterxml.jackson.core.JsonParser,
        state: StreamingChipState
    ) {
        if (parser.currentToken != JsonToken.START_ARRAY) {
            parser.skipChildren()
            return
        }

        var pageTokenInThisItems: String? = null
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken != JsonToken.START_OBJECT) {
                streamResultTree(parser, state, 1)
                continue
            }

            state.processedAny = true
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken != JsonToken.FIELD_NAME) {
                    parser.skipChildren()
                    continue
                }

                val field = parser.currentName
                parser.nextToken()
                when {
                    field == "continuationItemRenderer" -> {
                        val pageToken = streamContinuationRendererToken(parser)
                        if (!pageToken.isNullOrBlank()) {
                            pageTokenInThisItems = pageToken
                        }
                    }

                    field in chipResultRendererKeys ->
                        processStreamedRenderer(field, parser, state)

                    parser.currentToken == JsonToken.START_OBJECT ||
                        parser.currentToken == JsonToken.START_ARRAY ->
                        streamResultTree(parser, state, 1)

                    else -> Unit
                }
            }
        }

        if (state.pageLevelNextToken.isNullOrBlank() && !pageTokenInThisItems.isNullOrBlank()) {
            state.pageLevelNextToken = pageTokenInThisItems
        }
    }

    private fun streamContinuationCommand(
        parser: com.fasterxml.jackson.core.JsonParser,
        state: StreamingChipState
    ) {
        if (parser.currentToken != JsonToken.START_OBJECT) {
            parser.skipChildren()
            return
        }

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken != JsonToken.FIELD_NAME) {
                parser.skipChildren()
                continue
            }

            val field = parser.currentName
            parser.nextToken()
            if (field == "continuationItems") {
                streamContinuationItems(parser, state)
            } else if (parser.currentToken == JsonToken.START_OBJECT ||
                parser.currentToken == JsonToken.START_ARRAY
            ) {
                streamResultTree(parser, state, 1)
            }
        }
    }

    private fun streamActionArray(
        parser: com.fasterxml.jackson.core.JsonParser,
        state: StreamingChipState
    ) {
        if (parser.currentToken != JsonToken.START_ARRAY) {
            parser.skipChildren()
            return
        }

        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken != JsonToken.START_OBJECT) {
                parser.skipChildren()
                continue
            }

            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken != JsonToken.FIELD_NAME) {
                    parser.skipChildren()
                    continue
                }

                val field = parser.currentName
                parser.nextToken()
                when (field) {
                    "appendContinuationItemsAction",
                    "reloadContinuationItemsCommand" ->
                        streamContinuationCommand(parser, state)

                    else -> {
                        if (parser.currentToken == JsonToken.START_OBJECT ||
                            parser.currentToken == JsonToken.START_ARRAY
                        ) {
                            streamResultTree(parser, state, 1)
                        } else {
                            parser.skipChildren()
                        }
                    }
                }
            }
        }
    }

    private fun streamProcessChipResponse(body: String, metadataLocale: String): ProcessedChipPayload? {
        return try {
            val state = StreamingChipState(metadataLocale)
            mapper.factory.createParser(body).use { parser ->
                if (parser.nextToken() != JsonToken.START_OBJECT) return@use null

                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken != JsonToken.FIELD_NAME) {
                        parser.skipChildren()
                        continue
                    }

                    val field = parser.currentName
                    parser.nextToken()
                    when (field) {
                        "onResponseReceivedActions",
                        "onResponseReceivedEndpoints",
                        "onResponseReceivedCommands" ->
                            streamActionArray(parser, state)

                        "continuationContents", "contents" ->
                            streamResultTree(parser, state)

                        else -> {
                            if (parser.currentToken == JsonToken.START_OBJECT ||
                                parser.currentToken == JsonToken.START_ARRAY
                            ) {
                                streamResultTree(parser, state)
                            } else {
                                parser.skipChildren()
                            }
                        }
                    }
                }
            }

            if (!state.processedAny) return null

            var nextToken = state.pageLevelNextToken
            if (nextToken.isNullOrBlank()) {
                val fallback = streamFindFallbackContinuation(body)
                if (!fallback.recursiveToken.isNullOrBlank()) {
                    nextToken = fallback.recursiveToken
                } else if (fallback.genericCandidate != null) {
                    nextToken = fallback.genericCandidate.token
                }
            }

            ProcessedChipPayload(state.results, nextToken)
        } catch (e: Exception) {
            Log.e(
                "YoutubeUtils",
                "[CHIP] STREAM_PARSE_FAILED ${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    private suspend fun fetchAndParseChipPayload(
        bootstrap: ChipBootstrapSnapshot,
        token: String,
        requestKey: String,
        page: Int
    ): ProcessedChipPayload? {
        val apiUrl = "$mainUrl/youtubei/v1/browse?key=${bootstrap.apiKey}"
        val clientContext = linkedMapOf<String, Any>(
            "clientName" to "WEB",
            "clientVersion" to bootstrap.clientVersion,
            "hl" to bootstrap.locale.language,
            "gl" to bootstrap.locale.country,
            "platform" to "DESKTOP"
        )
        if (!bootstrap.visitorData.isNullOrBlank()) {
            clientContext["visitorData"] = bootstrap.visitorData
        }
        val payload = mapOf(
            "context" to mapOf("client" to clientContext),
            "continuation" to token
        )
        val headers = mapOf(
            "Origin" to mainUrl,
            "Referer" to mainUrl,
            "Cache-Control" to "no-cache",
            "Pragma" to "no-cache",
            "X-Youtube-Client-Name" to "WEB",
            "X-Youtube-Client-Version" to bootstrap.clientVersion
        )

        var body = run {
            val rawResponse = app.post(
                apiUrl,
                json = payload,
                headers = headers,
                interceptor = YouTubeInterceptor(this, bootstrap.locale)
            )
            currentCoroutineContext().ensureActive()
            rawResponse.textLarge
        }
        currentCoroutineContext().ensureActive()
        if (body.isBlank()) return null

        val processed = streamProcessChipResponse(body, bootstrap.locale.key)
        body = ""
        if (processed == null) {
            currentCoroutineContext().ensureActive()
            Log.e("YoutubeUtils", "[CHIP] JSON_PARSE_FAILED key=$requestKey page=$page")
            return null
        }
        return processed
    }

    private suspend fun executeChipBrowseAndProcess(
        bootstrap: ChipBootstrapSnapshot,
        token: String,
        requestKey: String,
        page: Int
    ): ProcessedChipPayload? {
        currentCoroutineContext().ensureActive()
        return youtubePayloadSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            fetchAndParseChipPayload(bootstrap, token, requestKey, page)
        }
    }

    private suspend fun awaitStartupDirectRequestSettle() {
        val now = System.currentTimeMillis()
        val firstAt = synchronized(startupGateLock) {
            if (startupFirstDirectRequestAtMs == 0L) {
                startupFirstDirectRequestAtMs = now
            }
            startupFirstDirectRequestAtMs
        }
        val remaining = STARTUP_DIRECT_REQUEST_SETTLE_MS - (now - firstAt)
        if (remaining > 0L) {
            delay(remaining)
            currentCoroutineContext().ensureActive()
        }
    }

    private fun mergeAndSaveChips(newChips: List<CachedChip>, locale: Loc.RequestLocale) {
        val prefs = appPrefs ?: return
        val key = YoutubeSectionStore.regionalChipsKey(locale)
        val existingJson = prefs.getString(key, "[]") ?: "[]"
        val existingChips = runCatching {
            mapper.readValue<List<CachedChip>>(existingJson)
        }.getOrDefault(emptyList())

        val merged = LinkedHashMap<String, CachedChip>()
        existingChips.forEach { merged[it.name] = it }
        newChips.forEach { merged[it.name] = it }
        runCatching {
            val json = mapper.writeValueAsString(merged.values.toList())
            // The original per-language catalog remains available for saved section layouts.
            val layoutKey = YoutubeSectionStore.chipsKey(locale.language)
            val layoutChips = runCatching {
                mapper.readValue<List<CachedChip>>(prefs.getString(layoutKey, "[]") ?: "[]")
            }.getOrDefault(emptyList()).associateByTo(LinkedHashMap()) { it.name }
            merged.forEach { (name, chip) -> layoutChips[name] = chip }
            prefs.edit().putString(key, json)
                .putString(layoutKey, mapper.writeValueAsString(layoutChips.values.toList())).apply()
        }.onFailure { logError(it) }
    }

    private fun extractDurationFromOverlays(obj: Any?): String {
        if (obj == null) return ""
        if (obj is Map<*, *>) {
            val timeRenderer = obj.getMapKey("thumbnailOverlayTimeStatusRenderer")
            if (timeRenderer != null && timeRenderer.getString("style").let { it.isNullOrBlank() || it == "DEFAULT" }) {
                val text = getText(timeRenderer.getMapKey("text"))
                val match = DURATION_REGEX.find(text)
                if (match != null) return match.value
            }

            val badgeRenderer = obj.getMapKey("thumbnailBadgeViewModel")
            if (badgeRenderer != null && badgeRenderer.getString("badgeStyle").orEmpty().let { !it.contains("LIVE") && !it.contains("UPCOMING") }) {
                val text = getText(badgeRenderer.getString("text"))
                val match = DURATION_REGEX.find(text)
                if (match != null) return match.value
            }

            val contentImage = obj.getMapKey("contentImage")
            if (contentImage != null) {
                val d = extractDurationFromOverlays(contentImage)
                if (d.isNotBlank()) return d
            }
            
            val collectionThumbnail = obj.getMapKey("collectionThumbnailViewModel")
            if (collectionThumbnail != null) {
                val d = extractDurationFromOverlays(collectionThumbnail)
                if (d.isNotBlank()) return d
            }

            val primaryThumbnail = obj.getMapKey("primaryThumbnail")
            if (primaryThumbnail != null) {
                val d = extractDurationFromOverlays(primaryThumbnail)
                if (d.isNotBlank()) return d
            }

            val thumbnailViewModel = obj.getMapKey("thumbnailViewModel")
            if (thumbnailViewModel != null) {
                val d = extractDurationFromOverlays(thumbnailViewModel)
                if (d.isNotBlank()) return d
            }

            val overlays = obj.getListKey("overlays") ?: YoutubeUtils.getListKeyFromAny(obj, "overlays") as? List<*>
            if (overlays != null) {
                for (overlay in overlays) {
                    val d = extractDurationFromOverlays(overlay)
                    if (d.isNotBlank()) return d
                }
            }

            val thumbnailOverlays = obj.getListKey("thumbnailOverlays") ?: YoutubeUtils.getListKeyFromAny(obj, "thumbnailOverlays") as? List<*>
            if (thumbnailOverlays != null) {
                for (overlay in thumbnailOverlays) {
                    val d = extractDurationFromOverlays(overlay)
                    if (d.isNotBlank()) return d
                }
            }
            
            val badges = obj.getListKey("badges") ?: YoutubeUtils.getListKeyFromAny(obj, "badges") as? List<*>
            if (badges != null) {
                for (badge in badges) {
                    val d = extractDurationFromOverlays(badge)
                    if (d.isNotBlank()) return d
                }
            }
            
            val thumbnailBottomOverlay = obj.getMapKey("thumbnailBottomOverlayViewModel")
            if (thumbnailBottomOverlay != null) {
                val d = extractDurationFromOverlays(thumbnailBottomOverlay)
                if (d.isNotBlank()) return d
            }
        } else if (obj is List<*>) {
            for (item in obj) {
                val d = extractDurationFromOverlays(item)
                if (d.isNotBlank()) return d
            }
        }
        return ""
    }

    private fun getEpisodeMetaString(videoData: Map<*, *>?): String = getCardMetadata(videoData).description()

    private fun getCardMetadata(videoData: Map<*, *>?): CardMetadata {
        if (videoData == null) return CardMetadata()
        
        var duration = ""
        val lengthText = getText(videoData.getMapKey("lengthText"))
        if (lengthText.isNotBlank()) {
            duration = DURATION_REGEX.find(lengthText)?.value ?: ""
        }

        if (duration.isBlank()) {
            duration = extractDurationFromOverlays(videoData)
        }

        var channel = getText(videoData.getMapKey("longBylineText"))
            .ifBlank { getText(videoData.getMapKey("shortBylineText")) }
            .ifBlank { getText(videoData.getMapKey("ownerText")) }

        var views = ""
        var date = ""

        val shortViewCountText = getText(videoData.getMapKey("shortViewCountText"))
        val viewCountText = getText(videoData.getMapKey("viewCountText"))
        val publishedTimeText = getText(videoData.getMapKey("publishedTimeText"))
        val videoInfo = getText(videoData.getMapKey("videoInfo"))

        var rawViews = shortViewCountText.ifBlank { viewCountText }
        date = publishedTimeText

        if (rawViews.isBlank() && videoInfo.isNotBlank()) {
            val parts = videoInfo.split("•", "·").map { it.trim() }
            if (parts.isNotEmpty()) rawViews = parts[0]
            if (parts.size > 1 && date.isBlank()) date = parts[1]
        }

        if (rawViews.isNotBlank()) {
            views = rawViews
        }

        if (views.isBlank() || date.isBlank()) {
            val rows = videoData.getMapKey("metadata")?.getMapKey("lockupMetadataViewModel")?.getMapKey("metadata")?.getMapKey("contentMetadataViewModel")?.getListKey("metadataRows")
            if (rows != null && rows.isNotEmpty()) {
                if (rows.size == 1) {
                    val singleRow = rows.getOrNull(0)
                    if (singleRow != null) {
                        val parts = singleRow.getListKey("metadataParts") ?: YoutubeUtils.getListKeyFromAny(singleRow, "metadataParts") as? List<*>
                        val firstPart = parts?.getOrNull(0) as? Map<*, *>
                        if (firstPart != null) {
                            val rawViews = getText(firstPart.getMapKey("text") ?: firstPart["text"])
                            if (rawViews.isNotBlank() && rawViews != duration) {
                                views = rawViews
                            }
                        }
                        val secondPart = parts?.getOrNull(1) as? Map<*, *>
                        if (secondPart != null) {
                            val rawDate = getText(secondPart.getMapKey("text") ?: secondPart["text"])
                            if (rawDate.isNotBlank() && rawDate != duration) {
                                date = rawDate
                            }
                        }
                    }
                } else {
                    rows.forEachIndexed { index, row ->
                        val parts = row.getListKey("metadataParts") ?: YoutubeUtils.getListKeyFromAny(row, "metadataParts") as? List<*>
                        parts?.forEachIndexed { pIndex, part ->
                            if (part is Map<*, *>) {
                                val t = getText(part.getMapKey("text"))
                                if (t.isNotBlank() && t != duration && t != channel) {
                                    if (index == 0) {
                                        channel = t
                                    } else if (index == 1) {
                                        if (pIndex == 0) {
                                            views = t
                                        } else {
                                            date = t
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val cleanDur = duration.stripWhitespace()
        val cleanViews = views.stripWhitespace()
        val cleanDate = date.stripWhitespace()
        val cleanChannel = channel.stripWhitespace()

        return CardMetadata(cleanDur, cleanViews.takeUnless { it == "N/A" }.orEmpty(), cleanDate, cleanChannel)
    }

    /** Modern Shorts exposes localized view count and optional age in secondRow.
     * Older responses expose secondaryText. Never infer a date or channel from a title.
     */
    private fun getShortCardMetadata(shorts: Map<*, *>, fallback: CardMetadata = CardMetadata()): CardMetadata {
        val overlay = shorts.getMapKey("overlayMetadata")
        val parts = overlay?.getMapKey("secondRow")?.getListKey("metadataParts").orEmpty()
        val first = getText(parts.getOrNull(0)?.getMapKey("text"))
        val second = getText(parts.getOrNull(1)?.getMapKey("text"))
        val accessible = shorts.getString("accessibilityText").orEmpty()
        val suppliedTitle = getText(overlay?.getMapKey("primaryText")).ifBlank { getText(shorts.getMapKey("headline")) }
        val accessibleMeta = if (suppliedTitle.isNotBlank() && accessible.startsWith("$suppliedTitle, "))
            accessible.removePrefix("$suppliedTitle, ").substringBeforeLast(" - ").replace(", ", " · ") else ""
        val value = first.ifBlank { getText(overlay?.getMapKey("secondaryText")) }
            .ifBlank { getText(shorts.getMapKey("viewCountText")) }.ifBlank { accessibleMeta }
        val split = value.split('·', '•', limit = 2)
        val direct = getCardMetadata(shorts)
        val views = split.firstOrNull().orEmpty().stripWhitespace().ifBlank { direct.views }.ifBlank { fallback.views }.takeUnless { it == "N/A" }.orEmpty()
        val date = second.stripWhitespace().ifBlank { split.getOrNull(1).orEmpty().stripWhitespace() }.ifBlank { direct.date }.ifBlank { fallback.date }
        return CardMetadata(direct.duration.ifBlank { fallback.duration }, views, date, direct.channel.ifBlank { fallback.channel })
    }

    private fun membershipTitle(title: String, label: String?): String =
        if (label.isNullOrBlank()) title else "[$label] $title"
    
    private fun Map<*, *>.getMapKey(key: String): Map<*, *>? {
        return this[key] as? Map<*, *>
    }

    private fun Map<*, *>.getListKey(key: String): List<Map<*, *>>? {
        return this[key] as? List<Map<*, *>>
    }

    private fun Map<*, *>.getString(key: String): String? {
        val value = this[key] ?: return null
        return if (value is String) value else value.toString()
    }

    private fun getText(obj: Any?): String {
        if (obj == null) return ""
        if (obj is String) return obj
        if (obj is Map<*, *>) {
            obj.getString("simpleText")?.let { return it }
            obj.getString("text")?.let { return it }
            obj.getString("content")?.let { return it }
            obj.getString("label")?.let { return it }
            val runs = obj.getListKey("runs") ?: YoutubeUtils.getListKeyFromAny(obj, "runs")
            if (runs != null) {
                val result = StringBuilder()
                for (run in runs) {
                    when (run) {
                        is String -> result.append(run)
                        is Map<*, *> -> result.append((run["text"] as? String)
                            ?: run.getString("simpleText") ?: "")
                    }
                }
                return result.toString()
            }
        }
        return ""
    }

    private fun getMembershipLabel(data: Map<*, *>?): String? {
        if (data == null) return null
        return findMembersBadgeRecursive(data)
    }

    private fun findMembersBadgeRecursive(obj: Any?, depth: Int = 0): String? {
        if (obj == null || depth > 20) return null

        if (obj is Map<*, *>) {
            val style = obj["badgeStyle"] as? String
                ?: obj["style"] as? String
                ?: (obj["metadataBadgeRenderer"] as? Map<*, *>)?.get("style") as? String
                ?: (obj["metadataBadgeViewModel"] as? Map<*, *>)?.get("badgeStyle") as? String
                ?: (obj["badgeViewModel"] as? Map<*, *>)?.get("badgeStyle") as? String

            val iconType = (obj["icon"] as? Map<*, *>)?.get("iconType") as? String
                ?: obj["iconType"] as? String
                ?: obj["iconName"] as? String
                ?: (obj["metadataBadgeRenderer"] as? Map<*, *>)?.getMapKey("icon")?.get("iconType") as? String

            val isMembersBadge = style == "BADGE_MEMBERS_ONLY" ||
                    style == "BADGE_STYLE_TYPE_MEMBERS_ONLY" ||
                    style?.contains("MEMBERS_ONLY", ignoreCase = true) == true ||
                    iconType == "MEMBERS_ONLY" ||
                    iconType?.contains("MEMBERS", ignoreCase = true) == true

            if (isMembersBadge) {
                var label = getText(obj["badgeText"])
                if (label.isBlank()) label = getText(obj["label"])
                if (label.isBlank()) label = getText(obj["text"])
                if (label.isBlank()) label = getText(obj["tooltip"])
                if (label.isBlank()) label = getText(obj["accessibilityData"])
                if (label.isBlank()) label = getText(obj["accessibility"])

                if (label.isNotBlank()) {
                    return label
                }
            }

            for (value in obj.values) {
                if (value is Map<*, *> || value is List<*>) {
                    val found = findMembersBadgeRecursive(value, depth + 1)
                    if (found != null) return found
                }
            }
        } else if (obj is List<*>) {
            for (item in obj) {
                if (item is Map<*, *> || item is List<*>) {
                    val found = findMembersBadgeRecursive(item, depth + 1)
                    if (found != null) return found
                }
            }
        }

        return null
    }

    private fun extractLockupMetadata(lockup: Map<*, *>) : Triple<String, String, String> {
        var channel = ""
        var views = ""
        var date = ""

        try {
            val rows = lockup.getMapKey("metadata")
                ?.getMapKey("lockupMetadataViewModel")
                ?.getMapKey("metadata")
                ?.getMapKey("contentMetadataViewModel")
                ?.getListKey("metadataRows")

            if (rows != null && rows.isNotEmpty()) {
                if (rows.size == 1) {
                    val singleRow = rows.getOrNull(0)
                    if (singleRow != null) {
                        val parts = singleRow.getListKey("metadataParts")
                            ?: YoutubeUtils.getListKeyFromAny(singleRow, "metadataParts") as? List<*>
                        
                        val firstPart = parts?.getOrNull(0) as? Map<*, *>
                        if (firstPart != null) {
                            val rawViews = getText(firstPart.getMapKey("text") ?: firstPart["text"])
                            if (rawViews.isNotBlank()) {
                                views = rawViews
                            }
                        }
                        
                        val secondPart = parts?.getOrNull(1) as? Map<*, *>
                        if (secondPart != null) {
                            date = getText(secondPart.getMapKey("text") ?: secondPart["text"])
                        }
                    }
                } else {
                    val firstRow = rows.getOrNull(0)
                    if (firstRow != null) {
                        val parts = firstRow.getListKey("metadataParts")
                            ?: YoutubeUtils.getListKeyFromAny(firstRow, "metadataParts") as? List<*>
                        val firstPart = parts?.getOrNull(0) as? Map<*, *>
                        if (firstPart != null) {
                            channel = getText(firstPart.getMapKey("text") ?: firstPart["text"])
                        }
                    }

                    val secondRow = rows.getOrNull(1)
                    if (secondRow != null) {
                        val parts = secondRow.getListKey("metadataParts")
                            ?: YoutubeUtils.getListKeyFromAny(secondRow, "metadataParts") as? List<*>
                        
                        val firstPart = parts?.getOrNull(0) as? Map<*, *>
                        if (firstPart != null) {
                            val rawViews = getText(firstPart.getMapKey("text") ?: firstPart["text"])
                            if (rawViews.isNotBlank()) {
                                views = rawViews
                            }
                        }
                        
                        val secondPart = parts?.getOrNull(1) as? Map<*, *>
                        if (secondPart != null) {
                            date = getText(secondPart.getMapKey("text") ?: secondPart["text"])
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (views.isEmpty() || views == "N/A") {
            val direct = getText(
                lockup.getMapKey("metadata")?.getMapKey("lockupMetadataViewModel")
                    ?.getMapKey("viewCount")
            )
            if (direct.isNotBlank()) {
                views = direct
            }
        }

        return Triple(channel, views, date)
    }

    /** Inspect the nested JSON without constructing Map.toString() output. */
    private fun containsReelWatchEndpoint(value: Any?): Boolean = when (value) {
        is Map<*, *> -> value.any { (key, nested) ->
            (key is String && key.contains("reelWatchEndpoint")) ||
                containsReelWatchEndpoint(nested)
        }
        is Collection<*> -> value.any { containsReelWatchEndpoint(it) }
        is String -> value.contains("reelWatchEndpoint")
        else -> false
    }

    private fun newMetadataCard(title: String, url: String, poster: String?, metadata: CardMetadata?, locale: String): SearchResponse =
        newMovieSearchResponse(title, url.toCharArray().concatToString(), TvType.Movie) {
            posterUrl = poster
        }.also { card -> metadata?.let { bindCardMetadata(card.url, it, locale, true) } }

    private fun collectFromRenderer(
        renderer: Map<*, *>?,
        seenIds: MutableSet<String>,
        playlistId: String? = null,
        isSearch: Boolean,
        rendererField: String? = null,
        recordShorts: Boolean = true,
        channelHint: String? = null,
        metadataLocale: String = cardMetadataLocale.orEmpty()
    ): SearchResponse? {
        if (renderer == null) return null

        val videoData = when (rendererField) {
            "videoRenderer", "compactVideoRenderer", "gridVideoRenderer",
            "playlistVideoRenderer", "playlistPanelVideoRenderer" -> renderer
            else -> renderer.getMapKey("videoRenderer")
                ?: renderer.getMapKey("compactVideoRenderer")
                ?: renderer.getMapKey("gridVideoRenderer")
                ?: renderer.getMapKey("playlistVideoRenderer")
                ?: renderer.getMapKey("playlistPanelVideoRenderer")
        }

        if (videoData != null) {
            val videoId = videoData.getString("videoId")
            if (!videoId.isNullOrBlank() && seenIds.add(videoId)) {
                
                val meta = getCardMetadata(videoData)
                val title = getText(videoData.getMapKey("title")) ?: "Video"
                val channel = getText(videoData.getMapKey("ownerText"))
                    .ifBlank { meta.channel }.ifBlank { channelHint.orEmpty() }
                val membershipLabel = getMembershipLabel(videoData) ?: getMembershipLabel(renderer)
                val finalTitle = membershipTitle(title, membershipLabel)

                var poster = YoutubeUtils.getBestThumbnail(videoData.getMapKey("thumbnail"))
                if (poster.isNullOrBlank()) poster = YoutubeUtils.buildThumbnailFromId(videoId)
                
                val watchUrl = if (!playlistId.isNullOrBlank()) {
                    "$mainUrl/watch?v=$videoId&list=$playlistId"
                } else {
                    "$mainUrl/watch?v=$videoId"
                }

                return newMetadataCard(finalTitle, watchUrl, poster, meta.copy(channel = channel), metadataLocale)
            }
            return null
        }

        val richContent = (if (rendererField == "richItemRenderer") renderer
            else renderer.getMapKey("richItemRenderer"))?.getMapKey("content")
        val shortsData = if (rendererField == "reelItemRenderer" ||
            rendererField == "shortsLockupViewModel") renderer else
            renderer.getMapKey("reelItemRenderer")
                ?: renderer.getMapKey("shortsLockupViewModel")
                ?: richContent?.getMapKey("shortsLockupViewModel")

        if (shortsData != null) {
            val onTap = shortsData.getMapKey("onTap")
            val videoId = onTap?.getMapKey("innertubeCommand")?.getMapKey("reelWatchEndpoint")
                ?.getString("videoId")
                ?: shortsData.getString("videoId")
                ?: shortsData.getString("entityId")?.replace("shorts-shelf-item-", "")

            if (!videoId.isNullOrBlank() && seenIds.add(videoId)) {
                val overlay = shortsData.getMapKey("overlayMetadata")
                val accessibilityText = shortsData.getString("accessibilityText") ?: ""

                var title = overlay?.getMapKey("primaryText")?.getString("content")
                if (title.isNullOrBlank()) title = getText(shortsData.getMapKey("headline"))
                if (title.isNullOrBlank()) title =
                    overlay?.getMapKey("primaryText")?.getString("simpleText")
                if (title.isNullOrBlank() && accessibilityText.contains(",")) title =
                    accessibilityText.substringBefore(",").trim()
                if (title.isNullOrBlank()) title = "Shorts Clip"

                val meta = getShortCardMetadata(shortsData, CardMetadata(channel = channelHint.orEmpty()))
                val membershipLabel = getMembershipLabel(shortsData) ?: getMembershipLabel(renderer)
                val labeledTitle = membershipTitle(title, membershipLabel)

                val poster = YoutubeUtils.getBestThumbnail(shortsData.getMapKey("thumbnail"))
                    ?: YoutubeUtils.getBestThumbnail(shortsData.getMapKey("thumbnailViewModel")?.getMapKey("image"))
                    ?: YoutubeUtils.getBestThumbnail(shortsData.getMapKey("contentImage")?.getMapKey("image"))
                    ?: YoutubeUtils.getShortsSearchPoster(videoId)

                val currentList = if (isSearch) searchShorts else homeShorts
                val contextTag = if (isSearch) "?ctx=search" else "?ctx=home"
                val finalUrl = "$mainUrl/shorts/$videoId$contextTag"

                val descText = meta.description()
                
                val finalTitle = if (recordShorts) {
                    val newShortEp = newEpisode(finalUrl) {
                        this.name = title
                        this.posterUrl = poster
                        this.description = descText
                    }
                    bindCardMetadata(newShortEp.data, meta, metadataLocale, false)
                    addToShortsList(currentList, newShortEp)
                    val actualIndex = synchronized(currentList) {
                        currentList.indexOfFirst { it.data == finalUrl } + 1
                    }
                    if (actualIndex > 0) currentList[actualIndex - 1].episode = actualIndex
                    val displayIndex = if (actualIndex > 0) actualIndex else currentList.size
                    "#$displayIndex [Shorts] $labeledTitle"
                } else "[Shorts] $labeledTitle"
                
                return newMetadataCard(finalTitle, finalUrl, poster, meta, metadataLocale)
            }
        }

        val lockup = if (rendererField == "lockupViewModel") renderer
            else renderer.getMapKey("lockupViewModel")
        if (lockup != null) {
            val contentType = lockup.getString("contentType") ?: ""
            if (contentType.contains("AD") || contentType.contains("SPONSORED") || contentType.contains("PROMOTED")) {
                return null
            }

            if (contentType == "LOCKUP_CONTENT_TYPE_PLAYLIST") {
                val playlistId = lockup.getString("contentId")
                if (!playlistId.isNullOrBlank() && seenIds.add(playlistId)) {
                    var title = lockup.getMapKey("metadata")?.getMapKey("lockupMetadataViewModel")
                        ?.getMapKey("title")?.getString("content") ?: "Playlist"

                    if (playlistId.startsWith("RD") || playlistId.startsWith("UL") || playlistId.startsWith("MM") || playlistId.startsWith("RDMM")) {
                        title = YoutubeUtils.cleanMixTitle(title)
                    }

                    val episodeCount =
                        lockup.getMapKey("contentImage")?.getMapKey("collectionThumbnailViewModel")
                            ?.getMapKey("primaryThumbnail")?.getMapKey("thumbnailViewModel")
                            ?.getListKey("overlays")?.firstOrNull()
                            ?.getMapKey("thumbnailOverlayBadgeViewModel")
                            ?.getListKey("thumbnailBadges")?.firstOrNull()
                            ?.getMapKey("thumbnailBadgeViewModel")?.getString("text") ?: ""
                    val poster =
                        lockup.getMapKey("contentImage")?.getMapKey("collectionThumbnailViewModel")
                            ?.getMapKey("primaryThumbnail")?.getMapKey("thumbnailViewModel")
                            ?.getMapKey("image")?.getListKey("sources")?.lastOrNull()
                            ?.getString("url")

                    val extractedUrl = YoutubeUtils.extractUrlFromLockup(lockup)
                    val targetPath = if (!extractedUrl.isNullOrBlank()) {
                        extractedUrl.removePrefix("/")
                    } else {
                        if (playlistId.startsWith("RD") || playlistId.startsWith("UL") || playlistId.startsWith("MM") || playlistId.startsWith("RDMM")) {
                            "watch?list=$playlistId"
                        } else {
                            "playlist?list=$playlistId"
                        }
                    }

                    return newTvSeriesSearchResponse(
                        if (episodeCount.isNotEmpty()) "$title ($episodeCount)" else title,
                        "$mainUrl/$targetPath",
                        TvType.TvSeries
                    ) {
                        this.posterUrl = poster
                    }
                }
            }

            val videoId = lockup.getString("contentId")
                ?: lockup.getMapKey("content")?.getString("videoId")
                ?: (lockup.getMapKey("content")?.getMapKey("videoRenderer")?.getString("videoId"))

            if (!videoId.isNullOrBlank() && seenIds.add(videoId)) {
                val title = getText(
                    lockup.getMapKey("metadata")?.getMapKey("lockupMetadataViewModel")
                        ?.getMapKey("title")
                )
                if (title.isBlank()) {
                    return null
                }
                var (channel, views, date) = extractLockupMetadata(lockup)     
                if (channel.isBlank()) {
                    val label = lockup.getMapKey("accessibility")?.getMapKey("accessibilityData")
                        ?.getString("label") ?: ""
                    val match = BY_CHANNEL_REGEX.find(label)
                    if (match != null) channel = match.groupValues[1].replace("Shorts", "").trim()
                }
                val isShorts = lockup.getMapKey("content")
                    ?.containsKey("shortsLockupViewModel") == true ||
                    containsReelWatchEndpoint(lockup)
                val finalTitle: String
                val poster: String

                val extracted = getCardMetadata(lockup)
                val nested = lockup.getMapKey("content")?.getMapKey("shortsLockupViewModel")
                val baseMeta = CardMetadata(extracted.duration.ifBlank { extractDurationFromOverlays(lockup.getMapKey("content")) }, views.ifBlank { extracted.views }, date.ifBlank { extracted.date }, channel.ifBlank { extracted.channel }.ifBlank { channelHint.orEmpty() })
                val meta = if (isShorts && nested != null) getShortCardMetadata(nested, baseMeta) else baseMeta

                val membershipLabel = getMembershipLabel(lockup) ?: getMembershipLabel(renderer)

                if (isShorts) {
                    val currentList = if (isSearch) searchShorts else homeShorts
                    val contextTag = if (isSearch) "?ctx=search" else "?ctx=home"
                    val finalUrl = "$mainUrl/shorts/$videoId$contextTag"
                    
                    poster = YoutubeUtils.getShortsSearchPoster(videoId)
                    
                    val descText = meta.description()
                    
                    finalTitle = if (recordShorts) {
                        val newShortEp2 = newEpisode(finalUrl) {
                            this.name = title
                            this.posterUrl = YoutubeUtils.getShortsEpisodeThumbnail(videoId)
                            this.description = descText
                        }
                        bindCardMetadata(newShortEp2.data, meta, metadataLocale, false)
                        addToShortsList(currentList, newShortEp2)
                        val actualIndex = synchronized(currentList) {
                            currentList.indexOfFirst { it.data == finalUrl } + 1
                        }
                        if (actualIndex > 0) currentList[actualIndex - 1].episode = actualIndex
                        val displayIndex = if (actualIndex > 0) actualIndex else currentList.size
                        "#$displayIndex [Shorts] ${membershipTitle(title, membershipLabel)}"
                    } else "[Shorts] ${membershipTitle(title, membershipLabel)}"
                    return newMetadataCard(finalTitle, finalUrl, poster, meta, metadataLocale)
                } else {
                    finalTitle = membershipTitle(title, membershipLabel)
                    poster = YoutubeUtils.getBestThumbnail(
                        lockup.getMapKey("contentImage")?.getMapKey("image")?.getListKey("sources")
                    ) ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                    return newMetadataCard(finalTitle, "$mainUrl/watch?v=$videoId", poster, meta, metadataLocale)
                }
            }
        }

        val channelData = if (rendererField == "channelRenderer") renderer
            else renderer.getMapKey("channelRenderer")
        if (channelData != null) {
            val id = channelData.getString("channelId")
            if (!id.isNullOrBlank() && seenIds.add(id)) {
                val title = getText(channelData.getMapKey("title")) ?: "Channel"
                val stats = (getText(channelData.getMapKey("videoCountText"))
                    ?: getText(channelData.getMapKey("subscriberCountText"))) ?: ""
                val poster = YoutubeUtils.getBestThumbnail(channelData.getMapKey("thumbnail"))
                return newMovieSearchResponse(
                    "$title ($stats)",
                    "$mainUrl/channel/$id",
                    TvType.Live
                ) {
                    this.posterUrl = poster
                }
            }
        }
        return null
    }

    private fun processRecursive(
        data: Any?,
        outList: MutableList<SearchResponse>,
        seenIds: MutableSet<String>,
        playlistMode: Boolean,
        isSearch: Boolean = false,
        depth: Int = 0,
        playlistId: String? = null,
        recordShorts: Boolean = true,
        channelHint: String? = null,
        metadataLocale: String = cardMetadataLocale.orEmpty()
    ) {    
        if (data == null || depth > 32) return 
        if (data is Map<*, *>) {
            val extracted = collectFromRenderer(
                data, seenIds, playlistId, isSearch, recordShorts = recordShorts, channelHint = channelHint, metadataLocale = metadataLocale
            )
            if (extracted != null) {
                if (!playlistMode || extracted.type == TvType.TvSeries) {
                    outList.add(extracted)
                }
                return
            }

            var foundContainer = false
            val keysSize = KEYS_TO_CHECK.size
            for (i in 0 until keysSize) {
                val key = KEYS_TO_CHECK[i]
                if (data.containsKey(key)) {
                    processRecursive(data[key], outList, seenIds, playlistMode, isSearch, depth + 1, playlistId, recordShorts, channelHint, metadataLocale)
                    foundContainer = true
                }
            }
            if (!foundContainer) {
                for (value in data.values) {
                    if (value is Map<*, *> || value is List<*>) {
                        processRecursive(value, outList, seenIds, playlistMode, isSearch, depth + 1, playlistId, recordShorts, channelHint, metadataLocale)
                    }
                }
            }
        } else if (data is List<*>) {
            for (item in data) {
                processRecursive(item, outList, seenIds, playlistMode, isSearch, depth + 1, playlistId, recordShorts, channelHint, metadataLocale)
            }
        }
    }

    private fun extractBalancedJson(input: String): String? {
        var braceCount = 0
        var inString = false
        var escape = false
        val len = input.length
        for (i in 0 until len) {
            val char = input[i]
            if (escape) {
                escape = false
                continue
            }
            if (char == '\\') {
                escape = true
                continue
            }
            if (char == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (char == '{') {
                    braceCount++
                } else if (char == '}') {
                    braceCount--
                    if (braceCount == 0) {
                        return input.substring(0, i + 1)
                    }
                }
            }
        }
        return null
    }

    private class StringRangeReader(
        private val source: String,
        private val start: Int,
        private val endExclusive: Int
    ) : java.io.Reader() {
        private var position = start

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (position >= endExclusive) return -1
            val count = minOf(len, endExclusive - position)
            var i = 0
            while (i < count) {
                cbuf[off + i] = source[position + i]
                i++
            }
            position += count
            return count
        }

        override fun close() = Unit
    }

    private fun findBalancedJsonEndExclusive(input: String, startIdx: Int): Int? {
        var braceCount = 0
        var inString = false
        var escape = false
        for (i in startIdx until input.length) {
            val char = input[i]
            if (escape) {
                escape = false
                continue
            }
            if (char == '\\') {
                escape = true
                continue
            }
            if (char == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (char == '{') {
                    braceCount++
                } else if (char == '}') {
                    braceCount--
                    if (braceCount == 0) return i + 1
                }
            }
        }
        return null
    }

    private fun readJsonObjectFromRange(
        input: String,
        startIdx: Int,
        endExclusive: Int,
        allowedTopLevelKeys: Set<String>? = null
    ): Map<String, Any>? {
        return try {
            mapper.factory.createParser(StringRangeReader(input, startIdx, endExclusive)).use { parser ->
                if (parser.nextToken() != JsonToken.START_OBJECT) return@use null
                val out = LinkedHashMap<String, Any>()
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken != JsonToken.FIELD_NAME) {
                        parser.skipChildren()
                        continue
                    }
                    val fieldName = parser.currentName
                    parser.nextToken()
                    if (allowedTopLevelKeys == null || fieldName in allowedTopLevelKeys) {
                        val value = mapper.readValue(parser, Any::class.java)
                        if (value != null) out[fieldName] = value
                    } else {
                        parser.skipChildren()
                    }
                }
                out
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractYtInitialDataInternal(
        html: String,
        allowedTopLevelKeys: Set<String>?
    ): Map<String, Any>? {
        var index = 0
        val htmlLen = html.length
        while (true) {
            val found = html.indexOf("ytInitialData", index)
            if (found == -1) break
            val contextEnd = minOf(found + 100, htmlLen)
            var hasAssign = false

            for (i in found until contextEnd) {
                if (html[i] == '=') {
                    hasAssign = true
                    break
                }
            }

            val hasVarOrWindow =
                html.indexOf("var", found, ignoreCase = false) in found until contextEnd ||
                    html.indexOf("window", found, ignoreCase = false) in found until contextEnd ||
                    html.startsWith("ytInitialData", found)

            if (hasAssign && hasVarOrWindow) {
                val braceIndex = html.indexOf("{", found)
                if (braceIndex != -1 && braceIndex - found < 150) {
                    val endExclusive = findBalancedJsonEndExclusive(html, braceIndex)
                    if (endExclusive != null) {
                        val parsed = readJsonObjectFromRange(
                            html,
                            braceIndex,
                            endExclusive,
                            allowedTopLevelKeys
                        )
                        if (parsed != null) {
                            return parsed
                        }
                    }
                }
            }
            index = minOf(found + 13, htmlLen)
        }
        return null
    }

    private fun extractYtInitialData(html: String): Map<String, Any>? {
        return extractYtInitialDataInternal(html, null)
    }

    /** Watch/Shorts pages only read result renderers from 'contents'.
     * Preserve the complete parser as a fallback for unexpected layouts.
     * StringRangeReader already streams the selected JSON range without substring copies.
     */
    private fun extractWatchContents(html: String): Map<String, Any>? =
        extractYtInitialDataInternal(html, setOf("contents"))
            ?.takeIf { it.containsKey("contents") } ?: extractYtInitialData(html)

    /** Reuse the existing watch-page HTML; no additional metadata request. */
    private fun extractVideoDetails(html: String): Map<*, *>? {
        val match = Regex("""(?:var\s+)?ytInitialPlayerResponse\s*=\s*\{""").find(html) ?: return null
        val start = match.range.last
        val end = findBalancedJsonEndExclusive(html, start) ?: return null
        val response = readJsonObjectFromRange(html, start, end, setOf("videoDetails"))
        return response?.get("videoDetails") as? Map<*, *>
    }

    /** Only split hashtags grouped in one keyword; preserve regular multi-word keywords. */
    private fun videoKeywords(details: Map<*, *>?): List<String> =
        ((details?.get("keywords") as? List<*>) ?: emptyList<Any>()).flatMap { value ->
            val keyword = (value as? String)?.trim().orEmpty()
            if (keyword.isBlank()) emptyList() else {
                val parts = keyword.split(Regex("\\s+"))
                if (parts.all { it.startsWith("#") && it.length > 1 }) {
                    parts.map { it.removePrefix("#") }
                } else listOf(keyword)
            }
        }.filter { it.isNotBlank() }.distinct().take(10)

    /** Move visible description hashtags to native keyword chips without altering other text. */
    private fun extractDescriptionHashtags(text: String): Pair<String, List<String>> {
        val tags = mutableListOf<String>()
        val regex = Regex("""(?<!\S)#([\p{L}\p{N}_]+)""")
        val clean = text.lineSequence().mapNotNull { line ->
            var matched = false
            val stripped = regex.replace(line) { match ->
                tags.add(match.groupValues[1])
                matched = true
                ""
            }.trimEnd()
            if (matched && stripped.isBlank()) null else stripped
        }.joinToString("\n").trimEnd()
        return clean to tags.distinctBy { it.lowercase() }
    }

    /** CloudStream renders plot as HTML; escape plain text before converting newlines. */
    private fun descriptionAsHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\r\n", "\n").replace('\r', '\n').replace("\n", "<br>")

    private fun channelDescriptionFromData(data: Map<String, Any>?): String =
        ((safeGet(data, "metadata", "channelMetadataRenderer", "description") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: (safeGet(data, "microformat", "microformatDataRenderer", "description") as? String))
            .orEmpty()

    /** New YouTube channel layouts can place the About text in nested view models. */
    private fun aboutViewDescription(node: Any?, depth: Int = 0): String {
        if (depth > 24) return ""
        return when (node) {
            is Map<*, *> -> {
                val about = node["aboutChannelViewModel"] as? Map<*, *>
                val description = getText(about?.get("description"))
                if (description.isNotBlank()) description else
                    node.values.firstNotNullOfOrNull { value ->
                        if (value is Map<*, *> || value is List<*>) {
                            aboutViewDescription(value, depth + 1).takeIf { it.isNotBlank() }
                        } else null
                    }.orEmpty()
            }
            is List<*> -> node.firstNotNullOfOrNull { value ->
                if (value is Map<*, *> || value is List<*>) {
                    aboutViewDescription(value, depth + 1).takeIf { it.isNotBlank() }
                } else null
            }.orEmpty()
            else -> ""
        }
    }

    private fun extractHomeInitialData(html: String): Map<String, Any>? {
        return extractYtInitialDataInternal(html, setOf("contents"))
    }

    /** Channel pages consume tabs, channel metadata, and native sort chips.
     * Keep action/continuation roots for layouts that expose page tokens there.
     * Unexpected browse layouts use the original full parser unchanged.
     */
    private fun extractChannelInitialData(html: String): Map<String, Any>? {
        val scoped = extractYtInitialDataInternal(html, setOf(
            "contents", "header", "metadata", "microformat", "continuationContents",
            "onResponseReceivedActions", "onResponseReceivedEndpoints", "onResponseReceivedCommands"
        ))
        val browseTabs = safeGet(scoped, "contents", "twoColumnBrowseResultsRenderer", "tabs")
            ?: safeGet(scoped, "contents", "singleColumnBrowseResultsRenderer", "tabs")
        val filtered = browseTabs is List<*>
        val result = if (filtered) scoped else extractYtInitialData(html)
        return result
    }

    private fun findTokenRecursive(data: Any?): String? {
        if (data is Map<*, *>) {
            val renderer = data["continuationItemRenderer"] as? Map<*, *>
            val rendererToken = extractContinuationRendererToken(renderer)
            if (!rendererToken.isNullOrBlank()) {
                return rendererToken
            }

            val nextData = data["nextContinuationData"] as? Map<*, *>
                ?: data["reloadContinuationData"] as? Map<*, *>
                ?: data["timedContinuationData"] as? Map<*, *>
                ?: data["invalidationContinuationData"] as? Map<*, *>
            if (nextData != null) {
                val token = nextData["continuation"] as? String
                    ?: nextData["token"] as? String
                if (!token.isNullOrBlank()) {
                    return token
                }
            }

            for ((k, v) in data) {
                val keyStr = k as? String ?: continue
                if (keyStr == "header" ||
                    keyStr == "feedFilterChipBarRenderer" || 
                    keyStr == "chipCloudRenderer" || 
                    keyStr == "relatedChipCloudRenderer" ||
                    keyStr == "chipCloudChipRenderer" ||
                    keyStr == "chipViewModel" ||
                    keyStr == "chipCloud") {
                    continue
                }
                val t = findTokenRecursive(v)
                if (t != null) return t
            }
        } else if (data is List<*>) {
            for (item in data) {
                val t = findTokenRecursive(item)
                if (t != null) return t
            }
        }
        return null
    }

    override val mainPage: List<MainPageData>
        get() {
            val requestLocale = Loc.requestLocale()
            prepareMetadataLocale(requestLocale)
            val currentLang = requestLocale.language
            val regionalChipsJson = appPrefs?.getString(YoutubeSectionStore.regionalChipsKey(requestLocale), null)
            val currentCustomSectionsJson = listOf(
                appPrefs?.getString("custom_homepages_v3", "[]"),
                appPrefs?.getString(YoutubeSectionStore.chipsKey(currentLang), "[]"),
                regionalChipsJson,
                appPrefs?.getString(YoutubeSectionStore.layoutKey(currentLang), "[]")
            ).joinToString("\u001F") { it ?: "[]" }

            val fastCached = sharedCachedMainPageList
            if (fastCached != null &&
                requestLocale.key == sharedLastLang &&
                currentCustomSectionsJson == sharedLastCustomSectionsJson
            ) {
                return fastCached
            }

            return synchronized(mainPageCacheLock) {
                val lockedCached = sharedCachedMainPageList
                if (lockedCached != null &&
                    requestLocale.key == sharedLastLang &&
                    currentCustomSectionsJson == sharedLastCustomSectionsJson
                ) {
                    return@synchronized lockedCached
                }

                val customSections = getCustomHomepages()
                val list = mutableListOf<MainPageData>()

                val cachedChipsJson = regionalChipsJson
                    ?: appPrefs?.getString(YoutubeSectionStore.chipsKey(currentLang), "[]") ?: "[]"
                val cachedChipsMap = try {
                    mapper.readValue<List<CachedChip>>(cachedChipsJson).associateBy { it.name }
                } catch (e: Exception) {
                    emptyMap()
                }


                customSections.filter { section -> section.isEnabled }.forEach { section ->
                    val url = section.url
                    when {
                        url == "Home" -> {
                            list.add(MainPageData("Home", "Home", horizontalImages = true))
                        }
                        url.startsWith("chip_name_") -> {
                            val chipName = url.removePrefix("chip_name_")
                            val activeChip = cachedChipsMap[chipName]
                            if (activeChip != null) {
                                list.add(
                                    MainPageData(
                                        activeChip.name,
                                        "chip_name_${activeChip.name}",
                                        horizontalImages = true
                                    )
                                )
                            }
                        }
                        else -> {
                            var title = section.name
                            if (title.isBlank()) title = extractNameFromUrl(url)
                            list.add(MainPageData(title, url, horizontalImages = true))
                        }
                    }
                }

                val activeKeys = customSections.asSequence()
                    .filter { it.isEnabled }
                    .map { section ->
                        val url = YoutubeUtils.urlDecode(section.url)
                        "${requestLocale.key}|${if (url == "Home") mainUrl else url}"
                    }.toSet()
                synchronized(directMainPageLock) {
                    directMainPageCache.keys.retainAll(activeKeys)
                }

                sharedLastLang = requestLocale.key
                sharedLastCustomSectionsJson = currentCustomSectionsJson
                sharedCachedMainPageList = list
                list
            }
        }

    private fun getCustomHomepages(): List<CustomSection> =
        YoutubeSectionStore.load(appPrefs, lang)

    private fun extractNameFromUrl(url: String): String {
        return when {
            url.contains("/@") -> "@" + url.substringAfter("/@").substringBefore("/")
            url.contains("/c/") -> url.substringAfter("/c/").substringBefore("/")
            url.contains("/channel/") -> "Channel " + url.substringAfter("/channel/").take(5)
            url.contains("list=") -> "Playlist: " + url.substringAfter("list=").take(8)
            else -> "Custom Section"
        }
    }

    private fun resetContinuation() {
        savedContinuationToken = null
    }

    private fun homeCacheKey(requestData: String, locale: Loc.RequestLocale): String =
        "${locale.key}|${if (requestData == "Home") mainUrl else requestData}"

    private fun getCachedHomePage(cacheKey: String): DirectPageResult? {
        val now = System.currentTimeMillis()
        val result = synchronized(directMainPageLock) {
            val entry = directMainPageCache[cacheKey]
            if (entry != null && now - entry.savedAt in 0L..PREPARED_HOME_REUSE_MS) {
                entry.result
            } else {
                if (entry != null) directMainPageCache.remove(cacheKey)
                null
            }
        }
        return result
    }

    private fun storeCachedHomePage(cacheKey: String, result: DirectPageResult) {
        if (result.items.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(directMainPageLock) {
            val entries = directMainPageCache.entries.iterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                if (now - entry.value.savedAt !in 0L..PREPARED_HOME_REUSE_MS) entries.remove()
            }
            directMainPageCache[cacheKey] = CachedDirectMainPage(result, now)
        }
    }

    private fun getFreshPreparedHomePage(requestLocale: Loc.RequestLocale): PreparedHomePage? {
        val prepared = sharedPreparedHomePage ?: return null
        val age = System.currentTimeMillis() - prepared.createdAtMs
        return prepared.takeIf {
            it.locale == requestLocale && age in 0L..PREPARED_HOME_REUSE_MS
        }
    }

    private suspend fun loadDirectPage1(requestData: String, requestLocale: Loc.RequestLocale): DirectPageResult? {
        val targetUrl = if (requestData == "Home") mainUrl else requestData
        val cacheKey = homeCacheKey(requestData, requestLocale)
        getCachedHomePage(cacheKey)?.let { return it }
        awaitStartupDirectRequestSettle()
        return youtubePayloadSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            val html = app.get(
                targetUrl,
                interceptor = YouTubeInterceptor(this, requestLocale),
                headers = mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
            ).textLarge
            currentCoroutineContext().ensureActive()

            savedApiKey = YoutubeUtils.findConfig(html, "INNERTUBE_API_KEY") ?: savedApiKey
            savedVisitorData = YoutubeUtils.findConfig(html, "VISITOR_DATA") ?: savedVisitorData
            savedClientVersion = YoutubeUtils.findConfig(html, "INNERTUBE_CLIENT_VERSION")
                ?: savedClientVersion
                ?: YoutubeUtils.DEFAULT_CLIENT_VERSION

            if (!savedApiKey.isNullOrBlank()) {
                appPrefs?.edit()
                    ?.putString("yt_api_key", savedApiKey)
                    ?.putString("yt_visitor_data", savedVisitorData)
                    ?.putString("yt_client_version", savedClientVersion)
                    ?.apply()
            }

            val initialData = if (requestData == "Home") {
                extractHomeInitialData(html)
            } else {
                extractYtInitialData(html)
            } ?: return@withPermit null

            if (requestData == "Home") {
                val chips = extractChipTokens(initialData)
                if (chips.isNotEmpty()) {
                    mergeAndSaveChips(chips.map { CachedChip(it.key, it.value) }, requestLocale)
                    publishChipBootstrapFromHome(
                        savedApiKey,
                        savedClientVersion,
                        savedVisitorData,
                        chips, requestLocale
                    )
                }
            }

            val playlistId = if (requestData.contains("list=")) {
                requestData.substringAfter("list=", "").substringBefore("&")
            } else null

            val channelInfo = initialData.getMapKey("metadata")?.getMapKey("channelMetadataRenderer")
            val channelHint = channelInfo?.getString("title")?.takeIf { requestData.substringBefore('?').trimEnd('/').substringAfterLast('/') in setOf("videos", "shorts", "streams") }
            if (!channelHint.isNullOrBlank()) rememberChannel(requestData, channelHint, channelInfo?.getString("externalId").orEmpty())
            val directResults = mutableListOf<SearchResponse>()
            val directSeenIds = mutableSetOf<String>()
            processRecursive(
                initialData,
                directResults,
                directSeenIds,
                playlistMode = false,
                isSearch = false,
                playlistId = playlistId,
                channelHint = channelHint,
                metadataLocale = requestLocale.key
            )
            val next = findTokenRecursive(initialData)

            val result = DirectPageResult(directResults.toList(), next)
            storeCachedHomePage(cacheKey, result)
            if (requestData == "Home") {
                sharedPreparedHomePage = PreparedHomePage(
                    locale = requestLocale,
                    items = result.items,
                    nextToken = result.nextToken,
                    createdAtMs = System.currentTimeMillis()
                )
            }
            result
        }
    }

    /** Convert the clicked Home cards once, when playback actually needs Episodes. */
    private fun shortsCardEpisode(card: SearchResponse, number: Int): Episode {
        val rawLabel = card.name
        val label = if (rawLabel.startsWith("#") && rawLabel.getOrNull(1)?.isDigit() == true) {
            rawLabel.substringAfter(' ', rawLabel)
        } else rawLabel
        val hasViews = label.startsWith("[Shorts | ")
        val title = if (hasViews || label.startsWith("[Shorts] ")) label.substringAfter("] ", label) else label
        val views = if (hasViews) label.substringAfter("[Shorts | ").substringBefore("]") else ""
        val metadata = boundCardMetadata(card.url)
        return newEpisode(card.url) {
            name = title
            posterUrl = card.posterUrl
            description = metadata?.description().orEmpty().ifBlank { views }
            episode = number
        }
    }

    /** Reuse the playback Episodes instead of copying all of them for detail. */
    private fun homeShortEpisodes(
        url: String, clicked: HomeShortsSelection? = clickedHomeShorts
    ): List<Episode> {
        val videoId = YoutubeUtils.extractYoutubeId(url) ?: return emptyList()
        if (clicked != null) synchronized(clicked) {
            val episodes = clicked.episodes
            if (episodes != null) {
                if (episodes.any { YoutubeUtils.extractYoutubeId(it.data) == videoId }) {
                    return episodes
                }
            } else {
                val cards = clicked.cards
                if (cards != null && cards.any {
                        YoutubeUtils.extractYoutubeId(it.url) == videoId
                    }) {
                    val items = ArrayList<Episode>(minOf(cards.size, 200))
                    val seen = HashSet<String>(minOf(cards.size, 200))
                    for (card in cards) {
                        if (items.size == 200) break
                        if (!card.url.contains("/shorts/")) continue
                        val id = YoutubeUtils.extractYoutubeId(card.url) ?: continue
                        if (seen.add(id)) items.add(shortsCardEpisode(card, items.size + 1))
                    }
                    clicked.episodes = items
                    clicked.cards = null
                    return items
                }
            }
        }
        // Only uncaptured/native Home opens need copies of the original global cache.
        return synchronized(homeShorts) {
            if (homeShorts.none { YoutubeUtils.extractYoutubeId(it.data) == videoId }) {
                emptyList()
            } else homeShorts.map { it.copy() }
        }
    }

    /** One ordered list drives both detail episodes and recommendation cards. */
    private fun expandShortEpisodes(
        url: String, initial: List<Episode>, recommendations: List<SearchResponse>,
        clicked: HomeShortsSelection?
    ): List<Episode> {
        if (initial.size >= 200 || (recommendations.isEmpty() && !url.contains("ctx=home"))) {
            return initial
        }
        val items = ArrayList<Episode>(200)
        val seen = HashSet<String>(200)
        for (episode in initial) {
            if (items.size == 200) break
            val id = YoutubeUtils.extractYoutubeId(episode.data) ?: continue
            if (seen.add(id)) items.add(episode)
        }
        for (card in recommendations) {
            if (items.size == 200) break
            if (!card.url.contains("/shorts/")) continue
            val id = YoutubeUtils.extractYoutubeId(card.url) ?: continue
            if (seen.add(id)) items.add(shortsCardEpisode(card, items.size + 1))
        }
        // Global cache objects must remain unchanged when the detail renumbers them.
        if (url.contains("ctx=home") && items.size < 200) {
            synchronized(homeShorts) {
                for (episode in homeShorts) {
                    if (items.size == 200) break
                    val id = YoutubeUtils.extractYoutubeId(episode.data) ?: continue
                    if (seen.add(id)) items.add(episode.copy())
                }
            }
        }
        items.forEachIndexed { index, episode -> episode.episode = index + 1 }
        val videoId = YoutubeUtils.extractYoutubeId(url)
        if (url.contains("ctx=home") && clicked != null && clicked === clickedHomeShorts) {
            synchronized(clicked) {
                if (clicked.episodes?.any {
                        YoutubeUtils.extractYoutubeId(it.data) == videoId
                    } == true) {
                    clicked.episodes = items
                    clicked.cards = null
                }
            }
        }
        return items
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rawRequestData = request.data
        val requestData = YoutubeUtils.urlDecode(rawRequestData)
        val requestLocale = Loc.requestLocale()
        prepareMetadataLocale(requestLocale)
        val ytInterceptor = YouTubeInterceptor(this, requestLocale)
        val continuationKey = homeCacheKey(requestData, requestLocale)

        val results = mutableListOf<SearchResponse>()
        val seenIds = mutableSetOf<String>()
        var nextContinuation: String? = null
        val isChip = requestData.startsWith("chip_")

        try {
            if (isChip) {
                if (page == 1) {
                    val cached = getCachedHomePage(continuationKey)
                    if (cached != null) {
                        results.addAll(cached.items)
                        nextContinuation = cached.nextToken
                        if (!cached.nextToken.isNullOrBlank()) {
                            val session = chipCatalogSessions[continuationKey]
                            if (session == null || session.bootstrap.locale != requestLocale) {
                                ensureChipBootstrap(requestLocale)?.let { bootstrap ->
                                    val restored = ChipCatalogSession(bootstrap)
                                    restored.pageTokens[2] = cached.nextToken
                                    chipCatalogSessions[continuationKey] = restored
                                }
                            }
                        }
                    } else {
                        val bootstrap = ensureChipBootstrap(requestLocale)
                        if (bootstrap != null) {
                            val persistedChips = readPersistedChips(requestLocale)
                            val chipName: String?
                            val tokenToUse: String?

                            if (requestData.startsWith("chip_name_")) {
                                chipName = requestData.removePrefix("chip_name_")
                                val freshToken = bootstrap.chips[chipName]
                                val persistedToken = persistedChips.firstOrNull { it.name == chipName }?.token
                                tokenToUse = freshToken ?: persistedToken
                            } else {
                                val legacyToken = requestData.removePrefix("chip_")
                                chipName = persistedChips.firstOrNull { it.token == legacyToken }?.name
                                val freshToken = chipName?.let { bootstrap.chips[it] }
                                tokenToUse = freshToken ?: persistedChips.firstOrNull { it.token == legacyToken }?.token
                            }

                            if (!tokenToUse.isNullOrBlank()) {
                                val browse = executeChipBrowseAndProcess(bootstrap, tokenToUse, requestData, 1)
                                if (browse != null) {
                                    results.addAll(browse.items)
                                    val nextToken = browse.nextToken?.takeUnless { it == tokenToUse }
                                    nextContinuation = nextToken
                                    

                                    if (results.isNotEmpty() || !nextToken.isNullOrBlank()) {
                                        val newSession = ChipCatalogSession(bootstrap)
                                        if (!nextToken.isNullOrBlank()) {
                                            newSession.pageTokens[2] = nextToken
                                        }
                                        chipCatalogSessions[continuationKey] = newSession
                                        storeCachedHomePage(
                                            continuationKey,
                                            DirectPageResult(results.toList(), nextToken)
                                        )
                                    }

                                }
                            }
                        }
                    }
                } else {
                    val session = chipCatalogSessions[continuationKey]
                    val tokenToUse = session?.pageTokens?.get(page)
                    if (session != null && !tokenToUse.isNullOrBlank()) {
                        val browse = executeChipBrowseAndProcess(session.bootstrap, tokenToUse, requestData, page)
                        if (browse != null) {
                            results.addAll(browse.items)
                            val nextToken = browse.nextToken?.takeUnless { it == tokenToUse || session.pageTokens.any { (index, token) -> index <= page && token == it } }
                            nextContinuation = nextToken
                            
                            if (!nextToken.isNullOrBlank()) {
                                session.pageTokens[page + 1] = nextToken
                                session.pageTokens.keys.removeIf { it < page - 100 }
                            } else {
                                session.pageTokens.remove(page + 1)
                            }

                        }
                    }
                }
            } else if (page == 1) {
                if (requestData == "Home") {
                    val prepared = getFreshPreparedHomePage(requestLocale)
                    val cached = if (prepared == null) getCachedHomePage(continuationKey) else null
                    if (prepared != null) {
                        results.addAll(prepared.items)
                        nextContinuation = prepared.nextToken
                    } else if (cached != null) {
                        results.addAll(cached.items)
                        nextContinuation = cached.nextToken
                    } else {
                        ensureChipBootstrap(requestLocale)
                        currentCoroutineContext().ensureActive()
                        val refreshed = getFreshPreparedHomePage(requestLocale)
                        if (refreshed != null) {
                            results.addAll(refreshed.items)
                            nextContinuation = refreshed.nextToken
                        } else {
                            val direct = loadDirectPage1(requestData, requestLocale)
                            if (direct != null) {
                                results.addAll(direct.items)
                                nextContinuation = direct.nextToken
                            }
                        }
                    }
                } else {
                    val direct = loadDirectPage1(requestData, requestLocale)
                    if (direct != null) {
                        results.addAll(direct.items)
                        nextContinuation = direct.nextToken
                    }
                }
            } else {
                var tokenToUse = getSavedContinuationToken(continuationKey)

                if (!tokenToUse.isNullOrBlank() && results.isEmpty()) {
                    val apiKey = savedApiKey ?: appPrefs?.getString("yt_api_key", null)
                    val cVersion = savedClientVersion
                        ?: appPrefs?.getString("yt_client_version", YoutubeUtils.DEFAULT_CLIENT_VERSION)
                        ?: YoutubeUtils.DEFAULT_CLIENT_VERSION
                    val apiUrl = if (requestData.contains("/results")) {
                        "$mainUrl/youtubei/v1/search?key=$apiKey"
                    } else {
                        "$mainUrl/youtubei/v1/browse?key=$apiKey"
                    }
                    val payload = mapOf(
                        "context" to mapOf(
                            "client" to mapOf(
                                "clientName" to "WEB",
                                "clientVersion" to cVersion,
                                "hl" to requestLocale.language,
                                "gl" to requestLocale.country,
                                "platform" to "DESKTOP"
                            )
                        ),
                        "continuation" to tokenToUse
                    )
                    val headers = mapOf("Origin" to mainUrl, "Referer" to mainUrl)
                    val response = app.post(
                        apiUrl,
                        json = payload,
                        headers = headers,
                        interceptor = ytInterceptor
                    ).parsedSafe<Map<String, Any>>()
                    currentCoroutineContext().ensureActive()

                    if (response != null) {
                        val actions = response["onResponseReceivedActions"]
                            ?: response["onResponseReceivedEndpoints"]
                            ?: response["onResponseReceivedCommands"]
                            ?: response["continuationContents"]
                            ?: response

                        val playlistId = if (requestData.contains("list=")) {
                            requestData.substringAfter("list=", "").substringBefore("&")
                        } else null

                        processRecursive(
                            actions,
                            results,
                            seenIds,
                            playlistMode = false,
                            isSearch = false,
                            playlistId = playlistId,
                            channelHint = channelForUrl(requestData)?.name,
                            metadataLocale = requestLocale.key
                        )
                        nextContinuation = findTokenRecursive(response)?.takeUnless { it == tokenToUse }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logError(e)
        }

        if (!isChip) {
            saveContinuationToken(continuationKey, nextContinuation)
        }

        if (requestData.contains("history", ignoreCase = true)) {
            val sorted = mutableListOf<SearchResponse>()
            val tempShorts = mutableListOf<SearchResponse>()
            val tempVods = mutableListOf<SearchResponse>()

            for (item in results) {
                val isShort = item.url.contains("/shorts/")
                if (isShort) {
                    if (tempVods.isNotEmpty()) {
                        sorted.addAll(tempVods)
                        tempVods.clear()
                        sorted.addAll(tempShorts)
                        tempShorts.clear()
                    }
                    tempShorts.add(item)
                } else {
                    tempVods.add(item)
                }
            }
            if (tempVods.isNotEmpty() || tempShorts.isNotEmpty()) {
                sorted.addAll(tempVods)
                sorted.addAll(tempShorts)
            }
            results.clear()
            results.addAll(sorted)
        }

        return newHomePageResponse(request, results, hasNext = !nextContinuation.isNullOrBlank())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return search(query, 1)?.items ?: emptyList()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val requestLocale = Loc.requestLocale()
        prepareMetadataLocale(requestLocale)
        val ytInterceptor = YouTubeInterceptor(this, requestLocale)
        val continuationKey = "search_token_${requestLocale.key}|$query"

        val results = mutableListOf<SearchResponse>()
        if (page == 1) {
            searchShorts.clear()
        }

        val seenIds = mutableSetOf<String>()
        
        var actualQuery = query
        var playlistMode = false
        var spParam = ""

        val playlistTag = appPrefs?.getString("playlist_search_tag", "{p}") ?: "{p}"
        if (query.contains(playlistTag)) {
            actualQuery = query.replace(playlistTag, "").trim()
            playlistMode = true
            spParam = "&sp=EgIQAw%3D%3D"
        }
        
        try {
            if (page == 1) {
                saveContinuationToken(continuationKey, null)
                val encoded = URLEncoder.encode(actualQuery, "utf-8")
                val url = "$mainUrl/results?search_query=$encoded$spParam"
                val html = app.get(url, interceptor = ytInterceptor).text

                val localApiKey = API_KEY_EXTRACT_REGEX.find(html)?.groupValues?.get(1)
                val localVisitorData = YoutubeUtils.findConfig(html, "VISITOR_DATA")
                if (!localApiKey.isNullOrBlank()) {
                    savedApiKey = localApiKey
                    savedVisitorData = localVisitorData
                }

                val initialData = extractYtInitialData(html)
                if (initialData != null) {
                    processRecursive(initialData, results, seenIds, playlistMode, isSearch = true, metadataLocale = requestLocale.key)
                    val localContToken = findTokenRecursive(initialData)
                    saveContinuationToken(continuationKey, localContToken)
                }
            } else {
                val tokenToUse = getSavedContinuationToken(continuationKey)
                if (!tokenToUse.isNullOrBlank()) {
                    val apiKey = savedApiKey ?: appPrefs?.getString("yt_api_key", null)
                    val vData = savedVisitorData ?: appPrefs?.getString("yt_visitor_data", null) ?: ""
                    val apiUrl = "$mainUrl/youtubei/v1/search?key=$apiKey"
                    val payload = mapOf(
                        "context" to mapOf(
                            "client" to mapOf(
                                "clientName" to "WEB",
                                "clientVersion" to "2.20240101.00",
                                "hl" to requestLocale.language,
                                "gl" to requestLocale.country,
                                "visitorData" to vData
                            )
                        ),
                        "continuation" to tokenToUse
                    )
                    val reqHeaders = mapOf("Origin" to mainUrl, "Referer" to mainUrl) 
                    val response = app.post(apiUrl, json = payload, headers = reqHeaders, interceptor = ytInterceptor)
                        .parsedSafe<Map<String, Any>>()
                    if (response != null) {
                        val actions = response["onResponseReceivedActions"]
                            ?: response["onResponseReceivedEndpoints"]
                            ?: response["onResponseReceivedCommands"] 
                            ?: response
                        processRecursive(actions, results, seenIds, playlistMode, isSearch = true, metadataLocale = requestLocale.key)
                        val localContToken = findTokenRecursive(response)?.takeUnless { it == tokenToUse }
                        saveContinuationToken(continuationKey, localContToken)
                    }
                }
            }
            return newSearchResponseList(results, !getSavedContinuationToken(continuationKey).isNullOrBlank())
        } catch (e: Exception) {
            return newSearchResponseList(emptyList(), false)
        }
    }
    
    private val collectedShorts = mutableListOf<Episode>()

    private fun addShortToCache(title: String, url: String, poster: String?) {
        if (collectedShorts.none { it.data == url }) {
             collectedShorts.add(
                newEpisode(url) {
                    this.name = title
                    this.posterUrl = poster
                    this.episode = collectedShorts.size + 1
                }
             )
        }
    }

    private fun safeGet(data: Any?, vararg keys: Any): Any? {
        var current = data
        for (key in keys) {
            current = when {
                current is Map<*, *> && key is String -> current[key]
                current is List<*> && key is Int -> current.getOrNull(key)
                else -> return null
            }
        }
        return current
    }

    private fun extractTitle(titleObject: Map<*, *>?): String? {
        if (titleObject == null) return null
        return titleObject.getString("simpleText")
            ?: titleObject.getListKey("runs")?.joinToString("") { it.getString("text") ?: "" }
            ?: titleObject.getString("text")
    }

    private fun extractPlaylistEpisodes(data: Any?, seenIds: MutableSet<String>, metadataLocale: String): List<Episode> {
        val episodes = mutableListOf<Episode>()
        
        fun recurse(node: Any?, depth: Int = 0) {
            if (node == null || depth > 32) return
            if (node is Map<*, *>) {
                val playlistVideo = node.getMapKey("playlistVideoRenderer")
                if (playlistVideo != null) {
                    val videoId = playlistVideo.getString("videoId")
                    if (!videoId.isNullOrBlank() && seenIds.add(videoId)) {
                        val title = getText(playlistVideo.getMapKey("title"))
                        val thumb = YoutubeUtils.getBestThumbnail(playlistVideo.getMapKey("thumbnail")) ?: YoutubeUtils.buildThumbnailFromId(videoId)
                        val meta = getCardMetadata(playlistVideo)
                        episodes.add(newEpisode("$mainUrl/watch?v=$videoId") {
                            this.name = title
                            this.episode = episodes.size + 1
                            this.posterUrl = thumb
                            this.description = meta.description()
                        }.also { bindCardMetadata(it.data, meta, metadataLocale, false) })
                    }
                }
                
                val playlistPanelVideo = node.getMapKey("playlistPanelVideoRenderer")
                if (playlistPanelVideo != null) {
                    val videoId = playlistPanelVideo.getString("videoId")
                    if (!videoId.isNullOrBlank() && seenIds.add(videoId)) {
                        val title = getText(playlistPanelVideo.getMapKey("title"))
                        val thumb = YoutubeUtils.getBestThumbnail(playlistPanelVideo.getMapKey("thumbnail")) ?: YoutubeUtils.buildThumbnailFromId(videoId)
                        val meta = getCardMetadata(playlistPanelVideo)
                        episodes.add(newEpisode("$mainUrl/watch?v=$videoId") {
                            this.name = title
                            this.episode = episodes.size + 1
                            this.posterUrl = thumb
                            this.description = meta.description()
                        }.also { bindCardMetadata(it.data, meta, metadataLocale, false) })
                    }
                }
                
                for (value in node.values) {
                    if (value is Map<*, *> || value is List<*>) {
                        recurse(value, depth + 1)
                    }
                }
            } else if (node is List<*>) {
                for (item in node) {
                    recurse(item, depth + 1)
                }
            }
        }
        
        recurse(data)
        return episodes
    }

    /** Select only channel continuation items, without materializing the whole browse JSON.
     * The existing Map parser remains the fallback for response layouts without this array.
     * Unlike chip pagination, channel rendering requires the original Episode metadata.
     */
    private fun streamChannelContinuationItems(body: ByteArray): List<*>? = try {
        mapper.factory.createParser(body).use { parser ->
            fun scan(depth: Int): List<*>? {
                if (depth > 32) {
                    parser.skipChildren()
                    return null
                }
                when (parser.currentToken) {
                    JsonToken.START_OBJECT -> {
                        while (true) {
                            val token = parser.nextToken() ?: return null
                            if (token == JsonToken.END_OBJECT) break
                            if (token != JsonToken.FIELD_NAME) {
                                parser.skipChildren()
                                continue
                            }
                            val field = parser.currentName
                            parser.nextToken() ?: return null
                            if (field == "continuationItems" && parser.currentToken == JsonToken.START_ARRAY) {
                                return mapper.readValue(parser, List::class.java) as? List<*>
                            }
                            if (depth == 0 && field != "onResponseReceivedActions" &&
                                field != "onResponseReceivedEndpoints" &&
                                field != "onResponseReceivedCommands" &&
                                field != "onResponseReceivedResults" &&
                                field != "continuationContents"
                            ) {
                                parser.skipChildren()
                            } else if (parser.currentToken == JsonToken.START_OBJECT ||
                                parser.currentToken == JsonToken.START_ARRAY
                            ) {
                                scan(depth + 1)?.let { return it }
                            }
                        }
                    }
                    JsonToken.START_ARRAY -> {
                        while (true) {
                            val token = parser.nextToken() ?: return null
                            if (token == JsonToken.END_ARRAY) break
                            scan(depth + 1)?.let { return it }
                        }
                    }
                    else -> Unit
                }
                return null
            }
            if (parser.nextToken() == JsonToken.START_OBJECT) scan(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun findContinuationItemsRecursive(obj: Any?, depth: Int = 0): List<*>? {
        if (obj == null || depth > 32) return null
        when (obj) {
            is Map<*, *> -> {
                if (obj.containsKey("continuationItems")) return obj["continuationItems"] as? List<*>
                val reload = obj["reloadContinuationItemsCommand"] as? Map<*, *>
                if (reload != null) {
                    (reload["continuationItems"] as? List<*>
                        ?: reload["contents"] as? List<*>)?.let { return it }
                }
                val keysToTry = listOf("onResponseReceivedActions", "onResponseReceivedEndpoints", "onResponseReceivedCommands", "onResponseReceivedResults", "continuationContents")
                val keysToTrySize = keysToTry.size
                for (i in 0 until keysToTrySize) {
                    val k = keysToTry[i]
                    val v = obj[k]
                    val r = findContinuationItemsRecursive(v, depth + 1)
                    if (r != null) return r
                }
                for (v in obj.values) {
                    val r = findContinuationItemsRecursive(v, depth + 1)
                    if (r != null) return r
                }
            }
            is List<*> -> {
                for (i in obj) {
                    val r = findContinuationItemsRecursive(i, depth + 1)
                    if (r != null) return r
                }
            }
        }
        return null
    }

    private fun extractVideosFromItems(items: List<*>, collectTo: MutableList<Episode>, isShortsTab: Boolean = false) {
        items.forEachIndexed { index, item ->
            try {
                val map = item as? Map<*, *>
                if (map == null) return@forEachIndexed
                if (map.containsKey("continuationItemRenderer")) return@forEachIndexed

                val foundRenderers = mutableListOf<Map<*, *>>()
                findAllRenderers(map, foundRenderers)

                if (foundRenderers.isEmpty()) return@forEachIndexed

                for (renderer in foundRenderers) {
                    var vidId = renderer["videoId"] as? String
                    if (vidId.isNullOrBlank() && renderer.containsKey("contentId")) {
                        vidId = renderer["contentId"] as? String
                    }
                    if (vidId.isNullOrBlank()) {
                        vidId = safeGet(renderer, "onTap", "innertubeCommand", "reelWatchEndpoint", "videoId") as? String
                    }

                    if (!vidId.isNullOrBlank()) {
                        var vidTitle = getText(renderer["title"])
                        if (vidTitle.isBlank()) vidTitle = getText(renderer["headline"])
                        if (vidTitle.isBlank()) vidTitle = getText(safeGet(renderer, "overlayMetadata", "primaryText"))
                        if (vidTitle.isBlank()) {
                            val accessibilityText = renderer["accessibilityText"] as? String ?: ""
                            if (accessibilityText.isNotBlank()) {
                                vidTitle = accessibilityText.substringBefore(",").trim()
                            }
                        }
                        if (vidTitle.isBlank()) vidTitle = getText(renderer["shortBylineText"])
                        if (vidTitle.isBlank()) vidTitle = getText(safeGet(renderer, "metadata", "lockupMetadataViewModel", "title"))
                        if (vidTitle.isBlank()) vidTitle = "Video"

                        val membershipLabel = getMembershipLabel(renderer) ?: getMembershipLabel(item as? Map<*, *>)
                        if (!membershipLabel.isNullOrBlank()) {
                            vidTitle = "[$membershipLabel] $vidTitle"
                        }

                        val thumb = YoutubeUtils.getBestThumbnail(renderer["thumbnail"])
                            ?: YoutubeUtils.getBestThumbnail(safeGet(renderer, "contentImage", "image", "sources"))
                            ?: if (isShortsTab) YoutubeUtils.getShortsEpisodeThumbnail(vidId)
                               else YoutubeUtils.buildThumbnailFromId(vidId)

                        var metaString = getEpisodeMetaString(renderer)
                        if (metaString.isBlank()) {
                            var viewRaw = getText(safeGet(renderer, "overlayMetadata", "secondaryText"))
                            if (viewRaw.isBlank()) {
                                viewRaw = getText(renderer["viewCountText"] ?: renderer["shortViewCountText"])
                            }
                            if (viewRaw.isBlank()) {
                                viewRaw = getText(safeGet(renderer, "metadata", "lockupMetadataViewModel", "viewCount"))
                            }
                            if (viewRaw.isBlank()) {
                                try {
                                    val rows = safeGet(renderer, "metadata", "lockupMetadataViewModel", "metadata", "contentMetadataViewModel", "metadataRows") as? List<*>
                                    val firstRow = rows?.firstOrNull()
                                    val parts = safeGet(firstRow, "metadataParts") as? List<*>
                                    val firstPart = parts?.firstOrNull()
                                    if (firstPart != null) {
                                        viewRaw = getText(safeGet(firstPart, "text"))
                                    }
                                } catch (_: Exception) {}
                            }
                            metaString = viewRaw.stripWhitespace().ifBlank { "\u200b" }
                        }

                        val videoUrl = if (isShortsTab) "$mainUrl/shorts/$vidId" else "$mainUrl/watch?v=$vidId"
                        collectTo.add(newEpisode(videoUrl) {
                            this.name = vidTitle
                            this.posterUrl = thumb
                            this.description = metaString
                        })
                        break 
                    }
                }
            } catch (e: Exception) {
            }
        }
    }

    private fun extractEpisodesFromData(data: Map<String, Any>?): List<Episode> {
        if (data == null) return emptyList()
        val episodes = mutableListOf<Episode>()
        var initialItems: List<*>? = null
        val tabs = safeGet(data, "contents", "twoColumnBrowseResultsRenderer", "tabs") as? List<*>
        if (tabs != null) {
            val actualActiveTab = tabs.firstOrNull { tab ->
                safeGet(tab, "tabRenderer", "selected") == true
            }

            val activeContent = safeGet(actualActiveTab, "tabRenderer", "content") as? Map<*, *>

            if (activeContent?.containsKey("richGridRenderer") == true) {
                initialItems = safeGet(activeContent, "richGridRenderer", "contents") as? List<*>
            } else if (activeContent?.containsKey("gridRenderer") == true) {
                initialItems = safeGet(activeContent, "gridRenderer", "items") as? List<*>
            }

            if (initialItems == null) {
                for (tab in tabs) {
                    val tabMap = tab as? Map<*, *>
                    val tabRenderer = tabMap?.get("tabRenderer") as? Map<*, *>
                    val tabContent = tabRenderer?.get("content") as? Map<*, *>
                    if (tabContent?.containsKey("richGridRenderer") == true) {
                        initialItems = safeGet(tabContent, "richGridRenderer", "contents") as? List<*>
                        break
                    }
                    if (tabContent?.containsKey("gridRenderer") == true) {
                        initialItems = safeGet(tabContent, "gridRenderer", "items") as? List<*>
                        break
                    }
                }
            }
        }
        
        if (initialItems != null) {
            extractVideosFromItems(initialItems, episodes)
        }
        return episodes
    }

    private fun findAllRenderers(
        obj: Any?, outRenderers: MutableList<Map<*, *>>, depth: Int = 0
    ) {
        if (obj == null || depth > 32) return
        when (obj) {
            is Map<*, *> -> {
                // Keep the original two-pass order: direct keys before descendants.
                for ((k, v) in obj) {
                    if (k is String && TARGET_RENDERER_KEYS.contains(k)) {
                        val match = v as? Map<*, *>
                        if (match != null) {
                            outRenderers.add(match)
                        }
                    }
                }
                for (value in obj.values) {
                    if (value is Map<*, *> || value is List<*>) {
                        findAllRenderers(value, outRenderers, depth + 1)
                    }
                }
            }
            is List<*> -> {
                for (item in obj) {
                    if (item is Map<*, *> || item is List<*>) {
                        findAllRenderers(item, outRenderers, depth + 1)
                    }
                }
            }
        }
    }

    private class PlaylistMetadata {
        var title: String = ""
        var author: String = ""
        var videoAuthor: String = ""
        var description: String = ""
        var channelId: String = ""
        var channelAvatar: String = ""
        var subscriberCount: String = ""
        var videoCount: String = ""
    }

    private fun findPlaylistMetadataRecursive(obj: Any?, metadata: PlaylistMetadata, depth: Int = 0) {
        if (obj == null || depth > 32) return
        if (obj is Map<*, *>) {

            val primary = YoutubeUtils.getMapKeyFromAny(obj, "playlistSidebarPrimaryInfoRenderer")
            if (primary != null) {
                val t = getText(primary["title"] ?: YoutubeUtils.getMapKeyFromAny(primary, "title"))
                if (t.isNotBlank()) {
                    metadata.title = t
                }
                val d = getText(primary["description"] ?: YoutubeUtils.getMapKeyFromAny(primary, "description"))
                if (d.isNotBlank()) metadata.description = d

                val stats = primary["stats"] as? List<*> ?: YoutubeUtils.getListKeyFromAny(primary, "stats")
                if (stats != null && stats.isNotEmpty()) {
                    val vCount = getText(stats[0])
                    if (vCount.isNotBlank()) metadata.videoCount = vCount
                }
            }

            val secondary = YoutubeUtils.getMapKeyFromAny(obj, "playlistSidebarSecondaryInfoRenderer")
            if (secondary != null) {
                val owner = YoutubeUtils.getMapKeyFromAny(secondary, "videoOwner")?.let { YoutubeUtils.getMapKeyFromAny(it, "videoOwnerRenderer") }
                if (owner != null) {
                    val a = getText(owner["title"] ?: YoutubeUtils.getMapKeyFromAny(owner, "title"))
                    if (a.isNotBlank()) {
                        metadata.author = a
                    }
                }
            }

            val header = YoutubeUtils.getMapKeyFromAny(obj, "playlistHeaderRenderer")
            if (header != null) {
                val t = getText(header["title"] ?: YoutubeUtils.getMapKeyFromAny(header, "title"))
                if (t.isNotBlank()) metadata.title = t
                val ownerText = YoutubeUtils.getMapKeyFromAny(header, "ownerText")
                if (ownerText != null) {
                    val a = getText(ownerText)
                    if (a.isNotBlank()) metadata.author = a
                }
                val d = getText(header["description"] ?: YoutubeUtils.getMapKeyFromAny(header, "description"))
                if (d.isNotBlank()) metadata.description = d

                val stats = header["stats"] as? List<*> ?: header["briefStats"] as? List<*> ?: YoutubeUtils.getListKeyFromAny(header, "briefStats")
                if (stats != null && stats.isNotEmpty()) {
                    val vCount = getText(stats[0])
                    if (vCount.isNotBlank() && metadata.videoCount.isBlank()) {
                        metadata.videoCount = vCount
                    }
                }
                
                val numVideos = getText(header["numVideosText"] ?: YoutubeUtils.getMapKeyFromAny(header, "numVideosText"))
                if (numVideos.isNotBlank() && metadata.videoCount.isBlank()) metadata.videoCount = numVideos
            }

            val panel = YoutubeUtils.getMapKeyFromAny(obj, "playlistPanelRenderer")
            if (panel != null) {
                val t = getText(panel["titleText"] ?: YoutubeUtils.getMapKeyFromAny(panel, "titleText"))
                    .ifBlank { getText(panel["title"] ?: YoutubeUtils.getMapKeyFromAny(panel, "title")) }
                if (t.isNotBlank()) {
                    metadata.title = t
                }
                
                val a = getText(panel["shortBylineText"] ?: YoutubeUtils.getMapKeyFromAny(panel, "shortBylineText"))
                    .ifBlank { getText(panel["longBylineText"] ?: YoutubeUtils.getMapKeyFromAny(panel, "longBylineText")) }
                    .ifBlank { getText(panel["ownerName"] ?: YoutubeUtils.getMapKeyFromAny(panel, "ownerName")) }
                if (a.isNotBlank()) {
                    metadata.author = a
                }
            }

            val metaRenderer = YoutubeUtils.getMapKeyFromAny(obj, "playlistMetadataRenderer")
            if (metaRenderer != null) {
                val t = YoutubeUtils.getStringFromAny(metaRenderer, "title") ?: getText(YoutubeUtils.getMapKeyFromAny(metaRenderer, "title"))
                if (!t.isNullOrBlank()) {
                    metadata.title = t
                }
                val d = YoutubeUtils.getStringFromAny(metaRenderer, "description") ?: getText(YoutubeUtils.getMapKeyFromAny(metaRenderer, "description"))
                if (!d.isNullOrBlank()) metadata.description = d
            }

            val hasPlaylistId = obj.containsKey("playlistId")
            val hasTitleInfo = obj.containsKey("titleText") || obj.containsKey("title")
            if (hasPlaylistId && hasTitleInfo) {
                val t = getText(obj["titleText"] ?: YoutubeUtils.getMapKeyFromAny(obj, "titleText"))
                    .ifBlank { getText(obj["title"] ?: YoutubeUtils.getMapKeyFromAny(obj, "title")) }
                if (t.isNotBlank() && metadata.title.isBlank()) {
                    metadata.title = t
                }
                val a = getText(obj["shortBylineText"] ?: YoutubeUtils.getMapKeyFromAny(obj, "shortBylineText"))
                    .ifBlank { getText(obj["longBylineText"] ?: YoutubeUtils.getMapKeyFromAny(obj, "longBylineText")) }
                    .ifBlank { getText(obj["ownerName"] ?: YoutubeUtils.getMapKeyFromAny(obj, "ownerName")) }
                if (a.isNotBlank() && metadata.author.isBlank()) {
                    metadata.author = a
                }
            }

            val ownerRenderer = obj["videoOwnerRenderer"] as? Map<*, *>
                ?: YoutubeUtils.getMapKeyFromAny(obj, "videoOwnerRenderer")
            if (ownerRenderer != null) {
                val sub = getText(ownerRenderer["subscriberCountText"] ?: YoutubeUtils.getMapKeyFromAny(ownerRenderer, "subscriberCountText"))
                if (sub.isNotBlank()) metadata.subscriberCount = sub
                
                val avatar = YoutubeUtils.getBestThumbnail(ownerRenderer["thumbnail"] ?: YoutubeUtils.getMapKeyFromAny(ownerRenderer, "thumbnail"))
                if (!avatar.isNullOrBlank()) metadata.channelAvatar = avatar
                
                val browseId = YoutubeUtils.getMapKeyFromAny(ownerRenderer, "navigationEndpoint")
                    ?.let { YoutubeUtils.getMapKeyFromAny(it, "browseEndpoint") }
                    ?.let { YoutubeUtils.getStringFromAny(it, "browseId") }
                if (!browseId.isNullOrBlank()) metadata.channelId = browseId
                
                val vAuth = getText(ownerRenderer["title"] ?: YoutubeUtils.getMapKeyFromAny(ownerRenderer, "title"))
                if (vAuth.isNotBlank()) {
                    metadata.videoAuthor = vAuth
                }
            }

            for (value in obj.values) {
                findPlaylistMetadataRecursive(value, metadata, depth + 1)
            }
        } else if (obj is List<*>) {
            for (item in obj) {
                findPlaylistMetadataRecursive(item, metadata, depth + 1)
            }
        }
    }

    private val directPageCache = ConcurrentHashMap<String, TvSeriesLoadResponse>()

    internal fun cacheChannelResponse(url: String, page: TvSeriesLoadResponse) {
        if (directPageCache.size >= 16) directPageCache.clear()
        directPageCache["${Loc.requestLocale().key}|$url"] = page
    }

    private data class NativeChannelSort(val label: String, val token: String)

    // Normal channels expose three sort chips. Membership channels place the
    // same three sort actions inside the first chip's sheet; the other top-level
    // chips are membership/public filters, NOT sort choices.
    private fun nativeChannelSort(data: Map<String, Any>?): List<NativeChannelSort>? {
        val tabs = (safeGet(data, "contents", "twoColumnBrowseResultsRenderer", "tabs")
            ?: safeGet(data, "contents", "singleColumnBrowseResultsRenderer", "tabs")) as? List<*>
            ?: return null
        val tab = tabs.firstOrNull { safeGet(it, "tabRenderer", "selected") == true }
            ?: return null
        val chips = safeGet(tab, "tabRenderer", "content", "richGridRenderer",
            "header", "chipBarViewModel", "chips") as? List<*> ?: return null

        val sheetItems = safeGet(chips.firstOrNull(), "chipViewModel", "tapCommand",
            "innertubeCommand", "showSheetCommand", "panelLoadingStrategy",
            "inlineContent", "sheetViewModel", "content", "listViewModel",
            "listItems") as? List<*>
        if (sheetItems != null) {
            val sort = sheetItems.mapNotNull { item ->
                val entry = safeGet(item, "listItemViewModel") as? Map<*, *>
                    ?: return@mapNotNull null
                val label = getText(entry["title"])
                val commands = safeGet(entry, "rendererContext", "commandContext",
                    "onTap", "innertubeCommand", "commandExecutorCommand", "commands") as? List<*>
                val token = commands?.firstNotNullOfOrNull {
                    safeGet(it, "continuationCommand", "token") as? String
                }
                if (label.isBlank() || token.isNullOrBlank()) null
                else NativeChannelSort(label, token)
            }
            return sort.takeIf { it.size >= 3 }?.take(3)
        }

        return chips.mapNotNull { chip ->
            val view = safeGet(chip, "chipViewModel") as? Map<*, *>
                ?: return@mapNotNull null
            val label = getText(view["text"]).ifBlank { getText(view["accessibilityLabel"]) }
            val token = safeGet(view, "tapCommand", "innertubeCommand",
                "continuationCommand", "token") as? String
            if (label.isBlank() || token.isNullOrBlank()) null
            else NativeChannelSort(label, token)
        }.takeIf { it.size >= 3 }?.take(3)
    }

    private fun rememberChannelSortLabels(channel: String, data: Map<String, Any>?, locale: Loc.RequestLocale) {
        val labels = nativeChannelSort(data)?.map { it.label } ?: return
        val key = "${normalizedChannelUrl(channel)}|${locale.key}"
        channelSortLabels[key] = labels
    }

    internal fun channelLoadedPages(url: String, tab: String): Int =
        Companion.channelLoadedPages(url, tab, Loc.requestLocale().key)

    internal fun channelHasMorePages(url: String, tab: String): Boolean =
        Companion.channelHasMorePages(url, tab, Loc.requestLocale().key)

    internal suspend fun loadChannelPages(url: String, targetPages: Int, tab: String): TvSeriesLoadResponse? =
        loadPage(url, direct = false, channelTargetPages = targetPages,
            channelExpansionTab = tab) as? TvSeriesLoadResponse

    override suspend fun load(url: String): LoadResponse {
        val requestLocale = Loc.requestLocale()
        val cached = directPageCache.remove("${requestLocale.key}|$url")
        val response = cached ?: loadPage(url, direct = false, requestLocale = requestLocale)
        if (url.contains("/shorts/") && response is TvSeriesLoadResponse) {
            YoutubeUtils.extractYoutubeId(url)?.let { videoId ->
                val episode = response.episodes.firstOrNull {
                    YoutubeUtils.extractYoutubeId(it.data) == videoId
                }?.episode
                if (episode != null && episode > 0) {
                    val rangeSize = if (Globals.isLayout(Globals.TV or Globals.EMULATOR)) 50 else 20
                    val start = ((episode - 1) / rangeSize) * rangeSize + 1
                    val id = response.uniqueUrl.replace(mainUrl, "").replace("/", "").hashCode()
                    if (getResultEpisode(id) != start) setResultEpisode(id, start)
                }
            }
        }
        return response
    }

    /** The new native Home keeps immutable DTOs, not legacy SearchResponse objects.
     * Its video cards are the same MovieSearchResponse fields used by quickPlaybackPage.
     */
    internal fun composeHomeCard(title: String, url: String, poster: String?): SearchResponse =
        newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster }

    /** Construct the initial player episode list from the home card, with no HTTP. */
    internal suspend fun quickPlaybackPage(card: SearchResponse): TvSeriesLoadResponse {
        val url = card.url
        val videoId = YoutubeUtils.extractYoutubeId(url) ?: error("Invalid YouTube video")
        val shorts = url.contains("/shorts/")
        val list = if (shorts) {
            if (url.contains("ctx=search")) {
                synchronized(searchShorts) { searchShorts.map { it.copy() } }
            } else homeShortEpisodes(url)
        } else emptyList()
        val episodes = if (list.isNotEmpty() &&
            list.any { YoutubeUtils.extractYoutubeId(it.data) == videoId }) {
            list.onEachIndexed { index, episode -> episode.episode = index + 1 }
        } else listOf(newEpisode(url) {
            name = card.name
            posterUrl = card.posterUrl
            episode = 1
        })
        return newTvSeriesLoadResponse(card.name, url, TvType.TvSeries, episodes) {
            posterUrl = card.posterUrl
            plot = "\u200b"
        }
    }

    /** Supply a network-free detail fallback for Back, for both videos and Shorts. */
    internal fun cacheDirectReturnPage(url: String, page: TvSeriesLoadResponse) {
        if (directPageCache.size >= 16) directPageCache.clear()
        directPageCache["${Loc.requestLocale().key}|$url"] = page
    }

    /** Fetch HTML metadata only after stream links resolve; never block initial playback. */
    internal suspend fun prefetchDirectDetails(url: String): TvSeriesLoadResponse? {
        val requestLocale = Loc.requestLocale()
        val page = loadPage(url, direct = true, requestLocale = requestLocale)
            as? TvSeriesLoadResponse ?: return null
        if (directPageCache.size >= 16) directPageCache.clear()
        directPageCache["${requestLocale.key}|$url"] = page
        return page
    }

    /** HTML-only detail path; initial playback uses quickPlaybackPage(). */
    internal suspend fun loadForDirectPlayback(url: String): LoadResponse =
        loadPage(url, direct = true)

    private suspend fun loadPage(
        url: String, direct: Boolean, channelTargetPages: Int = 2,
        channelExpansionTab: String? = null,
        requestLocale: Loc.RequestLocale = Loc.requestLocale()
    ): LoadResponse {
        prepareMetadataLocale(requestLocale)
        val ytInterceptor = YouTubeInterceptor(this, requestLocale)
        if (url.contains("/shorts/")) {
            val videoId = YoutubeUtils.extractYoutubeId(url) ?: "video"
            val useSearchList = url.contains("ctx=search")
            val clickedSnapshot = clickedHomeShorts
            var targetEpisodes = if (useSearchList) {
                synchronized(searchShorts) { searchShorts.map { it.copy() } }
            } else homeShortEpisodes(url, clickedSnapshot)
            if (targetEpisodes.isEmpty()) {
                targetEpisodes = listOf(newEpisode(url) {
                    name = "Shorts Video"
                    posterUrl = YoutubeUtils.getShortsEpisodeThumbnail(videoId)
                    episode = 1
                })
            }
            targetEpisodes.forEachIndexed { index, ep -> ep.episode = index + 1 }

            var shortTitle = targetEpisodes.find {
                YoutubeUtils.extractYoutubeId(it.data) == videoId
            }?.name ?: "Shorts Video"
            var channelName = ""
            var channelId = ""
            var channelAvatar = ""
            var subscriberCount = ""
            val watchUrl = "https://www.youtube.com/watch?v=$videoId"
            val response = withContext(Dispatchers.IO) {
                try {
                    app.get(watchUrl, headers = mapOf("Referer" to "https://www.youtube.com/"), interceptor = ytInterceptor)
                } catch (e: Exception) {
                    logError(e)
                    null
                }
            }
            val html = response?.text ?: ""
            val videoDetails = extractVideoDetails(html)
            val htmlTags = videoKeywords(videoDetails)
            val shortsDescription = (videoDetails?.get("shortDescription") as? String).orEmpty()
            val (cleanShortsDescription, descriptionTags) = extractDescriptionHashtags(shortsDescription)
            val displayTags = (descriptionTags + htmlTags).distinctBy { it.lowercase() }.take(10)
            val htmlUploader = (videoDetails?.get("author") as? String).orEmpty()
            val data = extractWatchContents(html)

            val recs = mutableListOf<SearchResponse>()

            if (data != null) {
                val resultsContents = safeGet(data, "contents", "twoColumnWatchNextResults", "results", "results", "contents") as? List<*>
                resultsContents?.forEach { item ->
                    val m = item as? Map<*, *>
                    val primary = m?.get("videoPrimaryInfoRenderer") as? Map<*, *>
                    if (primary != null) {
                        val t = extractTitle(primary["title"] as? Map<*, *>)
                        if (!t.isNullOrBlank()) shortTitle = t
                    }
                    val secondary = m?.get("videoSecondaryInfoRenderer") as? Map<*, *>
                    if (secondary != null) {
                        val owner = safeGet(secondary, "owner", "videoOwnerRenderer") as? Map<*, *>
                        if (owner != null) {
                            channelName = extractTitle(owner["title"] as? Map<*, *>) ?: ""
                            channelAvatar = YoutubeUtils.getBestThumbnail(owner["thumbnail"]) ?: ""
                            subscriberCount = getText(owner["subscriberCountText"])
                            
                            channelId = safeGet(owner, "navigationEndpoint", "browseEndpoint", "browseId") as? String ?: ""
                            if (channelId.isEmpty()) {
                                val curl = safeGet(owner, "navigationEndpoint", "commandMetadata", "webCommandMetadata", "url") as? String
                                if (!curl.isNullOrBlank()) channelId = curl.substringAfterLast("/")
                            }
                        }
                    }
                }
                
                val secondaryResults = safeGet(data, "contents", "twoColumnWatchNextResults", "secondaryResults", "secondaryResults", "results")
                if (secondaryResults != null) {
                    processRecursive(
                        secondaryResults, recs, mutableSetOf(videoId), false,
                        recordShorts = false, metadataLocale = requestLocale.key
                    )
                }
                
            } else {
                targetEpisodes.forEach { ep ->
                    val epVidId = YoutubeUtils.extractYoutubeId(ep.data)
                    if (epVidId != null) {
                        ep.posterUrl = YoutubeUtils.getShortsEpisodeThumbnail(epVidId)
                        val boundMeta = boundCardMetadata(ep.data)?.description()
                        if (ep.description.isNullOrBlank() && !boundMeta.isNullOrBlank()) ep.description = boundMeta
                    }
                }
            }

            targetEpisodes = expandShortEpisodes(url, targetEpisodes, recs, clickedSnapshot)
            val currentEpIndex = targetEpisodes.indexOfFirst {
                YoutubeUtils.extractYoutubeId(it.data) == videoId
            }.let { if (it >= 0) it + 1 else 1 }

            var ep1Views = ""
            val foundRenderers = mutableListOf<Map<*, *>>()
            findAllRenderers(data, foundRenderers)
            
            val viewCountRenderer = foundRenderers.firstOrNull { it.containsKey("shortViewCount") }
            if (viewCountRenderer != null) {
                val vCount = getText(viewCountRenderer["shortViewCount"] ?: viewCountRenderer["viewCount"])
                if (vCount.isNotBlank()) {
                    ep1Views = vCount.stripWhitespace()
                }
            }

            if (ep1Views.isBlank()) {
                val viewMatch = VIEW_COUNT_REGEX.find(html)
                if (viewMatch != null) ep1Views = viewMatch.groupValues[1].stripWhitespace()
            }
            
            val cViews = ep1Views.ifBlank { "Playing" }
            val mainTargetEp = targetEpisodes.find { it.episode == currentEpIndex }
            val oldMeta = mainTargetEp?.let { boundCardMetadata(it.data, expectedLocale = requestLocale.key) }
                ?: boundCardMetadata(url, expectedLocale = requestLocale.key) ?: CardMetadata()
            val seconds = videoDetails?.get("lengthSeconds")?.toString()?.toLongOrNull()?.takeIf { it > 0 }
            val detailDuration = badgeDuration(seconds)
            val detailMeta = oldMeta.copy(duration = detailDuration.ifBlank { oldMeta.duration }, views = ep1Views.ifBlank { oldMeta.views }, channel = channelName.ifBlank { oldMeta.channel })
            updateBoundCardMetadata(url, requestLocale.key) { detailMeta }
            if (mainTargetEp != null) {
                mainTargetEp.description = cViews
                bindCardMetadata(mainTargetEp.data, detailMeta, requestLocale.key, false)
            }

            val finalTitle = "#$currentEpIndex $shortTitle".replace("##", "#")
            val finalPlot = descriptionAsHtml(cleanShortsDescription).ifBlank { "\u200b" }

            rememberChannel(url, channelName, channelId)
            // One response list; avoid map() plus addAll() intermediate copies.
            val finalRecs = ArrayList<SearchResponse>(targetEpisodes.size)
            for (ep in targetEpisodes) {
                val formattedTitle = "#${ep.episode} [Shorts] ${ep.name}"
                
                val metadata = if (ep === mainTargetEp) detailMeta else boundCardMetadata(ep.data, expectedLocale = requestLocale.key)
                finalRecs.add(newMetadataCard(formattedTitle, ep.data, ep.posterUrl, metadata, requestLocale.key))
            }

            return newTvSeriesLoadResponse(finalTitle, url, TvType.TvSeries, targetEpisodes) {
                this.posterUrl = YoutubeUtils.getShortsSearchPoster(videoId)
                this.plot = finalPlot
                this.recommendations = finalRecs

                if (displayTags.isNotEmpty()) this.tags = displayTags

                val actorList = mutableListOf<ActorData>()
                if (channelName.isNotBlank()) {
                    actorList.add(ActorData(Actor(channelName, channelAvatar)))
                } else if (htmlUploader.isNotBlank()) {
                    actorList.add(ActorData(Actor(htmlUploader, channelAvatar)))
                }
                if (subscriberCount.isNotBlank()) {
                    actorList.add(ActorData(Actor(subscriberCount, "https://raw.githubusercontent.com/hsp1020/TestPlugins/master/YouTube/Subscribe.jpg")))
                }
                if (actorList.isNotEmpty()) {
                    this.actors = actorList
                }
            }
        }

        if (url.contains("/@") || url.contains("/channel/") || url.contains("/c/") || url.contains("/user/")) {
            try {
                var cleanUrl = url.substringBefore("?").removeSuffix("/")
                val tabKeywords = listOf("/featured", "/shorts", "/streams", "/playlists", "/community", "/about", "/videos")
                for (keyword in tabKeywords) {
                    if (cleanUrl.endsWith(keyword)) {
                        cleanUrl = cleanUrl.removeSuffix(keyword)
                        break
                    }
                }

                val channelUrl = "$cleanUrl/videos"
                val pageTarget = channelTargetPages.coerceAtLeast(1)
                val headerKey = "${normalizedChannelUrl(cleanUrl)}|${requestLocale.key}"
                // Expansion reuses metadata only when both tab caches are still valid
                // for the current channel, language, and sort order.
                val cachedHeader = if (channelExpansionTab == "videos" || channelExpansionTab == "shorts") {
                    val now = System.currentTimeMillis()
                    val tabsValid = synchronized(channelTabCache) {
                        listOf("videos", "shorts").all { tab ->
                            val cached = channelTabCache[channelCacheKey(cleanUrl, tab, requestLocale.key)]
                            cached != null && cached.episodes.isNotEmpty() &&
                                (now - cached.savedAtMs) in 0L..(
                                    if (cached.nextToken.isNullOrBlank()) CHANNEL_TAB_REUSE_MS
                                    else CHANNEL_HEADER_REUSE_MS
                                )
                        }
                    }
                    if (tabsValid) synchronized(channelHeaderCache) {
                        channelHeaderCache[headerKey]?.takeIf {
                            !it.apiKey.isNullOrBlank() &&
                                (now - it.savedAtMs) in 0L..CHANNEL_HEADER_REUSE_MS
                        }
                    } else null
                } else null

                val response = if (cachedHeader == null) withContext(Dispatchers.IO) {
                    app.get(channelUrl, interceptor = ytInterceptor)
                } else null
                val html = response?.text.orEmpty()
                val data = if (response != null) {
                    extractChannelInitialData(html) ?: throw ErrorLoadingException("Failed to extract channel data")
                } else null
                if (data != null) rememberChannelSortLabels(cleanUrl, data, requestLocale)
                val channelTabs = (safeGet(data, "contents", "twoColumnBrowseResultsRenderer", "tabs")
                    ?: safeGet(data, "contents", "singleColumnBrowseResultsRenderer", "tabs")) as? List<*>
                fun channelTabTitle(suffix: String): String? = channelTabs?.firstNotNullOfOrNull { tab ->
                    val endpoint = safeGet(tab, "tabRenderer", "endpoint",
                        "commandMetadata", "webCommandMetadata", "url") as? String
                    if (endpoint?.substringBefore("?")?.endsWith(suffix) == true) {
                        (safeGet(tab, "tabRenderer", "title") as? String)?.takeIf { it.isNotBlank() }
                    } else null
                }
                val videosTitle = cachedHeader?.videosTitle ?: channelTabTitle("/videos")
                val shortsTitle = cachedHeader?.shortsTitle ?: channelTabTitle("/shorts")

                val apiKey = cachedHeader?.apiKey ?: YoutubeUtils.findConfig(html, "INNERTUBE_API_KEY")
                val clientVersion = cachedHeader?.clientVersion
                    ?: YoutubeUtils.findConfig(html, "INNERTUBE_CLIENT_VERSION") ?: YoutubeUtils.DEFAULT_CLIENT_VERSION
                val visitorData = cachedHeader?.visitorData ?: YoutubeUtils.findConfig(html, "VISITOR_DATA")

                var channelDescription = cachedHeader?.description ?: channelDescriptionFromData(data)
                if (cachedHeader == null && channelDescription.isBlank()) {
                    try {
                        val aboutResponse = withContext(Dispatchers.IO) {
                            app.get("$cleanUrl/about", interceptor = ytInterceptor)
                        }
                        val aboutData = extractYtInitialData(aboutResponse.text)
                        channelDescription = channelDescriptionFromData(aboutData)
                        if (channelDescription.isBlank()) {
                            channelDescription = aboutViewDescription(aboutData)
                        }
                        if (channelDescription.isBlank()) {
                            channelDescription = aboutResponse.document
                                .selectFirst("meta[property=og:description]")?.attr("content").orEmpty()
                        }
                    } catch (e: Exception) {
                        logError(e)
                    }
                }
                if (channelDescription.isBlank()) {
                    channelDescription = response?.document
                        ?.selectFirst("meta[property=og:description]")?.attr("content").orEmpty()
                }
                
                val header = safeGet(data, "header", "c4TabbedHeaderRenderer")
                    ?: safeGet(data, "header", "pageHeaderRenderer")

                val title = cachedHeader?.title ?: extractTitle(safeGet(header, "title") as? Map<*, *>)
                    ?: extractTitle(safeGet(header, "pageTitle") as? Map<*, *>)
                    ?: safeGet(header, "content", "pageHeaderViewModel", "title", "dynamicTextViewModel", "text", "content") as? String
                    ?: response?.document?.selectFirst("meta[property=og:title]")?.attr("content")
                    ?: "YouTube Channel"

                val poster = cachedHeader?.poster ?: YoutubeUtils.getBestThumbnail(safeGet(header, "avatar"))
                    ?: YoutubeUtils.getBestThumbnail(safeGet(header, "content", "pageHeaderViewModel", "image", "decoratedAvatarViewModel", "avatar", "avatarViewModel", "image"))
                    ?: response?.document?.selectFirst("meta[property=og:image]")?.attr("content")

                if (channelDescription.isBlank()) {
                    channelDescription = "\u200b"
                }

                var subscriberCount = cachedHeader?.subscriberCount.orEmpty()
                var videoCount = cachedHeader?.videoCount.orEmpty()
                val metaParts = mutableListOf<String>()

                val rows = safeGet(header, "content", "pageHeaderViewModel", "metadata", "contentMetadataViewModel", "metadataRows") as? List<*>
                    ?: safeGet(header, "metadata", "pageHeaderViewModel", "metadata", "contentMetadataViewModel", "metadataRows") as? List<*>
                
                rows?.forEach { row ->
                    val parts = safeGet(row, "metadataParts") as? List<*>
                    parts?.forEach { part ->
                        val text = getText(safeGet(part, "text"))
                        if (text.isNotBlank()) {
                            metaParts.add(text)
                        }
                    }
                }

                if (cachedHeader == null && metaParts.isNotEmpty()) {
                    if (metaParts.size >= 3) {
                        subscriberCount = metaParts[metaParts.size - 2]
                        videoCount = metaParts[metaParts.size - 1]
                    } else if (metaParts.size == 2) {
                        subscriberCount = metaParts[0]
                        videoCount = metaParts[1]
                    }
                } else if (cachedHeader == null) {
                    subscriberCount = getText(safeGet(header, "subscriberCountText"))
                    videoCount = getText(safeGet(header, "videosCountText") ?: safeGet(header, "videoCountText"))
                }

                fun findContinuationFromItems(items: List<*>?): String? {
                    if (items == null) return null
                    for (it in items) {
                        val m = it as? Map<*, *> ?: continue
                        val token = findTokenRecursive(m)
                        if (!token.isNullOrBlank()) return token
                    }
                    return null
                }

                suspend fun fetchTab(tabUrl: String): List<Episode> {
                    val baseTabUrl = tabUrl.substringBefore("?")
                    val tabName = if (baseTabUrl.endsWith("/shorts")) "shorts" else "videos"
                    val cacheKey = channelCacheKey(cleanUrl, tabName, requestLocale.key)
                    val startedMs = System.currentTimeMillis()
                    val snapshot = synchronized(channelTabCache) {
                        channelTabCache[cacheKey]?.let { item ->
                            val allowedAge = if (item.nextToken.isNullOrBlank()) CHANNEL_TAB_REUSE_MS else 30 * 60_000L
                            if (startedMs - item.savedAtMs in 0L..allowedAge) item
                            else {
                                channelTabCache.remove(cacheKey)
                                null
                            }
                        }
                    }
                    // An expansion must not advance the other tab's continuation.
                    val tabPageTarget = if (channelExpansionTab == null ||
                        channelExpansionTab == tabName) pageTarget
                        else snapshot?.pagesFetched ?: 1
                    if (snapshot != null && (snapshot.pagesFetched >= tabPageTarget ||
                            snapshot.nextToken.isNullOrBlank())) {
                        return snapshot.episodes.map { it.copy() }
                    }
                    val tabEpisodes = snapshot?.episodes?.map { it.copy() }?.toMutableList()
                        ?: mutableListOf()
                    var cacheable = true
                    var pagesFetchedLocal = snapshot?.pagesFetched ?: 1
                    var currentToken: String? = snapshot?.nextToken
                    val requestedTokens = LinkedHashSet(snapshot?.recentTokens.orEmpty())
                    try {
                        if (snapshot == null) {
                        // The channel header already fetched and parsed /videos.
                        var tabData = if (tabUrl == channelUrl && data != null) data else {
                            val tabHtml = app.get(tabUrl, interceptor = ytInterceptor).text
                            extractChannelInitialData(tabHtml) ?: return emptyList()
                        }

                        var initialItems: List<*>? = null
                        val tabs = (safeGet(tabData, "contents", "twoColumnBrowseResultsRenderer", "tabs")
                            ?: safeGet(tabData, "contents", "singleColumnBrowseResultsRenderer", "tabs")) as? List<*>
                        if (tabs != null) {
                            val targetPath = when {
                                baseTabUrl.endsWith("/videos") -> "/videos"
                                baseTabUrl.endsWith("/shorts") -> "/shorts"
                                else -> ""
                            }

                            val matchingTab = tabs.firstOrNull { tab ->
                                val commandUrl = safeGet(tab, "tabRenderer", "endpoint", "commandMetadata", "webCommandMetadata", "url") as? String
                                commandUrl != null && targetPath.isNotEmpty() &&
                                    commandUrl.endsWith(targetPath) &&
                                    safeGet(tab, "tabRenderer", "content") != null
                            }

                            val tabToUse = matchingTab ?: run {
                                val selectedTab = tabs.firstOrNull { tab ->
                                    safeGet(tab, "tabRenderer", "selected") == true
                                }
                                val selectedUrl = safeGet(selectedTab, "tabRenderer", "endpoint", "commandMetadata", "webCommandMetadata", "url") as? String

                                if (targetPath == "/videos" && selectedUrl?.endsWith("/shorts") == true) {
                                    return@run null
                                }
                                if (targetPath == "/shorts" && selectedUrl?.endsWith("/videos") == true) {
                                    return@run null
                                }
                                selectedTab
                            }

                            val activeContent = safeGet(tabToUse, "tabRenderer", "content") as? Map<*, *>
                            if (activeContent?.containsKey("richGridRenderer") == true) {
                                initialItems = safeGet(activeContent, "richGridRenderer", "contents") as? List<*>
                            } else if (activeContent?.containsKey("gridRenderer") == true) {
                                initialItems = safeGet(activeContent, "gridRenderer", "items") as? List<*>
                            } else if (activeContent?.containsKey("sectionListRenderer") == true) {
                                initialItems = safeGet(activeContent, "sectionListRenderer", "contents") as? List<*>
                            }

                            if (initialItems == null && targetPath.isEmpty()) {
                                for (tab in tabs) {
                                    val tabMap = tab as? Map<*, *>
                                    val tabRenderer = tabMap?.get("tabRenderer") as? Map<*, *>
                                    val tabContent = tabRenderer?.get("content") as? Map<*, *>
                                    if (tabContent?.containsKey("richGridRenderer") == true) {
                                        initialItems = safeGet(tabContent, "richGridRenderer", "contents") as? List<*>
                                        break
                                    }
                                    if (tabContent?.containsKey("gridRenderer") == true) {
                                        initialItems = safeGet(tabContent, "gridRenderer", "items") as? List<*>
                                        break
                                    }
                                }
                            }
                        }

                        // Some channel header responses contain metadata but an empty tab grid.
                        // Retry /videos only in that case; normally the existing HTML is reused.
                        if (initialItems.isNullOrEmpty() && tabUrl == channelUrl) {
                            val refreshedData = extractChannelInitialData(
                                app.get(tabUrl, interceptor = ytInterceptor).text
                            )
                            if (refreshedData != null) {
                                tabData = refreshedData
                                val refreshedTabs = (safeGet(refreshedData, "contents", "twoColumnBrowseResultsRenderer", "tabs")
                                    ?: safeGet(refreshedData, "contents", "singleColumnBrowseResultsRenderer", "tabs")) as? List<*>
                                val refreshedTab = refreshedTabs?.firstOrNull {
                                    (safeGet(it, "tabRenderer", "endpoint", "commandMetadata", "webCommandMetadata", "url")
                                        as? String)?.endsWith("/videos") == true &&
                                        safeGet(it, "tabRenderer", "content") != null
                                } ?: refreshedTabs?.firstOrNull {
                                    safeGet(it, "tabRenderer", "selected") == true &&
                                        safeGet(it, "tabRenderer", "content") != null
                                }
                                val refreshedContent = safeGet(refreshedTab, "tabRenderer", "content")
                                initialItems = (safeGet(refreshedContent, "richGridRenderer", "contents")
                                    ?: safeGet(refreshedContent, "gridRenderer", "items")
                                    ?: safeGet(refreshedContent, "sectionListRenderer", "contents")) as? List<*>
                            }
                        }

                        // Apply server-provided browse reload token before any pagination.
                        val mode = channelSortMode(cleanUrl)
                        var sortedNextToken: String? = null
                        if (mode != ChannelSortMode.LATEST) {
                            val options = nativeChannelSort(tabData)
                            val index = if (mode == ChannelSortMode.POPULAR) 1 else 2
                            val token = options?.getOrNull(index)?.token
                            if (!token.isNullOrBlank() && !apiKey.isNullOrBlank()) {
                                val sorted = app.post(
                                    "$mainUrl/youtubei/v1/browse?key=$apiKey",
                                    json = mapOf("context" to mapOf("client" to mapOf(
                                        "clientName" to "WEB", "clientVersion" to clientVersion,
                                        "hl" to requestLocale.language, "gl" to requestLocale.country,
                                        "visitorData" to (visitorData ?: ""), "platform" to "DESKTOP"
                                    )), "continuation" to token),
                                    headers = mapOf(
                                        "X-Youtube-Client-Name" to "WEB",
                                        "X-Youtube-Client-Version" to clientVersion
                                    ),
                                    interceptor = ytInterceptor
                                ).parsedSafe<Map<String, Any>>()
                                val sortedItems = findContinuationItemsRecursive(sorted)
                                val sortedEpisodes = mutableListOf<Episode>()
                                if (!sortedItems.isNullOrEmpty()) {
                                    extractVideosFromItems(sortedItems, sortedEpisodes, tabName == "shorts")
                                }
                                if (sortedEpisodes.isNotEmpty()) {
                                    initialItems = sortedItems
                                } else {
                                    // A reload response may wrap items in a different action.
                                    // Re-scan every supported renderer, preserving server order.
                                    val renderers = mutableListOf<Map<*, *>>()
                                    findAllRenderers(sorted, renderers)
                                    val flattened = renderers.map { mapOf("lockupViewModel" to it) }
                                    extractVideosFromItems(flattened, sortedEpisodes, tabName == "shorts")
                                    if (sortedEpisodes.isNotEmpty()) initialItems = flattened
                                }
                                if (sortedEpisodes.isEmpty()) {
                                    throw ErrorLoadingException("YouTube channel sorting returned no playable videos: $tabName / $mode")
                                }
                                sortedNextToken = findTokenRecursive(sorted)
                            } else if (tabName == "videos") {
                                throw ErrorLoadingException("YouTube channel sort token unavailable: $mode")
                            }
                        }
                        if (initialItems != null) {
                            extractVideosFromItems(initialItems, tabEpisodes, baseTabUrl.endsWith("/shorts"))
                        }

                        currentToken = sortedNextToken ?: findContinuationFromItems(initialItems)
                        if (currentToken.isNullOrBlank() && mode == ChannelSortMode.LATEST) {
                            val conts = findContinuationItemsRecursive(tabData)
                            currentToken = findContinuationFromItems(conts)
                        }

                        }
                        while (!currentToken.isNullOrBlank() && pagesFetchedLocal < tabPageTarget && !apiKey.isNullOrBlank()) {
                            if (!requestedTokens.add(currentToken)) {
                                currentToken = null
                                break
                            }
                            try {
                                pagesFetchedLocal += 1
                                val apiUrl = "$mainUrl/youtubei/v1/browse?key=$apiKey"
                                val payload = mapOf(
                                    "context" to mapOf(
                                        "client" to mapOf(
                                            "clientName" to "WEB",
                                            "clientVersion" to clientVersion,
                                            "hl" to requestLocale.language,
                                            "gl" to requestLocale.country,
                                            "visitorData" to (visitorData ?: ""),
                                            "platform" to "DESKTOP"
                                        )
                                    ),
                                    "continuation" to currentToken
                                )
                                val headers = mapOf("X-Youtube-Client-Name" to "WEB", "X-Youtube-Client-Version" to clientVersion)
                                val httpResponse = app.post(apiUrl, json = payload, headers = headers, interceptor = ytInterceptor)
                                val responseBody = httpResponse.body.bytes()
                                var javaContinuationItems = streamChannelContinuationItems(responseBody)
                                if (javaContinuationItems == null) {
                                    @Suppress("UNCHECKED_CAST")
                                    val fullResponse = runCatching {
                                        mapper.readValue(responseBody, Map::class.java) as? Map<String, Any>
                                    }.getOrNull()
                                    if (fullResponse != null) {
                                        javaContinuationItems = findContinuationItemsRecursive(fullResponse)
                                    }
                                }
                                if (javaContinuationItems == null) {
                                    cacheable = false
                                    break
                                }
                                extractVideosFromItems(javaContinuationItems, tabEpisodes, baseTabUrl.endsWith("/shorts"))
                                currentToken = findContinuationFromItems(javaContinuationItems)
                                    ?.takeUnless { it in requestedTokens }
                            } catch (e: Exception) {
                                cacheable = false
                                break
                            }
                        }
                        if (tabEpisodes.isEmpty() && currentToken.isNullOrBlank()) {
                            cacheable = false
                        }
                        if (!currentToken.isNullOrBlank() && apiKey.isNullOrBlank()) {
                            cacheable = false
                        } else if (!currentToken.isNullOrBlank() && pagesFetchedLocal < tabPageTarget) {
                            cacheable = false
                        }
                    } catch (e: Exception) {
                        cacheable = false
                        logError(e)
                    }
                    if (cacheable && tabEpisodes.isNotEmpty()) {
                        synchronized(channelTabCache) {
                            channelTabCache[cacheKey] = CachedChannelTab(
                                tabEpisodes.map { it.copy() }, System.currentTimeMillis(),
                                pagesFetchedLocal, currentToken, requestedTokens.toList().takeLast(32).toSet()
                            )
                        }
                    }
                    return tabEpisodes
                }
                
                val pair: Pair<List<Episode>, List<Episode>> = kotlinx.coroutines.coroutineScope {
                    val videosDeferred = async { fetchTab("$cleanUrl/videos") }
                    val shortsDeferred = async { fetchTab("$cleanUrl/shorts") }
                    Pair(videosDeferred.await(), shortsDeferred.await())
                }
                // Keep only the small header fields, not HTML, DOM or the JSON tree.
                if (cachedHeader == null && data != null) synchronized(channelHeaderCache) {
                    channelHeaderCache[headerKey] = CachedChannelHeader(
                        title, poster, channelDescription, subscriberCount, videoCount,
                        videosTitle, shortsTitle, apiKey, clientVersion, visitorData,
                        System.currentTimeMillis()
                    )
                }

                val videosEpisodes = pair.first
                val shortsEpisodes = pair.second

                val allEpisodes = mutableListOf<Episode>()

                if (videosEpisodes.isNotEmpty()) {
                    videosEpisodes.forEachIndexed { index, ep ->
                        ep.season = 1
                        ep.episode = index + 1
                        allEpisodes.add(ep)
                    }
                    if (shortsEpisodes.isNotEmpty()) {
                        shortsEpisodes.forEachIndexed { index, ep ->
                            ep.season = 2
                            ep.episode = index + 1
                            allEpisodes.add(ep)
                        }
                    }
                } else if (shortsEpisodes.isNotEmpty()) {
                    shortsEpisodes.forEachIndexed { index, ep ->
                        ep.season = 1
                        ep.episode = index + 1
                        allEpisodes.add(ep)
                    }
                }

                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, allEpisodes) {
                    this.seasonNames = buildList {
                        if (videosEpisodes.isNotEmpty()) {
                            videosTitle?.let { add(SeasonData(season = 1, name = it)) }
                            if (shortsEpisodes.isNotEmpty()) {
                                shortsTitle?.let { add(SeasonData(season = 2, name = it)) }
                            }
                        } else if (shortsEpisodes.isNotEmpty()) {
                            shortsTitle?.let { add(SeasonData(season = 1, name = it)) }
                        }
                    }.ifEmpty { null }
                    this.posterUrl = poster
                    this.plot = descriptionAsHtml(channelDescription).ifBlank { "\u200b" }

                    val actorList = mutableListOf<ActorData>()
                    actorList.add(ActorData(Actor(title, poster ?: "")))
                    
                    if (subscriberCount.isNotBlank()) {
                        actorList.add(ActorData(Actor(subscriberCount, "https://raw.githubusercontent.com/hsp1020/TestPlugins/master/YouTube/Subscribe.jpg")))
                    }
                    if (videoCount.isNotBlank()) {
                        actorList.add(ActorData(Actor(videoCount, "https://raw.githubusercontent.com/hsp1020/TestPlugins/master/YouTube/Videos.jpg")))
                    }
                    if (actorList.isNotEmpty()) {
                        this.actors = actorList
                    }
                }
                
            } catch (e: Exception) {
                logError(e)
            }
        }

        if (url.contains("list=")) {
            try {
                var targetUrl = url
                if (url.contains("playlist?list=")) {
                    val listId = url.substringAfter("list=").substringBefore("&")
                    if (listId.startsWith("RD") || listId.startsWith("UL") || listId.startsWith("MM") || listId.startsWith("RDMM")) {
                        targetUrl = "$mainUrl/watch?list=$listId"
                    }
                }

                val response = app.get(targetUrl, interceptor = ytInterceptor)
                val html = response.text
                
                val data = extractYtInitialData(html) ?: throw ErrorLoadingException("Failed to extract playlist data")

                val playlistMeta = PlaylistMetadata()
                findPlaylistMetadataRecursive(data, playlistMeta)

                var author = playlistMeta.videoAuthor.ifBlank { playlistMeta.author }.ifBlank { "Unknown Channel" }
                var title = playlistMeta.title.ifBlank { "YouTube Playlist" }

                val seenPlaylistIds = mutableSetOf<String>()
                val episodes = extractPlaylistEpisodes(data, seenPlaylistIds, requestLocale.key).toMutableList()

                title = YoutubeUtils.cleanMixTitle(title)

                episodes.forEachIndexed { index, ep ->
                    ep.episode = index + 1
                }

                val playlistPoster = episodes.firstOrNull()?.posterUrl ?: response.document.selectFirst("meta[property=og:image]")?.attr("content")

                rememberChannel(url, author, playlistMeta.channelId)
                val recList = mutableListOf<SearchResponse>()
                
                val episodeResponses = episodes.map { ep ->
                    val formattedTitle = "#${ep.episode} ${ep.name}"
                    
                    newMetadataCard(formattedTitle, ep.data, ep.posterUrl, boundCardMetadata(ep.data), requestLocale.key)
                }
               
                recList.addAll(episodeResponses)
                
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = playlistPoster
                    this.recommendations = recList
                    
                    this.plot = "\u200b" 
                    
                    val actorList = mutableListOf<ActorData>()
                    if (author.isNotBlank()) {
                        actorList.add(ActorData(Actor(author, playlistMeta.channelAvatar)))
                    }
                    if (playlistMeta.subscriberCount.isNotBlank()) {
                        actorList.add(ActorData(Actor(playlistMeta.subscriberCount, "https://raw.githubusercontent.com/hsp1020/TestPlugins/master/YouTube/Subscribe.jpg")))
                    }
                    if (playlistMeta.videoCount.isNotBlank()) {
                        actorList.add(ActorData(Actor(playlistMeta.videoCount, "https://raw.githubusercontent.com/hsp1020/TestPlugins/master/YouTube/Videos.jpg")))
                    }
                    if (actorList.isNotEmpty()) {
                        this.actors = actorList
                    }
                }
                
            } catch (e: Exception) {
                logError(e)
            }
        }          

        // ==========================================
        // 4. [기본 에피소드(단일 비디오) 처리 블록]
        // ==========================================

        val videoId = YoutubeUtils.extractYoutubeId(url) ?: throw ErrorLoadingException("Invalid YouTube URL")

        val response = withContext(Dispatchers.IO) {
            try {
                app.get(url, headers = mapOf("Referer" to "https://www.youtube.com/"), interceptor = ytInterceptor)
            } catch (e: Exception) {
                logError(e)
                null
            }
        }
        val html = response?.text ?: ""
        val videoDetails = extractVideoDetails(html)
        val htmlTags = videoKeywords(videoDetails)
        val htmlUploader = (videoDetails?.get("author") as? String).orEmpty()
        val data = extractWatchContents(html)

        var title = "YouTube Video"
        var plot = (videoDetails?.get("shortDescription") as? String).orEmpty()
        var plotSource = if (plot.isNotBlank()) "player" else "none"
        var poster = YoutubeUtils.buildThumbnailFromId(videoId)

        var channelName = ""
        var channelId = ""
        var channelAvatar = ""
        var subscriberCount = ""

        val recommendations = mutableListOf<SearchResponse>()
        val seenRecIds = mutableSetOf<String>()
        
        // 1화 메인 영상 본문의 정보 노드만 따로 담을 변수
        var primaryMap: Map<*, *>? = null

        if (data != null) {
            val resultsContents = safeGet(data, "contents", "twoColumnWatchNextResults", "results", "results", "contents") as? List<*>

            resultsContents?.forEach { item ->
                val m = item as? Map<*, *>

                val primary = m?.get("videoPrimaryInfoRenderer") as? Map<*, *>
                if (primary != null) {
                    primaryMap = primary // 1화 메인 영상 노드 저장
                    val t = extractTitle(primary["title"] as? Map<*, *>)
                    if (!t.isNullOrBlank()) title = t
                }

                val secondary = m?.get("videoSecondaryInfoRenderer") as? Map<*, *>
                if (secondary != null) {
                    val owner = safeGet(secondary, "owner", "videoOwnerRenderer") as? Map<*, *>
                    if (owner != null) {
                        channelName = extractTitle(owner["title"] as? Map<*, *>) ?: ""
                        channelAvatar = YoutubeUtils.getBestThumbnail(owner["thumbnail"]) ?: ""
                        channelId = safeGet(owner, "navigationEndpoint", "browseEndpoint", "browseId") as? String ?: ""
                        if (channelId.isEmpty()) {
                            val curl = safeGet(owner, "navigationEndpoint", "commandMetadata", "webCommandMetadata", "url") as? String
                            if (!curl.isNullOrBlank()) channelId = curl.substringAfterLast("/")
                        }
                        
                        subscriberCount = getText(owner["subscriberCountText"])
                    }

                    if (plot.isBlank()) {
                        val descObj = secondary["attributedDescription"] as? Map<*, *>
                            ?: secondary["description"] as? Map<*, *>
                        val fullDesc = getText(descObj)
                        if (fullDesc.isNotBlank()) {
                            plot = fullDesc
                            plotSource = "initialData"
                        }
                    }
                }
            }

            val secondaryResults = safeGet(data, "contents", "twoColumnWatchNextResults", "secondaryResults", "secondaryResults", "results")
            if (secondaryResults != null) {
                processRecursive(
                    secondaryResults, recommendations, seenRecIds, false,
                    recordShorts = false, metadataLocale = requestLocale.key
                )
            }

        } else if (response != null) {
            val doc = response.document
            title = doc.selectFirst("meta[property=og:title]")?.attr("content") ?: title
            poster = doc.selectFirst("meta[property=og:image]")?.attr("content") ?: poster
        }
        if (plot.isBlank() && response != null) {
            plot = response.document.selectFirst("meta[property=og:description]")
                ?.attr("content").orEmpty()
            if (plot.isNotBlank()) plotSource = "og"
        }
        if (channelName.isBlank()) channelName = htmlUploader
        val (cleanPlot, descriptionTags) = extractDescriptionHashtags(plot)
        val displayTags = (descriptionTags + htmlTags).distinctBy { it.lowercase() }.take(10)

        rememberChannel(url, channelName, channelId)

        val filteredRecs = recommendations.filter { it.type != TvType.Live && !it.url.contains("/shorts/") }
        val episodes = mutableListOf<Episode>()
        
        var ep1Dur = ""
        val lengthMatch = LENGTH_SECONDS_REGEX.find(html)
        if (lengthMatch != null) {
            try {
                val s = lengthMatch.groupValues[1].toLong()
                ep1Dur = if (s >= 3600) String.format("%d:%02d:%02d", s/3600, (s%3600)/60, s%60) else String.format("%d:%02d", s/60, s%60)
            } catch (e: Exception) {}
        }
        
        var ep1Views = ""
        var ep1Date = ""

        val foundRenderers = mutableListOf<Map<*, *>>()
        findAllRenderers(data, foundRenderers)
        
        val viewCountRenderer = foundRenderers.firstOrNull { it.containsKey("shortViewCount") }
        if (viewCountRenderer != null) {
            val vCount = getText(viewCountRenderer["shortViewCount"] ?: viewCountRenderer["viewCount"])
            if (vCount.isNotBlank()) ep1Views = vCount.stripWhitespace()
        }

        val primaryRenderer = foundRenderers.firstOrNull { it.containsKey("dateText") }
        if (primaryRenderer != null) {
            val dText = getText(primaryRenderer["dateText"])
            if (dText.isNotBlank()) ep1Date = dText.stripWhitespace()
        }

        if (ep1Views.isBlank() && html.isNotEmpty()) {
            val viewMatch = VIEW_COUNT_REGEX.find(html)
            if (viewMatch != null) ep1Views = viewMatch.groupValues[1].stripWhitespace()
        }
        if (ep1Date.isBlank() && html.isNotEmpty()) {
            val dateMatch = PUBLISH_DATE_REGEX.find(html)
            if (dateMatch != null) ep1Date = dateMatch.groupValues[1].stripWhitespace()
        }

        val cDur = ep1Dur.stripWhitespace()
        val cViews = ep1Views.stripWhitespace()
        val cDate = ep1Date.stripWhitespace()
        val cChannel = channelName.stripWhitespace()

        val mainDescParts = listOf(cDur, cViews, cDate, cChannel).filter { it.isNotBlank() && it != "N/A" }
        val mainDescStr = mainDescParts.joinToString(" • ")
        val detailMeta = CardMetadata(cDur, cViews, cDate, cChannel)
        updateBoundCardMetadata(url, requestLocale.key) { old -> CardMetadata(cDur.ifBlank { old.duration }, cViews.ifBlank { old.views }, cDate.ifBlank { old.date }, cChannel.ifBlank { old.channel }) }

        // direct_dub 쿼리를 붙이지 않고 오리지널 URL 그대로 사용
        val episodeUrl = url
    
        // 페이지 전체(data)가 아닌 메인 영상 본문 노드(primaryMap)만 검사하여 가입 버튼/추천 영상 오인 감지 방지
        val mainMembershipLabel = getMembershipLabel(primaryMap)
        val firstEpisodeName = if (!mainMembershipLabel.isNullOrBlank()) "[$mainMembershipLabel] $title" else title

        episodes.add(newEpisode(episodeUrl) {
            this.name = firstEpisodeName
            this.posterUrl = poster
            this.episode = 1
            this.description = mainDescStr.ifBlank { cChannel.ifBlank { "Playing" } }
        }.also { bindCardMetadata(it.data, detailMeta, requestLocale.key, false) })
        
        var epCount = 2
        filteredRecs.forEach { rec ->
            if (rec.url.contains("watch?v=") || rec.url.contains("/shorts/")) {
                val extraMeta = boundCardMetadata(rec.url)?.description()
                val cleanName = rec.name

                episodes.add(newEpisode(rec.url) {
                    this.name = cleanName
                    this.posterUrl = rec.posterUrl
                    this.episode = epCount++
                    if (!extraMeta.isNullOrBlank()) {
                        this.description = extraMeta
                    }
                })
            }
        }
        
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = descriptionAsHtml(cleanPlot).ifBlank { "\u200b" }
            this.recommendations = filteredRecs

            if (displayTags.isNotEmpty()) {
                this.tags = displayTags
            }

            val actorList = mutableListOf<ActorData>()
            if (channelName.isNotBlank()) {
                actorList.add(ActorData(Actor(channelName, channelAvatar)))
            }

            if (subscriberCount.isNotBlank()) {
                actorList.add(ActorData(Actor(subscriberCount, "https://raw.githubusercontent.com/hsp1020/TestPlugins/master/YouTube/Subscribe.jpg")))
            }

            if (actorList.isNotEmpty()) {
                this.actors = actorList
            }
        }
    }
    
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val videoId = YoutubeUtils.extractYoutubeId(data) ?: data
        val isShort = data.contains("/shorts/")
        val requestLocale = Loc.requestLocale()
        val ytInterceptor = YouTubeInterceptor(this, requestLocale)

        val fullUrl = "https://www.youtube.com/watch?v=$videoId"

        var playerResponseJson: String? = null
        try {
            val htmlUrl = if (isShort) "$mainUrl/shorts/$videoId" else fullUrl
            val htmlResponse = app.get(htmlUrl, interceptor = ytInterceptor).text
            
            val marker1 = "ytInitialPlayerResponse = "
            var startIdx = htmlResponse.indexOf(marker1)
            if (startIdx != -1) {
                playerResponseJson = extractBalancedJson(htmlResponse.substring(startIdx + marker1.length))
            }
            
            if (playerResponseJson == null) {
                val marker2 = "var ytInitialPlayerResponse = "
                startIdx = htmlResponse.indexOf(marker2)
                if (startIdx != -1) {
                    playerResponseJson = extractBalancedJson(htmlResponse.substring(startIdx + marker2.length))
                }
            }

            if (playerResponseJson == null) {
                val desktopApiKey = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
                val apiUrl = "https://www.youtube.com/youtubei/v1/player?key=$desktopApiKey"
                val payload = mapOf(
                    "videoId" to videoId,
                    "context" to mapOf(
                        "client" to mapOf("clientName" to "WEB", "clientVersion" to "2.20240725.01.00", "hl" to requestLocale.language, "gl" to requestLocale.country)
                    )
                )
                val webHeaders = mapOf(
                    "User-Agent" to YoutubeUtils.CHROME_USER_AGENT,
                    "Origin" to "https://www.youtube.com",
                    "Referer" to "https://www.youtube.com/"
                )
                playerResponseJson = app.post(apiUrl, json = payload, headers = webHeaders).text
            }            
            
        } catch (e: Exception) {
            logError(e)
        }

        if (!playerResponseJson.isNullOrBlank()) {
            try {
                val root = org.json.JSONObject(playerResponseJson)
                val targetJson = if (root.has("playerResponse")) {
                    root.getJSONObject("playerResponse").toString()
                } else {
                    playerResponseJson
                }
                val playerResponse = mapper.readValue<PlayerResponse>(targetJson)
                
                triggerPlaybackTracking(playerResponse.playbackTracking, videoId, isShort)
            } catch (e: Exception) {
                logError(e)
            }
        }

        com.hsp1020.youtube.YoutubeExtractor().getUrlWithDownloader(fullUrl, null, subtitleCallback, callback)

        return true
    }                                             
}
