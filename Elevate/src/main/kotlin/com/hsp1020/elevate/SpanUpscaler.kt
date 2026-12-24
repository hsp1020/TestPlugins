package com.hsp1020.elevate

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/** NNAPI and optional Qualcomm HTP. No software inference fallback. */
internal object SpanNative {
    private var loaded = false
    @Synchronized
    fun load(context: Context, assets: UpscalingAssets) {
        if (loaded) return
        require(Build.VERSION.SDK_INT >= 29 && "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS &&
            android.os.Process.is64Bit()) { "SPAN requires 64-bit Android 10+" }
        val bytes = assets.binary("upscaling_span_nnapi")
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(context.codeCacheDir, "elevate-span").apply { mkdirs() }
        val file = File(dir, "libspan_$hash.so")
        if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
            val tmp = File.createTempFile("span-", ".so", dir)
            try {
                tmp.writeBytes(bytes)
                check(tmp.setReadOnly())
                check(tmp.renameTo(file))
            } finally { tmp.delete() }
        }
        System.load(file.absolutePath)
        loaded = true
    }
    external fun create(data: ByteArray): Long
    external fun createQnn(data: ByteArray, directory: String, soc: Int): Long
    external fun estimateMs(handle: Long, width: Int, height: Int): Double
    external fun process(handle: Long, input: ByteBuffer, output: ByteBuffer, width: Int, height: Int): Int
    external fun destroy(handle: Long)
}

/** Extract only the pinned ARM64/v69 vendor runtime, on demand, outside the APK. */
private object SpanQnnRuntime {
    private val files = linkedMapOf(
        "libonnxruntime.so" to "f1caf5448b86fb5ab6584f26c219786dc3c807d20b2bc02667782c2dd3c7a32c",
        "libQnnHtp.so" to "429b74453f3dc95c6b94ca20894b4e5f08fbf8604bf339e37ef30fc17819e542",
        "libQnnSystem.so" to "dcdef54ab054072c5713974feada8af8c56558da184b7d9228e2e116aa3c7016",
        "libQnnHtpPrepare.so" to "6db1ae82a43610030e3be326f36cf5f5323ed0f2adf4bb9222e5445e98b86e03",
        "libQnnHtpV69Stub.so" to "8d57cc81e9be654cd71d25d02fab457ad2c8182145c37cb499015cd6e1b96df7",
        "libQnnHtpV69Skel.so" to "f9e6fc5a8bcb4dce64e30d63782591bfdc101e469d5e84696515b6e143bfc921",
    )
    private var cached: File? = null
    fun soc(): Int? {
        if (Build.VERSION.SDK_INT < 31) return null
        return when (Build.SOC_MODEL.uppercase(java.util.Locale.ROOT)) {
            "SM8450" -> 36
            "SM8475" -> 42
            else -> null
        }
    }
    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val read = stream.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    @Synchronized
    fun prepare(context: Context, assets: UpscalingAssets): File {
        cached?.takeIf { dir -> files.keys.all { File(dir, it).isFile } }?.let { return it }
        val dir = File(context.codeCacheDir, "elevate-span-qnn-1.29.0-2.42.0-v69").apply { mkdirs() }
        val missing = files.filter { (name, hash) ->
            val file = File(dir, name)
            !file.isFile || sha(file) != hash
        }.keys.toMutableSet()
        if (missing.isNotEmpty()) {
            ZipInputStream(assets.openQnnBundle().buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (!entry.isDirectory && name in missing) {
                        val temp = File.createTempFile("qnn-", ".so", dir)
                        try {
                            temp.outputStream().buffered().use { output -> zip.copyTo(output, 128 * 1024) }
                            check(sha(temp) == files[name]) { "QNN runtime checksum: $name" }
                            check(temp.setReadOnly())
                            val target = File(dir, name)
                            if (target.exists()) check(target.delete())
                            check(temp.renameTo(target))
                            missing.remove(name)
                        } finally {
                            temp.delete()
                        }
                    }
                    zip.closeEntry()
                }
            }
            check(missing.isEmpty()) { "Missing QNN runtime files: $missing" }
        }
        cached = dir
        Log.i("ElevateSPAN", "QNN_RUNTIME_OK arch=69 files=${files.size} bytes=${files.keys.sumOf { File(dir, it).length() }}")
        return dir
    }
}

internal class SpanUpscaler(
    context: Context,
    assets: UpscalingAssets,
    private val size: UpscalingSize,
    private val status: (String) -> Unit,
) {
    private val lock = Any()
    private var handle = 0L
    private var closed = false
    @Volatile private var failed = false
    private var approved = false
    private var reported = false
    private var frameCount = 0
    private var totalFrameMs = 0.0
    private var maxFrameMs = 0.0
    private var inputBuffer: ByteBuffer? = null
    private var outputBuffer: ByteBuffer? = null

    init {
        status("Preparing SPAN NPU")
        // Compilation and tile warmup never block Media3's GL thread.
        preparation.execute {
            if (synchronized(lock) { closed }) return@execute
            var created = 0L
            try {
                SpanNative.load(context.applicationContext, assets)
                val soc = SpanQnnRuntime.soc()
                var backend = "NNAPI"
                try {
                    created = SpanNative.create(assets.binary("upscaling_span_model"))
                    check(created != 0L)
                } catch (e: Exception) {
                    if (soc == null) throw e
                    Log.w(TAG, "NNAPI_UNAVAILABLE_TRY_QNN soc=$soc", e)
                }
                if (created != 0L && soc != null &&
                    SpanNative.estimateMs(created, size.width, size.height) > 32.0) {
                    Log.i(TAG, "NNAPI_TOO_SLOW_TRY_QNN soc=$soc")
                    SpanNative.destroy(created)
                    created = 0L
                }
                if (created == 0L) {
                    check(soc != null) { "SPAN NPU unavailable" }
                    if (synchronized(lock) { closed }) return@execute
                    backend = "QNN_HTP"
                    status("Preparing SPAN QNN")
                    val directory = SpanQnnRuntime.prepare(context.applicationContext, assets)
                    if (synchronized(lock) { closed }) return@execute
                    created = SpanNative.createQnn(assets.binary("upscaling_span_qnn_model"), directory.absolutePath, soc)
                    check(created != 0L)
                }
                val estimate = SpanNative.estimateMs(created, size.width, size.height)
                Log.i(TAG, "PREFLIGHT backend=$backend input=$size estimatedFrameMs=$estimate budgetMs=32")
                synchronized(lock) {
                    if (!closed) {
                        if (estimate.isFinite() && estimate <= 32.0) {
                            handle = created
                            created = 0
                            status("Processing first frame")
                        } else {
                            failed = true
                            status("SPAN NPU too slow")
                        }
                    }
                }
            } catch (e: Exception) {
                synchronized(lock) {
                    if (!closed) {
                        failed = true
                        status("SPAN NPU unavailable")
                        Log.w(TAG, "INIT_FAILED", e)
                    }
                }
            } catch (e: OutOfMemoryError) {
                synchronized(lock) {
                    if (!closed) {
                        failed = true
                        status("SPAN memory unavailable")
                        Log.w(TAG, "INIT_MEMORY_UNAVAILABLE", e)
                    }
                }
            } catch (e: LinkageError) {
                synchronized(lock) {
                    if (!closed) {
                        failed = true
                        status("SPAN NPU unavailable")
                        Log.w(TAG, "NATIVE_UNAVAILABLE", e)
                    }
                }
            } finally {
                if (created != 0L) SpanNative.destroy(created)
            }
        }
    }

    /** GL thread calls these only; close also occurs on the GL thread. */
    fun ready(): Boolean = !failed && synchronized(lock) { handle != 0L && !closed }
    fun input(): ByteBuffer = inputBuffer ?: ByteBuffer.allocateDirect(size.width * size.height * 4)
        .order(ByteOrder.nativeOrder()).also { inputBuffer = it }
    fun output(): ByteBuffer = outputBuffer ?: ByteBuffer.allocateDirect(size.width * size.height * 16)
        .order(ByteOrder.nativeOrder()).also { outputBuffer = it }

    fun process(): Boolean {
        if (!ready()) return false
        val start = System.nanoTime()
        val result = synchronized(lock) {
            if (closed || handle == 0L) return false
            SpanNative.process(handle, input(), output(), size.width, size.height)
        }
        val ms = (System.nanoTime() - start) / 1_000_000.0
        if (result != 0 || ms > 40.0) {
            fail(if (result == 1 || ms > 40.0) "SPAN NPU too slow" else "SPAN NPU processing failed",
                "FRAME_SKIPPED code=$result inferenceMs=$ms")
            return false
        }
        if (!reported) {
            reported = true
            Log.i(TAG, "FIRST_INFERENCE_OK input=$size inferenceMs=$ms")
        }
        return true
    }

    fun applied(totalMs: Double, presentationTimeUs: Long) {
        if (!approved) {
            approved = true
            status("Active")
            Log.i(TAG, "FIRST_FRAME_OK input=$size totalMs=$totalMs ptsUs=$presentationTimeUs")
        }
        // Include GPU readback, upload and draw submission, not merely NPU inference.
        frameCount++
        totalFrameMs += totalMs
        maxFrameMs = maxOf(maxFrameMs, totalMs)
        if (frameCount % 60 == 0) {
            Log.i(TAG, "PERF frames=$frameCount avgMs=${totalFrameMs / frameCount} maxMs=$maxFrameMs")
        }
        if (totalMs > 41.7) fail("SPAN NPU too slow", "FRAME_BUDGET_EXCEEDED totalMs=$totalMs")
    }

    fun fail(reason: String, detail: String) {
        if (failed) return
        failed = true
        Log.w(TAG, detail)
        status(reason)
        synchronized(lock) {
            if (handle != 0L) SpanNative.destroy(handle)
            handle = 0L
        }
        inputBuffer = null
        outputBuffer = null
    }

    fun close() {
        synchronized(lock) {
            closed = true
            if (handle != 0L) SpanNative.destroy(handle)
            handle = 0L
        }
        inputBuffer = null
        outputBuffer = null
    }

    companion object {
        private const val TAG = "ElevateSPAN"
        private val preparation = Executors.newSingleThreadExecutor { task ->
            Thread(task, "ElevateSPAN-init").apply { isDaemon = true }
        }
    }
}
