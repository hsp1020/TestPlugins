package com.hsp1020.elevate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val ANTIGRAVITY_MODEL = "gemini-3.5-flash-lite"

/** Uses only an application OAuth client supplied and authorized by its owner.
 * No first-party client IDs/secrets, CLI binaries, or permission modifications. */
internal object ElevateAntigravityAuth {
    // Fill only with credentials registered and authorized for this application.
    private const val OAUTH_CLIENT_ID = "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com"
    private const val OAUTH_CLIENT_SECRET = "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"
    private const val OAUTH_REDIRECT_URI = "http://localhost:51121/oauth-callback"

    private const val AUTH_SCOPE = "https://www.googleapis.com/auth/aicode"
    private const val BASE = "https://aicode.googleapis.com/v1alpha:"
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val RECORD = "account"
    private val storage = ElevateOAuthStorage("elevate-antigravity", "elevate.antigravity.credentials.v1")
    private val mutex = Mutex()
    private val random = SecureRandom()
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
    }
    // Match GPT's generation read timeout; keep the existing 30-second overall
    // deadline and the OAuth/quota client unchanged.
    private val metadataHttp by lazy { http.newBuilder().readTimeout(480, TimeUnit.SECONDS).build() }
    val supported get() = storage.supported
    fun clientConfigured() = OAUTH_CLIENT_ID.isNotBlank()
    fun configured(ctx: Context) = storage.exists(ctx, RECORD)
    private fun account(ctx: Context) = storage.read(ctx, RECORD)?.let(::JSONObject)
    fun accountLabel(ctx: Context): String? = runCatching {
        account(ctx)?.optString("email")?.ifBlank { "Google" }
    }.getOrNull()
    private fun encode(value: ByteArray) =
        Base64.encodeToString(value, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun randomValue() = encode(ByteArray(32).also(random::nextBytes))

    /** App registration must permit this loopback callback and requested scope. */
    private class Client(val id: String, val secret: String, val redirect: String)
    private fun form(url: String, values: Map<String, String>): Request {
        val body = FormBody.Builder().apply { values.forEach { (k, v) -> add(k, v) } }.build()
        return Request.Builder().url(url).post(body).build()
    }
    private fun token(client: Client, parameters: Map<String, String>): JSONObject {
        val fields = parameters + ("client_id" to client.id) +
            (if (client.secret.isNotBlank()) mapOf("client_secret" to client.secret) else emptyMap())
        return http.newCall(form(TOKEN_URL, fields)).execute().use { it.accountJson(262144) }
    }
    private fun get(url: String, access: String): JSONObject = http.newCall(Request.Builder().url(url)
        .header("Authorization", "Bearer $access")
        .cacheControl(CacheControl.Builder().noCache().noStore().build()).build())
        .execute().use { it.accountJson() }

    private fun updated(record: JSONObject, tokens: JSONObject): JSONObject {
        val scope = tokens.optString("scope", record.optString("scope"))
        check(AUTH_SCOPE in scope.split(' ')) { "AICode scope not granted" }
        check(tokens.optString("token_type").equals("Bearer", ignoreCase = true))
        val expires = tokens.getLong("expires_in")
        check(expires in 1..86400)
        val access = tokens.getString("access_token").also { check(it.isNotBlank()) }
        val refresh = tokens.optString("refresh_token", record.optString("refresh"))
        check(refresh.isNotBlank()) { "No refresh token returned" }
        return record.put("access", access).put("refresh", refresh).put("scope", scope)
            .put("expires", System.currentTimeMillis() + expires * 1000)
    }
    private fun client(record: JSONObject) =
        Client(record.getString("client"), record.optString("secret"), record.getString("redirect"))

    suspend fun signIn(ctx: Context) = withContext(Dispatchers.IO) {
        check(supported)
        check(clientConfigured()) { "Google OAuth client is not configured" }
        val client = Client(OAUTH_CLIENT_ID, OAUTH_CLIENT_SECRET, OAUTH_REDIRECT_URI)
        check(client.id.matches(Regex("[A-Za-z0-9_-]+\\.apps\\.googleusercontent\\.com"))) {
            "A Google OAuth client ID is required"
        }
        val redirect = Uri.parse(client.redirect)
        val path = redirect.path.orEmpty()
        check(redirect.scheme == "http" && redirect.host in setOf("127.0.0.1", "localhost") &&
            redirect.port in 1..65535 && redirect.userInfo == null && redirect.query == null &&
            redirect.fragment == null && path.startsWith("/") && redirect.encodedPath == path && !path.contains('?')) {
            "A registered HTTP loopback redirect with an explicit port and path is required"
        }
        mutex.withLock {
            check(!configured(ctx)) { "Sign out before signing in again" }
            val state = randomValue()
            val verifier = randomValue()
            ServerSocket(redirect.port, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
                val params = mapOf("client_id" to client.id, "redirect_uri" to client.redirect,
                    "response_type" to "code", "scope" to "openid email profile $AUTH_SCOPE",
                    "access_type" to "offline", "prompt" to "consent", "state" to state,
                    "code_challenge_method" to "S256",
                    "code_challenge" to encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                params.forEach { (k, v) -> url.appendQueryParameter(k, v) }
                withContext(Dispatchers.Main) { ctx.startActivity(Intent(Intent.ACTION_VIEW, url.build())) }
                val callback = awaitOAuthCallback(server, state, redirect.encodedPath.orEmpty())
                check(callback.getQueryParameter("error") == null) { "Google authorization declined" }
                val issuer = callback.getQueryParameter("iss")
                check(issuer == null || issuer == "https://accounts.google.com")
                val code = callback.getQueryParameter("code")?.takeIf { it.isNotBlank() }
                    ?: error("No authorization code")
                val tokens = token(client, mapOf("grant_type" to "authorization_code",
                    "redirect_uri" to client.redirect, "code" to code, "code_verifier" to verifier))
                try {
                    val record = updated(JSONObject().put("client", client.id)
                        .put("secret", client.secret).put("redirect", client.redirect), tokens)
                    val access = record.getString("access")
                    val profile = get("https://www.googleapis.com/oauth2/v2/userinfo", access)
                    val email = profile.optString("email").also { check(it.isNotBlank()) }
                    val tier = get(BASE + "fetchLicenses", access).getJSONArray("licenses")
                        .optJSONObject(0)?.optString("userTier").orEmpty()
                    check(tier.isNotBlank()) { "No Antigravity entitlement" }
                    val experiences = get(BASE + "fetchConfig", access).getJSONArray("availableExperiences")
                    check((0 until experiences.length()).any {
                        val experience = experiences.optJSONObject(it) ?: return@any false
                        experience.optString("name") == ANTIGRAVITY_MODEL &&
                            experience.optJSONObject("surfaceConfig")?.optBoolean("disabled") != true &&
                            experience.optJSONObject("model")?.optString("modelId") == ANTIGRAVITY_MODEL
                    }) { "Gemini 3.5 Flash Lite is not available" }
                    record.put("email", email).put("tier", tier)
                    ensureActive()
                    storage.write(ctx, RECORD, record.toString())
                } catch (e: Exception) {
                    tokens.optString("refresh_token").takeIf { it.isNotBlank() }?.let {
                        runCatching { revoke(it) }
                    }
                    throw e
                }
            }
        }
    }

    private suspend fun session(ctx: Context): JSONObject = withContext(Dispatchers.IO) {
        mutex.withLock {
            val record = account(ctx) ?: error("Sign in with Google first")
            if (record.getLong("expires") > System.currentTimeMillis() + 60_000) return@withLock record
            // Google normally does not rotate the refresh token, but preserve a replacement if supplied.
            val refreshed = token(client(record), mapOf("grant_type" to "refresh_token",
                "refresh_token" to record.getString("refresh")))
            val renewed = updated(record, refreshed)
            storage.write(ctx, RECORD, renewed.toString())
            renewed
        }
    }

    suspend fun quota(ctx: Context): JSONObject = withContext(Dispatchers.IO) {
        get(BASE + "fetchQuotaStatus", session(ctx).getString("access"))
    }

    /** Both metadata and subtitle paths use one prompt shape and no CLI/tool harness. */
    suspend fun generationRequest(ctx: Context, prompt: JSONObject, stream: Boolean): Request {
        val record = session(ctx)
        val body = JSONObject(prompt.toString())
            .put("entitlement", JSONObject().put("userTier", record.getString("tier")))
            .put("aicode", JSONObject().put("experience", ANTIGRAVITY_MODEL))
        val contents = body.getJSONArray("contents")
        for (i in 0 until contents.length()) {
            val item = contents.getJSONObject(i)
            if (!item.has("role")) item.put("role", "user")
        }
        val path = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
        return Request.Builder().url(BASE + path)
            .apply { if (stream) header("Accept", "text/event-stream") }
            .header("Authorization", "Bearer " + record.getString("access"))
            .cacheControl(CacheControl.Builder().noCache().noStore().build())
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    suspend fun metadata(ctx: Context, prompt: JSONObject, timing: TranslationPerformance): JSONObject {
        val request = generationRequest(ctx, prompt, false)
        return suspendCancellableCoroutine { continuation ->
            val call = metadataHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            timing.headers()
                            it.accountJson(4L * 1024 * 1024).also { timing.eof() }
                        }
                        if (continuation.isActive) continuation.resume(result)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }
    }

    private fun revoke(refresh: String): Boolean =
        http.newCall(form("https://oauth2.googleapis.com/revoke", mapOf("token" to refresh)))
            .execute().use { it.isSuccessful }

    suspend fun signOut(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val record = runCatching { account(ctx) }.getOrNull()
            try {
                record == null || revoke(record.getString("refresh"))
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { false }
            finally { storage.file(ctx, RECORD).delete() }
        }
    }
}

