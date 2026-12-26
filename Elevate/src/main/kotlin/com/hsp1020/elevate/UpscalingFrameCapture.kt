package com.hsp1020.elevate

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Explicit diagnostic action, never a frame sampler. Read exactly one final FBO,
 * and encode/write the PNG away from the Media3 GL and application threads. */
internal class UpscalingFrameCapture(private val context: Context, private val changed: () -> Unit) {
    private data class CapturePoint(val ptsUs: Long, val positionMs: Long?)
    private class Request(val generation: Long, val choice: UpscalingChoice, val targetPtsUs: Long?, val positionMs: Long?, val benchmarkId: String? = null, val completed: ((Boolean, Long?) -> Unit)? = null) {
        val claimed = AtomicBoolean(false)
        val armedAtNs = System.nanoTime()
    }

    private val pending = AtomicReference<Request?>(null)
    // Media3 frame time is relative to the renderer start position; seeking before it
    // legitimately yields a negative PTS. Only null denotes an unsaved frame.
    private val savedPoint = AtomicReference<CapturePoint?>(null)
    private val main = Handler(Looper.getMainLooper())
    private class QualityRun(val id: String, val file: File) {
        @Volatile var point: Pair<UpscalingSize, Long>? = null
    }
    private val qualityRun = AtomicReference<QualityRun?>(null)
    fun beginQsnQuality(id: String) {
        qualityRun.getAndSet(null)?.file?.delete()
        val file = File(context.cacheDir, "elevate-qsn-quality-$id.rgba")
        file.delete()
        qualityRun.set(QualityRun(id, file))
    }
    fun endQsnQuality(id: String) {
        val active = qualityRun.get() ?: return
        if (active.id == id && qualityRun.compareAndSet(active, null)) active.file.delete()
    }
    private fun compareQsn(request: Request, actual: UpscalingChoice, size: UpscalingSize, pts: Long,
        pixels: ByteBuffer, bytes: Int) {
        val active = qualityRun.get() ?: return
        val id = request.benchmarkId ?: return
        if (!id.startsWith("${active.id}_QSN_") || actual.qsnBenchmarkVariant == null) return
        val case = id.removePrefix("${active.id}_QSN_")
        try {
            if (case == "BASELINE") {
                QsnFrameQuality.save(active.file, pixels, bytes)
                active.point = size to pts
                Log.i(TAG, "QSN_QUALITY_REFERENCE run=${active.id} ptsUs=$pts size=${size.width}x${size.height} bytes=$bytes")
            } else if (active.point == (size to pts) && active.file.isFile) {
                val q = QsnFrameQuality.compare(active.file, pixels, bytes)
                Log.i(TAG, "QSN_QUALITY run=${active.id} case=$case ptsUs=$pts size=${size.width}x${size.height} pixels=${q.pixels} changedRgbPixels=${q.changedRgbPixels} changedAlphaPixels=${q.changedAlphaPixels} maxRgb=${q.maxRgb} maxAlpha=${q.maxAlpha} mae=${q.mae} psnr=${q.psnr} exact=${q.changedRgbPixels == 0L && q.changedAlphaPixels == 0L}")
            } else Log.w(TAG, "QSN_QUALITY_UNMEASURED run=${active.id} case=$case reason=reference_missing_or_mismatched")
        } catch (failure: Exception) {
            Log.w(TAG, "QSN_QUALITY_UNMEASURED run=${active.id} case=$case reason=${failure.javaClass.simpleName}")
        } finally {
            if (qualityRun.get() !== active) active.file.delete()
        }
    }
    val lastPtsUs: Long? get() = savedPoint.get()?.ptsUs
    val lastPositionMs: Long? get() = savedPoint.get()?.positionMs
    val busy: Boolean get() = pending.get() != null

    fun request(generation: Long, choice: UpscalingChoice, samePts: Boolean, positionMs: Long?): Boolean {
        val previous = if (samePts) savedPoint.get() ?: return false else null
        val target = previous?.ptsUs
        val request = Request(generation, choice, target, if (samePts) previous?.positionMs else positionMs)
        if (!pending.compareAndSet(null, request)) return false
        Log.i(TAG, "CAPTURE_ARM generation=$generation method=${choice.method} variant=${choice.variant} targetPtsUs=${target ?: "next"} approximatePositionMs=${request.positionMs ?: "unknown"}")
        message(if (target == null) "Capturing next frame" else "Waiting for exact frame at ${request.positionMs?.let { formatPosition(it) } ?: "PTS $target"}")
        // One-shot request timeout, not a playback sampler or polling loop.
        main.postDelayed({
            if (pending.get() === request && request.claimed.compareAndSet(false, true)) {
                finish(request, "No matching frame arrived: resume video and retry",
                    "CAPTURE_MISS targetPtsUs=${target ?: "next"} reason=timeout")
            }
        }, 15_000L)
        return true
    }

    fun requestBenchmark(generation: Long, choice: UpscalingChoice, targetPtsUs: Long,
                         positionMs: Long?, id: String, completed: (Boolean, Long?) -> Unit): Boolean {
        val request = Request(generation, choice, targetPtsUs, positionMs, id, completed)
        if (!pending.compareAndSet(null, request)) return false
        Log.i(TAG, "CAPTURE_ARM benchmark=$id generation=$generation targetPtsUs=$targetPtsUs")
        main.postDelayed({
            if (pending.get() === request && request.claimed.compareAndSet(false, true))
                finish(request, "", "CAPTURE_MISS benchmark=$id reason=timeout")
        }, 15_000L)
        return true
    }

    /** Cancel a request that has not read pixels. Do not discard an explicitly
     * captured PNG merely because the player switches while it is being saved. */
    fun cancelPending(reason: String) {
        val request = pending.get() ?: return
        if (!request.claimed.compareAndSet(false, true)) return
        finish(request, "Capture cancelled: $reason", "CAPTURE_CANCEL reason=$reason")
    }

    fun onFrame(size: UpscalingSize, ptsUs: Long, generation: Long, actual: UpscalingChoice): Boolean {
        val request = pending.get() ?: return false
        if (request.claimed.get() || request.generation != generation) return false
        if (request.choice.qsnBenchmarkVariant != null && actual != request.choice) {
            if (request.claimed.compareAndSet(false, true)) finish(request, "",
                "CAPTURE_MISS reason=qsn_candidate_mismatch expected=${request.choice.qsnBenchmarkVariant} actual=${actual.qsnBenchmarkVariant}")
            return false
        }
        val target = request.targetPtsUs
        if (target != null && ptsUs != target) {
            if (ptsUs > target || System.nanoTime() - request.armedAtNs > 15_000_000_000L) {
                if (request.claimed.compareAndSet(false, true)) finish(request,
                    "Exact frame missed: seek before ${request.positionMs?.let { formatPosition(it) } ?: "PTS $target µs"}, then try again",
                    "CAPTURE_MISS targetPtsUs=$target receivedPtsUs=$ptsUs generation=$generation")
            }
            return false
        }
        if (!request.claimed.compareAndSet(false, true)) return false
        Log.i(TAG, "CAPTURE_BEGIN generation=$generation method=${actual.method} mode=${actual.mode} quality=${actual.quality} variant=${actual.variant} requestedVariant=${request.choice.variant} ptsUs=$ptsUs size=${size.width}x${size.height}")
        try {
            val bytes = size.width.toLong() * size.height.toLong() * 4L
            require(size.width > 0 && size.height > 0 && bytes <= Int.MAX_VALUE)
            val pixels = ByteBuffer.allocateDirect(bytes.toInt())
            GLES20.glReadPixels(0, 0, size.width, size.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "GL readback failed" }
            // Position is unspecified by GLES; use absolute offsets on the writer.
            Thread({
                try {
                    compareQsn(request, actual, size, ptsUs, pixels, bytes.toInt())
                    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                    val fileName = "Elevate_${request.benchmarkId?.let { "${it}_" }.orEmpty()}${actual.method}_${actual.mode}_${actual.quality}_${actual.variant}_${size.width}x${size.height}_${ptsUs}us_${System.currentTimeMillis()}.png"
                    val location = try {
                        bitmap.setHasAlpha(true)
                        bitmap.setPremultiplied(false)
                        val row = IntArray(size.width)
                        // GLES origin is bottom-left, Android PNG rows start at top.
                        for (y in 0 until size.height) {
                            var offset = (size.height - y - 1) * size.width * 4
                            for (x in row.indices) {
                                val r = pixels.get(offset++).toInt() and 255
                                val g = pixels.get(offset++).toInt() and 255
                                val b = pixels.get(offset++).toInt() and 255
                                val a = pixels.get(offset++).toInt() and 255
                                row[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                            }
                            bitmap.setPixels(row, 0, size.width, 0, y, size.width, 1)
                        }
                        writePng(bitmap, fileName)
                    } finally { bitmap.recycle() }
                    if (request.benchmarkId == null) savedPoint.set(CapturePoint(ptsUs, request.positionMs))
                    finish(request, "Saved $fileName", "CAPTURE_END generation=$generation method=${actual.method} variant=${actual.variant} ptsUs=$ptsUs approximatePositionMs=${request.positionMs ?: "unknown"} location=$location", ptsUs)
                } catch (failure: Exception) {
                    finish(request, "Unable to save capture", "CAPTURE_ERROR generation=$generation reason=${failure.javaClass.simpleName}")
                } catch (_: OutOfMemoryError) {
                    finish(request, "Not enough memory to save capture", "CAPTURE_ERROR generation=$generation reason=memory")
                }
            }, "Elevate-Upscaling-PNG").start()
        } catch (failure: Exception) {
            finish(request, "Unable to read capture", "CAPTURE_ERROR generation=$generation reason=${failure.javaClass.simpleName}")
        } catch (_: OutOfMemoryError) {
            finish(request, "Not enough memory to capture", "CAPTURE_ERROR generation=$generation reason=memory")
        }
        return true
    }

    private fun writePng(bitmap: Bitmap, fileName: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = context.contentResolver
            val folder = "${Environment.DIRECTORY_DOWNLOADS}/Elevate/Benchmarks"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            try {
                requireNotNull(resolver.openOutputStream(uri)).use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            } catch (failure: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw failure
            }
            return "$folder/$fileName"
        }
        val folder = File(requireNotNull(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)), "Elevate/Benchmarks")
        check(folder.isDirectory || folder.mkdirs())
        val file = File(folder, fileName)
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
        return file.absolutePath
    }

    private fun finish(request: Request, notice: String, log: String, ptsUs: Long? = null) {
        pending.compareAndSet(request, null)
        Log.i(TAG, log)
        if (request.completed != null) main.post { request.completed.invoke(ptsUs != null, ptsUs); changed() }
        else message(notice)
    }

    private fun message(notice: String) {
        main.post {
            Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
            changed()
        }
    }

    private fun formatPosition(ms: Long): String {
        val seconds = ms / 1000
        return "%02d:%02d:%02d".format(java.util.Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private companion object {
        const val TAG = "ElevateUpscaling"
    }
}

