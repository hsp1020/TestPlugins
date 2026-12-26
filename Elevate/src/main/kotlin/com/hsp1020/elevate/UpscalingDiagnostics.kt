package com.hsp1020.elevate

import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import kotlin.math.ceil

/** A bounded diagnostic window. No extra render, GL wait, or frame-rate policy. */
internal class UpscalingFrameWindow(private val capacity: Int = 60) {
    private val ns = LongArray(capacity)
    var count = 0
        private set
    fun add(elapsedNs: Long) { ns[count++] = elapsedNs.coerceAtLeast(0) }
    fun report(): String {
        if (count == 0) return ""
        val sorted = ns.copyOf(count).apply { sort() }
        return "frames=$count avgMs=${sorted.average() / 1e6} p95Ms=${sorted[(ceil(count * .95).toInt()-1)] / 1e6} maxMs=${sorted.last() / 1e6}"
    }
    fun clear() { count = 0 }
    val full get() = count == capacity
}

/** GL-thread only. Samples separate, non-overlapping GPU elapsed queries every 60
 * frames. Never blocks waiting for results; unavailable/disjoint samples are discarded.
 * CPU submission/wait time and GPU elapsed time are deliberately separate. */
@OptIn(UnstableApi::class)
internal class UpscalingDiagnostics(
    private val generation: Long,
    private val choice: UpscalingChoice,
) {
    private data class Query(val id: Int, val stage: String)
    private val tag = "ElevateUpscaling"
    private val key = "generation=$generation method=${choice.method} mode=${choice.mode} quality=${choice.quality} variant=${choice.variant}"
    private val cpu = UpscalingFrameWindow()
    private var frame = 0L
    private var enhancedFrames = 0
    private var windowStartNs = 0L
    private var firstPts = 0L
    private var sampleFrame = 0L
    private var samplePtsUs = 0L
    private var sampleEnhanced = false
    private var supported = false
    private var sampling = false
    private var active = false
    private var initialized = false
    private val queries = ArrayList<Query>()
    private val scratch = IntArray(1)

    fun startFrame(startNs: Long, ptsUs: Long) {
        frame++
        if (cpu.count == 0) { windowStartNs = startNs; firstPts = ptsUs }
        if (!initialized) {
            initialized = true
            supported = GLES20.glGetString(GLES20.GL_VERSION)?.contains("OpenGL ES 3") == true &&
                GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty().split(' ').contains("GL_EXT_disjoint_timer_query")
            if (supported) {
                GLES30.glGetQueryiv(TIME_ELAPSED, GLES30.GL_CURRENT_QUERY, scratch, 0)
                supported = GLES20.glGetError() == GLES20.GL_NO_ERROR && scratch[0] == 0
            }
            Log.i(tag, "GPU_TIMER $key supported=$supported")
        }
        if (supported && queries.isNotEmpty() && !active && (frame % 4 == 0L || frame % 60 == 0L)) {
            if (frame - sampleFrame > 120) {
                Log.w(tag, "GPU_SAMPLE_TIMEOUT $key frame=$sampleFrame")
                clearQueries()
            } else collect()
        }
        sampling = supported && queries.isEmpty() && (frame == 1L || frame % 60 == 0L)
        if (sampling) {
            sampleFrame = frame
            samplePtsUs = ptsUs
            if (disjoint()) sampling = false
            else {
                GLES30.glGetQueryiv(TIME_ELAPSED, GLES30.GL_CURRENT_QUERY, scratch, 0)
                if (GLES20.glGetError() != GLES20.GL_NO_ERROR || scratch[0] != 0) disable("busy")
            }
        }
    }

    fun beginPass(index: Int) { if (sampling) begin("pass$index") }

    fun begin(stage: String) {
        if (!sampling || active) return
        // Preserve the original render error handling. Only consume errors from
        // the diagnostic calls, not from preceding shader work.
        GlUtil.checkGlError()
        GLES30.glGenQueries(1, scratch, 0)
        val id = scratch[0]
        val genError = GLES20.glGetError()
        if (id == 0 || genError != GLES20.GL_NO_ERROR) {
            if (id != 0) GLES30.glDeleteQueries(1, intArrayOf(id), 0)
            disable("gen"); return
        }
        GLES30.glBeginQuery(TIME_ELAPSED, id)
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            GLES30.glDeleteQueries(1, intArrayOf(id), 0)
            disable("begin"); return
        }
        queries += Query(id, stage)
        active = true
    }

    fun end() {
        if (!active) return
        // A real shader error should behave exactly as before.
        GlUtil.checkGlError()
        GLES30.glEndQuery(TIME_ELAPSED)
        active = false
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) disable("end")
    }

    fun finishFrame(startNs: Long, ptsUs: Long, enhanced: Boolean) {
        if (sampling) sampleEnhanced = enhanced
        sampling = false
        val now = System.nanoTime()
        cpu.add(now - startNs)
        if (enhanced) enhancedFrames++
        if (cpu.full) {
            Log.i(tag, "FRAME_PERF $key ${cpu.report()} enhancedFrames=$enhancedFrames wallMs=${(now-windowStartNs)/1e6} ptsSpanUs=${ptsUs-firstPts}")
            cpu.clear()
            enhancedFrames = 0
        }
    }

    private fun disjoint(): Boolean {
        GLES20.glGetIntegerv(GPU_DISJOINT, scratch, 0)
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            disable("disjoint"); return true
        }
        return scratch[0] != 0
    }

    private fun collect() {
        if (disjoint()) { Log.i(tag, "GPU_SAMPLE_DISJOINT $key frame=$sampleFrame"); clearQueries(); return }
        for (query in queries) {
            GLES30.glGetQueryObjectuiv(query.id, GLES30.GL_QUERY_RESULT_AVAILABLE, scratch, 0)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) { disable("available"); return }
            if (scratch[0] == 0) return
        }
        var totalNs = 0L
        val parts = ArrayList<String>(queries.size)
        for (query in queries) {
            GLES30.glGetQueryObjectuiv(query.id, GLES30.GL_QUERY_RESULT, scratch, 0)
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) { disable("result"); return }
            val ns = scratch[0].toLong() and 0xffffffffL
            if (ns == 0xffffffffL) { clearQueries(); return }
            totalNs += ns
            parts += "${query.stage}:${ns/1e6}"
        }
        if (!disjoint()) Log.i(tag, "GPU_PERF $key frame=$sampleFrame ptsUs=$samplePtsUs enhanced=$sampleEnhanced gpuMs=${totalNs/1e6} stagesMs=${parts.joinToString(",")}")
        clearQueries()
    }

    private fun disable(reason: String) {
        supported = false
        sampling = false
        clearQueries()
        Log.w(tag, "GPU_TIMER_UNAVAILABLE $key reason=$reason")
    }

    private fun clearQueries() {
        if (!active && queries.isEmpty()) return
        if (active) { GLES30.glEndQuery(TIME_ELAPSED); active = false }
        if (queries.isNotEmpty()) GLES30.glDeleteQueries(queries.size, queries.map { it.id }.toIntArray(), 0)
        queries.clear()
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
            supported = false
            sampling = false
            Log.w(tag, "GPU_TIMER_UNAVAILABLE $key reason=cleanup")
        }
    }

    fun abortSample() { sampling = false; clearQueries() }

    fun close() {
        if (supported && !active && queries.isNotEmpty()) collect()
        clearQueries()
        if (cpu.count > 0) Log.i(tag, "FRAME_PERF_PARTIAL $key ${cpu.report()} enhancedFrames=$enhancedFrames")
        cpu.clear()
    }

    private companion object {
        const val TIME_ELAPSED = 0x88BF // GL_TIME_ELAPSED_EXT
        const val GPU_DISJOINT = 0x8FBB // GL_GPU_DISJOINT_EXT
    }
}
