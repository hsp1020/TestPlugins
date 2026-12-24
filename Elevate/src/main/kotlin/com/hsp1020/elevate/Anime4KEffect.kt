package com.hsp1020.elevate

import android.content.Context
import android.content.res.Resources
import android.opengl.GLES20
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.util.concurrent.ConcurrentHashMap

/** Load only the fixed, packaged MIT shader files. Never load arbitrary remote GLSL. */
internal class Anime4KAssets(private val resources: Resources) {
    private val loaded = ConcurrentHashMap<String, String>()
    fun read(name: String): String = loaded.getOrPut(name) {
        require(name.matches(Regex("anime4k_[a-z0-9_]+")))
        val id = resources.getIdentifier(name, "raw", "com.example")
        require(id != 0) { "Missing $name" }
        resources.openRawResource(id).bufferedReader().use { it.readText() }.also {
            Log.i("ElevateAnime4K", "SHADER_ASSET_OK name=$name bytes=${it.length}")
        }
    }
}

@OptIn(UnstableApi::class)
internal class Anime4KEffect(
    private val assets: Anime4KAssets,
    private val choice: Anime4KChoice,
    private val display: () -> Anime4KSize,
    private val status: (String) -> Unit,
    private val onFirstFrame: (Anime4KSize) -> Unit,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        Log.i("ElevateAnime4K", "Creating GL shader program: ${choice.mode}/${choice.quality}")
        return try {
            Program(assets, choice, display, useHdr, status, onFirstFrame).also {
                Log.i("ElevateAnime4K", "Created GL shader program")
            }
        } catch (failure: LinkageError) {
            Log.e("ElevateAnime4K", "GL program linkage failure", failure)
            throw VideoFrameProcessingException(failure)
        }
    }

    // Keep the graph installed even when C has no upscale to perform, so a
    // later mode/size change can use the same graph without replacing the player.
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

    private class Program(
        private val assets: Anime4KAssets,
        private val choice: Anime4KChoice,
        private val display: () -> Anime4KSize,
        private val hdr: Boolean,
        private val status: (String) -> Unit,
        private val onFirstFrame: (Anime4KSize) -> Unit,
    ) : BaseGlShaderProgram(hdr, 2) {
        private data class Target(val texture: Int, val framebuffer: Int)
        private data class Bound(val program: GlProgram, val pass: Anime4KPlan.Pass)
        private var plan: Anime4KPlan.Plan? = null
        private var input = Anime4KSize(0, 0)
        private val programs = mutableListOf<Bound>()
        private val targets = mutableListOf<Target>()
        private var copy: GlProgram? = null
        private var firstFrame = true
        private var configuredDisplay = Anime4KSize(0, 0)

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            releaseChain()
            firstFrame = true
            input = Anime4KSize(inputWidth, inputHeight)
            configuredDisplay = display()
            Log.i(TAG, "Configure shader: ${input.width}x${input.height}, display=${configuredDisplay.width}x${configuredDisplay.height}")
            try {
                Log.i(TAG, "GL_CAPABILITIES version=${GLES20.glGetString(GLES20.GL_VERSION)} renderer=${GLES20.glGetString(GLES20.GL_RENDERER)}")
                if (copy == null) copy = GlProgram(COPY_VERTEX, COPY_FRAGMENT).also(::setQuad)
                Log.i(TAG, "COPY_SHADER_OK")
                // Signed CNN values require real floating-point render targets.
                // Never substitute RGBA8 intermediates for the CNN feature maps.
                if (hdr || !isGles3()) {
                    status(if (hdr) "HDR bypass" else "GLES3 unavailable")
                    return Size(inputWidth, inputHeight)
                }
                val candidate = Anime4KPlan.build(input, configuredDisplay, choice, assets::read)
                Log.i(TAG, "SHADER_PLAN_OK passes=${candidate.passes.size} slots=${candidate.slots.size} result=${candidate.resultSize}")
                val max = IntArray(1)
                GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0)
                require(max[0] > 0 && candidate.slots.all { it.width <= max[0] && it.height <= max[0] })
                require(candidate.output.width <= max[0] && candidate.output.height <= max[0])
                for ((index, slot) in candidate.slots.withIndex()) {
                    val texture = GlUtil.createTexture(slot.width, slot.height, true)
                    try {
                        val framebuffer = GlUtil.createFboForTexture(texture)
                        targets += Target(texture, framebuffer)
                    } catch (failure: Exception) {
                        Log.e(TAG, "FBO_ERROR slot=$index size=$slot", failure)
                        runCatching { GlUtil.deleteTexture(texture) }
                        throw failure
                    }
                }
                Log.i(TAG, "FBO_ALL_OK count=${targets.size}")
                for ((index, pass) in candidate.passes.withIndex()) {
                    try {
                        val program = GlProgram(VERTEX, Anime4KPlan.fragment(pass))
                        programs += Bound(program, pass)
                        setQuad(program)
                    } catch (failure: Throwable) {
                        Log.e(TAG, "GLSL_COMPILE_ERROR pass=$index hook=${pass.shader.hook} save=${pass.shader.save}", failure)
                        throw failure
                    }
                }
                Log.i(TAG, "GLSL_ALL_OK count=${programs.size}")
                plan = candidate
                status(when {
                    choice.mode == Anime4KMode.NONE -> "Disabled for this video"
                    candidate.passes.isEmpty() -> "No upscale needed"
                    else -> "Processing first frame"
                })
                Log.i(TAG, "plan mode=${choice.mode} quality=${choice.quality} passes=${candidate.passes.size} " +
                    "in=${input.width}x${input.height} out=${candidate.output.width}x${candidate.output.height} textures=${targets.size}")
                return Size(candidate.output.width, candidate.output.height)
            } catch (failure: LinkageError) {
                Log.e(TAG, "Shader configuration linkage error", failure)
                throw VideoFrameProcessingException(failure)
            } catch (failure: Exception) {
                releaseChain()
                status("Shader setup failed")
                Log.w(TAG, "Shader configuration failed; preserving input", failure)
                if (copy == null) throw VideoFrameProcessingException(failure)
                return Size(inputWidth, inputHeight)
            }
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            val outputFbo = IntArray(1)
            val viewport = IntArray(4)
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, outputFbo, 0)
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, viewport, 0)
            val blending = GLES20.glIsEnabled(GLES20.GL_BLEND)
            var activePass = -1
            try {
                GLES20.glDisable(GLES20.GL_BLEND)
                for ((index, bound) in programs.withIndex()) {
                    activePass = index
                    val (program, pass) = bound
                    val target = targets[pass.slot]
                    GlUtil.focusFramebufferUsingCurrentContext(target.framebuffer, pass.size.width, pass.size.height)
                    program.use()
                    pass.inputs.forEachIndexed { index, binding ->
                        val tex = if (binding.slot < 0) inputTexId else targets[binding.slot].texture
                        if (program.getUniformLocation("uTex$index") >= 0)
                            program.setSamplerTexIdUniform("uTex$index", tex, index)
                        program.setFloatsUniformIfPresent("uSize$index", floatArrayOf(binding.size.width.toFloat(), binding.size.height.toFloat()))
                        program.setFloatsUniformIfPresent("uPt$index", floatArrayOf(1f / binding.size.width, 1f / binding.size.height))
                    }
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                }
                activePass = programs.size
                val current = plan
                val result = current?.resultSlot?.takeIf { it >= 0 }?.let { targets[it].texture } ?: inputTexId
                val size = current?.output ?: input
                GlUtil.focusFramebufferUsingCurrentContext(outputFbo[0], size.width, size.height)
                checkNotNull(copy).apply {
                    use()
                    setSamplerTexIdUniform("uTex", result, 0)
                    val source = current?.resultSize ?: input
                    setFloatsUniform("uOffset", floatArrayOf(
                        if (source.width > size.width) 0.25f / size.width else 0f,
                        if (source.height > size.height) 0.25f / size.height else 0f))
                    bindAttributesAndUniforms()
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
                if (firstFrame) {
                    firstFrame = false
                    if (current != null && current.passes.isNotEmpty()) {
                        status("Active")
                        Log.i(TAG, "First processed frame: ${choice.mode}/${choice.quality}")
                    }
                    onFirstFrame(configuredDisplay)
                }
            } catch (failure: Exception) {
                status("Frame processing failed")
                Log.e(TAG, "FRAME_ERROR pass=$activePass", failure)
                throw VideoFrameProcessingException(failure, presentationTimeUs)
            } finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outputFbo[0])
                GLES20.glViewport(viewport[0], viewport[1], viewport[2], viewport[3])
                if (blending) GLES20.glEnable(GLES20.GL_BLEND)
            }
        }

        private fun setQuad(program: GlProgram) {
            program.setBufferAttribute("aPosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }

        private fun releaseChain() {
            plan = null
            programs.forEach { runCatching { it.program.delete() } }
            programs.clear()
            targets.forEach {
                runCatching { GlUtil.deleteFbo(it.framebuffer) }
                runCatching { GlUtil.deleteTexture(it.texture) }
            }
            targets.clear()
        }

        override fun release() {
            try { super.release() } finally {
                releaseChain()
                runCatching { copy?.delete() }
                copy = null
            }
        }

        private fun isGles3(): Boolean =
            GLES20.glGetString(GLES20.GL_VERSION)?.contains("OpenGL ES 3") == true

        companion object {
            private const val TAG = "ElevateAnime4K"
            private const val VERTEX = """#version 300 es
                in vec4 aPosition;
                out vec2 vPos;
                void main(){ gl_Position=aPosition; vPos=aPosition.xy*0.5+0.5; }
            """
            private const val COPY_VERTEX = """
                attribute vec4 aPosition;
                varying vec2 vPos;
                void main(){ gl_Position=aPosition; vPos=aPosition.xy*0.5+0.5; }
            """
            private const val COPY_FRAGMENT = """
                precision highp float;
                varying vec2 vPos;
                uniform sampler2D uTex; uniform vec2 uOffset;
                void main(){ gl_FragColor=0.25*(texture2D(uTex,vPos+vec2(-uOffset.x,-uOffset.y))
                    +texture2D(uTex,vPos+vec2(uOffset.x,-uOffset.y))
                    +texture2D(uTex,vPos+vec2(-uOffset.x,uOffset.y))
                    +texture2D(uTex,vPos+uOffset)); }
            """


        }
    }
}
