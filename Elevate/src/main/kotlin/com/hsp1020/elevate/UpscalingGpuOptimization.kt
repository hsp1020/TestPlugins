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
            UpscalingMethod.FSRCNNX -> lumaInput ||
                (shader.save == "MAIN" && shader.binds == listOf("SUBCONV1") &&
                    shader.body.contains("return vec4(res[index.x * 2 + index.y], 0, 0, 1);"))
            else -> false
        }
        return if (scalar) 1 else 4
    }

    /** Use the GLES 3.1 gather only for the existing SGSR four-green-sample pattern. */
    fun fragment(method: UpscalingMethod, pass: UpscalingPlan.Pass, gatherSupported: Boolean): String {
        val original = UpscalingPlan.fragment(pass)
        if (method != UpscalingMethod.SGSR || !gatherSupported) return original
        val gather = "return vec4(greenAt(p+ivec2(-1,0)),greenAt(p),greenAt(p+ivec2(0,-1)),greenAt(p+ivec2(-1,-1)));"
        if (!original.contains(gather)) return original
        return original.replace("#version 300 es", "#version 310 es")
            .replace(gather, "return textureGather(uTex0,vec2(p)/MAIN_size,1);")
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
}
