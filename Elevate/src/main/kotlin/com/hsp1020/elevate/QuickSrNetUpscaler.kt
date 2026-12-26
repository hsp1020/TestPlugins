package com.hsp1020.elevate

import android.content.Context
import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** NNAPI and optional Qualcomm HTP. No software inference fallback. */
internal object QuickSrNetNative {
    private var loaded = false
    @Synchronized
    fun load(context: Context, assets: UpscalingAssets) {
        if (loaded) return
        require(Build.VERSION.SDK_INT >= 29 && "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS &&
            android.os.Process.is64Bit()) { "QuickSRNet requires 64-bit Android 10+" }
        val bytes = assets.binary("upscaling_quicksrnet_nnapi")
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(context.codeCacheDir, "elevate-quicksrnet").apply { mkdirs() }
        val file = File(dir, "libquicksrnet_$hash.so")
        if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
            val tmp = File.createTempFile("quicksrnet-", ".so", dir)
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
    external fun createQnn(data: ByteArray, directory: String, arch: Int, tile: Int): Long
    external fun createQnnCandidate(data: ByteArray, directory: String, arch: Int,
        tileWidth: Int, tileHeight: Int, variant: Int, profilePath: String?): Long
    external fun processPacked(handle: Long, input: ByteBuffer, output: ByteBuffer, width: Int, height: Int): Int
    external fun estimateMs(handle: Long, width: Int, height: Int): Double
    external fun process(handle: Long, input: ByteBuffer, output: ByteBuffer, width: Int, height: Int): Int
    external fun destroy(handle: Long)
}

/** Download only the exact official AAR file ranges required by this SoC. */
private object QnnRuntime {
    private var cached: File? = null
    fun arch(): Int? {
        if (Build.VERSION.SDK_INT < 31) return null
        return when (Regex("^SM[0-9]{4}").find(Build.SOC_MODEL.uppercase(java.util.Locale.ROOT))?.value) {
            "SM8450", "SM8475" -> 69
            "SM8550", "SM8635", "SM7675" -> 73
            "SM8650" -> 75
            "SM8750" -> 79
            "SM8845", "SM8850" -> 81
            "SM8950", "SM8975" -> 85
            else -> null
        }
    }
    private fun hex(digest: MessageDigest) = digest.digest().joinToString("") { "%02x".format(it) }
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
        return hex(digest)
    }
    private fun valid(file: File, entry: QnnArtifacts.Entry): Boolean =
        file.isFile && file.length() == entry.bytes && sha(file) == entry.sha256

    private fun download(dir: File, entry: QnnArtifacts.Entry, cancelled: () -> Boolean) {
        val temp = File.createTempFile("qnn-", ".tmp", dir)
        val end = entry.start + entry.compressed - 1
        val range = "bytes ${entry.start}-$end/${entry.source.bytes}"
        val connection = URL(entry.source.url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.setRequestProperty("Range", "bytes=${entry.start}-$end")
            connection.setRequestProperty("Accept-Encoding", "identity")
            Log.i("ElevateQuickSRNet", "QNN_DOWNLOAD_START file=${entry.name} compressedBytes=${entry.compressed}")
            val code = connection.responseCode
            check(code == HttpURLConnection.HTTP_PARTIAL && connection.getHeaderField("Content-Range") == range &&
                connection.contentLengthLong == entry.compressed) {
                "QNN download ${entry.name} HTTP $code range=${connection.getHeaderField("Content-Range")}"
            }
            val inflater = if (entry.method == 8) Inflater(true) else null
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                connection.inputStream.buffered().use { raw ->
                    val stream = if (inflater != null) InflaterInputStream(raw, inflater, 128 * 1024) else raw
                    stream.use {
                        temp.outputStream().buffered().use { output ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                check(!cancelled()) { "QNN download cancelled" }
                                val n = it.read(buf)
                                if (n < 0) break
                                bytes += n
                                check(bytes <= entry.bytes) { "QNN download exceeds expected size" }
                                digest.update(buf, 0, n)
                                output.write(buf, 0, n)
                            }
                        }
                    }
                }
                check(bytes == entry.bytes && hex(digest) == entry.sha256) { "QNN checksum: ${entry.name}" }
            } finally {
                inflater?.end()
            }
            check(temp.setReadOnly())
            val target = File(dir, entry.name)
            if (target.exists()) check(target.delete())
            check(temp.renameTo(target))
            Log.i("ElevateQuickSRNet", "QNN_DOWNLOAD_OK file=${entry.name} bytes=${entry.bytes}")
        } finally {
            connection.disconnect()
            temp.delete()
        }
    }
    @Synchronized
    fun prepare(context: Context, arch: Int, cancelled: () -> Boolean, status: (String) -> Unit): File {
        val files = QnnArtifacts.forArch(arch)
        check(files.any { it.name == "libQnnHtpV${arch}Skel.so" }) { "QNN HTP architecture unsupported" }
        // Retain the original on-disk QNN cache key so upgrades reuse verified libraries.
        val dir = File(context.noBackupFilesDir, "elevate-span-qnn/${QnnArtifacts.VERSION}/v$arch").apply { mkdirs() }
        cached?.takeIf { it == dir && files.all { e -> File(it, e.name).isFile } }?.let {
            Log.i("ElevateQuickSRNet", "QNN_RUNTIME_CACHE_HIT arch=$arch")
            return it
        }
        val missing = files.filter { !valid(File(dir, it.name), it) }
        if (missing.isNotEmpty()) {
            Log.i("ElevateQuickSRNet", "QNN_DOWNLOAD_PLAN arch=$arch files=${missing.size} bytes=${missing.sumOf { it.compressed }}")
            missing.forEachIndexed { index, entry ->
                check(!cancelled()) { "QNN download cancelled" }
                status("Downloading QuickSRNet QNN (${index + 1}/${missing.size})")
                download(dir, entry, cancelled)
            }
        } else Log.i("ElevateQuickSRNet", "QNN_RUNTIME_CACHE_HIT arch=$arch")
        cached = dir
        Log.i("ElevateQuickSRNet", "QNN_RUNTIME_OK arch=$arch files=${files.size} bytes=${files.sumOf { it.bytes }}")
        return dir
    }
}

internal class QuickSrNetUpscaler(
    context: Context,
    assets: UpscalingAssets,
    private val size: UpscalingSize,
    private val status: (String) -> Unit,
    private val optimized: Boolean = false,
    private val benchmarkVariant: QsnBenchmarkVariant? = null,
) {
    private val lock = Any()
    private val appContext = context.applicationContext
    private var profileFile: File? = null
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
    val gpuUnpack: Boolean get() = benchmarkVariant == QsnBenchmarkVariant.GPU_UNPACK
    // Actual candidate is exposed only after a successful full frame AND upload.
    private var executedVariant: QsnBenchmarkVariant? = null
    val actualBenchmarkVariant: QsnBenchmarkVariant?
        get() = executedVariant.takeIf { approved && !failed }
    private fun failureStatus(default: String): String = if (benchmarkVariant != null)
        "QuickSRNet benchmark unsupported: ${benchmarkVariant.name} ($default)" else default

    init {
        status("Preparing QuickSRNet NPU")
        // Compilation and tile warmup never block Media3's GL thread.
        preparation.execute {
            if (synchronized(lock) { closed }) return@execute
            var created = 0L
            var pendingProfile: File? = null
            try {
                QuickSrNetNative.load(context.applicationContext, assets)
                val arch = QnnRuntime.arch()
                var backend = "NNAPI"
                var tile = BASE_TILE
                if (benchmarkVariant == null) try {
                    created = QuickSrNetNative.create(assets.binary("upscaling_quicksrnet_model"))
                    check(created != 0L)
                } catch (e: Exception) {
                    if (arch == null) throw e
                    Log.w(TAG, "NNAPI_UNAVAILABLE_TRY_QNN arch=$arch", e)
                }
                if (created == 0L) {
                    check(arch != null) { "QuickSRNet NPU unavailable" }
                    if (synchronized(lock) { closed }) return@execute
                    status("Preparing QuickSRNet QNN")
                    val directory = QnnRuntime.prepare(context.applicationContext, arch, { synchronized(lock) { closed } }, status)
                    if (synchronized(lock) { closed }) return@execute
                    status("Preparing QuickSRNet QNN")
                    backend = "QNN_HTP_W8A8"
                    tile = selectQnnTile(size, optimized)
                    fun createQnn(tile: Int): Long {
                        val resource = if (tile == LARGE_TILE) "upscaling_quicksrnet_qnn_model_648" else "upscaling_quicksrnet_qnn_model"
                        Log.i(TAG, "QNN_MODEL model=QuickSRNet-Small precision=W8A8 arch=$arch tile=$tile optimized=$optimized")
                        return QuickSrNetNative.createQnn(assets.binary(resource), directory.absolutePath, arch, tile).also {
                            check(it != 0L)
                        }
                    }
                    if (benchmarkVariant != null) {
                        // Compare QNN against QNN: no NNAPI or 512 fallback can masquerade
                        // as an experiment. Only the explicit BASELINE uses original setup.
                        check(optimized) { "Benchmark requires the optimized baseline" }
                        val variant = benchmarkVariant
                        val height = if (variant == QsnBenchmarkVariant.RECT) RECT_HEIGHT else tile
                        if (variant == QsnBenchmarkVariant.RECT) {
                            check(tile == LARGE_TILE && size.height >= RECT_HEIGHT &&
                                paddedPixels(size, LARGE_TILE, RECT_HEIGHT) < paddedPixels(size, tile)) {
                                "Rectangular tile not beneficial or incompatible with input dimensions"
                            }
                        }
                        if (variant == QsnBenchmarkVariant.BATCH) {
                            check(tile == LARGE_TILE && tileCount(size, tile, tile) == 6L) {
                                "Batch6 requires exactly six 648 tiles"
                            }
                        }
                        val resource = when (variant) {
                            QsnBenchmarkVariant.RECT -> "upscaling_quicksrnet_qnn_model_648x548"
                            QsnBenchmarkVariant.BATCH -> "upscaling_quicksrnet_qnn_model_batch6_648"
                            else -> if (tile == LARGE_TILE) "upscaling_quicksrnet_qnn_model_648" else "upscaling_quicksrnet_qnn_model"
                        }
                        val profile = if (variant.diagnostic) {
                            File.createTempFile("elevate-qsn-profile-", ".csv", appContext.cacheDir).also {
                                it.delete()
                                pendingProfile = it
                            }.absolutePath
                        } else null
                        Log.i(TAG, "QSN_CANDIDATE_START candidate=$variant tile=${tile}x$height model=$resource profile=$profile")
                        created = if (variant == QsnBenchmarkVariant.BASELINE) createQnn(tile)
                            else QuickSrNetNative.createQnnCandidate(assets.binary(resource), directory.absolutePath,
                                arch, tile, height, variant.nativeId, profile)
                        check(created != 0L) { "QNN candidate not initialized: $variant" }
                        Log.i(TAG, "QSN_CANDIDATE_READY candidate=$variant tile=${tile}x$height")
                    } else if (tile == LARGE_TILE) {
                        try {
                            created = createQnn(tile)
                        } catch (e: Exception) {
                            Log.w(TAG, "QNN_TILE_FALLBACK rejected=$tile fallback=$BASE_TILE", e)
                            if (synchronized(lock) { closed }) return@execute
                            tile = BASE_TILE
                        }
                    }
                    if (created == 0L) created = createQnn(BASE_TILE)
                }
                val estimate = QuickSrNetNative.estimateMs(created, size.width, size.height)
                Log.i(TAG, "PREFLIGHT model=QuickSRNet-Small backend=$backend input=$size tile=$tile optimized=$optimized estimatedFrameMs=$estimate performanceLimit=none")
                // Allocate and physically touch the direct buffer pages on the worker,
                // rather than faulting them in during the first video frame.
                val allocationStart = System.nanoTime()
                if (synchronized(lock) { closed }) return@execute
                val preparedInput = prepareBuffer(4)
                val preparedOutput = prepareBuffer(if (gpuUnpack) 12 else 16)
                Log.i(TAG, "BUFFER_READY inputBytes=${preparedInput.capacity()} outputBytes=${preparedOutput.capacity()} allocationMs=${(System.nanoTime() - allocationStart) / 1_000_000.0}")
                synchronized(lock) {
                    if (!closed) {
                        inputBuffer = preparedInput
                        outputBuffer = preparedOutput
                        handle = created
                        executedVariant = benchmarkVariant
                        profileFile = pendingProfile
                        pendingProfile = null
                        created = 0
                        status("Processing first frame")
                    }
                }
            } catch (e: Exception) {
                synchronized(lock) {
                    if (!closed) {
                        failed = true
                        status(failureStatus("QuickSRNet NPU unavailable"))
                        Log.w(TAG, "INIT_FAILED", e)
                    }
                }
            } catch (e: OutOfMemoryError) {
                synchronized(lock) {
                    if (!closed) {
                        failed = true
                        status(failureStatus("QuickSRNet memory unavailable"))
                        Log.w(TAG, "INIT_MEMORY_UNAVAILABLE", e)
                    }
                }
            } catch (e: LinkageError) {
                synchronized(lock) {
                    if (!closed) {
                        failed = true
                        status(failureStatus("QuickSRNet NPU unavailable"))
                        Log.w(TAG, "NATIVE_UNAVAILABLE", e)
                    }
                }
            } finally {
                if (created != 0L) QuickSrNetNative.destroy(created)
                pendingProfile?.delete()
            }
        }
    }

    private fun prepareBuffer(bytesPerPixel: Int): ByteBuffer {
        val bytes = size.width.toLong() * size.height * bytesPerPixel
        require(bytes in 1L..Int.MAX_VALUE.toLong()) { "QuickSRNet direct-buffer size unsupported" }
        return ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.nativeOrder()).apply {
            var offset = 0L
            while (offset < bytes) {
                put(offset.toInt(), 0.toByte())
                offset += 4096L
            }
            put((bytes - 1).toInt(), 0.toByte())
        }
    }

    /** GL thread calls these only; close also occurs on the GL thread. */
    fun ready(): Boolean = !failed && synchronized(lock) { handle != 0L && !closed }
    fun input(): ByteBuffer = checkNotNull(inputBuffer)
    fun output(): ByteBuffer = checkNotNull(outputBuffer)

    fun process(): Boolean {
        if (!ready()) return false
        val start = System.nanoTime()
        val result = synchronized(lock) {
            if (closed || handle == 0L) return false
            if (gpuUnpack) QuickSrNetNative.processPacked(handle, input(), output(), size.width, size.height)
            else QuickSrNetNative.process(handle, input(), output(), size.width, size.height)
        }
        val ms = (System.nanoTime() - start) / 1_000_000.0
        if (result != 0) {
            fail("QuickSRNet NPU processing failed", "FRAME_FAILED code=$result inferenceMs=$ms")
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
            Log.i(TAG, "FIRST_FRAME_OK input=$size candidate=$benchmarkVariant totalMs=$totalMs ptsUs=$presentationTimeUs")
        }
        // Include GPU readback, upload and draw submission, not merely NPU inference.
        frameCount++
        totalFrameMs += totalMs
        maxFrameMs = maxOf(maxFrameMs, totalMs)
        if (frameCount % 60 == 0) {
            Log.i(TAG, "PERF frames=$frameCount avgMs=${totalFrameMs / frameCount} maxMs=$maxFrameMs")
        }
    }

    fun fail(reason: String, detail: String) {
        if (failed) return
        failed = true
        Log.w(TAG, detail)
        status(failureStatus(reason))
        synchronized(lock) {
            if (handle != 0L) QuickSrNetNative.destroy(handle)
            handle = 0L
            exportProfile()
        }
        inputBuffer = null
        outputBuffer = null
    }

    fun close() {
        synchronized(lock) {
            closed = true
            if (handle != 0L) QuickSrNetNative.destroy(handle)
            handle = 0L
            exportProfile()
        }
        inputBuffer = null
        outputBuffer = null
    }

    // QNN closes its CSV on session destruction. Export after teardown,
    // off the playback/GL thread; no profiling write costs in timing candidates.
    private fun exportProfile() {
        val file = profileFile ?: return
        profileFile = null
        preparation.execute {
            try {
                require(file.isFile && file.length() > 0) { "QNN profile CSV missing" }
                val folder = "${Environment.DIRECTORY_DOWNLOADS}/Elevate/Benchmarks"
                val name = "Elevate_QSN_PROFILE_${System.currentTimeMillis()}.csv"
                val resolver = appContext.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                try {
                    requireNotNull(resolver.openOutputStream(uri)).use { output ->
                        file.inputStream().use { it.copyTo(output) }
                    }
                    check(resolver.update(uri, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null) == 1)
                } catch (failure: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw failure
                }
                Log.i(TAG, "QSN_PROFILE_SAVED location=$folder/$name bytes=${file.length()}")
            } catch (failure: Exception) {
                Log.w(TAG, "QSN_PROFILE_UNAVAILABLE reason=${failure.message}")
            } finally { file.delete() }
        }
    }

    companion object {
        private const val TAG = "ElevateQuickSRNet"
        private const val BASE_TILE = 512
        private const val LARGE_TILE = 648
        private const val RECT_HEIGHT = 548
        private const val CONTEXT = 4
        private fun tileCount(size: UpscalingSize, width: Int, height: Int): Long {
            val coreW = width - 2 * CONTEXT
            val coreH = height - 2 * CONTEXT
            return ((size.width.toLong() + coreW - 1) / coreW) *
                ((size.height.toLong() + coreH - 1) / coreH)
        }
        private fun paddedPixels(size: UpscalingSize, tile: Int, height: Int = tile): Long =
            tileCount(size, tile, height) * tile * height

        internal fun selectQnnTile(size: UpscalingSize, optimized: Boolean): Int {
            // Retain the true source edge for both tile sizes. A dimension smaller
            // than 648 would require extra zero extension and can alter edge pixels.
            return if (optimized && size.width >= LARGE_TILE && size.height >= LARGE_TILE &&
                paddedPixels(size, LARGE_TILE) < paddedPixels(size, BASE_TILE)) LARGE_TILE else BASE_TILE
        }
        private val preparation = Executors.newSingleThreadExecutor { task ->
            Thread(task, "ElevateQuickSRNet-init").apply { isDaemon = true }
        }
    }
}

