package com.hsp1020.elevate

/**
 * Optional Anime4K A/B bandwidth candidate. Fuse final model output and highlight
 * clamp at their ORIGINAL resolution, before the existing final resize. Avoid one
 * full-size RGBA16F write/read. The intermediate is kept highp instead of
 * round-tripping through half-float; visual equivalence must be verified.
 *
 * The first pass's safe output slot is retained. The following clamp output slot
 * may reuse one of the first pass's inputs, and MUST NOT be used for fusion.
 */
internal object UpscalingAnime4KClampFusion {
    private const val hook = "vec4 hook()"
    private const val sample = "HOOKED_tex(HOOKED_pos)"
    fun plan(original: UpscalingPlan.Plan): UpscalingPlan.Plan? {
        val before = original.passes.getOrNull(original.passes.size - 2) ?: return null
        val clamp = original.passes.last()
        if (clamp.shader.hook != "PREKERNEL" || clamp.inputs.size != 2 ||
            clamp.inputs[0].name != "HOOKED" || clamp.inputs[1].name != "STATSMAX" ||
            clamp.inputs[0].slot != before.slot || clamp.size != before.size ||
            original.resultSlot != clamp.slot ||
            before.inputs.any { it.slot == before.slot || it.name == "STATSMAX" } ||
            before.inputs.none { it.name == "MAIN" || it.name == "HOOKED" } ||
            clamp.inputs[1].slot == before.slot) return null
        val model = before.shader.body
        val deRing = clamp.shader.body
        if (!model.contains(hook) || model.contains("get_luma(") ||
            model.contains("precedingHook(") || model.contains("STATSMAX") ||
            !deRing.contains(hook) || !deRing.contains("STATSMAX_tex(HOOKED_pos).x") ||
            !deRing.contains(sample)) return null
        // Use the bundled clamp's exact formula and arguments. Only the previous
        // RGBA16F texture lookup is replaced by its highp computed pixel.
        val body = model.replace(hook, "vec4 precedingHook()") + "\n" +
            deRing.replace(hook+" {", hook+" {\n    vec4 modelPixel = precedingHook();")
                .replace(sample,"modelPixel")
        // Fail closed if someone changes the asset's syntax.
        if (!body.contains("vec4 modelPixel = precedingHook();") ||
            body.contains(sample)) return null
        val shader = before.shader.copy(
            binds = before.shader.binds + "STATSMAX",
            body = body,
        )
        val fused = before.copy(shader = shader, inputs = before.inputs + clamp.inputs[1])
        return original.copy(
            passes = original.passes.dropLast(2) + fused,
            resultSlot = fused.slot,
        )
    }
}
