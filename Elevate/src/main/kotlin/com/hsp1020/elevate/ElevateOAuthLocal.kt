package com.hsp1020.elevate

import android.content.Context
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Device-local authenticated encryption. Keep directory, alias and AAD stable for existing accounts. */
internal class ElevateOAuthStorage(private val directoryName: String, private val keyAlias: String) {
    val supported get() = Build.VERSION.SDK_INT >= 23
    fun directory(ctx: Context) = File(ctx.noBackupFilesDir, directoryName)
    fun file(ctx: Context, name: String) = AtomicFile(File(directory(ctx), name))
    fun exists(ctx: Context, name: String) = supported && file(ctx, name).let {
        it.baseFile.isFile || File(it.baseFile.path + ".bak").isFile
    }

    @Synchronized private fun key(): SecretKey {
        check(supported) { "Account credentials require Android 6 or later" }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    @Synchronized fun read(ctx: Context, name: String): String? {
        if (!supported) return null
        val stored = file(ctx, name)
        if (!stored.baseFile.isFile && !File(stored.baseFile.path + ".bak").isFile) return null
        val bytes = stored.readFully()
        check(bytes.size in 29..262144) { "Invalid saved account credentials" }
        val iv = bytes.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(name.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }

    @Synchronized fun write(ctx: Context, name: String, value: String) {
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
}

internal suspend fun awaitOAuthCallback(server: ServerSocket, state: String, callbackPath: String): Uri = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching { server.close() } }
    Thread({
        try {
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
            while (continuation.isActive) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                check(remaining > 0) { "Account login timed out" }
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
                    val returned = if (line.firstOrNull() == "GET" && path.startsWith(callbackPath + "?"))
                        Uri.parse("http://127.0.0.1:${server.localPort}$path") else null
                    val valid = returned?.getQueryParameter("state") == state
                    val body = if (valid) "Authorization received. Return to CloudStream." else "Invalid callback."
                    val status = if (valid) "200 OK" else "400 Bad Request"
                    runCatching {
                        it.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: text/plain\r\n" +
                            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n" +
                            "Content-Length: ${body.length}\r\n\r\n$body").toByteArray())
                    }
                    if (returned != null && valid && continuation.isActive) {
                        continuation.resume(returned)
                        return@Thread
                    }
                }
            }
        } catch (e: Exception) {
            if (continuation.isActive) continuation.resumeWithException(e)
        } finally { runCatching { server.close() } }
    }, "Elevate-OAuth").start()
}
