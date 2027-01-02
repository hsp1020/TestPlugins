package com.hsp1020.elevate

import com.hsp1020.elevate.AutomaticSubtitleSync.BIN
import com.hsp1020.elevate.AutomaticSubtitleSync.BLOCK
import com.hsp1020.elevate.AutomaticSubtitleSync.Fit
import com.hsp1020.elevate.AutomaticSubtitleSync.RANGE
import com.hsp1020.elevate.AutomaticSubtitleSync.rates
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A single reference fit. All scratch arrays are owned by the invoking worker. */
internal object SubtitleAlignment {
    // Use the legacy fast-path threshold only after checking held-out support.
    private const val STRONG = .83
    private const val BINS = 2 * RANGE / BIN + 1
    private const val TOLERANCE = 300
    private const val LOCAL_LINES = 3
    private val switchCost = ln(2.0 * RANGE / TOLERANCE)

    private class Line(val r: Double, val d: Long, val strength: Double) {
        fun at(x: Long) = (x * r).roundToLong() + d
    }

    // Local alignment of inter-onset durations. State (i,j) ends at an onset pair.
    // The distance is robust to drift and the two skip lengths are independent.
    // Each pointer packs a 1..3 source stride and a 1..3 reference stride.
    private suspend fun warp(
        a: LongArray,
        b: LongArray,
        guide: LongArray,
        thin: Boolean,
    ): LongArray {
        val context = currentCoroutineContext()
        val width = minOf(96, b.size)
        val ids = IntArray(a.size)
        var n = 0
        for (i in a.indices) if (!thin || i % 4 != 3) ids[n++] = i
        val origin = IntArray(n)
        val trace = ByteArray(n * width)
        val dp = Array(4) { DoubleArray(width) }
        var high = 0.0
        var end = 0
        var at = 0
        for (i in 0 until n) {
            if (i % 64 == 0) context.ensureActive()
            val t = a[ids[i]]
            val c = b.binarySearch(guide[ids[i]]).let { if (it < 0) -it - 1 else it }
            val lo = (c - width / 2).coerceIn(0, b.size - width)
            origin[i] = lo
            val row = dp[i % 4]
            for (j in lo until lo + width) {
                var best = 0.0
                var step = 0
                for (x in 1..min(3, i)) {
                    val dt = t - a[ids[i - x]]
                    val old = dp[(i - x) % 4]
                    for (y in 1..3) {
                        val index = j - y - origin[i - x]
                        if (index !in 0 until width) continue
                        val diff = abs(b[j] - b[j - y] - dt)
                        val z = diff / (TOLERANCE + 0.04 * dt)
                        val v = old[index] + 2.0 - min(4.0, ln(1 + z * z)) - (x + y - 2) * 0.65
                        if (v > best) {
                            best = v
                            step = x * 4 + y
                        }
                    }
                }
                row[j - lo] = best
                trace[i * width + j - lo] = step.toByte()
                if (best > high) {
                    high = best
                    end = i
                    at = j
                }
            }
        }
        val match = IntArray(a.size) { -1 }
        while (true) {
            match[ids[end]] = at
            val step = trace[end * width + at - origin[end]].toInt()
            if (step == 0) break
            end -= step / 4
            at -= step % 4
        }
        // Check whether the observed pair is consistent with its two neighbors.
        var l = -1
        for (i in a.indices) if (match[i] >= 0) {
            if (l >= 0) {
                var h = i + 1
                while (h < a.size && match[h] < 0) h++
                if (h < a.size) {
                    val d = b[match[i]] - a[i]
                    val d0 = b[match[l]] - a[l]
                    val d1 = b[match[h]] - a[h]
                    if (
                        (d - d0).toDouble() * (d - d1) > 0 &&
                            min(abs(d - d0), abs(d - d1)) > 2 * TOLERANCE + 0.05 * (a[h] - a[l])
                    ) {
                        match[i] = -1
                        continue
                    }
                }
            }
            l = i
        }
        val out = LongArray(a.size)
        l = -1
        for (i in a.indices) if (match[i] >= 0) {
            out[i] = b[match[i]]
            if (l < 0) for (j in 0 until i) out[j] = a[j] + out[i] - a[i]
            else
                for (j in l + 1 until i) {
                    out[j] =
                        out[l] +
                            ((out[i] - out[l]).toDouble() * (a[j] - a[l]) / (a[i] - a[l]))
                                .roundToLong()
                }
            l = i
        }
        for (i in l + 1 until a.size) out[i] = a[i] + out[l] - a[l]
        return out
    }

    private fun scores(
        x: LongArray,
        y: LongArray,
        validation: Boolean,
        shift: Long = 0,
        tolerance: Int = TOLERANCE,
    ): DoubleArray {
        val res = DoubleArray((x.size + BLOCK - 1) / BLOCK)
        var j = 0
        for (i in x.indices) {
            if (validation && i % 4 != 3) continue
            val t = x[i] + shift
            while (j < y.size && y[j] < t - tolerance) j++
            if (j >= y.size) break
            while (j < y.lastIndex && abs(y[j + 1] - t) < abs(y[j] - t)) j++
            if (abs(y[j] - t) <= tolerance) res[i / BLOCK] += 1 - abs(y[j++] - t) / (2.5 * tolerance)
        }
        return res
    }

    // Block-level paired gain, a decision statistic, not a formal p-value.
    private fun gain(a: DoubleArray, b: DoubleArray, z: Double = 1.96): Double {
        val n = a.size
        var sum = 0.0
        var sq = 0.0
        for (i in a.indices) {
            val d = a[i] - b[i]
            sum += d
            sq += d * d
        }
        return if (n < 2) -1.0 else sum - z * sqrt(max(0.0, (n * sq - sum * sum) / (n - 1)))
    }

    private const val CONTROL_STEPS = 8
    private const val CONTROL_Z = 2.71
    // A gain confined to fraction f of k equal regions has z² <= (k-1)f/(1-f).
    // Cap k so a shared intro covering only the legacy anchor fraction (1/4)
    // cannot become arbitrarily significant just by adding more cues.
    private val regionLimit = 1 + (3 * CONTROL_Z * CONTROL_Z).toInt()

    private fun supported(
        pred: LongArray, ref: LongArray, observed: DoubleArray, tolerance: Int = TOLERANCE
    ): Boolean {
        val controls = DoubleArray(observed.size)
        val shifts = 2 * CONTROL_STEPS
        for (h in -CONTROL_STEPS..CONTROL_STEPS) if (h != 0) {
            val shifted = scores(pred, ref, true, h * 4L * TOLERANCE, tolerance)
            for (i in shifted.indices) controls[i] += shifted[i] / shifts
        }

        // Every fourth onset was withheld. Compare its mean bounded reward
        // with the shifted controls, smoothing their pooled rate by half a
        // success and half a failure. Binary KL is an evidence score here,
        // not a calibrated probability for correlated subtitle events.
        val count = pred.size / 4
        val p = observed.sum() / count
        val q = (controls.sum() * shifts + 0.5) / (count * shifts + 1.0)
        if (p <= q) return false
        val divergence = p * ln(p / q) +
            if (p == 1.0) 0.0 else (1 - p) * ln((1 - p) / (1 - q))
        // Reuse the cost of choosing one offset from the search range.
        if (count * divergence <= switchCost) return false
        // A partial second block cannot estimate between-block variance.
        if (pred.size < 2 * BLOCK) return true
        if (gain(observed, controls, CONTROL_Z) <= 0) return false
        if (observed.size <= regionLimit) return true

        fun regions(values: DoubleArray): DoubleArray {
            val sums = DoubleArray(regionLimit)
            for (i in values.indices) sums[i * regionLimit / values.size] += values[i]
            return sums
        }
        return gain(regions(observed), regions(controls), CONTROL_Z) > 0
    }

    // Do not reward a flexible path just for snapping each cue to a reference.
    // Apply exactly the same lower of the observed and neighbor-predicted
    // onset scores to both solvers, including when ranking multiple tracks.
    private fun projected(a: LongArray, mapped: LongArray): LongArray {
        val out = mapped.copyOf()
        for (i in 1 until a.lastIndex) {
            out[i] =
                mapped[i - 1] +
                    ((mapped[i + 1] - mapped[i - 1]).toDouble() * (a[i] - a[i - 1]) /
                            (a[i + 1] - a[i - 1]))
                        .roundToLong()
        }
        return out
    }

    internal fun predictionQuality(
        source: LongArray, mapped: LongArray, score: (LongArray) -> Double,
    ): Double = min(score(mapped), score(projected(source, mapped)))

    private fun quality(a: LongArray, b: LongArray, mapped: LongArray): Double {
        return predictionQuality(a, mapped) { scores(it, b, false).sum() } / min(a.size, b.size)
    }

    // Earliest feasible pairs give maximum one-to-one coverage at one second.
    private fun coverage(mapped: LongArray, b: LongArray): DoubleArray {
        val matches = DoubleArray((mapped.size + BLOCK - 1) / BLOCK)
        var j = 0
        for (i in mapped.indices) {
            val t = mapped[i]
            while (j < b.size && b[j] < t - 1000) j++
            if (j == b.size) break
            if (b[j] <= t + 1000) {
                matches[i / BLOCK]++
                j++
            }
        }
        return matches
    }

    class Proposal(
        val fit: Fit,
        val times: LongArray,
        val confident: Boolean,
        val withheld: LongArray?,
    )

    fun choose(raw: LongArray, a: LongArray, b: LongArray, old: Fit?, alt: Proposal): Fit {
        if (old == null) return alt.fit
        var j = 0
        val baseline =
            LongArray(a.size) { i ->
                while (raw[j] < a[i]) j++
                old.time(a[i], j)
            }
        val score = quality(a, b, baseline)
        val prior = Fit(old.rate, score, old.shifts)
        if (score > STRONG || alt.fit.score <= score) return prior
        val after = coverage(alt.times, b)
        val before = coverage(baseline, b)
        if (after.sum() < before.sum()) return prior
        // A snapped path has seen the reference. Check predictions from the
        // run that omitted every fourth source onset before replacing a fit.
        val evidence = alt.withheld ?: alt.times
        val candidate = scores(evidence, b, true)
        val incumbent = scores(baseline, b, true)
        if (alt.withheld != null && candidate.sum() <= incumbent.sum()) return prior
        return if (gain(candidate, incumbent) > 0 || gain(after, before) > 0) alt.fit else prior
    }

    // Normalize a large common origin only if independent quantiles agree on its direction.
    fun originShift(a: LongArray, b: LongArray): Long {
        val d =
            longArrayOf(b.first() - a.first(), b[b.size / 2] - a[a.size / 2], b.last() - a.last())
        return if (d.all { it > RANGE } || d.all { it < -RANGE }) d.sortedArray()[1] else 0
    }

    private suspend fun hypotheses(
        a: LongArray,
        b: LongArray,
        center: Long,
        blocks: Int,
    ): Pair<List<Line>, Array<out List<Line>>> {
        val context = currentCoroutineContext()
        val n = a.size
        val m = b.size
        fun start(q: Int) = (q.toLong() * n / blocks).toInt()
        // Vote on three training onsets out of four. A two-level smoothing kernel
        // selects a peak, followed by two median refinements.
        val hist = IntArray(BINS + 8)
        val full = IntArray(BINS + 8)
        val scratch = LongArray(n)
        val scaled = LongArray(n)
        val lines = Array(blocks) { ArrayList<Line>() }
        val common = ArrayList<Line>()
        fun peak(h: IntArray): Long {
            var peak = 0
            var best = 0
            var sum = 0
            for (k in 0..5) sum += h[k]
            for (k in 3..BINS + 3) {
                sum += h[k + 3]
                val z = 2 * sum + h[k - 1] + h[k] + h[k + 1]
                if (z > best) {
                    best = z
                    peak = k
                }
                sum -= h[k - 3]
            }
            return center + (peak - 4L) * BIN - RANGE + BIN / 2
        }
        fun refine(l: Int, h: Int, r: Double, d: Long): Line {
            var shift = d
            var strength = 0.0
            repeat(3) { pass ->
                var cnt = 0
                var j =
                    b.binarySearch(scaled[l] + shift - 2 * TOLERANCE).let {
                        if (it < 0) -it - 1 else it
                    }
                strength = 0.0
                for (i in l until h) {
                    if (i % 4 == 3) continue
                    val t = scaled[i] + shift
                    while (j < m && b[j] < t - 2 * TOLERANCE) j++
                    if (j >= m) break
                    while (j + 1 < m && abs(b[j + 1] - t) < abs(b[j] - t)) j++
                    val err = b[j] - t
                    if (abs(err) <= 2 * TOLERANCE) {
                        scratch[cnt++] = err
                        strength += 1 - abs(err) / (2.0 * TOLERANCE)
                        j++
                    }
                }
                if (cnt > 0 && pass < 2) {
                    scratch.sort(0, cnt)
                    shift += scratch[cnt / 2]
                }
            }
            return Line(r, shift, strength)
        }
        for (r in rates) {
            for (i in a.indices) scaled[i] = (a[i] * r).roundToLong()
            full.fill(0)
            var left = 0
            for (q in lines.indices) {
                context.ensureActive()
                hist.fill(0)
                val lo = start(q)
                val hi = start(q + 1)
                for (i in lo until hi) {
                    if (i % 4 == 3) continue
                    val origin = scaled[i] + center - RANGE - 4 * BIN
                    while (left < m && b[left] < origin) left++
                    var j = left
                    while (j < m && b[j] < origin + hist.size * BIN) {
                        hist[((b[j] - origin) / BIN).toInt()]++
                        j++
                    }
                }
                for (k in hist.indices) full[k] += hist[k]
                lines[q].add(refine(lo, hi, r, peak(hist)))
            }
            common.add(refine(0, n, r, peak(full)))
        }
        for (list in lines) {
            list.sortByDescending { it.strength }
            list.subList(LOCAL_LINES, list.size).clear()
        }
        return common to lines
    }

    private suspend fun segment(
        a: LongArray,
        b: LongArray,
        common: List<Line>,
        lines: Array<out List<Line>>,
        global: Line,
    ): Array<Line> {
        val context = currentCoroutineContext()
        val blocks = lines.size
        val n = a.size
        val m = b.size
        fun start(q: Int) = (q.toLong() * n / blocks).toInt()
        // Each observation has the global lines and a sliding set of local lines.
        val width = common.size + 5 * LOCAL_LINES
        val path = ByteArray(width * n)
        var prev = DoubleArray(width)
        var next = DoubleArray(width)
        val sets =
            Array(blocks) { q ->
                ArrayList<Line>(width).apply {
                    addAll(common)
                    for (v in max(0, q - 2)..min(blocks - 1, q + 2)) addAll(lines[v])
                }
            }
        val pos = IntArray(width)
        val last = LongArray(width)
        val now = LongArray(width)
        var before = sets[0]
        for (q in sets.indices) {
            context.ensureActive()
            val cur = sets[q]
            for (k in cur.indices) pos[k] =
                b.binarySearch(cur[k].at(a[start(q)]) - 2 * TOLERANCE).let {
                    if (it < 0) -it - 1 else it
                }
            for (i in start(q) until start(q + 1)) {
                for (k in cur.indices) {
                    val t = cur[k].at(a[i])
                    now[k] = t
                    var best = if (i == 0) 0.0 else -1e20
                    var pick = 0
                    if (i > 0) {
                        val gap = a[i] - a[i - 1]
                        for (j in before.indices) {
                            if (last[j] > t) continue
                            val diff = abs(t - last[j] - gap)
                            val fee =
                                if (cur[k] === before[j]) 0.0
                                else min(switchCost, 1.0 + diff / (2.0 * TOLERANCE))
                            val s = prev[j] - fee
                            if (s > best) {
                                best = s
                                pick = j
                            }
                        }
                    }
                    if (i % 4 != 3) {
                        var j = pos[k]
                        while (j + 1 < m && abs(b[j + 1] - t) < abs(b[j] - t)) j++
                        pos[k] = j
                        if (j < m) best += max(0.0, 1 - abs(b[j] - t) / (2.0 * TOLERANCE))
                    }
                    next[k] = best
                    path[i * width + k] = pick.toByte()
                }
                now.copyInto(last)
                val tmp = prev
                prev = next
                next = tmp
                before = cur
            }
        }
        var k = before.indices.maxBy { prev[it] }
        val model = Array(n) { global }
        for (q in sets.indices.reversed()) for (i in start(q + 1) - 1 downTo start(q)) {
            model[i] = sets[q][k]
            k = path[i * width + k].toInt()
        }
        return model
    }

    // After model selection, move each large cut within the two neighboring runs.
    // Reuse the two lines and include the onsets reserved for validation.
    private fun refineCuts(a: LongArray, b: LongArray, rich: LongArray, model: Array<Line>) {
        val n = a.size
        val m = b.size
        fun proximity(t: Long): Double {
            val j = b.binarySearch(t).let { if (it < 0) -it - 1 else it }
            val d =
                min(
                    if (j < m) abs(b[j] - t) else 2L * TOLERANCE,
                    if (j > 0) abs(b[j - 1] - t) else 2L * TOLERANCE,
                )
            return max(0.0, 1 - d / (2.0 * TOLERANCE))
        }
        var start = 0
        for (i in 1 until n) {
            // A cut moved to the right has already been optimized. Processing
            // its new position again would walk it all the way to the tail.
            if (i <= start) continue
            val l = model[i - 1]
            val r = model[i]
            if (l === r) continue
            if (abs(l.at(a[i]) - r.at(a[i])) > switchCost * 2 * TOLERANCE) {
                var end = i + 1
                while (end < n && model[end] === r && end < i + BLOCK) end++
                val first = maxOf(start + 1, i - BLOCK)
                var delta = 0.0
                var best = Double.NEGATIVE_INFINITY
                var choice = i
                for (j in first until end) {
                    if (
                        j == first ||
                            delta > best ||
                            (delta == best && abs(j - i) < abs(choice - i))
                    ) {
                        if (l.at(a[j - 1]) <= r.at(a[j])) {
                            choice = j
                            best = delta
                        }
                    }
                    delta += proximity(l.at(a[j])) - proximity(r.at(a[j]))
                }
                if (choice < i)
                    for (j in choice until i) {
                        rich[j] = r.at(a[j])
                        model[j] = r
                    }
                if (choice > i)
                    for (j in i until choice) {
                        rich[j] = l.at(a[j])
                        model[j] = l
                    }
                start = choice
            } else start = i
        }
    }

    suspend fun fit(raw: LongArray, a: LongArray, b: LongArray): Proposal? {
        val n = a.size
        val m = b.size
        val center = originShift(a, b)
        if (n == m) {
            val delta = b[0] - a[0]
            if (abs(delta - center) <= RANGE && a.indices.all { b[it] - a[it] == delta })
                return Proposal(Fit(1.0, 1.0, LongArray(raw.size) { delta }), b, true, null)
        }
        val blocks = max(1, n / BLOCK)
        val (common, lines) = hypotheses(a, b, center, blocks)
        val global = common.maxBy { it.strength }
        val model = segment(a, b, common, lines, global)
        val simple = LongArray(n) { global.at(a[it]) }
        val rich = LongArray(n) { model[it].at(a[it]) }

        // Choose the global or segmented model before testing interval alignment.
        val sr = scores(rich, b, true)
        val sg = scores(simple, b, true)
        val gr = scores(rich, b, false).sum() - scores(simple, b, false).sum()
        var candidate =
            if (gr > 0 && (gain(sr, sg) > 0 || (sr.sum() > sg.sum() && gr > switchCost))) rich
            else simple
        var test = if (candidate === rich) sr else sg
        val support = test.sum() * 4 / min(n, m)
        // Compare held-out events to time-shifted controls. On weak evidence,
        // the interval path must predict those events without seeing their starts.
        var withheld: LongArray? = null
        val trusted = supported(candidate, b, test)
        if (support < STRONG && test.size >= 2) {
            val pathOut = warp(a, b, rich, false)
            // Neighbor interpolation measures path regularity, not independent validation.
            val seq = projected(a, pathOut)
            val hold = scores(seq, b, true)
            if (gain(hold, test) > 0) {
                val thin = warp(a, b, rich, true)
                val validation = scores(thin, b, true)
                if (supported(thin, b, validation)) {
                    candidate = pathOut
                    test = validation
                    withheld = thin
                }
            }
        }
        if (!trusted && withheld == null) {
            // Alternating timing jitter can systematically put all withheld
            // cues on one side of the training median. Recheck the same
            // unsnapped prediction at the training radius against equally
            // widened controls. The 300 ms ranking and fast path stay strict.
            val radius = 2 * TOLERANCE
            val wider = scores(candidate, b, true, tolerance = radius)
            if (!supported(candidate, b, wider, radius)) return null
        }
        if (candidate === rich) refineCuts(a, b, rich, model)
        if (candidate.indices.any { it > 0 && candidate[it] < candidate[it - 1] }) return null
        val score = quality(a, b, candidate)
        val local = if (candidate === simple) null else ByteArray(raw.size)
        var p = 0
        val shifts =
            LongArray(raw.size) { i ->
                while (p < a.lastIndex && a[p + 1] <= raw[i]) p++
                val speed = if (local != null) model[p].r else global.r
                if (local != null) local[i] = rates.indexOfFirst { it == speed }.toByte()
                val mapped = candidate[p] + ((raw[i] - a[p]) * speed).roundToLong()
                val bounded = if (p == a.lastIndex) mapped else min(mapped, candidate[p + 1])
                bounded - (raw[i] * global.r).roundToLong()
            }
        val speeds = local?.takeUnless { indices -> indices.all { rates[it.toInt()] == global.r } }
        val fit = Fit(global.r, score, shifts, raw, speeds)
        if (shifts.any { it !in center - 2L * RANGE..center + 2L * RANGE }) return null
        val confident = (trusted || withheld != null) && score > STRONG && test.sum() * 4 > STRONG * min(n, m)
        return Proposal(fit, candidate, confident, withheld)
    }
}
