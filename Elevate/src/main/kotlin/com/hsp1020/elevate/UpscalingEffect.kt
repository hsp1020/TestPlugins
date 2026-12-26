package com.hsp1020.elevate

import android.content.Context
import android.content.res.Resources
import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

/** Load only the fixed, packaged upscaling shader files. Never load arbitrary remote GLSL. */
internal class UpscalingAssets(private val resources: Resources) {
    private val loaded = ConcurrentHashMap<String, String>()
    fun read(name: String): String = loaded.getOrPut(name) {
        require(name.matches(Regex("(anime4k|upscaling)_[a-z0-9_]+")))
        val id = resources.getIdentifier(name, "raw", "com.example")
        require(id != 0) { "Missing $name" }
        resources.openRawResource(id).bufferedReader().use { it.readText() }.also {
            Log.i("ElevateUpscaling", "SHADER_ASSET_OK name=$name bytes=${it.length}")
        }
    }
    fun binary(name: String): ByteArray {
        require(name in setOf("upscaling_quicksrnet_model", "upscaling_quicksrnet_nnapi", "upscaling_quicksrnet_qnn_model"))
        val id = resources.getIdentifier(name, "raw", "com.example")
        require(id != 0) { "Missing $name" }
        return resources.openRawResource(id).use { it.readBytes() }
    }
    fun lut(asset: UpscalingPlan.StaticTexture): ByteBuffer {
        val id = resources.getIdentifier(asset.asset, "raw", "com.example")
        require(id != 0) { "Missing ${asset.asset}" }
        val bytes = resources.openRawResource(id).use { it.readBytes() }
        require(bytes.size == asset.size.width * asset.size.height * 16)
        return ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(bytes)
            position(0)
        }
    }
}

@OptIn(UnstableApi::class)
internal class UpscalingEffect(
    private val assets: UpscalingAssets,
    private val choice: UpscalingChoice,
    private val generation: Long,
    private val display: () -> UpscalingSize,
    private val status: (String) -> Unit,
    private val onFirstFrame: (UpscalingSize) -> Unit,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        Log.i("ElevateUpscaling", "Creating GL shader program: ${choice.method}/${choice.mode}/${choice.quality}")
        return try {
            Program(context, assets, choice, generation, display, useHdr, status, onFirstFrame).also {
                Log.i("ElevateUpscaling", "Created GL shader program")
            }
        } catch (failure: LinkageError) {
            Log.e("ElevateUpscaling", "GL program linkage failure", failure)
            throw VideoFrameProcessingException(failure)
        }
    }

    // Keep the graph installed even when C has no upscale to perform, so a
    // later mode/size change can use the same graph without replacing the player.
    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

    private class Program(
        private val context: Context,
        private val assets: UpscalingAssets,
        private val choice: UpscalingChoice,
        private val generation: Long,
        private val display: () -> UpscalingSize,
        private val hdr: Boolean,
        private val status: (String) -> Unit,
        private val onFirstFrame: (UpscalingSize) -> Unit,
    ) : BaseGlShaderProgram(hdr, 2) {
        private data class Target(val texture: Int, val framebuffer: Int)
        private data class Bound(val program: GlProgram, val pass: UpscalingPlan.Pass)
        private var plan: UpscalingPlan.Plan? = null
        private var input = UpscalingSize(0, 0)
        private val programs = mutableListOf<Bound>()
        private val targets = mutableListOf<Target>()
        private val staticTextures = mutableMapOf<Int, Int>()
        private var copy: GlProgram? = null
        private var firstFrame = true
        private var configuredDisplay = UpscalingSize(0, 0)
        private var quickSrNet: QuickSrNetUpscaler? = null
        private var quickSrNetReadTarget: Target? = null
        private var quickSrNetOutputTexture = 0
        private var quickSrNetOutputSize: UpscalingSize? = null
        private var quickSrNetTimingFrames = 0
        private var diagnostics = UpscalingDiagnostics(generation, choice)

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            releaseChain()
            diagnostics = UpscalingDiagnostics(generation, choice)
            firstFrame = true
            input = UpscalingSize(inputWidth, inputHeight)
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
                if (choice.method == UpscalingMethod.QUICKSRNET) {
                    val target = UpscalingPlan.displayTarget(input, configuredDisplay)
                    if (target.width <= input.width || target.height <= input.height) {
                        status("No upscale needed")
                        return Size(inputWidth, inputHeight)
                    }
                    // Respect only real texture and Java direct-buffer capacity limits.
                    val max = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0)
                    if (input.width.toLong() * input.height * 16 > Int.MAX_VALUE.toLong() ||
                        input.width * 2L > max[0] || input.height * 2L > max[0] ||
                        target.width > max[0] || target.height > max[0]) {
                        status("QuickSRNet resolution unsupported")
                        return Size(inputWidth, inputHeight)
                    }
                    quickSrNetOutputSize = target
                    quickSrNet = QuickSrNetUpscaler(context, assets, input, status)
                    return Size(target.width, target.height)
                }
                val candidate = UpscalingPlan.build(input, configuredDisplay, choice, assets::read)
                Log.i(TAG, "SHADER_PLAN_OK generation=$generation passes=${candidate.passes.size} slots=${candidate.slots.size} result=${candidate.resultSize}")
                val max = IntArray(1)
                GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0)
                require(max[0] > 0 && candidate.slots.all { it.width <= max[0] && it.height <= max[0] })
                require(candidate.output.width <= max[0] && candidate.output.height <= max[0])
                val neededLuts = candidate.passes.flatMap { it.inputs }.map { it.slot }.toSet()
                for (asset in UpscalingPlan.StaticTexture.entries.filter { it.slot in neededLuts }) {
                    require(asset.size.width <= max[0] && asset.size.height <= max[0])
                    val ids = IntArray(1)
                    GLES20.glGenTextures(1, ids, 0)
                    require(ids[0] != 0)
                    staticTextures[asset.slot] = ids[0]
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, asset.size.width, asset.size.height,
                        0, GLES20.GL_RGBA, GLES20.GL_FLOAT, assets.lut(asset))
                    GlUtil.checkGlError()
                    Log.i(TAG, "LUT_OK asset=${asset.asset} size=${asset.size}")
                }
                val floatIntermediates = choice.method !in setOf(UpscalingMethod.EWA, UpscalingMethod.SGSR, UpscalingMethod.BICUBIC)
                for ((index, slot) in candidate.slots.withIndex()) {
                    val texture = GlUtil.createTexture(slot.width, slot.height, floatIntermediates)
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
                        val program = GlProgram(VERTEX, UpscalingPlan.fragment(pass))
                        programs += Bound(program, pass)
                        setQuad(program)
                    } catch (failure: Throwable) {
                        Log.e(TAG, "GLSL_COMPILE_ERROR pass=$index hook=${pass.shader.hook} save=${pass.shader.save}", failure)
                        throw failure
                    }
                }
                Log.i(TAG, "GLSL_ALL_OK count=${programs.size}")
                Log.i(TAG, "SHADER_PASS_MAP generation=$generation method=${choice.method} stages=" +
                    candidate.passes.mapIndexed { i, pass -> "pass$i:${pass.shader.hook}/${pass.shader.save}:${pass.size.width}x${pass.size.height}" }.joinToString(","))
                plan = candidate
                status(when {
                    choice.method == UpscalingMethod.NONE -> "Disabled for this video"
                    candidate.passes.isEmpty() -> "No upscale needed"
                    else -> "Processing first frame"
                })
                Log.i(TAG, "plan method=${choice.method} mode=${choice.mode} quality=${choice.quality} passes=${candidate.passes.size} " +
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
            val startNs = System.nanoTime()
            val outputFbo = IntArray(1)
            val viewport = IntArray(4)
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, outputFbo, 0)
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, viewport, 0)
            val blending = GLES20.glIsEnabled(GLES20.GL_BLEND)
            var activePass = -1
            try {
                GLES20.glDisable(GLES20.GL_BLEND)
                diagnostics.startFrame(startNs, presentationTimeUs)
                for ((index, bound) in programs.withIndex()) {
                    activePass = index
                    val (program, pass) = bound
                    diagnostics.beginPass(index)
                    val target = targets[pass.slot]
                    GlUtil.focusFramebufferUsingCurrentContext(target.framebuffer, pass.size.width, pass.size.height)
                    program.use()
                    pass.inputs.forEachIndexed { index, binding ->
                        val tex = when {
                            binding.slot == -1 -> inputTexId
                            binding.slot < -1 -> staticTextures.getValue(binding.slot)
                            else -> targets[binding.slot].texture
                        }
                        if (program.getUniformLocation("uTex$index") >= 0)
                            program.setSamplerTexIdUniform("uTex$index", tex, index)
                        program.setFloatsUniformIfPresent("uSize$index", floatArrayOf(binding.size.width.toFloat(), binding.size.height.toFloat()))
                        program.setFloatsUniformIfPresent("uPt$index", floatArrayOf(1f / binding.size.width, 1f / binding.size.height))
                    }
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    diagnostics.end()
                }
                activePass = programs.size
                val current = plan
                val quickSrNetStartedAt = if (quickSrNet != null) System.nanoTime() else 0L
                val quickSrNetResult = drawQuickSrNet(inputTexId)
                val result = quickSrNetResult ?: current?.resultSlot?.takeIf { it >= 0 }?.let { targets[it].texture } ?: inputTexId
                val size = quickSrNetOutputSize ?: current?.output ?: input
                diagnostics.begin("output")
                GlUtil.focusFramebufferUsingCurrentContext(outputFbo[0], size.width, size.height)
                checkNotNull(copy).apply {
                    use()
                    setSamplerTexIdUniform("uTex", result, 0)
                    val source = if (quickSrNetResult != null) UpscalingSize(input.width * 2, input.height * 2)
                        else current?.resultSize ?: input
                    setFloatsUniform("uOffset", floatArrayOf(
                        if (source.width > size.width) 0.25f / size.width else 0f,
                        if (source.height > size.height) 0.25f / size.height else 0f))
                    bindAttributesAndUniforms()
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
                diagnostics.end()
                diagnostics.finishFrame(startNs, presentationTimeUs, programs.isNotEmpty() || quickSrNetResult != null)
                if (quickSrNetResult != null) {
                    quickSrNet?.applied((System.nanoTime() - quickSrNetStartedAt) / 1_000_000.0, presentationTimeUs)
                    if (quickSrNet?.ready() != true) releaseQuickSrNetTextures()
                }
                if (firstFrame) {
                    firstFrame = false
                    if (current != null && current.passes.isNotEmpty()) {
                        status("Active")
                        Log.i(TAG, "First processed frame: ${choice.method}/${choice.mode}/${choice.quality}")
                    }
                    onFirstFrame(configuredDisplay)
                }
            } catch (failure: Exception) {
                diagnostics.abortSample()
                status("Frame processing failed")
                Log.e(TAG, "FRAME_ERROR pass=$activePass", failure)
                throw VideoFrameProcessingException(failure, presentationTimeUs)
            } finally {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outputFbo[0])
                GLES20.glViewport(viewport[0], viewport[1], viewport[2], viewport[3])
                if (blending) GLES20.glEnable(GLES20.GL_BLEND)
            }
        }

        private fun drawQuickSrNet(inputTexId: Int): Int? {
            val processor = quickSrNet ?: return null
            if (!processor.ready()) return null
            val stageStart = System.nanoTime()
            val reportTiming = quickSrNetTimingFrames < 3 || (quickSrNetTimingFrames + 1) % 60 == 0
            try {
                diagnostics.begin("npuInputCopy")
                val target = quickSrNetReadTarget ?: run {
                    val texture = GlUtil.createTexture(input.width, input.height, false)
                    try {
                        Target(texture, GlUtil.createFboForTexture(texture)).also { quickSrNetReadTarget = it }
                    } catch (e: Exception) {
                        GlUtil.deleteTexture(texture)
                        throw e
                    }
                }
                GlUtil.focusFramebufferUsingCurrentContext(target.framebuffer, input.width, input.height)
                checkNotNull(copy).apply {
                    use()
                    setSamplerTexIdUniform("uTex", inputTexId, 0)
                    setFloatsUniform("uOffset", floatArrayOf(0f, 0f))
                    bindAttributesAndUniforms()
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                diagnostics.end()
                val buffer = processor.input().apply { clear() }
                val readStartedAt = System.nanoTime()
                GLES20.glReadPixels(0, 0, input.width, input.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
                GlUtil.checkGlError()
                val readMs = (System.nanoTime() - readStartedAt) / 1_000_000.0
                val nativeStartedAt = System.nanoTime()
                if (!processor.process()) {
                    Log.w("ElevateQuickSRNet", "GL_TIMING success=false setupMs=${(readStartedAt - stageStart) / 1_000_000.0} readbackMs=$readMs nativeMs=${(System.nanoTime() - nativeStartedAt) / 1_000_000.0}")
                    releaseQuickSrNetTextures()
                    return null
                }
                val nativeMs = (System.nanoTime() - nativeStartedAt) / 1_000_000.0
                val textureStartedAt = System.nanoTime()
                if (quickSrNetOutputTexture == 0) quickSrNetOutputTexture = GlUtil.createTexture(input.width * 2, input.height * 2, false)
                val uploadStartedAt = System.nanoTime()
                val textureCreateMs = (uploadStartedAt - textureStartedAt) / 1_000_000.0
                diagnostics.begin("npuUpload")
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, quickSrNetOutputTexture)
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, input.width * 2, input.height * 2,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, processor.output().apply { clear() })
                GlUtil.checkGlError()
                diagnostics.end()
                quickSrNetTimingFrames++
                if (reportTiming) {
                    Log.i("ElevateQuickSRNet", "GL_TIMING frame=$quickSrNetTimingFrames success=true setupMs=${(readStartedAt - stageStart) / 1_000_000.0} readbackMs=$readMs nativeMs=$nativeMs textureCreateMs=$textureCreateMs uploadMs=${(System.nanoTime() - uploadStartedAt) / 1_000_000.0}")
                }
                return quickSrNetOutputTexture
            } catch (e: Exception) {
                diagnostics.abortSample()
                processor.fail("QuickSRNet NPU processing failed", "GL_TRANSFER_FAILED ${e.javaClass.simpleName}: ${e.message}")
                releaseQuickSrNetTextures()
                return null
            } catch (e: OutOfMemoryError) {
                diagnostics.abortSample()
                processor.fail("QuickSRNet memory unavailable", "GL_BUFFER_MEMORY_UNAVAILABLE")
                releaseQuickSrNetTextures()
                return null
            } catch (e: LinkageError) {
                diagnostics.abortSample()
                processor.fail("QuickSRNet NPU unavailable", "NATIVE_FRAME_FAILED ${e.javaClass.simpleName}")
                releaseQuickSrNetTextures()
                return null
            }
        }

        private fun releaseQuickSrNetTextures() {
            quickSrNetReadTarget?.let {
                runCatching { GlUtil.deleteFbo(it.framebuffer) }
                runCatching { GlUtil.deleteTexture(it.texture) }
            }
            quickSrNetReadTarget = null
            if (quickSrNetOutputTexture != 0) runCatching { GlUtil.deleteTexture(quickSrNetOutputTexture) }
            quickSrNetOutputTexture = 0
        }

        private fun setQuad(program: GlProgram) {
            program.setBufferAttribute("aPosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }

        private fun releaseChain() {
            diagnostics.close()
            quickSrNet?.close()
            quickSrNet = null
            quickSrNetOutputSize = null
            quickSrNetTimingFrames = 0
            releaseQuickSrNetTextures()
            plan = null
            programs.forEach { runCatching { it.program.delete() } }
            programs.clear()
            targets.forEach {
                runCatching { GlUtil.deleteFbo(it.framebuffer) }
                runCatching { GlUtil.deleteTexture(it.texture) }
            }
            targets.clear()
            staticTextures.values.forEach { runCatching { GlUtil.deleteTexture(it) } }
            staticTextures.clear()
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
            private const val TAG = "ElevateUpscaling"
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
