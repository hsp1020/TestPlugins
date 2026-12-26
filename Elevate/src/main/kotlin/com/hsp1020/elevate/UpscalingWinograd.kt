package com.hsp1020.elevate

import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import androidx.media3.common.util.GlUtil
import java.security.MessageDigest

/** Benchmark-only FSRCNNX F(2×2,3×3) compute stages, on the existing EGL context.
 * The raster pipeline and texture ownership remain in UpscalingEffect. No waits/readbacks.
 */
internal class UpscalingWinograd private constructor(
    private var program: Int,
    private val tex0: Int,
    private val tex1: Int,
    private val sizeUniform: Int,
) : AutoCloseable {

    /** Both outputs must be distinct immutable GL_RGBA16F textures sized [size].
     * The caller may bind an unrelated framebuffer (or 0) before dispatch.
     * Image units 0 and 1 are reserved for this optional compute stage and unbound afterward.
     * Exceptions are deliberately propagated: the benchmark must not label fallback as Winograd.
     */
    fun dispatch(inputA: Int, inputB: Int, outputA: Int, outputB: Int, size: UpscalingSize) {
        check(program != 0 && size.valid)
        require(inputA > 0 && inputB > 0 && outputA > 0 && outputB > 0 && outputA != outputB)
        require(outputA != inputA && outputA != inputB && outputB != inputA && outputB != inputB)
        val state = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_ACTIVE_TEXTURE, state, 0)
        val active = state[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, state, 0)
        val previousA = state[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, state, 0)
        val previousB = state[0]
        try {
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputA)
            GLES20.glUniform1i(tex0, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputB)
            GLES20.glUniform1i(tex1, 1)
            GLES20.glUniform2i(sizeUniform, size.width, size.height)
            GLES31.glBindImageTexture(0, outputA, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES31.glBindImageTexture(1, outputB, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            // Check bindings before dispatch so unsupported image storage never runs the shader.
            GlUtil.checkGlError()
            GLES31.glDispatchCompute(groups(size.width), groups(size.height), 1)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or
                GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_FRAMEBUFFER_BARRIER_BIT)
            GlUtil.checkGlError()
        } finally {
            GLES31.glBindImageTexture(0, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES31.glBindImageTexture(1, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousA)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousB)
            GLES20.glActiveTexture(active)
        }
        GlUtil.checkGlError()
    }

    override fun close() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
    }

    companion object {
        // Transformed weights cannot be used if the packaged original model changes.
        // Identify by normalized original bodies, not by absolute pass index or mode.
        private val layerAssets = mapOf(
            ("657c8ad96655d4cad87808d44273278848002e0b81fdc7d9d52221401712ae70" to
                "3c5028218bd66c0ec5611935c0b1073c60e47b888e1fc717ecfa023a20abc514") to "upscaling_fsrcnnx_winograd_3",
            ("e0fa7f35fe2ba4d47128ea357ccb89d47e56cfa4bfda3a6aa8097838accdbba7" to
                "897dbd9e85e1f6712ff5b2e9dc15f674d49713805a0c48f79a59ca50ce1f7ce6") to "upscaling_fsrcnnx_winograd_5",
            ("d8a7dd9183dc07d18bd30bf1157c13de0f16da77a51ab98a75bf2d2bf293f450" to
                "a84f8358c9a7571e062e0e530a0e507f6dcbccada3a812fe93297f895f6a7055") to "upscaling_fsrcnnx_winograd_7",
            ("3d649d78e344bf2ba53b59ea861f678f7741fbd8f06ee06682179ac47e07cfb2" to
                "f40d7638e906038c86a35ec30162ea17fb201be28638f275773e5f57f47c0487") to "upscaling_fsrcnnx_winograd_9",
        )

        private fun bodyHash(s: String): String = MessageDigest.getInstance("SHA-256")
            .digest(s.trim().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

        fun assetName(a: UpscalingPlan.Pass, b: UpscalingPlan.Pass): String? {
            if (a.size != b.size || a.inputs != b.inputs || a.inputs.size != 2 ||
                a.inputs.any { it.size != a.size || it.slot < 0 || it.slot == a.slot || it.slot == b.slot } ||
                a.slot == b.slot) return null
            if ((a.shader.save to b.shader.save) !in setOf("MODEL21" to "MODEL22", "MODEL1" to "MODEL2")) return null
            return layerAssets[bodyHash(a.shader.body) to bodyHash(b.shader.body)]
        }

        /** Every 3×3 model layer must map, otherwise the variant falls back as a whole. */
        fun compatiblePlan(plan: UpscalingPlan.Plan): Boolean {
            val matched = plan.passes.zipWithNext().mapNotNull { (a,b) -> assetName(a,b) }
            return matched.size == layerAssets.size && matched.toSet() == layerAssets.values.toSet()
        }

        private fun groups(pixels: Int): Int = ((pixels.toLong() + 7L) / 8L).toInt()

        fun supports(size: UpscalingSize): Boolean {
            if (!size.valid) return false
            val v = IntArray(1)
            GLES20.glGetIntegerv(GLES30.GL_MAJOR_VERSION, v, 0)
            val major = v[0]
            GLES20.glGetIntegerv(GLES30.GL_MINOR_VERSION, v, 0)
            if (major < 3 || (major == 3 && v[0] < 1)) return false
            fun limit(name: Int): Int {
                GLES20.glGetIntegerv(name, v, 0); return v[0]
            }
            fun indexed(name: Int, index: Int): Int {
                GLES30.glGetIntegeri_v(name, index, v, 0); return v[0]
            }
            val ok = limit(GLES31.GL_MAX_IMAGE_UNITS) >= 2 &&
                limit(GLES31.GL_MAX_COMPUTE_IMAGE_UNIFORMS) >= 2 &&
                limit(GLES31.GL_MAX_COMPUTE_TEXTURE_IMAGE_UNITS) >= 2 &&
                limit(GLES31.GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS) >= 16 &&
                indexed(GLES31.GL_MAX_COMPUTE_WORK_GROUP_SIZE, 0) >= 4 &&
                indexed(GLES31.GL_MAX_COMPUTE_WORK_GROUP_SIZE, 1) >= 4 &&
                indexed(GLES31.GL_MAX_COMPUTE_WORK_GROUP_COUNT, 0) >= groups(size.width) &&
                indexed(GLES31.GL_MAX_COMPUTE_WORK_GROUP_COUNT, 1) >= groups(size.height)
            GlUtil.checkGlError()
            return ok
        }

        /** glBindImageTexture on ES requires an immutable texture. Same format/filter as
         * the original floating raster targets, only storage allocation changes.
         * Caller owns the returned texture, and may attach it to its existing FBOs.
         */
        fun createRgba16fTexture(size: UpscalingSize): Int {
            require(size.valid)
            val ids = IntArray(1)
            val previous = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, previous, 0)
            GLES20.glGenTextures(1, ids, 0)
            check(ids[0] != 0)
            try {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, size.width, size.height)
                GlUtil.checkGlError()
                return ids[0]
            } catch (failure: Throwable) {
                GLES20.glDeleteTextures(1, ids, 0)
                throw failure
            } finally {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previous[0])
            }
        }

        fun create(source: String): UpscalingWinograd {
            require(source.startsWith("#version 310 es"))
            val glShader = GLES20.glCreateShader(GLES31.GL_COMPUTE_SHADER)
            check(glShader != 0)
            var p = 0
            try {
                val status = IntArray(1)
                GLES20.glShaderSource(glShader, source)
                GLES20.glCompileShader(glShader)
                GLES20.glGetShaderiv(glShader, GLES20.GL_COMPILE_STATUS, status, 0)
                check(status[0] == GLES20.GL_TRUE) { "Winograd compute compile: ${GLES20.glGetShaderInfoLog(glShader)}" }
                p = GLES20.glCreateProgram()
                check(p != 0)
                GLES20.glAttachShader(p, glShader)
                GLES20.glLinkProgram(p)
                GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
                check(status[0] == GLES20.GL_TRUE) { "Winograd compute link: ${GLES20.glGetProgramInfoLog(p)}" }
                val t0 = GLES20.glGetUniformLocation(p, "uTex0")
                val t1 = GLES20.glGetUniformLocation(p, "uTex1")
                val sz = GLES20.glGetUniformLocation(p, "uSize")
                check(t0 >= 0 && t1 >= 0 && sz >= 0)
                GlUtil.checkGlError()
                return UpscalingWinograd(p, t0, t1, sz)
            } catch (failure: Throwable) {
                if (p != 0) GLES20.glDeleteProgram(p)
                throw failure
            } finally {
                GLES20.glDeleteShader(glShader)
            }
        }
    }
}
