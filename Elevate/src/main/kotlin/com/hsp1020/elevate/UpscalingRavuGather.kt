package com.hsp1020.elevate

/** Experimental hardware-gather RAVU classifier. Retains original filtering, coefficient table
 * and anti-ringing. Near unstable tensor or class boundaries, re-sample the original bilinear
 * coordinates and reclassify. Requires GLES 3.1 for textureGather; otherwise return null.
 */
internal object UpscalingRavuGather {
    fun fragment(pass: UpscalingPlan.Pass, gatherSupported: Boolean): String? {
        if (!gatherSupported || pass.shader.save != "ravu_lite_int" ||
            pass.shader.binds != listOf("HOOKED", "ravu_lite_lut4") ||
            pass.inputs.map { it.name } != pass.shader.binds || pass.inputs.first().size != pass.size
        ) return null
        val original = UpscalingPlan.fragment(pass)
        val hook = original.indexOf("vec4 hook() {")
        val sampleStart = original.indexOf("float luma0 =", hook)
        val classStart = original.indexOf("vec3 abd =", sampleStart)
        val weightsStart = original.indexOf("vec4 res =", classStart)
        val coordStart = original.indexOf("float coord_y =", classStart)
        if (hook < 0 || sampleStart <= hook || classStart <= sampleStart ||
            weightsStart <= classStart || coordStart !in (classStart+1) until weightsStart ||
            !original.contains("#define HOOKED_texOff(o) texture(uTex0,vPos+vec2(o)*uPt0)")
        ) return null
        // Match every one of the expected 7×7 original reads, including coordinates.
        val sample = original.substring(sampleStart, classStart)
        val sampleRe = Regex("""(?m)^float luma(\d+) = HOOKED_texOff\(vec2\((-?\d+)\.0, (-?\d+)\.0\)\)\.x;\s*$""")
        val found = sampleRe.findAll(sample).toList()
        if (found.size != 49 || found.withIndex().any { (i,m) ->
            m.groupValues[1].toInt()!=i || m.groupValues[2].toInt()!=i/7-3 || m.groupValues[3].toInt()!=i%7-3
        }) return null
        val classifier = original.substring(classStart,weightsStart)
        if (!classifier.contains("float angle = floor(theta * 24.0 / 3.141592653589793);") ||
            !classifier.contains("float lambda = sqrtL1;") ||
            !classifier.contains("float mu = mix(")
        ) return null
        // Constant array indexes; the GLSL compiler can inline the classifier.
        val luma = Regex("""\bluma(\d+)\b""")
        fun arrayReferences(text: String) = luma.replace(text) { "luma[${it.groupValues[1]}]" }
        val samplesOriginal = arrayReferences(sample.replace(Regex("""float (luma\d+) ="""), "$"+"1 ="))
        val gathers = buildString {
            for (i in 0..3) for (j in 0..3) {
                val x=-3+2*i; val y=-3+2*j
                appendLine("vec4 g$i$j = textureGather(uTex0, vPos + vec2(${x+0.5}, ${y+0.5}) * uPt0, 0);")
                // GLSL gather order is (x0,y1),(x1,y1),(x1,y0),(x0,y0).
                for ((dx,dy,c) in listOf(Triple(0,0,'w'),Triple(1,0,'z'),Triple(0,1,'x'),Triple(1,1,'y'))) {
                    if (x+dx>3 || y+dy>3) continue
                    appendLine("luma[${(x+dx+3)*7+y+dy+3}] = g$i$j.$c;")
                }
            }
        }
        val guard = """
            float anglef = theta * (24.0 / 3.141592653589793);
            float nearAngle = abs(anglef - round(anglef));
            bool flatCenter = abs(luma[17]-luma[24])+abs(luma[23]-luma[24])+abs(luma[25]-luma[24])+abs(luma[31]-luma[24]) == 0.0;
            ambiguous = (T > 1e-12 && (L2 < T * 0.0001 || delta < T * 0.015 || abs(b) < T * 0.005 || nearAngle < 0.016))
                || (T <= 1e-12 && !flatCenter)
                || abs(abs(b)-1.192092896e-7) < 2e-8
                || min(min(abs(lambda-0.004),abs(lambda-0.016)),abs(lambda-0.05)) < 0.00025
                || min(abs(mu-0.25),abs(mu-0.5)) < 0.005;
        """.trimIndent()
        return buildString {
            append(original.substring(0,hook).replace("#version 300 es", "#version 310 es"))
            appendLine("float classify(float luma[49],out bool ambiguous) {")
            append(arrayReferences(original.substring(classStart,coordStart)))
            appendLine(guard)
            append(arrayReferences(original.substring(coordStart,weightsStart)))
            appendLine("return coord_y;}")
            appendLine("vec4 hook(){float luma[49];")
            append(gathers)
            appendLine("bool ambiguous;float coord_y=classify(luma,ambiguous);if(ambiguous){")
            append(samplesOriginal)
            appendLine("coord_y=classify(luma,ambiguous);}")
            append(arrayReferences(original.substring(weightsStart)))
        }
    }
}
