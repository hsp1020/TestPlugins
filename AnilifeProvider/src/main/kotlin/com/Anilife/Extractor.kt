package com.anilife

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

// Only immutable, unencrypted media playlists can be reused without a refresh.
private fun verifiedVodPlaylist(content: String, finalUrl: String): ByteArray? {
    if (content.length > 2 * 1024 * 1024) return null
    val lines = content.lineSequence().map { it.trim() }.toList()
    if (lines.firstOrNull() != "#EXTM3U" || "#EXT-X-ENDLIST" !in lines ||
        lines.none { it.startsWith("#EXTINF:") }) return null
    val unsupported = setOf(
        "#EXT-X-KEY", "#EXT-X-SESSION-KEY", "#EXT-X-STREAM-INF", "#EXT-X-I-FRAME-STREAM-INF",
        "#EXT-X-MEDIA", "#EXT-X-DEFINE", "#EXT-X-CONTENT-STEERING", "#EXT-X-SKIP",
        "#EXT-X-PART", "#EXT-X-PRELOAD-HINT", "#EXT-X-RENDITION-REPORT"
    )
    val base = runCatching { URI(finalUrl) }.getOrNull() ?: return null
    fun absolute(value: String): String? {
        val resolved = runCatching {
            if (value.startsWith("?")) URI(finalUrl.substringBefore('#').substringBefore('?') + value)
            else base.resolve(value)
        }.getOrNull() ?: return null
        return resolved.takeIf { it.scheme?.lowercase() in setOf("http", "https") && it.host != null }
            ?.toString()
    }
    val mapUri = Regex("(?:^|,)URI=\"([^\"]+)\"")
    val uriField = Regex("""(?:^|[:,])[A-Z0-9-]*URI=""")
    val result = StringBuilder(content.length)
    var segments = 0
    for (line in lines) {
        if (line.isEmpty()) continue
        if (line.startsWith("#")) {
            val tag = line.substringBefore(':')
            if (tag in unsupported) return null
            if (tag == "#EXT-X-MAP") {
                val attrs = line.substringAfter(':')
                val match = mapUri.find(attrs) ?: return null
                val url = absolute(match.groupValues[1]) ?: return null
                val uriRange = match.groups[1]?.range ?: return null
                result.append(tag).append(':').append(attrs.replaceRange(uriRange, url))
            } else {
                if (uriField.containsMatchIn(line)) return null
                result.append(line)
            }
        } else {
            result.append(absolute(line) ?: return null)
            segments++
        }
        result.append('\n')
    }
    if (segments == 0) return null
    return result.toString().toByteArray(Charsets.UTF_8)
}

class AnilifeExtractor : ExtractorApi() {
    override val name = "Anilife"
    override val mainUrl = DEFAULT_PLAYER_ORIGIN
    override val requiresReferer = true

    companion object {
        private const val DEFAULT_PLAYER_ORIGIN = "https://bunny-video.com"
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
        private const val PLAYBACK_TRACE = "AnilifePlaybackTrace"
        private const val EPISODE_CAPTURE_TIMEOUT_MS = 18000L
        private const val KEY_HOOK_TIMEOUT_MS = 15000L
        private const val EMBED_GRACE_MS = 500L
        private const val KEY_HOOK_GRACE_MS = 2500L
        private const val DIRECT_M3U8_GRACE_MS = 1500L

        private val playbackEmbedRegex = Regex(
            """^https?://(?:[a-z0-9-]+\.)*poorcdn\.com/v/e/[^/?#]+/c\.html(?:[?#].*)?$""",
            RegexOption.IGNORE_CASE
        )
        private val playerFrameRegex = Regex(
            """^https?://(?:(?:[a-z0-9-]+\.)*bunny-video\.com/(?!player/assets/|cdn-cgi/)[^?#]+(?:\?[^#]*)?|player\.bunny-frame\.online/v/[^?#]+(?:\?[^#]*)?)$""",
            RegexOption.IGNORE_CASE
        )
        private val m3u8Regex = Regex(
            """^https?://[^\s]+\.m3u8(?:\?[^\s]*)?$""",
            RegexOption.IGNORE_CASE
        )
        private val subtitleRegex = Regex(
            """^https?://[^\s]+\.(?:vtt|srt)(?:\?[^\s]*)?$""",
            RegexOption.IGNORE_CASE
        )
        private val hex32Regex = Regex("""^[0-9a-fA-F]{32}$""")
        private val keyIvRegex = Regex("""IV=\"?(0x[0-9a-fA-F]{32})\"?""")
        private val keyUriRegex = Regex("""URI="([^"]+)"""")
        private val videoIdRegex = Regex("""/v/[ef]/([^/?#]+)""")
        private val m3u8InBodyRegex = Regex("""https?://[^\s"'<>]+\.m3u8(?:\?[^\s"'<>]*)?""")

        private val keyHookScript = """
            (function() {
                window.G = false;
                if (window.crypto && window.crypto.subtle && !window.__anilifeCryptoHooked) {
                    window.__anilifeCryptoHooked = true;
                    const originalImportKey = window.crypto.subtle.importKey;
                    Object.defineProperty(window.crypto.subtle, 'importKey', {
                        value: function(format, keyData, algorithm, extractable, keyUsages) {
                            if (format === 'raw' && keyData && (keyData.byteLength === 16 || keyData.length === 16)) {
                                try {
                                    let bytes = new Uint8Array(keyData);
                                    let hex = Array.from(bytes).map(b => b.toString(16).padStart(2, '0')).join('');
                                    console.log("CapturedKeyHex:[CRYPTO]" + hex);
                                } catch(e) {}
                            }
                            return originalImportKey.apply(this, arguments);
                        },
                        configurable: true,
                        writable: true
                    });
                }
                if (!window.__anilifeSetHooked) {
                    window.__anilifeSetHooked = true;
                    const originalSet = Uint8Array.prototype.set;
                    Uint8Array.prototype.set = function(source, offset) {
                        if (source && source.length === 16) {
                            try {
                                let hex = Array.from(source).map(b => b.toString(16).padStart(2, '0')).join('');
                                console.log("CapturedKeyHex:[SET]" + hex);
                            } catch(e) {}
                        }
                        return originalSet.apply(this, arguments);
                    };
                }
            })();
        """.trimIndent()

        private val proxyLock = Any()
        @Volatile private var sharedProxy: ProxyWebServer? = null

        private fun serverLocked(): ProxyWebServer? =
            sharedProxy?.takeIf { it.running } ?: ProxyWebServer().takeIf { it.start() }
                ?.also { sharedProxy = it }

        fun stop() = synchronized(proxyLock) {
            sharedProxy?.stop()
            sharedProxy = null
        }

        private fun originOf(url: String?): String? = try {
            val uri = url?.let(::URI) ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return null
            if (scheme == "http" || scheme == "https") "$scheme://$authority" else null
        } catch (_: Exception) {
            null
        }

        private fun headerIgnoreCase(headers: Map<String, String>?, name: String): String? =
            headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        // Diagnostic identifiers omit paths, query values and credentials.
        private fun diagnosticUrl(value: String?): String {
            val uri = runCatching { value?.let(::URI) }.getOrNull() ?: return "-"
            val ext = uri.path.orEmpty().substringAfterLast('.', "").lowercase()
                .takeIf { it in setOf("html", "m3u8", "ts", "m4s", "mp4", "vtt", "srt") } ?: "-"
            return "host=${uri.host ?: "-"} ext=$ext id=${value.hashCode().toUInt().toString(16)}"
        }

        private fun diagnosticHeaders(headers: Map<String, String>?): String =
            "origin=${runCatching { headerIgnoreCase(headers, "Origin")?.let(::URI)?.host }.getOrNull() ?: "-"} " +
            "referer=${runCatching { headerIgnoreCase(headers, "Referer")?.let(::URI)?.host }.getOrNull() ?: "-"} " +
            "cookie=${!headerIgnoreCase(headers, "Cookie").isNullOrBlank()} " +
            "range=${!headerIgnoreCase(headers, "Range").isNullOrBlank()}"

        private fun resolveUrl(baseUri: URI?, baseUrlStr: String, target: String): String {
            if (target.startsWith("http://") || target.startsWith("https://")) return target
            return try {
                baseUri?.resolve(target)?.toString() ?: fallbackResolve(baseUrlStr, target)
            } catch (_: Exception) {
                fallbackResolve(baseUrlStr, target)
            }
        }

        private fun fallbackResolve(baseUrlStr: String, target: String): String {
            return if (target.startsWith("/")) {
                val origin = originOf(baseUrlStr)
                if (origin != null) "$origin$target" else target
            } else {
                "${baseUrlStr.substringBeforeLast("/")}/$target"
            }
        }

        private fun decodeHex(hex: String): ByteArray {
            val clean = hex.removePrefix("0x").removePrefix("0X")
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }

        // Same seven inverse steps used by TVWiki's BunnyPoorCdn / player.js decodeL7().
        private fun decodeLevel7Key(payload: ByteArray): ByteArray? {
            return try {
                val json = JSONObject(String(payload, Charsets.UTF_8))
                if (json.getInt("version") != 7 || json.getInt("key_length") != 16) return null
                val layers = json.getJSONArray("layers")
                val byName = (0 until layers.length()).associate { i ->
                    val layer = layers.getJSONObject(i)
                    layer.getString("name") to layer
                }
                fun layer(name: String): JSONObject = byName.getValue(name)
                fun b64(value: String): ByteArray = Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP)
                fun ints(obj: JSONObject, field: String): List<Int> {
                    val array = obj.getJSONArray(field)
                    return (0 until array.length()).map { array.getInt(it) }
                }

                val encrypted = b64(json.getString("encrypted_key"))
                val mask = b64(layer("final_encrypt").getString("xor_mask"))
                val lengths = ints(layer("decoy_shuffle"), "segment_lengths")
                require(mask.isNotEmpty() && lengths.all { it > 0 })
                val total = lengths.sum()
                require(total in 16..encrypted.size && total <= 65536)
                val combined = ByteArray(total) { i ->
                    ((encrypted[i].toInt() and 255) xor (mask[i % mask.size].toInt() and 255)).toByte()
                }
                var offset = 0
                val segments = lengths.map { length ->
                    combined.copyOfRange(offset, offset + length).also { offset += length }
                }
                val positions = ints(layer("decoy_shuffle"), "real_positions")
                require(positions.size == 16 && positions.all { it in segments.indices })
                val chained = positions.map { segments[it] }

                var previous = b64(layer("xor_chain").getString("init_key"))
                require(previous.isNotEmpty())
                val noisy = chained.map { segment ->
                    val decoded = ByteArray(segment.size) { i ->
                        ((segment[i].toInt() and 255) xor (previous[i % previous.size].toInt() and 255)).toByte()
                    }
                    previous = segment.copyOfRange(0, minOf(4, segment.size))
                    decoded
                }
                val segmentPerm = ints(layer("segment_noise"), "perm")
                require(segmentPerm.size == 16 && segmentPerm.toSet().size == 16 && segmentPerm.all { it in 0..15 })
                val level3 = ByteArray(16)
                for (i in 0 until 16) level3[segmentPerm[i]] = noisy[i][0]

                val rotations = ints(layer("bit_rotate"), "rotations")
                require(rotations.isNotEmpty() && rotations.all { it >= 0 })
                val level2 = ByteArray(16) { i ->
                    val shift = rotations[i % rotations.size] % 8
                    val value = level3[i].toInt() and 255
                    ((value ushr shift) or (value shl (8 - shift))).toByte()
                }
                val inverse = b64(layer("sbox").getString("inverse_sbox"))
                require(inverse.size == 256)
                val level1 = ByteArray(16) { i -> inverse[level2[i].toInt() and 255] }

                val bitPerm = ints(layer("bit_interleave"), "perm")
                require(bitPerm.size == 128 && bitPerm.toSet().size == 128 && bitPerm.all { it in 0..127 })
                val bits = IntArray(128)
                for (i in 0 until 128) {
                    bits[bitPerm[i]] = ((level1[i / 8].toInt() and 255) ushr (7 - i % 8)) and 1
                }
                ByteArray(16) { i ->
                    var value = 0
                    for (bit in 0 until 8) value = (value shl 1) or bits[i * 8 + bit]
                    value.toByte()
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun looksLikeMedia(data: ByteArray): Boolean {
            if (data.size >= 189 && data[0] == 0x47.toByte() &&
                data[188] == 0x47.toByte() &&
                (data.size < 377 || data[376] == 0x47.toByte())
            ) return true
            if (data.size >= 3 && String(data, 0, 3, Charsets.US_ASCII) == "ID3") return true
            if (data.size >= 8) {
                val box = String(data, 4, 4, Charsets.US_ASCII)
                if (box == "moof" || box == "styp" || box == "ftyp" ||
                    box == "sidx" || box == "emsg"
                ) return true
            }
            return false
        }

        private fun decryptAesPrefix(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
            return try {
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                cipher.doFinal(data)
            } catch (_: Exception) {
                ByteArray(0)
            }
        }
    }

    private data class CaptureResult(
        val cUrl: String?,
        val playerFrameUrl: String?,
        val playerOrigin: String?,
        val directM3u8Url: String?,
        val subtitles: Map<String, Map<String, String>>
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.replace(Regex("[\\r\\n\\s]"), "").trim()
        val sessionKeys = Collections.synchronizedSet(mutableSetOf<String>())
        val playerFrameUrl = cleanUrl.takeIf { playerFrameRegex.matches(it) }
        val targetUrl = if (cleanUrl.contains("/c.html")) {
            cleanUrl
        } else {
            runKeyHookWebView(cleanUrl, referer ?: "$DEFAULT_PLAYER_ORIGIN/", DEFAULT_UA, sessionKeys) ?: cleanUrl
        }
        val playerOrigin = originOf(playerFrameUrl)
            ?: originOf(referer)?.takeIf { it.contains("bunny-video") || it.contains("bunny-frame") }
            ?: DEFAULT_PLAYER_ORIGIN
        extractMedia(
            targetUrl = targetUrl,
            playerOrigin = playerOrigin,
            playerFrameUrl = playerFrameUrl,
            episodeReferer = referer ?: "$playerOrigin/",
            userAgent = DEFAULT_UA,
            sessionKeys = sessionKeys,
            callback = callback,
            trace = { stage, detail -> Log.i(PLAYBACK_TRACE, "stage=$stage $detail") }
        )
    }

    suspend fun extractFromEpisodePage(
        episodeUrl: String,
        referer: String,
        userAgent: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val start = SystemClock.elapsedRealtime()
        fun trace(stage: String, detail: String = "") {
            Log.i(PLAYBACK_TRACE, "attempt=$start stage=$stage ms=${SystemClock.elapsedRealtime() - start} $detail")
        }
        trace("START", "casting=$isCasting")
        return try {
            val sessionKeys = Collections.synchronizedSet(mutableSetOf<String>())
            trace("WEBVIEW_START", "timeoutMs=$EPISODE_CAPTURE_TIMEOUT_MS")
            val capture = runEpisodeCaptureWebView(episodeUrl, referer, userAgent, sessionKeys, ::trace)
            trace(
                "WEBVIEW_END",
                "embedRequest=${capture?.cUrl != null} playerFrame=${capture?.playerFrameUrl != null} " +
                    "directM3u8=${capture?.directM3u8Url != null} keys=${sessionKeys.size} " +
                    "subtitles=${capture?.subtitles?.size ?: 0}"
            )
            if (capture == null) return false

            capture.subtitles.forEach { (subUrl, subHeaders) ->
                subtitleCallback(newSubtitleFile("Korean", subUrl) {
                    headers = subHeaders
                })
            }

            val targetUrl = capture.cUrl ?: capture.directM3u8Url ?: return false
            val playerOrigin = capture.playerOrigin
                ?: originOf(capture.playerFrameUrl)
                ?: DEFAULT_PLAYER_ORIGIN

            trace("CAPTURE_SELECTED", "${diagnosticUrl(targetUrl)} embed=${capture.cUrl != null}")
            val ok = extractMedia(
                targetUrl = targetUrl,
                playerOrigin = playerOrigin,
                playerFrameUrl = capture.playerFrameUrl,
                episodeReferer = episodeUrl,
                userAgent = userAgent,
                sessionKeys = sessionKeys,
                callback = callback,
                trace = ::trace,
                allowVerifiedVod = !isCasting
            )
            if (ok) trace("LINK_EMITTED")
            ok
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            trace("LINK_ERROR", "type=${e.javaClass.simpleName}")
            false
        }
    }

    private suspend fun extractMedia(
        targetUrl: String,
        playerOrigin: String,
        playerFrameUrl: String?,
        episodeReferer: String,
        userAgent: String,
        sessionKeys: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        trace: ((String, String) -> Unit)?,
        allowVerifiedVod: Boolean = false
    ): Boolean {
        val cookieManager = try { CookieManager.getInstance() } catch (_: Exception) { null }
        val cookie = cookieManager?.getCookie(targetUrl)
            ?.takeIf { it.isNotBlank() }
            ?: cookieManager?.getCookie(playerOrigin)?.takeIf { it.isNotBlank() }

        val headers = linkedMapOf(
            "User-Agent" to userAgent,
            "Referer" to "$playerOrigin/",
            "Origin" to playerOrigin
        )
        if (!cookie.isNullOrEmpty()) headers["Cookie"] = cookie

        var verifiedManifestUrl = targetUrl.substringBefore("#")
        var verifiedManifestResponseOk = false
        suspend fun fetchManifest(url: String, kind: String): String {
            val started = SystemClock.elapsedRealtime()
            trace?.invoke("MANIFEST_REQUEST", "kind=$kind ${diagnosticUrl(url)} ${diagnosticHeaders(headers)}")
            val response = app.get(url, headers = headers, timeout = 10L)
            val body = response.text.trim()
            verifiedManifestUrl = response.okhttpResponse.request.url.toString()
            verifiedManifestResponseOk = response.code in 200..299
            trace?.invoke("MANIFEST_RESPONSE", "kind=$kind code=${response.code} " +
                "ms=${SystemClock.elapsedRealtime() - started} chars=${body.length} " +
                "hls=${body.startsWith("#EXTM3U")} " +
                "final=${diagnosticUrl(response.okhttpResponse.request.url.toString())} " +
                "contentType=${response.headers["Content-Type"]?.substringBefore(';') ?: "-"}")
            return body
        }

        var requestUrl = targetUrl.substringBefore("#")
        var content = fetchManifest(requestUrl, "initial")

        if (!content.startsWith("#EXTM3U")) {
            m3u8InBodyRegex.find(content)?.let { match ->
                requestUrl = match.value
                content = fetchManifest(requestUrl, "referenced")
            }
        }
        if (!content.startsWith("#EXTM3U")) {
            trace?.invoke("MANIFEST_INVALID", "origin=$playerOrigin")
            return false
        }

        if (content.contains("#EXT-X-STREAM-INF")) {
            val subUrlLine = content.lines().lastOrNull { it.isNotBlank() && !it.startsWith("#") }
            if (subUrlLine != null) {
                val baseUri = try { URI(requestUrl) } catch (_: Exception) { null }
                requestUrl = resolveUrl(baseUri, requestUrl, subUrlLine)
                content = fetchManifest(requestUrl, "variant")
            }
        }

        val playlistLines = content.lines()
        val keyLine = playlistLines.firstOrNull {
            val trimmed = it.trim()
            trimmed.startsWith("#EXT-X-KEY") && trimmed.contains("/v/key7")
        }?.trim()

        trace?.invoke("PLAYLIST_INFO", "${diagnosticUrl(requestUrl)} " +
            "segments=${playlistLines.count { it.isNotBlank() && !it.trimStart().startsWith("#") }} " +
            "endList=${content.contains("#EXT-X-ENDLIST")} " +
            "keyTag=${content.contains("#EXT-X-KEY")} localRoute=${keyLine != null}")
        if (keyLine == null) {
            val localVod = if (allowVerifiedVod && verifiedManifestResponseOk) verifiedVodPlaylist(content, verifiedManifestUrl)?.let { playlist ->
                synchronized(proxyLock) {
                    val proxy = serverLocked() ?: return@synchronized null
                    val id = UUID.randomUUID().toString().replace("-", "")
                    if (!proxy.addVerifiedVod(id, playlist)) null
                    else "http://127.0.0.1:${proxy.port}/$id/playlist.m3u8"
                }
            } else null
            val playbackUrl = localVod ?: requestUrl
            val route = if (localVod == null) "native" else "verified_vod"
            trace?.invoke("PLAYER_LINK", "route=$route ${diagnosticUrl(playbackUrl)} ${diagnosticHeaders(headers)}")
            callback(newExtractorLink(name, name, playbackUrl, ExtractorLinkType.M3U8) {
                this.referer = "$playerOrigin/"
                this.headers = headers
            })
            return true
        }

        val ivHex = keyIvRegex.find(keyLine)?.groupValues?.get(1)
        val parsedIv = if (ivHex != null) {
            decodeHex(ivHex)
        } else {
            // HLS AES-128: without an explicit IV, the first segment uses its sequence number.
            val sequence = playlistLines.firstOrNull {
                it.trim().startsWith("#EXT-X-MEDIA-SEQUENCE:")
            }?.substringAfter(":")?.trim()?.toLongOrNull() ?: 0L
            ByteArray(16).also { iv ->
                for (i in 0 until 8) iv[15 - i] = (sequence ushr (i * 8)).toByte()
            }
        }

        val videoId = videoIdRegex.find(targetUrl)?.groupValues?.get(1) ?: "video"
        val sessionId = UUID.randomUUID().toString().replace("-", "")
        val baseUri = try { URI(requestUrl) } catch (_: Exception) { null }
        var keyUrlForSession: String? = null
        var testSegmentForSession: String? = null

        val proxyPrefixHolder = synchronized(proxyLock) {
            val proxy = serverLocked() ?: return false
            val prefix = "http://127.0.0.1:${proxy.port}/$sessionId"
            val sb = StringBuilder()

            playlistLines.forEach { rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) return@forEach
                if (trimmed.startsWith("#")) {
                    if (trimmed.startsWith("#EXT-X-KEY") && trimmed.contains("/v/key7")) {
                        val match = keyUriRegex.find(trimmed)
                        if (match != null) {
                            keyUrlForSession = resolveUrl(baseUri, requestUrl, match.groupValues[1])
                            sb.append(trimmed.replace(match.groupValues[1], "$prefix/key.bin")).append("\n")
                        } else {
                            sb.append(trimmed).append("\n")
                        }
                    } else {
                        sb.append(trimmed).append("\n")
                    }
                } else {
                    val absSeg = resolveUrl(baseUri, requestUrl, trimmed)
                    if (testSegmentForSession == null) testSegmentForSession = absSeg
                    sb.append(absSeg).append("\n")
                }
            }

            proxy.addSession(
                id = sessionId,
                playlist = sb.toString(),
                capturedKeys = sessionKeys,
                headers = headers,
                iv = parsedIv,
                keyUrl = keyUrlForSession,
                segmentUrl = testSegmentForSession
            )
            Pair(proxy, prefix)
        }

        val (proxy, prefix) = proxyPrefixHolder
        val session = proxy.getSession(sessionId)

        // Pre-verify level-7 key so we can fall back to a top-level player WebView key hook if needed.
        val verified = if (session != null) {
            session.keyMutex.withLock {
                session.verifiedKey ?: proxy.verifyMultipleKeys(session)?.also { session.verifiedKey = it }
            }
        } else null

        if (verified == null && playerFrameUrl != null && session != null) {
            trace?.invoke("KEY_HOOK_FALLBACK", "origin=$playerOrigin")
            runKeyHookWebView(playerFrameUrl, episodeReferer, userAgent, sessionKeys)
            session.keyMutex.withLock {
                session.verifiedKey ?: proxy.verifyMultipleKeys(session)?.also { session.verifiedKey = it }
            }
        }

        val finalUrl = "$prefix/$videoId/playlist.m3u8"
        trace?.invoke("PLAYER_LINK", "route=local ${diagnosticUrl(finalUrl)} ${diagnosticHeaders(headers)}")
        callback(newExtractorLink(name, name, finalUrl, ExtractorLinkType.M3U8) {
            this.referer = "$playerOrigin/"
            this.headers = headers
        })
        return true
    }

    private suspend fun runEpisodeCaptureWebView(
        episodeUrl: String,
        referer: String,
        userAgent: String,
        sessionKeys: MutableSet<String>,
        trace: (String, String) -> Unit
    ): CaptureResult? = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        val embedSeen = AtomicBoolean(false)
        val directM3u8Scheduled = AtomicBoolean(false)
        val manifestLogged = AtomicBoolean(false)

        var webView: WebView? = null
        val detectedCUrl = AtomicReference<String?>(null)
        val detectedPlayerFrameUrl = AtomicReference<String?>(null)
        val detectedPlayerOrigin = AtomicReference<String?>(null)
        val detectedDirectM3u8 = AtomicReference<String?>(null)
        val subtitles = ConcurrentHashMap<String, Map<String, String>>()

        fun snapshot() = if (detectedCUrl.get() == null && detectedDirectM3u8.get() == null) {
            null
        } else {
            CaptureResult(
                cUrl = detectedCUrl.get(),
                playerFrameUrl = detectedPlayerFrameUrl.get(),
                playerOrigin = detectedPlayerOrigin.get(),
                directM3u8Url = detectedDirectM3u8.get(),
                subtitles = subtitles.toMap()
            )
        }

        fun finish(result: CaptureResult?) {
            if (!finished.compareAndSet(false, true)) return
            handler.post {
                handler.removeCallbacksAndMessages(null)
                try {
                    webView?.stopLoading()
                    webView?.destroy()
                } catch (_: Exception) {
                } finally {
                    webView = null
                }
                if (cont.isActive) cont.resume(result)
            }
        }

        cont.invokeOnCancellation {
            if (finished.compareAndSet(false, true)) {
                handler.post {
                    handler.removeCallbacksAndMessages(null)
                    try {
                        webView?.stopLoading()
                        webView?.destroy()
                    } catch (_: Exception) {
                    } finally {
                        webView = null
                    }
                }
            }
        }

        handler.post {
            try {
                val context: Context = CloudStreamApp.context ?: run {
                    finish(null)
                    return@post
                }
                val view = WebView(context)
                webView = view

                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = userAgent
                }

                handler.postDelayed({ finish(snapshot()) }, EPISODE_CAPTURE_TIMEOUT_MS)

                view.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        val msg = consoleMessage?.message().orEmpty()
                        if (msg.startsWith("CapturedKeyHex:")) {
                            val key = msg.substringAfter("CapturedKeyHex:")
                                .removePrefix("[SET]")
                                .removePrefix("[CRYPTO]")
                                .trim()
                            if (hex32Regex.matches(key) && sessionKeys.add(key) && detectedCUrl.get() != null) {
                                finish(snapshot())
                            }
                        }
                        return true
                    }
                }

                view.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(v, url, favicon)
                        v?.evaluateJavascript(keyHookScript, null)
                    }

                    override fun shouldInterceptRequest(
                        v: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString().orEmpty()
                        val reqHeaders = request?.requestHeaders

                        if (playerFrameRegex.matches(reqUrl)) {
                            if (detectedPlayerFrameUrl.compareAndSet(null, reqUrl)) {
                                trace("PLAYER_FRAME", "${diagnosticUrl(reqUrl)} ${diagnosticHeaders(reqHeaders)}")
                                originOf(reqUrl)?.let { detectedPlayerOrigin.compareAndSet(null, it) }
                            }
                        }

                        if (subtitleRegex.matches(reqUrl)) {
                            subtitles.putIfAbsent(reqUrl, reqHeaders?.toMap() ?: emptyMap())
                        }

                        if (playbackEmbedRegex.matches(reqUrl) ||
                            (reqUrl.contains("/v/e/") && reqUrl.contains("/c.html") && reqUrl.contains("token="))
                        ) {
                            detectedCUrl.set(reqUrl)
                            val headerOrigin = originOf(headerIgnoreCase(reqHeaders, "Origin"))
                                ?: originOf(headerIgnoreCase(reqHeaders, "Referer"))
                            if (headerOrigin != null) {
                                detectedPlayerOrigin.set(headerOrigin)
                            }
                            if (embedSeen.compareAndSet(false, true)) {
                                trace("EMBED_REQUEST", "${diagnosticUrl(reqUrl)} ${diagnosticHeaders(reqHeaders)}")
                            }
                            if (sessionKeys.isNotEmpty()) {
                                finish(snapshot())
                            } else {
                                handler.postDelayed({ finish(snapshot()) }, EMBED_GRACE_MS)
                            }
                        } else if (m3u8Regex.matches(reqUrl)) {
                            if (manifestLogged.compareAndSet(false, true)) {
                                trace("WEB_MANIFEST", "${diagnosticUrl(reqUrl)} ${diagnosticHeaders(reqHeaders)}")
                            }
                            detectedDirectM3u8.set(reqUrl)
                            if (detectedPlayerFrameUrl.get() == null && directM3u8Scheduled.compareAndSet(false, true)) {
                                handler.postDelayed({
                                    if (detectedCUrl.get() == null && detectedPlayerFrameUrl.get() == null) {
                                        finish(snapshot())
                                    }
                                }, DIRECT_M3U8_GRACE_MS)
                            }
                        }

                        return super.shouldInterceptRequest(v, request)
                    }

                    override fun onReceivedHttpError(
                        view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?
                    ) {
                        val url = request?.url?.toString()
                        trace("WEB_HTTP_ERROR", "code=${errorResponse?.statusCode ?: 0} " +
                            "${diagnosticUrl(url)} ${diagnosticHeaders(request?.requestHeaders)}")
                        super.onReceivedHttpError(view, request, errorResponse)
                    }

                    override fun onPageFinished(v: WebView?, url: String?) {
                        super.onPageFinished(v, url)
                        v?.evaluateJavascript(keyHookScript, null)
                    }
                }

                view.loadUrl(episodeUrl, mapOf("Referer" to referer))
            } catch (_: Exception) {
                finish(null)
            }
        }
    }

    private suspend fun runKeyHookWebView(
        url: String,
        referer: String,
        userAgent: String,
        sessionKeys: MutableSet<String>
    ): String? = suspendCancellableCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        var webView: WebView? = null
        val detectedCUrl = AtomicReference<String?>(null)

        fun finish(result: String?) {
            if (!finished.compareAndSet(false, true)) return
            handler.post {
                handler.removeCallbacksAndMessages(null)
                try {
                    webView?.stopLoading()
                    webView?.destroy()
                } catch (_: Exception) {
                } finally {
                    webView = null
                }
                if (cont.isActive) cont.resume(result)
            }
        }

        cont.invokeOnCancellation {
            if (finished.compareAndSet(false, true)) {
                handler.post {
                    handler.removeCallbacksAndMessages(null)
                    try {
                        webView?.stopLoading()
                        webView?.destroy()
                    } catch (_: Exception) {
                    } finally {
                        webView = null
                    }
                }
            }
        }

        handler.post {
            try {
                val context: Context = CloudStreamApp.context ?: run {
                    finish(null)
                    return@post
                }
                val view = WebView(context)
                webView = view

                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = userAgent
                }

                handler.postDelayed({ finish(detectedCUrl.get()) }, KEY_HOOK_TIMEOUT_MS)

                view.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        val msg = consoleMessage?.message().orEmpty()
                        if (msg.startsWith("CapturedKeyHex:")) {
                            val key = msg.substringAfter("CapturedKeyHex:")
                                .removePrefix("[SET]")
                                .removePrefix("[CRYPTO]")
                                .trim()
                            if (hex32Regex.matches(key) && sessionKeys.add(key) && detectedCUrl.get() != null) {
                                finish(detectedCUrl.get())
                            }
                        }
                        return true
                    }
                }

                view.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(v: WebView?, pageUrl: String?, favicon: Bitmap?) {
                        super.onPageStarted(v, pageUrl, favicon)
                        v?.evaluateJavascript(keyHookScript, null)
                    }

                    override fun shouldInterceptRequest(
                        v: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString().orEmpty()
                        if (reqUrl.contains("/c.html") && reqUrl.contains("token=")) {
                            detectedCUrl.set(reqUrl)
                            v?.post { v.evaluateJavascript(keyHookScript, null) }
                            if (sessionKeys.isNotEmpty()) {
                                finish(detectedCUrl.get())
                            } else {
                                handler.postDelayed({ finish(detectedCUrl.get()) }, KEY_HOOK_GRACE_MS)
                            }
                        }
                        return super.shouldInterceptRequest(v, request)
                    }

                    override fun onPageFinished(v: WebView?, pageUrl: String?) {
                        super.onPageFinished(v, pageUrl)
                        v?.evaluateJavascript(keyHookScript, null)
                    }
                }

                view.loadUrl(url, mapOf("Referer" to referer))
            } catch (_: Exception) {
                finish(null)
            }
        }
    }

    private class ProxyWebServer {
        class Session(
            val id: String,
            val playlist: ByteArray,
            val capturedKeys: MutableSet<String>,
            val headers: Map<String, String>,
            val iv: ByteArray,
            val keyUrl: String?,
            val segmentUrl: String?,
            val keyMutex: Mutex = Mutex(),
            @Volatile var verifiedKey: ByteArray? = null,
            @Volatile var lastAccess: Long = SystemClock.elapsedRealtime()
        )

        private data class VodManifest(val bytes: ByteArray, var lastAccess: Long)
        // Accessed under proxyLock. Bound retained manifests, never video bytes.
        private val vodManifests = LinkedHashMap<String, VodManifest>(16, 0.75f, true)
        private val sessions = ConcurrentHashMap<String, Session>()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var socket: ServerSocket? = null
        @Volatile var running = false
            private set
        var port = 0
            private set

        fun start(): Boolean = try {
            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            server.soTimeout = 60000
            socket = server
            port = server.localPort
            running = true
            scope.launch {
                while (running) {
                    try {
                        val client = server.accept()
                        launch { serve(client) }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                    }
                    expire()
                }
            }
            true
        } catch (_: Exception) {
            false
        }

        fun stop() {
            running = false
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = null
            scope.cancel()
            sessions.clear()
            synchronized(proxyLock) { vodManifests.clear() }
        }

        fun addVerifiedVod(id: String, bytes: ByteArray): Boolean = synchronized(proxyLock) {
            val maxBytes = 2 * 1024 * 1024
            if (bytes.isEmpty() || bytes.size > maxBytes) return@synchronized false
            var storedBytes = 0
            for (manifest in vodManifests.values) storedBytes += manifest.bytes.size
            while (vodManifests.size >= 32 || storedBytes > maxBytes - bytes.size) {
                val oldest = vodManifests.entries.iterator()
                if (!oldest.hasNext()) break
                storedBytes -= oldest.next().value.bytes.size
                oldest.remove()
            }
            vodManifests[id] = VodManifest(bytes, SystemClock.elapsedRealtime())
            true
        }

        fun addSession(
            id: String,
            playlist: String,
            capturedKeys: MutableSet<String>,
            headers: Map<String, String>,
            iv: ByteArray,
            keyUrl: String?,
            segmentUrl: String?
        ) {
            sessions[id] = Session(
                id = id,
                playlist = playlist.toByteArray(Charsets.UTF_8),
                capturedKeys = capturedKeys,
                headers = headers.toMap(),
                iv = iv,
                keyUrl = keyUrl,
                segmentUrl = segmentUrl
            )
        }

        fun getSession(id: String): Session? = sessions[id]

        private fun expire() {
            val now = SystemClock.elapsedRealtime()
            for ((id, state) in sessions) {
                if (now - state.lastAccess >= 24L * 60 * 60 * 1000) {
                    sessions.remove(id, state)
                }
            }
            synchronized(proxyLock) {
                vodManifests.entries.removeAll { now - it.value.lastAccess >= 24L * 60 * 60 * 1000 }
                if (sessions.isEmpty() && vodManifests.isEmpty()) {
                    running = false
                    try {
                        socket?.close()
                    } catch (_: Exception) {
                    }
                    socket = null
                }
            }
        }

        private suspend fun serve(client: Socket) {
            try {
                client.use { s ->
                    s.soTimeout = 5000
                    val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                    val first = reader.readLine().orEmpty()
                    val requestParts = first.split(" ")
                    val method = requestParts.getOrNull(0).orEmpty()
                    val path = requestParts.getOrNull(1)?.substringBefore('?').orEmpty()
                    for (i in 0 until 64) {
                        if (reader.readLine().isNullOrEmpty()) break
                    }

                    val parts = path.trimStart('/').split('/')
                    val id = parts.firstOrNull().orEmpty()
                    val session = sessions[id]
                    val vod = if (parts.size == 2 && parts[1] == "playlist.m3u8" &&
                        (method == "GET" || method == "HEAD")) synchronized(proxyLock) {
                        vodManifests[id]?.also { it.lastAccess = SystemClock.elapsedRealtime() }?.bytes
                    } else null
                    val data = vod ?: if (session == null) null else when {
                        parts.size == 3 && parts[2] == "playlist.m3u8" -> session.playlist
                        parts.size == 2 && parts[1] == "key.bin" ->
                            session.keyMutex.withLock {
                                session.verifiedKey ?: verifyMultipleKeys(session)?.also {
                                    session.verifiedKey = it
                                }
                            }
                        else -> null
                    }
                    if (data != null) session?.lastAccess = SystemClock.elapsedRealtime()
                    val type = if (path.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "application/octet-stream"
                    val status = when {
                        vod != null -> "200 OK"
                        session == null -> "404 Not Found"
                        data == null && parts.size == 2 && parts[1] == "key.bin" -> "502 Bad Gateway"
                        data == null -> "404 Not Found"
                        else -> "200 OK"
                    }
                    val payload = data ?: ByteArray(0)
                    val header = "HTTP/1.1 $status\r\nContent-Type: $type\r\n" +
                        "Connection: close\r\nContent-Length: ${payload.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n\r\n"
                    val output = s.getOutputStream()
                    output.write(header.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") output.write(payload)
                    output.flush()
                }
            } catch (_: Exception) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
            }
        }

        suspend fun verifyMultipleKeys(session: Session): ByteArray? {
            val url = session.segmentUrl ?: return null
            val iv = session.iv
            return try {
                coroutineScope {
                    val keyRequest = async(Dispatchers.IO) {
                        session.keyUrl?.let { keyUrl ->
                            try {
                                val response = app.get(keyUrl, headers = session.headers, timeout = 10L)
                                val payload = response.body.bytes()
                                if (payload.size == 16) payload else decodeLevel7Key(payload)
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                    val response = app.get(url, headers = session.headers + ("Range" to "bytes=0-575"), timeout = 10L)
                    val prefix = ByteArray(576)
                    var count = 0
                    response.body.byteStream().use { input ->
                        while (count < prefix.size) {
                            val n = input.read(prefix, count, prefix.size - count)
                            if (n <= 0) break
                            count += n
                        }
                    }
                    val bytes = prefix.copyOf(count - count % 16)
                    if (bytes.size < 16) return@coroutineScope null
                    val captured = synchronized(session.capturedKeys) { session.capturedKeys.toList() }
                    val candidates = captured
                        .filter { hex32Regex.matches(it) }
                        .map(::decodeHex)
                        .toMutableList()
                    keyRequest.await()?.let { candidates.add(it) }
                    for (key in candidates) {
                        if (looksLikeMedia(decryptAesPrefix(bytes, key, iv))) {
                            synchronized(session.capturedKeys) { session.capturedKeys.clear() }
                            return@coroutineScope key
                        }
                    }
                    null
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
        }
    }
}
