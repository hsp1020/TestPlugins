package com.hsp1020.elevate

import com.hsp1020.elevate.AutomaticSubtitleSync as Sync
import com.hsp1020.elevate.ElevateHostAccess.SyncTrack
import com.hsp1020.elevate.ElevateHostAccess.SyncTrackInfo
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AutomaticSubtitleSyncTest {
    private fun track(
        times: LongArray,
        id: Int = 1,
        sdh: Boolean = false,
        forced: Boolean = false,
    ) = SyncTrack(id, SyncTrackInfo(null, sdh, forced), times)

    private fun starts(size: Int): LongArray {
        val random = Random(452)
        var time = 0L
        return LongArray(size) {
            time += random.nextInt(700, 8400)
            time
        }
    }

    @Test
    fun manualIdentityStaysOnV1() {
        val raw = LongArray(50) { it * 3011L + 103 }
        val reference = track(LongArray(50) { raw[it] + 2200 }, 9, sdh = true)
        val v1 = "7fd9e84a18c664cd4d268b0b9eef0f2f129f3ba0ac76082bcbf0e466d270de91"
        val saved = ManualSubtitleSync.decode("800\n3000\n$v1")!!
        assertEquals(v1, Sync.referenceKey(raw, reference))
        assertNotEquals(v1, Sync.cacheKey(raw, listOf(reference)))
        assertEquals(3000L, saved.afterAlignment(Sync.referenceKey(raw, reference)))
        assertEquals(0L, saved.afterAlignment(Sync.referenceKey(raw, track(reference.starts, 10))))
    }

    @Test
    fun offsetBeyondOldCacheRangeRoundTripsBothWays() = runBlocking {
        val times = starts(180)
        val later = LongArray(times.size) { times[it] + 1_604_000 }
        for ((raw, ref) in listOf(times to later, later to times)) {
            val reference = track(ref)
            val fit = Sync.align(raw, ref)!!
            val encoded = Sync.encodeFit(reference, fit)
            val decoded = Sync.decodeFit(encoded, raw, listOf(reference))!!.second
            for (i in raw.indices) assertEquals(ref[i], decoded.time(raw[i], i))
            assertNull(Sync.decodeFit(encoded, raw, listOf(track(raw))))
            assertNull(
                Sync.decodeFit(encoded + "\n" + "7".repeat(times.size), raw, listOf(reference))
            )
            assertNull(
                Sync.decodeFit(
                    encoded.replaceFirst(fit.shifts[0].toString(), Long.MAX_VALUE.toString()),
                    raw,
                    listOf(reference),
                )
            )
        }
    }

    @Test
    fun sameSpeedForCueEndsInverseAndStyledAssAcrossAnEdit() {
        val raw = LongArray(50) { it * 4000L }
        val ref = track(LongArray(50) { raw[it] + if (it == 0) 1000L else 51_000L })
        val shifts = LongArray(50) { ref.starts[it] - raw[it] }
        val speeds = ByteArray(50) { if (it == 0) 3 else 4 }
        val fit = Sync.Fit(1.0, 1.0, shifts, raw, speeds)
        val restored = Sync.decodeFit(Sync.encodeFit(ref, fit), raw, listOf(ref))!!.second
        assertEquals(6000L, restored.time(4800, 0))
        assertEquals(59800L, restored.time(9000, 1))
        assertEquals(-1200L, restored.offsetAt(6000, 0))
        assertEquals(-50800L, restored.offsetAt(59800, 1))
        val script =
            "[Events]\nFormat: Layer, Start, End, Text\n" +
                "Dialogue: 0,0:00:00.00,0:00:04.80,{\\b1}a,b\n" +
                "Dialogue: 1,0:00:04.00,0:00:09.00,c"
        val ass =
            AssOverlayTiming.retime(script.toByteArray(), raw, restored::time)!!.decodeToString()
        assertTrue(ass.contains("0,0:00:01.00,0:00:06.00,{\\b1}a,b"))
        assertTrue(ass.contains("1,0:00:55.00,0:00:59.80,c"))
    }

    @Test
    fun handlesLocalRateChangesAndCuts() = runBlocking {
        val raw = starts(600)
        val reference =
            LongArray(raw.size) { i ->
                if (i < 300) raw[i] + 5000
                else raw[300] + 50_000 + ((raw[i] - raw[300]) * 0.96).roundToLong()
            }
        val fit = Sync.align(raw, reference)!!
        assertTrue(raw.indices.count { abs(fit.time(raw[it], it) - reference[it]) <= 300 } >= 590)
        assertEquals(4800L, fit.time(raw[475] + 5000, 475) - fit.time(raw[475], 475))
        assertEquals(5000L, fit.time(raw[125] + 5000, 125) - fit.time(raw[125], 125))
    }

    @Test
    fun referenceRankingUsesComparableScoresAndHonorsTiers() = runBlocking {
        val raw = starts(200)
        val exact = track(LongArray(raw.size) { raw[it] + 5000 }, 1)
        val noisy =
            track(LongArray(raw.size) { raw[it] + 8000 + if (it % 2 == 0) 180 else -180 }, 2)
        val forced = track(raw, 3, forced = true)
        for (refs in listOf(listOf(noisy, exact), listOf(exact, noisy))) {
            val chosen = Sync.choose(raw, refs)!!
            assertEquals(1, chosen.first.id)
            assertEquals(1.0, chosen.second.score, 0.0)
        }
        assertEquals(2, Sync.choose(raw, listOf(forced, noisy))!!.first.id)
    }

    @Test
    fun boundedInputsAndLargeTrackSelection() = runBlocking {
        assertNull(Sync.align(starts(39), starts(39)))
        val raw = starts(Sync.MAX_CUES)
        val ref =
            LongArray(raw.size) {
                (raw[it] * 1.001).roundToLong() + if (it < 12000) 12000 else 59000
            }
        val fit = Sync.choose(raw, listOf(track(ref)))!!.second
        val errors = raw.indices.filter { abs(fit.time(raw[it], it) - ref[it]) > 300 }
        assertTrue(
            "Errors at ${errors.take(10)} of ${errors.size}, score=${fit.score}",
            errors.isEmpty(),
        )
        val over = starts(Sync.MAX_CUES + 1)
        assertNull(Sync.align(over, over))
        assertNull(Sync.choose(over, listOf(track(over))))
    }

    @Test
    fun aHigherScoreCannotTradeAwayOneSecondCoverage() {
        val raw = LongArray(400) { it * 4000L }
        val ref = LongArray(raw.size) { raw[it] + 5000 }
        val old = Sync.Fit(1.0, 0.0, LongArray(raw.size) { 5200 })
        val improved = LongArray(raw.size) { 5000 }
        fun choose(): Sync.Fit {
            val times = LongArray(raw.size) { raw[it] + improved[it] }
            val candidate = Sync.Fit(1.0, .99, improved)
            val proposal = SubtitleAlignment.Proposal(candidate, times, false, null)
            return SubtitleAlignment.choose(raw, raw, ref, old, proposal)
        }
        assertSame(improved, choose().shifts)
        improved[0] += 1500
        val kept = choose()
        assertSame(old.shifts, kept.shifts)
        assertEquals(1 - 200.0 / 750, kept.score, 1e-9)
    }

    @Test
    fun tenThousandCuesWithCompetingReferences() = runBlocking {
        val raw = starts(10_000)
        val refs =
            listOf(1.001, 0.96, 25.0 / 24).mapIndexed { index, speed ->
                track(
                    LongArray(raw.size) {
                        (raw[it] * speed).roundToLong() +
                            12_000 +
                            if (it % 2 == 0) 0 else (2 - index) * 40
                    },
                    index,
                )
            }
        val (winner, fit) = Sync.choose(raw, refs)!!
        assertEquals(2, winner.id)
        // Projecting between rounded FPS timestamps can differ by one millisecond.
        assertEquals(1.0, fit.score, 1.0 / 750)
        val restored = Sync.decodeFit(Sync.encodeFit(winner, fit), raw, refs)!!.second
        assertTrue(raw.indices.all { restored.time(raw[it], it) == winner.starts[it] })
    }

    @Test
    fun agreementCannotEliminateTheBestTrack() = runBlocking {
        val raw = starts(250)
        // Two different sources agree within 300 ms but both have jitter.
        val left =
            track(LongArray(raw.size) { raw[it] + 20000 + if (it % 2 == 0) 100 else -100 }, 1)
        val right =
            track(LongArray(raw.size) { raw[it] + 20000 + if (it % 2 == 0) -100 else 100 }, 2)
        val best = track(LongArray(raw.size) { raw[it] + 3500 }, 3)
        val refs = listOf(left, best, right)
        for (order in listOf(refs, refs.reversed(), listOf(best, left, right))) {
            val (selected, fit) = Sync.choose(raw, order)!!
            assertEquals(3, selected.id)
            assertTrue(fit.shifts.all { it == 3500L })
        }
    }

    @Test
    fun peerAgreementBreaksAPerfectTieRegardlessOfInputOrder() = runBlocking {
        val raw = starts(180)
        val refs =
            listOf(
                track(raw, 1),
                track(LongArray(raw.size) { raw[it] + 20000 }, 2),
                track(LongArray(raw.size) { raw[it] + 20500 }, 3),
            )
        assertEquals(2, Sync.choose(raw, refs)!!.first.id)
        assertEquals(2, Sync.choose(raw, refs.reversed())!!.first.id)
    }

    @Test
    fun unrelatedDialogueAndSharedIntroCannotActivateFallback() = runBlocking {
        val raw = starts(3000)
        val reversedGaps = LongArray(raw.size) { raw.last() - raw[raw.lastIndex - it] + 1000 }
        val shared = raw.size / 5
        val intro =
            LongArray(raw.size) {
                if (it < shared) raw[it] else reversedGaps[it] - reversedGaps[shared] + raw[shared]
            }
        for (other in listOf(reversedGaps, intro)) {
            var rejection: String? = null
            assertNull(Sync.align(raw, other) { rejection = it })
            assertEquals("insufficient-timing-evidence", rejection)
        }
        assertNull(Sync.choose(raw, listOf(track(reversedGaps), track(intro, 2))))
    }

    @Test
    fun shortTracksNeedEvidenceEvenWhenBlockVarianceIsUnavailable() = runBlocking {
        val raw = starts(40)
        val near = LongArray(raw.size) { raw[it] + 6000 + if (it % 2 == 0) 40 else -40 }
        val far = LongArray(raw.size) { raw.last() - raw[raw.lastIndex - it] }
        val fit = Sync.align(raw, near)!!
        assertTrue(raw.indices.all { abs(fit.time(raw[it], it) - near[it]) <= 100 })
        assertNull(Sync.align(raw, far))
    }
}
