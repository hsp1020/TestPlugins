package com.hsp1020.elevate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Device-local credentials. Never store bearer/refresh tokens in SyncCS preferences. */
internal object ElevateGptAuth {
    private const val ISSUER = "https://auth.openai.com"
    private const val RESOURCE = "https://api.openai.com/v1"
    private const val SHARE_SCOPE = "chatgpt.tokens.use.direct"
    private const val KEY_ALIAS = "elevate.gpt.credentials.v1"
    private val mutex = Mutex()
    private val random = SecureRandom()
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
    }

    val supported get() = Build.VERSION.SDK_INT >= 23
    private fun directory(ctx: Context) = File(ctx.noBackupFilesDir, "elevate-gpt")
    private fun file(ctx: Context, name: String) = AtomicFile(File(directory(ctx), name))
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun decode(text: String) = Base64.decode(text, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun randomValue() = encode(ByteArray(32).also(random::nextBytes))

    @Synchronized private fun key(): SecretKey {
        check(supported) { "GPT credentials require Android 6 or later" }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    @Synchronized private fun read(ctx: Context, name: String): String? {
        if (!supported) return null
        val stored = file(ctx, name)
        if (!stored.baseFile.isFile && !File(stored.baseFile.path + ".bak").isFile) return null
        val bytes = stored.readFully()
        check(bytes.size in 29..262144) { "Invalid saved GPT credentials" }
        val iv = bytes.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }

    @Synchronized private fun write(ctx: Context, name: String, value: String) {
        check(supported)
        directory(ctx).mkdirs()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        check(cipher.iv.size == 12)
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray())
        val atomic = file(ctx, name)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    // A key is edited only on explicit Save. No empty or stale UI field may overwrite it.
    fun apiKey(ctx: Context): String = ctx.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE)
        .getString(ElevateFeaturePrefs.GPT_API_KEY, null).orEmpty().trim()
    private fun account(ctx: Context): JSONObject? = read(ctx, "account")?.let(::JSONObject)
    // Registration metadata (NOT OAuth credentials) is portable via SyncCS.
    private const val REGISTRATION_PREFIX = "GPT_ACCOUNT_REGISTRATION_"
    internal data class Registration(val client: String, val subject: String, val email: String) {
        val label get() = "${email.ifBlank { "ChatGPT" }} · ${client.takeLast(6)}"
    }
    fun registrations(ctx: Context): List<Registration> =
        ctx.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE).all.mapNotNull { (k, v) ->
            if (!k.startsWith(REGISTRATION_PREFIX) || v !is String) null else runCatching {
                val data = JSONObject(v)
                val client = data.getString("client")
                val subject = data.getString("subject")
                check(client.matches(Regex("[a-zA-Z0-9_-]{1,200}")) && client != "dynamic_agent_client" &&
                    k == REGISTRATION_PREFIX + client && subject.isNotBlank())
                Registration(client, subject, data.optString("email"))
            }.getOrNull()
        }.sortedBy { it.label }

    private fun rememberRegistration(ctx: Context, record: JSONObject) {
        val client = record.getString("client")
        val data = JSONObject().put("client", client).put("subject", record.getString("subject"))
            .put("email", record.optString("email"))
        ctx.getSharedPreferences(ElevateFeaturePrefs.FILE, Context.MODE_PRIVATE).edit()
            .putString(REGISTRATION_PREFIX + client, data.toString()).apply()
    }
    fun accountLabel(ctx: Context): String? = runCatching {
        account(ctx)?.optString("email")?.ifBlank { "Connected" }
    }.getOrNull()
    fun configured(ctx: Context, engine: TranslationEngine): Boolean = when (engine) {
        TranslationEngine.GptApi -> apiKey(ctx).isNotBlank()
        TranslationEngine.GptAccount -> supported && file(ctx, "account").let { it.baseFile.isFile || File(it.baseFile.path + ".bak").isFile }
        else -> false
    }

    private fun host(ctx: Context): String {
        val path = File(directory(ctx), "host")
        if (path.isFile) return path.readText().trim().also { check(it.startsWith("urn:uuid:")) }
        directory(ctx).mkdirs()
        return ("urn:uuid:" + UUID.randomUUID()).also { path.writeText(it) }
    }

    internal class AuthFailure(val status: Int, val code: String) : IOException("GPT authentication failed (HTTP $status)")
    private fun json(request: Request, maxBytes: Long = 262144): JSONObject {
        http.newCall(request).execute().use {
            val source = it.body?.source() ?: throw IOException("Empty authentication response")
            val data = source.readByteArrayBounded(maxBytes)
            val value = runCatching { JSONObject(data) }.getOrElse { JSONObject() }
            if (!it.isSuccessful) {
                val code = value.optString("error").takeIf { text -> text.matches(Regex("[a-z_]{1,80}")) }.orEmpty()
                throw AuthFailure(it.code, code)
            }
            return value
        }
    }

    private fun okio.BufferedSource.readByteArrayBounded(maxBytes: Long): String {
        val out = okio.Buffer()
        while (true) {
            val count = read(out, 8192)
            if (count == -1L) break
            check(out.size <= maxBytes) { "Authentication response too large" }
        }
        return out.readUtf8()
    }

    private fun form(url: String, parameters: Map<String, String>): Request {
        val body = FormBody.Builder().apply { parameters.forEach { (k, v) -> add(k, v) } }.build()
        return Request.Builder().url(url).post(body).build()
    }

    private fun token(parameters: Map<String, String>) = json(form("$ISSUER/api/accounts/oauth/token", parameters + ("resource" to RESOURCE)))

    private fun identity(idToken: String, client: String, nonce: String?, expectedSubject: String? = null): JSONObject {
        val parts = idToken.split('.')
        check(parts.size == 3)
        val header = JSONObject(decode(parts[0]).toString(Charsets.UTF_8))
        check(header.optString("alg") == "RS256" && header.optString("kid").isNotBlank())
        val keys = json(Request.Builder().url("$ISSUER/.well-known/jwks.json").build()).getJSONArray("keys")
        val jwk = (0 until keys.length()).mapNotNull(keys::optJSONObject).singleOrNull {
            it.optString("kid") == header.getString("kid") && it.optString("kty") == "RSA"
        } ?: error("Unknown OpenAI signing key")
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(
            BigInteger(1, decode(jwk.getString("n"))), BigInteger(1, decode(jwk.getString("e")))))
        check(Signature.getInstance("SHA256withRSA").run {
            initVerify(publicKey)
            update((parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII))
            verify(decode(parts[2]))
        }) { "Invalid OpenAI identity signature" }
        val claims = JSONObject(decode(parts[1]).toString(Charsets.UTF_8))
        val audience = claims.optJSONArray("aud")?.let { a -> (0 until a.length()).map(a::getString) }
            ?: listOf(claims.optString("aud"))
        val now = System.currentTimeMillis() / 1000
        check(claims.optString("iss") == ISSUER && client in audience &&
            claims.getLong("exp") > now - 5 && claims.getLong("iat") <= now + 5 &&
            claims.optString("sub").isNotBlank())
        if (audience.size > 1 || claims.has("azp")) check(claims.optString("azp") == client)
        if (nonce != null) check(claims.optString("nonce") == nonce)
        if (expectedSubject != null) check(claims.optString("sub") == expectedSubject)
        return claims
    }

    private fun saved(tokens: JSONObject, client: String, claims: JSONObject, existing: JSONObject? = null): JSONObject {
        val scopes = tokens.optString("scope", existing?.optString("scope").orEmpty())
        check(tokens.optString("token_type").equals("Bearer", ignoreCase = true))
        check(SHARE_SCOPE in scopes.split(' ')) { "ChatGPT plan usage was not authorized" }
        val expiry = tokens.getLong("expires_in")
        check(expiry in 1..86400)
        return JSONObject().put("client", client)
            .put("scope", scopes).put("subject", claims.getString("sub"))
            .put("id", tokens.optString("id_token", existing?.optString("id").orEmpty()))
            .put("email", claims.optString("email", existing?.optString("email").orEmpty()))
            .put("access", tokens.getString("access_token").also { check(it.isNotBlank()) })
            .put("refresh", tokens.getString("refresh_token").also { check(it.isNotBlank()) })
            .put("expires", System.currentTimeMillis() + expiry * 1000)
    }

    /** Only one refresh may consume a rotating refresh token. */
    suspend fun bearer(ctx: Context, engine: TranslationEngine): String = withContext(Dispatchers.IO) {
        when (engine) {
            TranslationEngine.GptApi -> apiKey(ctx).also { check(it.isNotBlank()) { "OpenAI API key required" } }
            TranslationEngine.GptAccount -> mutex.withLock {
                val record = account(ctx) ?: error("Sign in with ChatGPT")
                if (record.getLong("expires") > System.currentTimeMillis() + 60_000)
                    return@withLock record.getString("access")
                val tokens = try {
                    token(mapOf("grant_type" to "refresh_token", "client_id" to record.getString("client"),
                        "refresh_token" to record.getString("refresh")))
                } catch (e: AuthFailure) {
                    if (e.code in setOf("invalid_grant", "invalid_refresh_token", "refresh_token_expired",
                            "refresh_token_invalidated", "refresh_token_reused", "token_expired"))
                        file(ctx, "account").delete()
                    throw e
                }
                // A renewed ID token, when present, must identify the same account.
                val claims = tokens.optString("id_token").takeIf { it.isNotBlank() }?.let {
                    identity(it, record.getString("client"), null, record.getString("subject"))
                } ?: JSONObject().put("sub", record.getString("subject")).put("email", record.optString("email"))
                val renewed = saved(tokens, record.getString("client"), claims, record)
                write(ctx, "account", renewed.toString())
                renewed.getString("access")
            }
            else -> error("Not a GPT engine")
        }
    }

    private suspend fun callback(server: ServerSocket, state: String): Uri = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { server.close() } }
        Thread({
            try {
                val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
                while (continuation.isActive) {
                    val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    check(remaining > 0) { "ChatGPT login timed out" }
                    server.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val socket = server.accept()
                    socket.use {
                        it.soTimeout = 5000
                        val input = it.getInputStream().buffered()
                        val header = StringBuilder()
                        try {
                            while (header.length < 16384) {
                                val b = input.read()
                                if (b < 0) break
                                header.append(b.toChar())
                                if (header.endsWith("\r\n\r\n")) break
                            }
                        } catch (_: SocketTimeoutException) { }
                        val line = header.lineSequence().firstOrNull().orEmpty().split(' ')
                        val path = line.getOrNull(1).orEmpty()
                        val returned = if (line.firstOrNull() == "GET" && path.startsWith("/auth/callback?"))
                            Uri.parse("http://127.0.0.1:${server.localPort}$path") else null
                        val valid = returned?.getQueryParameter("state") == state
                        val body = if (valid) "Authorization received. Return to CloudStream." else "Invalid callback."
                        val status = if (valid) "200 OK" else "400 Bad Request"
                        runCatching {
                            it.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: text/plain\r\n" +
                                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n" +
                                "Content-Length: ${body.length}\r\n\r\n$body").toByteArray())
                        }
                        if (valid && continuation.isActive) {
                            continuation.resume(returned)
                            return@Thread
                        }
                    }
                }
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resumeWithException(e)
            } finally { runCatching { server.close() } }
        }, "Elevate-GptOAuth").start()
    }

    suspend fun signIn(ctx: Context, registration: Registration? = null) = withContext(Dispatchers.IO) {
        check(supported) { "ChatGPT login requires Android 6 or later" }
        mutex.withLock {
            check(accountLabel(ctx) == null) { "Sign out before signing in again" }
            val state = randomValue()
            val nonce = randomValue()
            val verifier = randomValue()
            ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
                val redirect = "http://127.0.0.1:${server.localPort}/auth/callback"
                val query = Uri.parse("$ISSUER/api/accounts/authorize").buildUpon()
                val parameters = mutableMapOf("client_id" to (registration?.client ?: "dynamic_agent_client"),
                    "ext_agent_host_id" to host(ctx), "response_type" to "code", "redirect_uri" to redirect,
                    "scope" to "openid profile email offline_access resource.invoke $SHARE_SCOPE", "resource" to RESOURCE,
                    "state" to state, "nonce" to nonce, "code_challenge_method" to "S256",
                    "code_challenge" to encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                if (registration == null) parameters["agent_name_hint"] = "Elevate"
                else if (registration.email.isNotBlank()) parameters["login_hint"] = registration.email
                parameters.forEach { (k, v) -> query.appendQueryParameter(k, v) }
                withContext(Dispatchers.Main) { ctx.startActivity(Intent(Intent.ACTION_VIEW, query.build())) }
                val returned = callback(server, state)
                check(returned.getQueryParameter("error") == null) { "ChatGPT authorization declined" }
                val issued = returned.getQueryParameter("client_id")
                val client = if (registration != null) {
                    check(issued == null || issued == registration.client)
                    registration.client
                } else issued?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,200}")) && it != "dynamic_agent_client" }
                    ?: error("OpenAI did not issue a client ID")
                val code = returned.getQueryParameter("code") ?: error("No authorization code")
                val tokens = token(mapOf("grant_type" to "authorization_code", "client_id" to client,
                    "code" to code, "code_verifier" to verifier, "redirect_uri" to redirect))
                try {
                    val claims = identity(tokens.getString("id_token"), client, nonce, registration?.subject)
                    val record = saved(tokens, client, claims)
                    rememberRegistration(ctx, record)
                    // Model discovery is account-specific; never silently switch to paid inference.
                    val catalog = json(Request.Builder().url("$RESOURCE/models")
                        .header("Authorization", "Bearer " + record.getString("access")).build(), 4L * 1024 * 1024).getJSONArray("models")
                    check((0 until catalog.length()).any { catalog.optJSONObject(it)?.optString("slug") == GPT_MODEL }) {
                        "GPT-6 Luna is unavailable for this ChatGPT account"
                    }
                    ensureActive()
                    write(ctx, "account", record.toString())
                } catch (e: Exception) {
                    tokens.optString("refresh_token").takeIf { it.isNotBlank() }?.let {
                        runCatching { revoke(client, it) }
                    }
                    throw e
                }
            }
        }
    }

    private fun revoke(client: String, refresh: String): Boolean {
        val discovery = json(Request.Builder().url("$ISSUER/.well-known/openid-configuration").build())
        val url = Uri.parse(discovery.getString("revocation_endpoint"))
        check(url.scheme == "https" && url.host == "auth.openai.com" && url.userInfo == null)
        return http.newCall(form(url.toString(), mapOf("token" to refresh,
            "token_type_hint" to "refresh_token", "client_id" to client)))
            .execute().use { it.isSuccessful }
    }

    /** The local session is cleared even if remote revocation fails. */
    suspend fun signOut(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val record = runCatching { account(ctx) }.getOrNull()
            try {
                record == null || revoke(record.getString("client"), record.getString("refresh"))
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { false }
            finally { file(ctx, "account").delete() }
        }
    }
}
