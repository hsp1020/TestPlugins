package com.hsp1020.elevate

import kotlin.math.min
import kotlin.math.roundToInt

// Usage descriptions adapted from bloc97/Anime4K v4 advanced guide.
internal enum class Anime4KMode(val label: String, val restore: String?, val denoise: Boolean, val secondRestore: String?, val description: String) {
    A("A", "restore_cnn", false, null, "For most 1080p and older blurred anime. Restores degraded lines and reduces compression artifacts."),
    B("B", "restore_cnn_soft", false, null, "For most 720p or downsampled anime. Softer restoration reduces ringing and aliasing."),
    C("C", null, true, null, "For clean images and anime downsampled to 480p. Upscaling with denoising."),
    A_PLUS("A+A", "restore_cnn", false, "restore_cnn", "Enhanced A for 2× or greater upscaling. Restores more degraded lines; may oversharpen."),
    B_PLUS("B+B", "restore_cnn_soft", false, "restore_cnn_soft", "Enhanced B for 2× or greater upscaling. Improves perceived detail with softer restoration."),
    C_PLUS("C+A", null, true, "restore_cnn", "Enhanced C for 2× or greater upscaling. Adds line restoration after denoising for higher perceived sharpness.")
}
internal enum class Anime4KQuality(val suffix: String, val label: String) {
    FAST("s", "Fast"), BALANCED("m", "Balanced"), HIGH("l", "High")
}
internal enum class UpscalingMethod(val label: String, val description: String) {
    NONE("None", "Play without video enhancement."),
    BICUBIC("Bicubic", "Light · Smooth, natural-looking scaling without additional sharpening. Suitable for movies and TV."),
    SGSR("SGSR", "Light · Mobile-optimized upscaling for performance and power efficiency."),
    FSR("FSR", "Light · Fast general-purpose upscaling for a sharper picture with low GPU overhead."),
    EWA("EWA", "Medium · EWA Lanczos Sharp provides natural-looking upscaling for movies and anime."),
    RAVU("RAVU", "Medium · Balanced detail enhancement with reduced halos around edges. Suitable for movies and anime."),
    FSRCNNX("FSRCNNX", "Heavy · High-quality detail reconstruction, particularly suitable for live-action movies."),
    QUICKSRNET("QuickSRNet", "Experimental · Mobile AI upscaling for sharper images using the device’s supported NPU. Requires supported NPU hardware."),
    ANIME4K("Anime4K", "Variable · Restores anime line art and reduces blur and compression artifacts. GPU load varies by mode and quality.")
}
internal enum class UpscalingVariant { ORIGINAL, OPTIMIZED, EXPERIMENTAL, SECONDARY }
internal val UpscalingMethod.hasOptimizedVariant: Boolean
    get() = this == UpscalingMethod.BICUBIC || this == UpscalingMethod.SGSR ||
        this == UpscalingMethod.FSR || this == UpscalingMethod.FSRCNNX || this == UpscalingMethod.QUICKSRNET
internal val UpscalingMethod.hasExperimentalVariant: Boolean
    get() = this == UpscalingMethod.EWA || this == UpscalingMethod.RAVU ||
        this == UpscalingMethod.FSRCNNX || this == UpscalingMethod.ANIME4K
internal val UpscalingMethod.hasSecondaryVariant: Boolean get() = this == UpscalingMethod.RAVU
internal val UpscalingMethod.defaultVariant: UpscalingVariant
    get() = if (hasOptimizedVariant) UpscalingVariant.OPTIMIZED else UpscalingVariant.ORIGINAL
internal fun UpscalingMethod.resolveVariant(variant: UpscalingVariant): UpscalingVariant = when (variant) {
    UpscalingVariant.ORIGINAL -> UpscalingVariant.ORIGINAL
    UpscalingVariant.OPTIMIZED -> defaultVariant
    UpscalingVariant.EXPERIMENTAL -> if (hasExperimentalVariant) variant else defaultVariant
    UpscalingVariant.SECONDARY -> if (hasSecondaryVariant) variant else defaultVariant
}
internal fun UpscalingMethod.benchmarkVariant(optimized: Boolean): UpscalingVariant =
    if (!optimized) UpscalingVariant.ORIGINAL
    else if (hasExperimentalVariant) UpscalingVariant.EXPERIMENTAL
    else defaultVariant
internal data class UpscalingChoice(
    val method: UpscalingMethod,
    val mode: Anime4KMode,
    val quality: Anime4KQuality,
    val variant: UpscalingVariant = method.defaultVariant,
)
internal data class UpscalingSize(val width: Int, val height: Int) {
    val valid get() = width > 0 && height > 0
}

/** Planner for bundled, fixed upscaling shaders. No Android or GL calls. */
internal object UpscalingPlan {
    data class Shader(val hook: String, val binds: List<String>, val save: String,
        val width: String, val height: String, val condition: String?, val body: String)
    data class Binding(val name: String, val slot: Int, val size: UpscalingSize)
    data class Pass(val shader: Shader, val inputs: List<Binding>, val slot: Int, val size: UpscalingSize)
    data class Plan(val passes: List<Pass>, val slots: List<UpscalingSize>,
        val resultSlot: Int, val resultSize: UpscalingSize, val output: UpscalingSize)
    enum class StaticTexture(val key: String, val slot: Int, val size: UpscalingSize, val asset: String) {
        RAVU("ravu_lite_lut4", -2, UpscalingSize(25, 288), "upscaling_ravu_lut"),
        EWA("ewa_lut", -3, UpscalingSize(1024, 1), "upscaling_ewa_lut")
    }
    private data class Value(val id: Int, val size: UpscalingSize)
    private data class Logical(val shader: Shader, val inputs: List<Pair<String, Value>>, val output: Value)

    fun parse(source: String): List<Shader> {
        val blocks = mutableListOf<Shader>()
        var directives = mutableListOf<Pair<String, String>>()
        var body = StringBuilder()
        fun finish() {
            if (directives.isEmpty()) return
            fun value(name: String, default: String) = directives.firstOrNull { it.first == name }?.second ?: default
            val hook = value("HOOK", "")
            require(hook == "MAIN" || hook == "PREKERNEL") { "Unsupported HOOK: $hook" }
            require(body.contains("vec4 hook()"))
            val binds = directives.filter { it.first == "BIND" }.map { it.second }
            require(binds.isNotEmpty())
            blocks += Shader(hook, binds, value("SAVE", "MAIN"), value("WIDTH", "HOOKED.w"),
                value("HEIGHT", "HOOKED.h"), directives.firstOrNull { it.first == "WHEN" }?.second, body.toString())
        }
        source.lineSequence().forEach { raw ->
            val line = raw.trimEnd('\r')
            if (line.startsWith("//!DESC ")) {
                finish()
                directives = mutableListOf("DESC" to line.substring(8))
                body = StringBuilder()
            } else if (line.startsWith("//!") && directives.isNotEmpty()) {
                val parts = line.substring(3).split(' ', limit = 2)
                require(parts.size == 2)
                require(parts[0] in setOf("HOOK", "BIND", "SAVE", "WIDTH", "HEIGHT", "WHEN", "COMPONENTS"))
                directives += parts[0] to parts[1].trim()
            } else if (directives.isNotEmpty()) body.appendLine(line)
        }
        finish()
        require(blocks.isNotEmpty())
        return blocks
    }

    fun displayTarget(input: UpscalingSize, display: UpscalingSize): UpscalingSize {
        if (!display.valid || !input.valid) return input
        val scale = minOf(display.width.toDouble() / input.width, display.height.toDouble() / input.height, 4.0)
        // Restoration still operates on the input; never downscale before the model.
        if (scale <= 1.0) return input
        return UpscalingSize((input.width * scale).roundToInt(), (input.height * scale).roundToInt())
    }

    private fun evaluate(expression: String, lookup: (String) -> Double): Double {
        val stack = ArrayDeque<Double>()
        for (token in expression.trim().split(Regex("\\s+"))) {
            when (token) {
                "+", "-", "*", "/", ">", "<", "=" -> {
                    val b = stack.removeLast()
                    val a = stack.removeLast()
                    stack.addLast(when (token) {
                        "+" -> a + b
                        "-" -> a - b
                        "*" -> a * b
                        "/" -> { require(b != 0.0); a / b }
                        ">" -> if (a > b) 1.0 else 0.0
                        "<" -> if (a < b) 1.0 else 0.0
                        else -> if (a == b) 1.0 else 0.0
                    })
                }
                "!" -> stack.addLast(if (stack.removeLast() == 0.0) 1.0 else 0.0)
                else -> stack.addLast(token.toDoubleOrNull() ?: lookup(token))
            }
        }
        return stack.single().also { require(it.isFinite()) }
    }

    fun build(input: UpscalingSize, display: UpscalingSize, choice: UpscalingChoice,
              read: (String) -> String): Plan {
        if (choice.method == UpscalingMethod.NONE || choice.method == UpscalingMethod.QUICKSRNET) return Plan(emptyList(), emptyList(), -1, input, input)
        val target = displayTarget(input, display)
        val canUpscale = target.width.toDouble() / input.width > 1.2 &&
            target.height.toDouble() / input.height > 1.2
        if (choice.method != UpscalingMethod.ANIME4K) {
            val scale = minOf(target.width.toDouble() / input.width, target.height.toDouble() / input.height)
            val threshold = when (choice.method) {
                UpscalingMethod.RAVU -> 1.414214
                UpscalingMethod.FSRCNNX -> 1.3
                else -> 1.0
            }
            if (!input.valid || scale <= threshold) return Plan(emptyList(), emptyList(), -1, input, input)
            val luma = choice.method in setOf(UpscalingMethod.RAVU, UpscalingMethod.FSRCNNX)
            val shaders = buildList {
                if (luma) add(Shader("MAIN", listOf("MAIN"), "MAIN", "HOOKED.w", "HOOKED.h", null,
                    "vec4 hook() { return vec4(dot(MAIN_tex(MAIN_pos).rgb, vec3(0.2126,0.7152,0.0722)),0.0,0.0,1.0); }"))
                addAll(parse(read("upscaling_" + choice.method.name.lowercase(java.util.Locale.ROOT))))
                // Media3 supplies RGB, not accessible decoder YUV planes. Recombine the enhanced
                // luma with the original RGB's chroma; do not apply CfL or separate sharpening.
                if (luma) add(Shader("MAIN", listOf("MAIN", "SOURCE"), "MAIN", "OUTPUT.w", "OUTPUT.h", null,
                    """vec4 hook() {
                        vec3 rgb=SOURCE_tex(SOURCE_pos).rgb;
                        float delta=MAIN_tex(MAIN_pos).r-dot(rgb,vec3(0.2126,0.7152,0.0722));
                        return vec4(clamp(rgb+delta,0.0,1.0),1.0);
                    }"""))
            }
            return allocate(input, target, shaders, true)
        }
        val mode = choice.mode
        if (mode.denoise && !canUpscale) return Plan(emptyList(), emptyList(), -1, input, input)
        val suffix = choice.quality.suffix
        val clamp = parse(read("anime4k_clamp_highlights"))
        fun model(name: String) = parse(read("anime4k_${name}_$suffix"))
        val shaders = buildList {
            addAll(clamp.filter { it.hook == "MAIN" })
            mode.restore?.let { addAll(model(it)) }
            if (canUpscale) {
                addAll(model(if (mode.denoise) "upscale_denoise_cnn_x2" else "upscale_cnn_x2"))
                // Additional restoration belongs to the enhanced preset only.
                // Skip it with the upscale when the display is too small (e.g. PiP).
                mode.secondRestore?.let { addAll(model(it)) }
                // Match the official WHEN threshold on the already doubled image.
                // Do not run a second CNN upscale when its output is not needed.
                if (target.width.toDouble() / (input.width * 2.0) > 1.2 &&
                    target.height.toDouble() / (input.height * 2.0) > 1.2) {
                    addAll(model("upscale_cnn_x2"))
                }
            }
            // PREKERNEL is the final clamp, using statistics from the original frame.
            addAll(clamp.filter { it.hook == "PREKERNEL" })
        }
        return allocate(input, target, shaders, canUpscale)
    }

    private fun allocate(input: UpscalingSize, target: UpscalingSize, shaders: List<Shader>, canUpscale: Boolean): Plan {
        val latest = mutableMapOf("MAIN" to Value(-1, input), "SOURCE" to Value(-1, input))
        StaticTexture.entries.forEach { latest[it.key] = Value(it.slot, it.size) }
        val logical = mutableListOf<Logical>()
        fun named(name: String) = latest.getValue(if (name == "HOOKED") "MAIN" else name)
        fun lookup(token: String): Double {
            val name = token.substringBeforeLast('.')
            val dimension = token.substringAfterLast('.')
            val size = if (name == "OUTPUT") target else named(name).size
            return when (dimension) { "w" -> size.width.toDouble(); "h" -> size.height.toDouble(); else -> error("Bad dimension") }
        }
        for (shader in shaders) {
            if (shader.condition?.let { evaluate(it, ::lookup) == 0.0 } == true) continue
            val size = UpscalingSize(evaluate(shader.width, ::lookup).roundToInt(), evaluate(shader.height, ::lookup).roundToInt())
            require(size.valid && size.width <= input.width * 4L && size.height <= input.height * 4L)
            val bindings = shader.binds.map { it to named(it) }
            val output = Value(logical.size, size)
            logical += Logical(shader, bindings, output)
            latest[if (shader.save == "HOOKED") "MAIN" else shader.save] = output
        }
        val result = latest.getValue("MAIN")
        val lastUse = mutableMapOf<Int, Int>()
        logical.forEachIndexed { index, pass -> pass.inputs.forEach { lastUse[it.second.id] = index } }
        lastUse[result.id] = logical.size
        val slots = mutableListOf<UpscalingSize>()
        val free = linkedSetOf<Int>()
        val live = mutableMapOf(-1 to -1)
        StaticTexture.entries.forEach { live[it.slot] = it.slot }
        val planned = logical.mapIndexed { index, pass ->
            val bindings = pass.inputs.map { (name, value) -> Binding(name, live.getValue(value.id), value.size) }
            // Allocate before freeing bound textures: never sample the draw target.
            val slot = free.firstOrNull { slots[it] == pass.output.size }?.also { free.remove(it) }
                ?: slots.size.also { slots += pass.output.size }
            live[pass.output.id] = slot
            live.keys.filter { it >= 0 && (lastUse[it] ?: index) <= index }.toList().forEach {
                free += live.remove(it)!!
            }
            Pass(pass.shader, bindings, slot, pass.output.size)
        }
        val resultSlot = live.getValue(result.id)
        val output = if (canUpscale && result.size.width > input.width) target else input
        return Plan(planned, slots, resultSlot, result.size, output)
    }

    /** MPV HOOKED and MAIN are aliases for the same current image. */
    fun fragment(pass: Pass): String = buildString {
        appendLine("#version 300 es")
        appendLine("precision highp float; precision highp int; precision highp sampler2D; in vec2 vPos; out vec4 color;")
        val defined = mutableSetOf<String>()
        fun define(name: String, index: Int) {
            if (!defined.add(name)) return
            appendLine("#define ${name}_tex(p) texture(uTex$index,(p))")
            appendLine("#define ${name}_fetch(p) texelFetch(uTex$index,(p),0)")
            appendLine("#define ${name}_texOff(o) texture(uTex$index,vPos+vec2(o)*uPt$index)")
            appendLine("#define ${name}_pos vPos")
            appendLine("#define ${name}_size uSize$index")
            appendLine("#define ${name}_pt uPt$index")
        }
        pass.inputs.forEachIndexed { index, binding ->
            appendLine("uniform sampler2D uTex$index; uniform vec2 uSize$index; uniform vec2 uPt$index;")
            define(binding.name, index)
        }
        pass.inputs.forEachIndexed { index, binding ->
            if (binding.name == "HOOKED") define("MAIN", index)
            if (binding.name == "MAIN") define("HOOKED", index)
        }
        appendLine(pass.shader.body)
        appendLine("void main(){ color=hook(); }")
    }
}
