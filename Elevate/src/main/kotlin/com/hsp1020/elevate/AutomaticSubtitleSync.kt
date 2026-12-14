package com.hsp1020.elevate

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Match dialogue onsets only. A split or merged line can skip either side without
 * changing the alignment of subsequent lines. Times are always source milliseconds. */
internal object AutomaticSubtitleSync {
    private val rates = doubleArrayOf(1.0, 1.001, 1 / 1.001, 25 / 24.0, 24 / 25.0,
        25 * 1.001 / 24, 24 / (25 * 1.001))
    private const val BIN = 100
    private const val RANGE = 600_000
    private const val BLOCK = 50

    class Fit(val rate: Double, val score: Double, val shifts: LongArray) {
        fun time(t: Long, index: Int) = (t * rate).roundToLong() + shifts[index]
    }

    // Ignore stacked typesetting/karaoke when voting, then map every styled cue.
    private fun onsets(times: LongArray): LongArray {
        val out = LongArray(times.size)
        var n = 0
        for (t in times) if (n == 0 || t - out[n - 1] >= 300) out[n++] = t
        return out.copyOf(n)
    }

    suspend fun align(raw: LongArray, starts: LongArray): Fit? {
        val target = onsets(raw)
        val reference = onsets(starts)
        if (minOf(target.size, reference.size) * 3 < maxOf(target.size, reference.size)) return null
        if (target.size !in 40..10000 || reference.size !in 40..10000 ||
            target.last() - target.first() < 90_000) return null
        val bins = IntArray(2 * RANGE / BIN + 3)
        val residuals = LongArray(target.size)
        val scaled = LongArray(target.size)
        val context = currentCoroutineContext()

        // Smooth adjacent bins so a peak on a bin boundary gets one vote per pair.
        fun peak(from: Int, to: Int, center: Long, radius: Int, global: Boolean = false): Long? {
            val count = 2 * radius / BIN + 3
            bins.fill(0, 0, count)
            var left = 0
            val stride = maxOf(1, (to - from) / 180)
            for (i in from until to step stride) {
                val low = scaled[i] + center - radius
                while (left < reference.size && reference[left] < low) left++
                var j = left
                while (j < reference.size && reference[j] < low + 2 * radius) {
                    bins[((reference[j++] - low) / BIN).toInt() + 1]++
                }
            }
            fun votes(i: Int) = bins[i - 1] + bins[i] + bins[i + 1]
            var best = 1
            for (i in 2 until count - 1) if (votes(i) > votes(best)) best = i
            var other = 0
            for (i in 1 until count - 1) if (abs(best - i) > 8) other = maxOf(other, votes(i))
            if (votes(best) < other * 1.12 + 1) {
                if (!global) return null
                // Two similarly long cuts can have equally strong, distinct peaks.
                return peak(from, to / 2, center, radius) ?: peak(to / 2, to, center, radius)
            }
            return center - radius + best * BIN - BIN / 2
        }

        // Never count one reference onset twice, even for stacked ASS lines.
        fun matches(from: Int, to: Int, shift: Long): Int {
            var j = reference.binarySearch(scaled[from] + shift - 300).let { if (it < 0) -it - 1 else it }
            var n = 0
            for (i in from until to) {
                val time = scaled[i] + shift
                while (j < reference.size && reference[j] < time - 300) j++
                if (j == reference.size) break
                while (j + 1 < reference.size && abs(reference[j + 1] - time) < abs(reference[j] - time)) j++
                if (abs(reference[j] - time) <= 300) residuals[n++] = reference[j++] - time
            }
            return n
        }
        fun median(n: Int): Long {
            residuals.sort(0, n)
            return residuals[n / 2]
        }

        var winner: Fit? = null
        for (rate in rates) {
            context.ensureActive()
            for (i in target.indices) scaled[i] = (target[i] * rate).roundToLong()
            val delay = peak(0, target.size, 0, RANGE, global = true) ?: continue
            val hits = matches(0, target.size, delay)
            if (hits < maxOf(16, minOf(reference.size, target.size) / 4)) continue
            val base = delay + median(hits)
            val shifts = LongArray(target.size) { base }
            val blocks = maxOf(1, target.size / BLOCK)

            // Pool evidence across blocks before classifying weak or split dialogue.
            val candidates = mutableListOf(base)
            for (b in 0 until blocks) {
                context.ensureActive()
                val lo = maxOf(0, b * target.size / blocks - 24)
                val hi = minOf(target.size, (b + 1) * target.size / blocks + 24)
                val local = peak(lo, hi, base, 120_000) ?: continue
                if (candidates.any { abs(local - it) < 650 }) continue
                val n = matches(lo, hi, local)
                if (n < 14) continue
                val shift = local + median(n)
                if (n >= matches(lo, hi, base) + 5 && candidates.size < 5) candidates.add(shift)
            }
            if (candidates.size > 1) for (b in 0 until blocks) {
                val start = b * target.size / blocks
                val end = (b + 1) * target.size / blocks
                val lo = maxOf(0, start - 12)
                val hi = minOf(target.size, end + 12)
                var best = matches(lo, hi, base) + 3
                for (k in 1 until candidates.size) {
                    val n = matches(lo, hi, candidates[k])
                    if (n > best) {
                        best = n
                        shifts.fill(candidates[k], start, end)
                    }
                }
            }
            // Move each provisional block edge to the strongest change in onset support.
            fun support(i: Int, shift: Long): Int {
                val t = scaled[i] + shift
                val j = reference.binarySearch(t)
                if (j >= 0) return 300
                val k = -j - 1
                val d = minOf(reference.getOrNull(k)?.minus(t) ?: 300L,
                    t - (reference.getOrNull(k - 1) ?: (t - 300)))
                return (300 - d).coerceAtLeast(0).toInt()
            }
            for (b in 1 until blocks) {
                val edge = b * target.size / blocks
                val left = shifts[edge - 1]
                val right = shifts[edge]
                if (left == right) continue
                val lo = maxOf(0, edge - 40)
                val hi = minOf(target.size, edge + 40)
                var sum = 0
                var best = Int.MIN_VALUE
                var cut = edge
                for (i in lo until hi) {
                    sum += support(i, left) - support(i, right)
                    // A negative step must fit in a real gap in the external track.
                    if (i + 1 < target.size && scaled[i] + left > scaled[i + 1] + right) continue
                    if (sum > best) { best = sum; cut = i + 1 }
                }
                shifts.fill(left, lo, cut)
                shifts.fill(right, cut, hi)
            }
            if ((1 until target.size).any { scaled[it] + shifts[it] < scaled[it - 1] + shifts[it - 1] }) continue
            var score = 0.0
            var sections = 0
            var start = 0
            while (start < target.size) {
                val shift = shifts[start]
                var end = start + 1
                while (end < target.size && shifts[end] == shift) end++
                val n = matches(start, end, shift)
                if (n < 12) { score = 0.0; break }
                for (i in 0 until n) score += 1.0 - abs(residuals[i]) / 750.0
                sections++
                start = end
            }
            score /= minOf(reference.size, target.size)
            if (sections > 5 || score < .46) continue
            // Favor unit speed when tiny frame-rate differences are inconclusive.
            if (score <= (winner?.score ?: 0.0) + .025) continue
            winner = Fit(rate, score, shifts)
            if (rate == 1.0 && sections == 1 && score > .83) break
        }
        val fit = winner ?: return null
        var k = 0
        val mapped = LongArray(raw.size) { i ->
            while (k < target.lastIndex && target[k + 1] <= raw[i]) k++
            fit.shifts[k]
        }
        if ((1 until raw.size).any { raw[it] * fit.rate + mapped[it] < raw[it - 1] * fit.rate + mapped[it - 1] }) return null
        return Fit(fit.rate, fit.score, mapped)
    }
}
