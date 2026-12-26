package com.hsp1020.elevate

import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.util.GlUtil
import java.nio.ByteBuffer

/** Experimental full-frame QuickSRNet CRD unpack, on Media3's existing GL context.
 *
 * Native input contract: 12 tightly packed GL-bottom-up planes, each size.width*size.height
 * bytes, channels c*4+dy*2+dx in the model's native top-first subpixel order.
 * The caller owns the already allocated 2× RGBA8 [outputTexture]. This object owns only
 * its R8 array, framebuffer, VAO and program. No tile draws, readback, or glFinish().
 */
internal class QuickSrNetGpuUnpack private constructor(
    private val size: UpscalingSize,
    private val bytes: Int,
    private var planeTexture: Int,
    private var framebuffer: Int,
    private var vao: Int,
    private var program: Int,
    private val packedUniform: Int,
) : AutoCloseable {
    private var attachedTexture = 0

    /** Throws on upload, framebuffer or shader failure; benchmark must report failure,
     * not silently claim this variant while rendering CPU-unpacked output.
     */
    fun uploadAndDraw(planar: ByteBuffer, outputTexture: Int) {
        check(planeTexture != 0 && framebuffer != 0 && vao != 0 && program != 0)
        require(outputTexture > 0 && outputTexture != planeTexture)
        require(planar.isDirect && planar.capacity() >= bytes)
        // Preserve both 3D upload layout and draw state, shared with Media3.
        val scratch = IntArray(1)
        fun state(p: Int): Int { GLES20.glGetIntegerv(p, scratch, 0); return scratch[0] }
        val previousActive = state(GLES20.GL_ACTIVE_TEXTURE)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val previousArray = state(GLES30.GL_TEXTURE_BINDING_2D_ARRAY)
        val previousUnpackBuffer = state(GLES30.GL_PIXEL_UNPACK_BUFFER_BINDING)
        val previousDrawFbo = state(GLES30.GL_DRAW_FRAMEBUFFER_BINDING)
        val previousReadFbo = state(GLES30.GL_READ_FRAMEBUFFER_BINDING)
        val previousVao = state(GLES30.GL_VERTEX_ARRAY_BINDING)
        val previousProgram = state(GLES20.GL_CURRENT_PROGRAM)
        val previousViewport = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, it, 0) }
        val previousMask = BooleanArray(4).also { GLES20.glGetBooleanv(GLES20.GL_COLOR_WRITEMASK, it, 0) }
        val unpackNames = intArrayOf(
            GLES20.GL_UNPACK_ALIGNMENT, GLES30.GL_UNPACK_ROW_LENGTH, GLES30.GL_UNPACK_IMAGE_HEIGHT,
            GLES30.GL_UNPACK_SKIP_ROWS, GLES30.GL_UNPACK_SKIP_PIXELS, GLES30.GL_UNPACK_SKIP_IMAGES,
        )
        val unpackValues = IntArray(unpackNames.size) { state(unpackNames[it]) }
        val caps = intArrayOf(GLES20.GL_BLEND, GLES20.GL_DITHER, GLES20.GL_SCISSOR_TEST,
            GLES20.GL_DEPTH_TEST, GLES20.GL_STENCIL_TEST, GLES20.GL_CULL_FACE, GLES30.GL_RASTERIZER_DISCARD)
        val enabled = BooleanArray(caps.size) { GLES20.glIsEnabled(caps[it]) }
        val oldPosition = planar.position()
        val oldLimit = planar.limit()
        try {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, 0)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            for (i in 1 until unpackNames.size) GLES20.glPixelStorei(unpackNames[i], 0)
            GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, planeTexture)
            planar.clear()
            planar.limit(bytes)
            GLES30.glTexSubImage3D(GLES30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, 0,
                size.width, size.height, 12, GLES30.GL_RED, GLES20.GL_UNSIGNED_BYTE, planar)
            GlUtil.checkGlError()

            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, framebuffer)
            if (attachedTexture != outputTexture) {
                GLES30.glFramebufferTexture2D(GLES30.GL_DRAW_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, outputTexture, 0)
                GLES30.glDrawBuffers(1, intArrayOf(GLES20.GL_COLOR_ATTACHMENT0), 0)
                check(GLES30.glCheckFramebufferStatus(GLES30.GL_DRAW_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    "QuickSRNet GPU unpack incomplete output framebuffer"
                }
                GlUtil.checkGlError()
                attachedTexture = outputTexture
            }
            GLES20.glViewport(0, 0, size.width * 2, size.height * 2)
            for (cap in caps) GLES20.glDisable(cap)
            // No dithering: every normalized R8 input byte must round back to exactly the
            // same RGBA8 output byte. This avoids even a 1-LSB difference.
            GLES20.glColorMask(true, true, true, true)
            GLES30.glBindVertexArray(vao)
            GLES20.glUseProgram(program)
            GLES20.glUniform1i(packedUniform, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } finally {
            planar.limit(oldLimit)
            planar.position(oldPosition)
            for (i in unpackNames.indices) GLES20.glPixelStorei(unpackNames[i], unpackValues[i])
            GLES30.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer)
            GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, previousArray)
            GLES20.glActiveTexture(previousActive)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, previousDrawFbo)
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, previousReadFbo)
            GLES30.glBindVertexArray(previousVao)
            GLES20.glUseProgram(previousProgram)
            GLES20.glViewport(previousViewport[0], previousViewport[1], previousViewport[2], previousViewport[3])
            GLES20.glColorMask(previousMask[0], previousMask[1], previousMask[2], previousMask[3])
            for (i in caps.indices) if (enabled[i]) GLES20.glEnable(caps[i]) else GLES20.glDisable(caps[i])
        }
        GlUtil.checkGlError()
    }

    override fun close() {
        if (program != 0) GLES20.glDeleteProgram(program)
        if (vao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        if (framebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
        if (planeTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(planeTexture), 0)
        program = 0; vao = 0; framebuffer = 0; planeTexture = 0; attachedTexture = 0
    }

    companion object {
        // gl_FragCoord's origin is bottom-left. Each plane's model rows were already
        // flipped by native storage; only the subpixel dy is inverted (model top-first).
        internal const val VERTEX = """#version 300 es
void main() {
    vec2 p = vec2(float((gl_VertexID & 1) * 2 - 1), float((gl_VertexID >> 1) * 2 - 1));
    gl_Position = vec4(p, 0.0, 1.0);
}"""
        internal const val FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
precision highp sampler2DArray;
uniform sampler2DArray packedTex;
out vec4 color;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 q = p / 2;
    int k = (1 - (p.y & 1)) * 2 + (p.x & 1);
    color = vec4(texelFetch(packedTex, ivec3(q, k), 0).r,
                 texelFetch(packedTex, ivec3(q, 4 + k), 0).r,
                 texelFetch(packedTex, ivec3(q, 8 + k), 0).r, 1.0);
}"""
        private fun bytes(size: UpscalingSize): Long {
            val pixels = size.width.toLong() * size.height.toLong()
            return if (pixels in 1L..Int.MAX_VALUE.toLong() / 12L) pixels * 12L else -1L
        }

        fun supports(size: UpscalingSize): Boolean {
            if (!size.valid || bytes(size) <= 0L) return false
            if (GLES20.glGetString(GLES20.GL_VERSION)?.startsWith("OpenGL ES 3") != true) return false
            val limit = IntArray(1)
            fun state(p: Int): Int { GLES20.glGetIntegerv(p, limit, 0); return limit[0] }
            if (state(GLES30.GL_MAJOR_VERSION) < 3) return false
            val max = state(GLES20.GL_MAX_TEXTURE_SIZE)
            val viewport = IntArray(2)
            GLES20.glGetIntegerv(GLES20.GL_MAX_VIEWPORT_DIMS, viewport, 0)
            val ok = size.width * 2L <= max && size.height * 2L <= max &&
                size.width * 2L <= viewport[0] && size.height * 2L <= viewport[1] &&
                state(GLES30.GL_MAX_ARRAY_TEXTURE_LAYERS) >= 12 &&
                state(GLES20.GL_MAX_TEXTURE_IMAGE_UNITS) >= 1
            GlUtil.checkGlError()
            return ok
        }

        private fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            check(id != 0)
            try {
                GLES20.glShaderSource(id, source)
                GLES20.glCompileShader(id)
                val ok = IntArray(1)
                GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
                check(ok[0] == GLES20.GL_TRUE) { "QuickSRNet GPU unpack compile: ${GLES20.glGetShaderInfoLog(id)}" }
                return id
            } catch (failure: Throwable) {
                GLES20.glDeleteShader(id)
                throw failure
            }
        }

        fun create(size: UpscalingSize): QuickSrNetGpuUnpack {
            require(supports(size)) { "QuickSRNet GPU unpack unsupported dimensions or GLES capability" }
            var vertex = 0; var fragment = 0; var program = 0
            val texture = IntArray(1); val framebuffer = IntArray(1); val vao = IntArray(1)
            val previousArray = IntArray(1)
            GLES20.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D_ARRAY, previousArray, 0)
            try {
                vertex = shader(GLES20.GL_VERTEX_SHADER, VERTEX)
                fragment = shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT)
                program = GLES20.glCreateProgram()
                check(program != 0)
                GLES20.glAttachShader(program, vertex)
                GLES20.glAttachShader(program, fragment)
                GLES20.glLinkProgram(program)
                val ok = IntArray(1)
                GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
                check(ok[0] == GLES20.GL_TRUE) { "QuickSRNet GPU unpack link: ${GLES20.glGetProgramInfoLog(program)}" }
                val uniform = GLES20.glGetUniformLocation(program, "packedTex")
                check(uniform >= 0)
                GLES20.glGenTextures(1, texture, 0)
                GLES20.glGenFramebuffers(1, framebuffer, 0)
                GLES30.glGenVertexArrays(1, vao, 0)
                check(texture[0] != 0 && framebuffer[0] != 0 && vao[0] != 0)
                GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texture[0])
                GLES20.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES30.glTexStorage3D(GLES30.GL_TEXTURE_2D_ARRAY, 1, GLES30.GL_R8, size.width, size.height, 12)
                GlUtil.checkGlError()
                return QuickSrNetGpuUnpack(size, bytes(size).toInt(), texture[0], framebuffer[0], vao[0], program, uniform)
            } catch (failure: Throwable) {
                if (vao[0] != 0) GLES30.glDeleteVertexArrays(1, vao, 0)
                if (framebuffer[0] != 0) GLES20.glDeleteFramebuffers(1, framebuffer, 0)
                if (texture[0] != 0) GLES20.glDeleteTextures(1, texture, 0)
                if (program != 0) GLES20.glDeleteProgram(program)
                throw failure
            } finally {
                GLES20.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, previousArray[0])
                if (vertex != 0) GLES20.glDeleteShader(vertex)
                if (fragment != 0) GLES20.glDeleteShader(fragment)
            }
        }
    }
}
