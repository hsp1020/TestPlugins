package com.hsp1020.elevate

/** Experimental RAVU path: sample the virtual 2x luma plane directly from its packed 4-channel
 * step-1 output, eliminating the full-resolution step-2 render and attachment.
 * The original classifier, coefficients, anti-ringing and source chroma are untouched.
 * The caller must retain original plan fallback if this recognized graph cannot be optimized.
 */
internal object UpscalingRavuOptimization {
    fun fusedPlan(plan: UpscalingPlan.Plan): UpscalingPlan.Plan? {
        if (plan.passes.size != 4) return null
        val (luma, classify, unpack, combine) = plan.passes
        if (luma.shader.binds != listOf("MAIN") ||
            classify.shader.save != "ravu_lite_int" ||
            classify.shader.binds != listOf("HOOKED", "ravu_lite_lut4") ||
            unpack.shader.binds != listOf("HOOKED", "ravu_lite_int") ||
            !unpack.shader.body.contains("return vec4(ravu_lite_int_texOff(-dir)[idx], 0.0, 0.0, 0.0);") ||
            unpack.size.width.toLong() != classify.size.width * 2L || unpack.size.height.toLong() != classify.size.height * 2L ||
            combine.shader.binds != listOf("MAIN", "SOURCE") ||
            !combine.shader.body.contains("float delta=MAIN_tex(MAIN_pos).r-dot(rgb,vec3(0.2126,0.7152,0.0722));") ||
            combine.size != plan.output || combine.slot != plan.resultSlot || combine.size != plan.resultSize ||
            combine.inputs.size != 2 || combine.inputs[0].slot != unpack.slot || combine.inputs[0].size != unpack.size ||
            combine.inputs[1].slot != -1 || unpack.inputs.none { it.name == "ravu_lite_int" && it.slot == classify.slot } ||
            unpack.slot !in plan.slots.indices ||
            listOf(luma, classify, combine).any { it.slot == unpack.slot } ||
            listOf(luma, classify).any { p -> p.inputs.any { it.slot == unpack.slot } }
        ) return null

        // Binding names in the generated GLSL remain explicit, not dependent on source order.
        val fused = combine.copy(
            inputs = listOf(UpscalingPlan.Binding("ravu_lite_int", classify.slot, classify.size), combine.inputs[1]),
            shader = combine.shader.copy(
                binds = listOf("ravu_lite_int", "SOURCE"),
                body = """
                    float subpixel(ivec2 p) {
                        p=clamp(p,ivec2(0),ivec2(ravu_lite_int_size)*2-1);
                        ivec2 cell=p/2;
                        int idx=(p.x&1)*2+(p.y&1);
                        return ravu_lite_int_fetch(cell)[idx];
                    }
                    vec4 hook() {
                        vec2 p=vPos*(ravu_lite_int_size*2.0)-0.5;
                        ivec2 q=ivec2(floor(p));
                        vec2 f=fract(p);
                        float a=subpixel(q);
                        float b=subpixel(q+ivec2(1,0));
                        float c=subpixel(q+ivec2(0,1));
                        float d=subpixel(q+ivec2(1,1));
                        float lum=mix(mix(a,b,f.x),mix(c,d,f.x),f.y);
                        vec3 rgb=SOURCE_tex(SOURCE_pos).rgb;
                        float delta=lum-dot(rgb,vec3(0.2126,0.7152,0.0722));
                        return vec4(clamp(rgb+delta,0.0,1.0),1.0);
                    }
                """.trimIndent()
            )
        )
        // Drop the dead unpack allocation and keep slot IDs dense for the renderer.
        fun remap(slot: Int) = if (slot > unpack.slot) slot - 1 else slot
        val passes = listOf(luma, classify, fused).map { pass ->
            pass.copy(slot = remap(pass.slot), inputs = pass.inputs.map { it.copy(slot = remap(it.slot)) })
        }
        return plan.copy(
            passes = passes,
            slots = plan.slots.filterIndexed { i, _ -> i != unpack.slot },
            resultSlot = remap(plan.resultSlot)
        )
    }
}
