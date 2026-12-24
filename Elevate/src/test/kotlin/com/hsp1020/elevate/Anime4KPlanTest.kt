package com.hsp1020.elevate

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class Anime4KPlanTest {
    private val root = File("src/main/res/raw")
    private fun read(name: String) = File(root, "$name.glsl").readText()

    @Test fun combinationsPreserveDimensionsAndNeverSampleOutputTarget() {
        for (mode in Anime4KMode.entries) for (quality in Anime4KQuality.entries)
            for (input in listOf(Anime4KSize(640,360), Anime4KSize(1280,720), Anime4KSize(1920,1080), Anime4KSize(3840,2160)))
                for (display in listOf(Anime4KSize(360,202), Anime4KSize(0,0), input, Anime4KSize(2960,1848), Anime4KSize(7680,4320))) {
                    val plan = Anime4KPlan.build(input, display, Anime4KChoice(mode, quality), ::read)
                    val target = Anime4KPlan.displayTarget(input, display)
                    assertTrue(plan.output.width in input.width..target.width)
                    assertTrue(plan.output.height in input.height..target.height)
                    assertTrue(plan.slots.all { it.width <= input.width * 4 && it.height <= input.height * 4 })
                    val written = mutableSetOf(-1)
                    plan.passes.forEach { pass ->
                        assertFalse(pass.inputs.any { it.slot == pass.slot })
                        assertTrue(pass.inputs.all { it.slot in written })
                        assertTrue(Anime4KPlan.fragment(pass).startsWith("#version 300 es"))
                        written += pass.slot
                    }
                    assertTrue(plan.resultSlot in written)
                    if (mode.denoise && target.width.toDouble() / input.width <= 1.2)
                        assertTrue(plan.passes.isEmpty())
                }
    }

    @Test fun upscaleKeepsOriginalWhenPiPSmallerAndCapsAtFourX() {
        val source = Anime4KSize(1920,1080)
        assertEquals(source, Anime4KPlan.displayTarget(source, Anime4KSize(360,202)))
        assertEquals(Anime4KSize(7680,4320), Anime4KPlan.displayTarget(source, Anime4KSize(15360,8640)))
        val a = Anime4KPlan.build(source, Anime4KSize(360,202),
            Anime4KChoice(Anime4KMode.A, Anime4KQuality.FAST), ::read)
        assertTrue(a.passes.isNotEmpty())
        assertEquals(source, a.output)
    }
    @Test fun extendedPresetChainsAndQualityAreCorrect() {
        val source = Anime4KSize(640,360)
        for (quality in Anime4KQuality.entries) {
            val suffix = quality.suffix
            fun chain(mode: Anime4KMode, display: Anime4KSize): Pair<List<String>, Anime4KPlan.Plan> {
                val requested = mutableListOf<String>()
                val plan = Anime4KPlan.build(source, display, Anime4KChoice(mode, quality)) { name ->
                    requested += name
                    read(name)
                }
                return requested.filterNot { it.contains("clamp") } to plan
            }
            val restore = "anime4k_restore_cnn_$suffix"
            val soft = "anime4k_restore_cnn_soft_$suffix"
            val upscale = "anime4k_upscale_cnn_x2_$suffix"
            val denoise = "anime4k_upscale_denoise_cnn_x2_$suffix"
            val big = Anime4KSize(2560,1440)
            val small = Anime4KSize(360,202)
            val chains = mapOf(
                Anime4KMode.A to listOf(restore, upscale, upscale),
                Anime4KMode.B to listOf(soft, upscale, upscale),
                Anime4KMode.C to listOf(denoise, upscale),
                Anime4KMode.A_PLUS to listOf(restore, upscale, restore, upscale),
                Anime4KMode.B_PLUS to listOf(soft, upscale, soft, upscale),
                Anime4KMode.C_PLUS to listOf(denoise, restore, upscale)
            )
            for ((mode, expected) in chains) {
                val (names, plan) = chain(mode, big)
                assertEquals(expected, names)
                assertEquals(big, plan.resultSize)
                assertEquals(big, plan.output)
                val (pipNames, pipPlan) = chain(mode, small)
                assertEquals(expected.take(if (mode.denoise) 0 else 1), pipNames)
                assertEquals(source, pipPlan.output)
            }
            val (names, plan) = chain(Anime4KMode.A_PLUS, Anime4KSize(1280,720))
            assertEquals(listOf(restore, upscale, restore), names)
            assertEquals(Anime4KSize(1280,720), plan.resultSize)
        }
    }
    @Test fun noneNeverRunsRestorationOrUpscale() {
        val source = Anime4KSize(1920,1080)
        for (quality in Anime4KQuality.entries) {
            val plan = Anime4KPlan.build(source, Anime4KSize(7680,4320),
                Anime4KChoice(Anime4KMode.NONE, quality)) { error("None must not read any CNN shader") }
            assertTrue(plan.passes.isEmpty())
            assertTrue(plan.slots.isEmpty())
            assertEquals(source, plan.output)
        }
    }
}
