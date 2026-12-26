package com.hsp1020.elevate

/** Shader-only transformations of the bundled upscalers. No new renderer or model weights. */
internal object UpscalingGpuOptimization {
    private val pairedSaves = setOf("FEATURE1" to "FEATURE2", "MODEL21" to "MODEL22", "MODEL1" to "MODEL2")

    /**
     * Retain RGBA unless this pass is a known scalar plane in the bundled graph and
     * its consumers sample only red. The planner may reuse a logical slot for a
     * differently formatted plane later; the renderer must allocate by (slot, channels).
     */
    fun channels(method: UpscalingMethod, passIndex: Int, pass: UpscalingPlan.Pass): Int {
        val shader = pass.shader
        val lumaInput = passIndex == 0 && shader.save == "MAIN" && shader.binds == listOf("MAIN") &&
            shader.body.contains("dot(MAIN_tex(MAIN_pos).rgb, vec3(0.2126,0.7152,0.0722))")
        val scalar = when (method) {
            UpscalingMethod.FSR -> shader.save == "EASUTEX"
            UpscalingMethod.RAVU -> lumaInput
            UpscalingMethod.FSRCNNX -> lumaInput ||
                (shader.save == "MAIN" && shader.binds == listOf("SUBCONV1") &&
                    shader.body.contains("return vec4(res[index.x * 2 + index.y], 0, 0, 1);"))
            UpscalingMethod.ANIME4K -> shader.save == "STATSMAX"
            else -> false
        }
        return if (scalar) 1 else 4
    }

    fun fragment(method: UpscalingMethod, passIndex: Int, pass: UpscalingPlan.Pass, gatherSupported: Boolean): String {
        var result = UpscalingPlan.fragment(pass)
        if (method == UpscalingMethod.SGSR && gatherSupported) {
            // textureGather samples (lower-left, lower-right, upper-right, upper-left)
            // in the native GLSL ordering. The port's four greenAt calls match this order.
            // Keep the original integer-coordinate rounding to avoid edge/phase differences.
            val originalGather = "return vec4(greenAt(p+ivec2(-1,0)),greenAt(p),greenAt(p+ivec2(0,-1)),greenAt(p+ivec2(-1,-1)));"
            if (result.contains(originalGather)) {
                result = result.replace("#version 300 es", "#version 310 es")
                    .replace(originalGather, "return textureGather(uTex0,vec2(p)/MAIN_size,1);")
            }
        }
        // Only change the offset macros in actual CNN convolution passes and the first
        // RAVU neighborhood pass. Do not change normalized sampling, resize or depth-to-space.
        val useIntegerFetch = when (method) {
            UpscalingMethod.RAVU -> pass.shader.save == "ravu_lite_int"
            UpscalingMethod.ANIME4K -> pass.shader.body.contains("#define go_")
            else -> false
        }
        if (useIntegerFetch) {
            val names = mutableSetOf<String>()
            for (binding in pass.inputs) {
                if (binding.size != pass.size) continue
                names += binding.name
                // Preserve the generated HOOKED/MAIN alias only when it is a true alias.
                if (binding.name == "HOOKED" && pass.inputs.none { it.name == "MAIN" }) names += "MAIN"
                if (binding.name == "MAIN" && pass.inputs.none { it.name == "HOOKED" }) names += "HOOKED"
            }
            for (name in names) {
                val macro = Regex("(?m)^#define ${Regex.escape(name)}_texOff\\(o\\) texture\\(uTex(\\d+),vPos\\+vec2\\(o\\)\\*uPt\\d+\\)$")
                result = macro.replace(result) { match ->
                    val index = match.groupValues[1]
                    "#define ${name}_texOff(o) texelFetch(uTex$index,clamp(ivec2(gl_FragCoord.xy)+ivec2(o),ivec2(0),ivec2(uSize$index)-1),0)"
                }
            }
        }
        return result
    }

    fun canCombine(method: UpscalingMethod, a: UpscalingPlan.Pass, b: UpscalingPlan.Pass): Boolean =
        method == UpscalingMethod.FSRCNNX && (a.shader.save to b.shader.save) in pairedSaves &&
            a.size == b.size && a.inputs == b.inputs && a.slot != b.slot &&
            a.inputs.none { it.slot == a.slot || it.slot == b.slot } &&
            // Both known paired shaders consist of a hook only; no helper macros/functions
            // from the second shader are omitted or duplicated by the merge.
            a.shader.body.trimStart().startsWith("vec4 hook()") &&
            b.shader.body.trimStart().startsWith("vec4 hook()")

    fun combinedFragment(a: UpscalingPlan.Pass, b: UpscalingPlan.Pass): String {
        require(canCombine(UpscalingMethod.FSRCNNX, a, b))
        val first = UpscalingPlan.fragment(a)
        val header = first.substringBefore("vec4 hook()")
            .replace("out vec4 color;", "layout(location=0) out vec4 color; layout(location=1) out vec4 colorB;")
        val bodyA = a.shader.body.replaceFirst("vec4 hook()", "vec4 hookA()")
        val bodyB = b.shader.body.replaceFirst("vec4 hook()", "vec4 hookB()")
        return "$header$bodyA\n$bodyB\nvoid main(){ color=hookA();colorB=hookB(); }"
    }

    /**
     * Experimental CLAMP variant: only move the final PREKERNEL clamp to the output
     * when the existing 2x or 4x image is genuinely downscaled to display size.
     * The returned pass is a synthetic final-output draw: it has original input bindings
     * and display size, but its slot must NOT be allocated or used as the result texture.
     */
    fun clampFinalPass(plan: UpscalingPlan.Plan): UpscalingPlan.Pass? {
        val last = plan.passes.lastOrNull() ?: return null
        if (last.shader.hook != "PREKERNEL" || last.shader.binds != listOf("HOOKED", "STATSMAX") ||
            last.size.width <= plan.output.width || last.size.height <= plan.output.height ||
            last.slot != plan.resultSlot || last.inputs.firstOrNull()?.size != last.size
        ) return null
        return last.copy(size = plan.output)
    }

    /** Four-tap copy first, then clamp with the original full-precision luma/statistics. */
    fun clampFinalFragment(pass: UpscalingPlan.Pass): String {
        require(pass.shader.hook == "PREKERNEL" && pass.shader.binds == listOf("HOOKED", "STATSMAX"))
        val original = UpscalingPlan.fragment(pass)
        val header = original.substringBefore("float get_luma")
        val dx = 0.25f / pass.size.width
        val dy = 0.25f / pass.size.height
        return header + """
            vec4 hook() {
                vec2 off = vec2($dx, $dy);
                vec4 c = 0.25 * (
                    HOOKED_tex(vPos+vec2(-off.x,-off.y)) +
                    HOOKED_tex(vPos+vec2( off.x,-off.y)) +
                    HOOKED_tex(vPos+vec2(-off.x, off.y)) +
                    HOOKED_tex(vPos+off));
                float l = dot(c.rgb,vec3(.299,.587,.114));
                return c-(l-min(l,STATSMAX_tex(vPos).x));
            }
            void main(){ color=hook(); }
        """.trimIndent()
    }
}
