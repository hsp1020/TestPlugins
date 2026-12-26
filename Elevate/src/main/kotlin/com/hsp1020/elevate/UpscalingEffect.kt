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
        require(name in setOf("upscaling_quicksrnet_model", "upscaling_quicksrnet_nnapi", "upscaling_quicksrnet_qnn_model", "upscaling_quicksrnet_qnn_model_648",
            "upscaling_quicksrnet_qnn_model_648x548", "upscaling_quicksrnet_qnn_model_batch6_648"))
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
    private val onOutputFrame: (UpscalingSize, Long, UpscalingChoice, Double?) -> Unit = { _, _, _, _ -> },
    private val onFirstFrame: (UpscalingSize) -> Unit,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        Log.i("ElevateUpscaling", "Creating GL shader program: ${choice.method}/${choice.mode}/${choice.quality}")
        return try {
            Program(context, assets, choice, generation, display, useHdr, status, onOutputFrame, onFirstFrame).also {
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
        private val onOutputFrame: (UpscalingSize, Long, UpscalingChoice, Double?) -> Unit,
        private val onFirstFrame: (UpscalingSize) -> Unit,
    ) : BaseGlShaderProgram(hdr, 2) {
        private data class Target(val texture: Int, val framebuffer: Int)
        private data class TargetKey(val slot: Int, val channels: Int)
        private data class Bound(
            val program: GlProgram, val pass: UpscalingPlan.Pass, val framebuffer: Int,
            val textures: List<Int>, val label: String,
        )
        private var plan: UpscalingPlan.Plan? = null
        private var input = UpscalingSize(0, 0)
        private val programs = mutableListOf<Bound>()
        private val targets = mutableMapOf<TargetKey, Target>()
        private val mrtFbos = mutableListOf<Int>()
        private val staticTextures = mutableMapOf<Int, Int>()
        private var resultTexture = -1
        private var resultSize = UpscalingSize(0, 0)
        private var ownedTextureBytes = 0L
        private var copy: GlProgram? = null
        private var singleCopy: GlProgram? = null
        private var firstFrame = true
        private var configuredDisplay = UpscalingSize(0, 0)
        private var quickSrNet: QuickSrNetUpscaler? = null
        private var quickSrNetGpuUnpack: QuickSrNetGpuUnpack? = null
        private var quickSrNetReadTarget: Target? = null
        private var quickSrNetOutputTexture = 0
        private var quickSrNetOutputSize: UpscalingSize? = null
        private var quickSrNetTimingFrames = 0
        private var actualChoice = choice.copy(variant = choice.method.resolveVariant(choice.variant), qsnBenchmarkVariant = null)
        private var diagnostics = UpscalingDiagnostics(generation, choice)
        // Keep the final copy behavior of the validated paths. EWA, RAVU and
        // Anime4K were tested with their original final copy, not the old
        // experimental shared-copy optimization.
        private val optimizedCopy = choice.method in setOf(UpscalingMethod.BICUBIC, UpscalingMethod.SGSR,
            UpscalingMethod.FSR, UpscalingMethod.FSRCNNX, UpscalingMethod.QUICKSRNET)

        private fun textureBytes(size: UpscalingSize, channels: Int, bytes: Int): Long =
            size.width.toLong() * size.height * channels * bytes

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            releaseChain()
            actualChoice = choice.copy(variant = choice.method.resolveVariant(choice.variant), qsnBenchmarkVariant = null)
            diagnostics = UpscalingDiagnostics(generation, actualChoice)
            firstFrame = true
            input = UpscalingSize(inputWidth, inputHeight)
            configuredDisplay = display()
            resultSize = input
            Log.i(TAG, "Configure shader: ${input.width}x${input.height}, display=${configuredDisplay.width}x${configuredDisplay.height}")
            try {
                Log.i(TAG, "GL_CAPABILITIES version=${GLES20.glGetString(GLES20.GL_VERSION)} renderer=${GLES20.glGetString(GLES20.GL_RENDERER)}")
                if (copy == null) copy = GlProgram(COPY_VERTEX, COPY_FRAGMENT).also(::setQuad)
                Log.i(TAG, "COPY_SHADER_OK")
                if (hdr || !isGles3()) {
                    status(if (choice.qsnBenchmarkVariant != null) "QuickSRNet benchmark unsupported: HDR/GLES3"
                        else if (hdr) "HDR bypass" else "GLES3 unavailable")
                    return Size(inputWidth, inputHeight)
                }
                if (choice.method == UpscalingMethod.QUICKSRNET) {
                    val target = UpscalingPlan.displayTarget(input, configuredDisplay)
                    if (target.width <= input.width || target.height <= input.height) {
                        status(if (choice.qsnBenchmarkVariant != null) "QuickSRNet benchmark unsupported: No upscale needed"
                            else "No upscale needed")
                        return Size(inputWidth, inputHeight)
                    }
                    val max = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0)
                    if (input.width.toLong() * input.height * 16 > Int.MAX_VALUE.toLong() ||
                        input.width * 2L > max[0] || input.height * 2L > max[0] ||
                        target.width > max[0] || target.height > max[0]) {
                        status(if (choice.qsnBenchmarkVariant != null) "QuickSRNet benchmark unsupported: resolution"
                            else "QuickSRNet resolution unsupported")
                        return Size(inputWidth, inputHeight)
                    }
                    if (actualChoice.variant != UpscalingVariant.ORIGINAL) {
                        try { ensureSingleCopy() }
                        catch (failure: Exception) {
                            Log.w(TAG, "OPTIMIZATION_SETUP_FALLBACK method=QUICKSRNET", failure)
                            if (choice.qsnBenchmarkVariant != null) {
                                status("QuickSRNet benchmark unsupported: baseline GPU setup")
                                return Size(inputWidth, inputHeight)
                            }
                            actualChoice = choice.copy(variant = UpscalingVariant.ORIGINAL, qsnBenchmarkVariant = null)
                            diagnostics = UpscalingDiagnostics(generation, actualChoice)
                        }
                    }
                    if (choice.qsnBenchmarkVariant == QsnBenchmarkVariant.GPU_UNPACK &&
                        !QuickSrNetGpuUnpack.supports(input)) {
                        status("QuickSRNet benchmark unsupported: GPU unpack capabilities")
                        return Size(inputWidth, inputHeight)
                    }
                    quickSrNetOutputSize = target
                    quickSrNet = QuickSrNetUpscaler(context, assets, input, status,
                        optimized = actualChoice.variant != UpscalingVariant.ORIGINAL, benchmarkVariant = choice.qsnBenchmarkVariant)
                    Log.i(TAG, "GPU_MEMORY_LAYOUT generation=$generation method=${choice.method} variant=${actualChoice.variant} qsnCandidate=${choice.qsnBenchmarkVariant} plannedTextureBytes=${textureBytes(input, 4, 1) + textureBytes(UpscalingSize(input.width*2,input.height*2),4,1) + if (choice.qsnBenchmarkVariant == QsnBenchmarkVariant.GPU_UNPACK) textureBytes(input,12,1) else 0L}")
                    return Size(target.width, target.height)
                }
                val original = UpscalingPlan.build(input, configuredDisplay, choice, assets::read)
                var candidate = original
                // A setup failure retries the entire original graph, never a
                // partially optimized plan.
                while (true) {
                    try {
                        candidate = if (actualChoice.variant == UpscalingVariant.OPTIMIZED &&
                            choice.method == UpscalingMethod.ANIME4K && original.passes.isNotEmpty())
                            requireNotNull(UpscalingAnime4KClampFusion.plan(original)) { "Anime4K fusion unavailable" }
                        else original
                        configureChain(candidate, actualChoice)
                        break
                    } catch (failure: Throwable) {
                        if (actualChoice.variant == UpscalingVariant.ORIGINAL ||
                            (failure !is Exception && failure !is OutOfMemoryError)) throw failure
                        val fallback = UpscalingVariant.ORIGINAL
                        Log.w(TAG, "OPTIMIZATION_SETUP_FALLBACK generation=$generation method=${choice.method} variant=${actualChoice.variant} fallback=$fallback", failure)
                        releaseChain()
                        runCatching { GlUtil.checkGlError() }
                        actualChoice = choice.copy(variant = fallback)
                        diagnostics = UpscalingDiagnostics(generation, actualChoice)
                    }
                }
                plan = candidate
                status(when {
                    choice.method == UpscalingMethod.NONE -> "Disabled for this video"
                    candidate.passes.isEmpty() -> "No upscale needed"
                    else -> "Processing first frame"
                })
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

        private fun ensureSingleCopy() {
            if (singleCopy == null) singleCopy = GlProgram(COPY_VERTEX, SINGLE_COPY_FRAGMENT).also(::setQuad)
        }

        private fun createTarget(size: UpscalingSize, floating: Boolean, channels: Int): Target {
            val texture = if (channels == 1) {
                require(floating)
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                require(ids[0] != 0)
                try {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R16F, size.width, size.height,
                        0, GLES30.GL_RED, GLES30.GL_HALF_FLOAT, null)
                    GlUtil.checkGlError()
                    ids[0]
                } catch (failure: Exception) {
                    runCatching { GlUtil.deleteTexture(ids[0]) }
                    throw failure
                }
            } else GlUtil.createTexture(size.width, size.height, floating)
            try {
                val fbo = GlUtil.createFboForTexture(texture)
                try {
                    require(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE)
                    ownedTextureBytes += textureBytes(size, channels, if (floating) 2 else 1)
                    return Target(texture, fbo)
                } catch (failure: Exception) {
                    runCatching { GlUtil.deleteFbo(fbo) }; throw failure
                }
            } catch (failure: Exception) {
                runCatching { GlUtil.deleteTexture(texture) }
                throw failure
            }
        }

        private fun mrtFramebuffer(first: Target, second: Target): Int {
            val id = IntArray(1)
            GLES20.glGenFramebuffers(1, id, 0)
            require(id[0] != 0)
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, id[0])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, first.texture, 0)
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT1, GLES20.GL_TEXTURE_2D, second.texture, 0)
                GLES30.glDrawBuffers(2, intArrayOf(GLES20.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1), 0)
                GlUtil.checkGlError()
                require(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE)
                mrtFbos += id[0]
                return id[0]
            } catch (failure: Exception) {
                runCatching { GlUtil.deleteFbo(id[0]) }
                throw failure
            }
        }

        private fun configureChain(candidate: UpscalingPlan.Plan, configuredChoice: UpscalingChoice) {
            val optimized = configuredChoice.variant == UpscalingVariant.OPTIMIZED
            val max = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0)
            require(max[0] > 0 && candidate.slots.all { it.width <= max[0] && it.height <= max[0] })
            require(candidate.output.width <= max[0] && candidate.output.height <= max[0])
            val maxTextureSize = max[0]
            val neededLuts = candidate.passes.flatMap { it.inputs }.map { it.slot }.toSet()
            for (asset in UpscalingPlan.StaticTexture.entries.filter { it.slot in neededLuts }) {
                require(asset.size.width <= maxTextureSize && asset.size.height <= maxTextureSize)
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
                ownedTextureBytes += textureBytes(asset.size,4,2)
                GlUtil.checkGlError()
                Log.i(TAG, "LUT_OK asset=${asset.asset} size=${asset.size}")
            }
            if (optimized && optimizedCopy) ensureSingleCopy()
            val floatIntermediates = choice.method !in setOf(UpscalingMethod.EWA, UpscalingMethod.SGSR, UpscalingMethod.BICUBIC)
            val active = mutableMapOf<Int, Target>()
            val major = IntArray(1); val minor = IntArray(1)
            GLES20.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
            GLES20.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
            val gather = major[0] > 3 || (major[0] == 3 && minor[0] >= 1)
            GLES20.glGetIntegerv(GLES30.GL_MAX_DRAW_BUFFERS,max,0)
            val drawBuffers=max[0]
            GLES20.glGetIntegerv(GLES30.GL_MAX_COLOR_ATTACHMENTS,max,0)
            val canMrt = drawBuffers >= 2 && max[0] >= 2
            if (optimized && choice.method == UpscalingMethod.RAVU && candidate.passes.isNotEmpty())
                require(gather) { "RAVU gather requires GLES 3.1" }
            if (optimized && choice.method == UpscalingMethod.SGSR && !gather) Log.i(TAG, "SGSR_GATHER_FALLBACK reason=GLES31_unavailable")

            val passes = candidate.passes
            fun targetFor(index: Int, pass: UpscalingPlan.Pass): Target {
                val channels = if (optimized) UpscalingGpuOptimization.channels(choice.method,index,pass) else 4
                return targets.getOrPut(TargetKey(pass.slot,channels)) { createTarget(pass.size,floatIntermediates,channels) }
            }
            var index = 0
            var candidateShaders = 0
            while (index < passes.size) {
                val pass = passes[index]
                val next = passes.getOrNull(index+1)
                val fused = optimized && canMrt && next != null && UpscalingGpuOptimization.canCombine(choice.method,pass,next)
                val inputs = pass.inputs.map { binding ->
                    when {
                        binding.slot == -1 -> -1
                        binding.slot < -1 -> staticTextures.getValue(binding.slot)
                        else -> active.getValue(binding.slot).texture
                    }
                }
                val target = targetFor(index,pass)
                val nextTarget = if (fused) targetFor(index+1,checkNotNull(next)) else null
                val fbo = if (nextTarget != null) mrtFramebuffer(target,nextTarget) else target.framebuffer
                val base = if (fused) UpscalingGpuOptimization.combinedFragment(pass,checkNotNull(next))
                    else if (optimized) UpscalingGpuOptimization.fragment(choice.method,pass,gather)
                    else UpscalingPlan.fragment(pass)
                val fragment = when {
                    optimized && choice.method == UpscalingMethod.EWA -> UpscalingEwaPolynomial.fragment(base)
                    optimized && choice.method == UpscalingMethod.RAVU -> UpscalingRavuGather.fragment(pass,gather) ?: base
                    else -> base
                }
                if (fragment != base) candidateShaders++
                val vertex = if (fragment.startsWith("#version 310 es")) VERTEX.replace("#version 300 es","#version 310 es") else VERTEX
                val program = GlProgram(vertex,fragment)
                val label = if (fused) "pass$index+pass${index+1}" else "pass$index"
                programs += Bound(program,pass,fbo,inputs,label)
                setQuad(program)
                active[pass.slot] = target
                if (nextTarget != null) active[checkNotNull(next).slot] = nextTarget
                index += if (fused) 2 else 1
            }
            if (optimized && candidate.passes.isNotEmpty() && choice.method in setOf(UpscalingMethod.EWA, UpscalingMethod.RAVU))
                require(candidateShaders == 1) { "Optimized shader not applicable" }
            resultTexture = if (candidate.resultSlot >= 0) active.getValue(candidate.resultSlot).texture else -1
            resultSize = candidate.resultSize
            Log.i(TAG, "SHADER_PLAN_OK generation=$generation method=${choice.method} variant=${actualChoice.variant} passes=${programs.size} originalPasses=${candidate.passes.size} result=${candidate.resultSize}")
            Log.i(TAG, "SHADER_PASS_MAP generation=$generation method=${choice.method} variant=${actualChoice.variant} stages=" +
                programs.joinToString(",") { "${it.label}:${it.pass.shader.hook}/${it.pass.shader.save}:${it.pass.size.width}x${it.pass.size.height}" })
            Log.i(TAG, "GPU_MEMORY_LAYOUT generation=$generation method=${choice.method} variant=${actualChoice.variant} ownedTextureBytes=$ownedTextureBytes textures=${targets.size} mrtFbos=${mrtFbos.size}")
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
                    val pass = bound.pass
                    val program = bound.program
                    diagnostics.begin(bound.label)
                    GlUtil.focusFramebufferUsingCurrentContext(bound.framebuffer, pass.size.width, pass.size.height)
                    program.use()
                    pass.inputs.forEachIndexed { i, binding ->
                        val tex = if (bound.textures[i] == -1) inputTexId else bound.textures[i]
                        if (program.getUniformLocation("uTex$i") >= 0)
                            program.setSamplerTexIdUniform("uTex$i", tex, i)
                        program.setFloatsUniformIfPresent("uSize$i", floatArrayOf(binding.size.width.toFloat(), binding.size.height.toFloat()))
                        program.setFloatsUniformIfPresent("uPt$i", floatArrayOf(1f / binding.size.width, 1f / binding.size.height))
                    }
                    program.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    diagnostics.end()
                }
                activePass = programs.size
                val current = plan
                val quickSrNetStartedAt = if (quickSrNet != null) System.nanoTime() else 0L
                val quickSrNetResult = drawQuickSrNet(inputTexId)
                val result = quickSrNetResult ?: resultTexture.takeIf { it >= 0 } ?: inputTexId
                val size = quickSrNetOutputSize ?: current?.output ?: input
                val source = if (quickSrNetResult != null) UpscalingSize(input.width * 2, input.height * 2)
                    else if (resultTexture >= 0) resultSize else input
                diagnostics.begin("output")
                GlUtil.focusFramebufferUsingCurrentContext(outputFbo[0], size.width, size.height)
                val sameSize = source == size
                val outputProgram = when {
                    sameSize && optimizedCopy && actualChoice.variant == UpscalingVariant.OPTIMIZED -> singleCopy ?: copy
                    else -> copy
                }
                checkNotNull(outputProgram).apply {
                    use()
                    setSamplerTexIdUniform("uTex", result, 0)
                    setFloatsUniformIfPresent("uOffset", floatArrayOf(
                        if (source.width > size.width) 0.25f / size.width else 0f,
                        if (source.height > size.height) 0.25f / size.height else 0f))
                    bindAttributesAndUniforms()
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
                diagnostics.end()
                diagnostics.finishFrame(startNs, presentationTimeUs, programs.isNotEmpty() || quickSrNetResult != null)
                val qsnFrameMs = if (quickSrNetResult != null)
                    (System.nanoTime() - quickSrNetStartedAt) / 1_000_000.0 else null
                if (qsnFrameMs != null) {
                    quickSrNet?.applied(qsnFrameMs, presentationTimeUs)
                    if (quickSrNet?.ready() != true) releaseQuickSrNetTextures()
                }
                // Optional explicit capture reads this completed output only after
                // regular performance timing; no extra GL read on ordinary frames.
                val frameChoice = if (choice.qsnBenchmarkVariant != null) actualChoice.copy(
                    qsnBenchmarkVariant = if (quickSrNetResult != null) quickSrNet?.actualBenchmarkVariant else null)
                    else actualChoice
                onOutputFrame(size, presentationTimeUs, frameChoice, qsnFrameMs)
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
                checkNotNull(if (actualChoice.variant != UpscalingVariant.ORIGINAL) singleCopy ?: copy else copy).apply {
                    use()
                    setSamplerTexIdUniform("uTex", inputTexId, 0)
                    setFloatsUniformIfPresent("uOffset", floatArrayOf(0f, 0f))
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
                if (processor.gpuUnpack) {
                    val unpack = quickSrNetGpuUnpack ?: QuickSrNetGpuUnpack.create(input).also {
                        quickSrNetGpuUnpack = it
                    }
                    unpack.uploadAndDraw(processor.output().apply { clear() }, quickSrNetOutputTexture)
                } else {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, quickSrNetOutputTexture)
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, input.width * 2, input.height * 2,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, processor.output().apply { clear() })
                }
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
            quickSrNetGpuUnpack?.let { runCatching { it.close() } }
            quickSrNetGpuUnpack = null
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
            mrtFbos.forEach { runCatching { GlUtil.deleteFbo(it) } }
            mrtFbos.clear()
            targets.values.forEach {
                runCatching { GlUtil.deleteFbo(it.framebuffer) }
                runCatching { GlUtil.deleteTexture(it.texture) }
            }
            targets.clear()
            resultTexture = -1
            resultSize = input
            ownedTextureBytes = 0L
            staticTextures.values.forEach { runCatching { GlUtil.deleteTexture(it) } }
            staticTextures.clear()
        }

        override fun release() {
            try { super.release() } finally {
                releaseChain()
                runCatching { copy?.delete() }
                runCatching { singleCopy?.delete() }
                copy = null
                singleCopy = null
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
            private const val SINGLE_COPY_FRAGMENT = """
                precision highp float;
                varying vec2 vPos; uniform sampler2D uTex;
                void main(){ gl_FragColor=texture2D(uTex,vPos); }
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

