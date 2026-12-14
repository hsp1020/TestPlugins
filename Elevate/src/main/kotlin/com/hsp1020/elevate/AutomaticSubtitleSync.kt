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
    fun onsets(times: LongArray): LongArray {
        val out = LongArray(times.size)
        var n = 0
        for (t in times) if (n == 0 || t - out[n - 1] >= 300) out[n++] = t
        return out.copyOf(n)
    }


    private data class Candidate(
        val track: ElevateHostAccess.SyncTrack, val tier: Int, val suitability: Double
    )

    // One-to-one onset matching: correlated copies cannot vote independently.
    private fun overlap(a: LongArray, b: LongArray, shift: Long = 0, tolerance: Long = 150): Int {
        var i = 0
        var j = 0
        var count = 0
        while (i < a.size && j < b.size) {
            val delta = a[i] + shift - b[j]
            when {
                delta < -tolerance -> i++
                delta > tolerance -> j++
                else -> { i++; j++; count++ }
            }
        }
        return count
    }

    private fun sameSource(a: LongArray, b: LongArray): Boolean {
        if (a.contentEquals(b)) return true
        if (minOf(a.size, b.size) < maxOf(a.size, b.size) * .90) return false
        val shared = overlap(a, b)
        return shared >= (a.size + b.size - shared) * .90
    }

    private fun agrees(a: LongArray, b: LongArray): Boolean {
        val smaller = minOf(a.size, b.size)
        if (smaller * 3 < maxOf(a.size, b.size)) return false
        for (shift in -1000L..1000L step 200L) {
            if (overlap(a, b, shift, 300) >= smaller * .55) return true
        }
        return false
    }

    suspend fun choose(raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>,
                       trace: (String) -> Unit): Pair<ElevateHostAccess.SyncTrack, Fit>? {
        val target = onsets(raw)
        if (target.size !in 40..10000) {
            trace("reason=target-onsets")
            return null
        }
        val span = (target.last() - target.first()).coerceAtLeast(1L).toDouble()
        if (span < 90_000) {
            trace("reason=target-duration")
            return null
        }
        val context = currentCoroutineContext()
        fun ratio(a: Double, b: Double) = minOf(a, b) / maxOf(a, b).coerceAtLeast(1e-9)
        val ranked = refs.mapNotNull { track ->
            context.ensureActive()
            val a = track.onsets
            if (a.size !in 40..10000) return@mapNotNull null
            val count = ratio(a.size.toDouble(), target.size.toDouble())
            if (count < 1.0 / 3) return@mapNotNull null
            val duration = (a.last() - a.first()).toDouble()
            val density = ratio(a.size / duration, target.size / span)
            // Rank by cheap timing agreement at several plausible anchors,
            // not just zero delay (the selected file may need a large shift).
            val anchors = longArrayOf(0, a.first() - target.first(),
                a[a.size / 2] - target[target.size / 2], a.last() - target.last())
            val timing = anchors.filter { abs(it) <= RANGE }.distinct().maxOf { shift ->
                overlap(target, a, shift, 300)
            }.toDouble() / minOf(a.size, target.size)
            val tier = when {
                track.info.forced -> 2
                duration < 90_000 || a.size < target.size * .55 || a.size / duration < target.size / span * .55 -> 1
                else -> 0
            }
            Candidate(track, tier, .40 * count + .25 * ratio(duration, span) +
                .20 * density + .15 * timing - (if (track.info.sdh) .05 else 0.0))
        }.sortedWith(compareBy<Candidate> { it.tier }.thenByDescending { it.suitability }
            .thenBy { it.track.info.sdh })

        val groups = mutableListOf<Candidate>()
        for (candidate in ranked) {
            context.ensureActive()
            if (groups.any { sameSource(it.track.onsets, candidate.track.onsets) }) {
                trace("track=${candidate.track.id} reason=duplicate-source")
            } else groups += candidate
        }

        val regular = groups.filter { it.tier == 0 }
        // Only reject isolated full-dialogue sources if independent peers agree.
        val confirmed = hashSetOf<Int>()
        for (i in regular.indices) {
            for (j in i + 1 until regular.size) {
                context.ensureActive()
                val a = regular[i].track
                val b = regular[j].track
                if (a.id in confirmed && b.id in confirmed) continue
                if (agrees(a.onsets, b.onsets)) {
                    confirmed.add(a.id)
                    confirmed.add(b.id)
                }
            }
        }
        val rejected = if (regular.size >= 3 && confirmed.size >= 2)
            regular.filter { it.track.id !in confirmed }.mapTo(hashSetOf()) { it.track.id }
        else emptySet()
        rejected.forEach { trace("track=$it reason=reference-outlier") }

        for (tier in 0..2) {
            val candidates = groups.filter { it.tier == tier && it.track.id !in rejected }
            val fits = mutableListOf<Pair<Candidate, Fit>>()
            for ((index, candidate) in candidates.withIndex()) {
                context.ensureActive()
                val track = candidate.track
                val fit = alignPrepared(raw, target, track.onsets) { reason ->
                    trace("track=${track.id} rejected=$reason")
                } ?: continue
                trace("track=${track.id} tier=$tier sdh=${track.info.sdh} score=${fit.score} rate=${fit.rate}")
                fits += candidate to fit
                // Do not bypass conflicting sources merely because one fit is strong.
                // Cheaply confirm the mapped target against every untested source first.
                if (fit.score >= .90 && index < candidates.lastIndex && !track.info.sdh) {
                    val mapped = onsets(LongArray(raw.size) { fit.time(raw[it], it) })
                    if ((index + 1..candidates.lastIndex).all { i ->
                            context.ensureActive()
                            sameSource(mapped, candidates[i].track.onsets)
                        }) break
                }
            }
            if (fits.isEmpty()) continue
            fun quality(pair: Pair<Candidate, Fit>) = pair.second.score -
                (if (pair.first.track.info.sdh) .010 else 0.0)
            val best = fits.maxWithOrNull(compareBy<Pair<Candidate, Fit>> { quality(it) }
                .thenBy { !it.first.track.info.sdh }.thenBy { it.first.suitability }) ?: continue
            if (fits.any { other -> other !== best && quality(other) >= quality(best) - .05 &&
                    raw.indices.any { i -> abs(other.second.time(raw[i], i) - best.second.time(raw[i], i)) > 900 }
                }) {
                trace("reason=conflict")
                return null
            }
            return best.first.track to best.second
        }
        trace("reason=no-match")
        return null
    }

    suspend fun align(raw: LongArray, starts: LongArray, rejected: ((String) -> Unit)? = null): Fit? =
        alignPrepared(raw, onsets(raw), onsets(starts), rejected)

    private suspend fun alignPrepared(raw: LongArray, target: LongArray, reference: LongArray,
                                      rejected: ((String) -> Unit)? = null): Fit? {
        fun reject(reason: String): Fit? {
            rejected?.invoke(reason)
            return null
        }
        if (minOf(target.size, reference.size) * 3 < maxOf(target.size, reference.size)) return reject("count-ratio")
        if (target.size !in 40..10000 || reference.size !in 40..10000 ||
            target.last() - target.first() < 90_000) return reject("onsets-or-duration")
        val bins = IntArray(2 * RANGE / BIN + 3)
        val residuals = LongArray(target.size)
        val scaled = LongArray(target.size)
        val context = currentCoroutineContext()

        // Smooth adjacent bins so a peak on a bin boundary gets one vote per pair.
        fun peak(from: Int, to: Int, center: Long, radius: Int, global: Boolean = false): Long? {
            val count = 2 * radius / BIN + 3
            bins.fill(0, 0, count)
            var left = reference.binarySearch(scaled[from] + center - radius).let { if (it < 0) -it - 1 else it }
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

        // A short pre-title scene can be outvoted by the dialogue after a break.
        val breaks = (1 until target.size).filter { target[it] - target[it - 1] >= 12_000 }
            .sortedByDescending { target[it] - target[it - 1] }.take(12)
        var winner: Fit? = null
        var bestRejected = -1.0
        var rejectedSections = 0
        for (rate in rates) {
            context.ensureActive()
            for (i in target.indices) scaled[i] = (target[i] * rate).roundToLong()
            val delay = peak(0, target.size, 0, RANGE, global = true)
            val hits = if (delay == null) 0 else matches(0, target.size, delay)
            val anchored = delay != null && hits >= maxOf(16, minOf(reference.size, target.size) / 4)
            val candidates = mutableListOf<Long>()
            if (delay != null && anchored) candidates.add(delay + median(hits))
            if (!anchored && breaks.isEmpty()) continue
            val blocks = maxOf(1, target.size / BLOCK)

            // Seek evidence on each side of long silences as well as in regular
            // windows. A silence alone never causes a timing change.
            fun consider(lo: Int, hi: Int, wide: Boolean = false) {
                if (hi - lo < 16 || candidates.size >= 5) return
                val base = candidates.firstOrNull()
                fun probe(center: Long, radius: Int): Boolean {
                    val local = peak(lo, hi, center, radius) ?: return false
                    if (candidates.any { abs(local - it) < 650 }) return true
                    val n = matches(lo, hi, local)
                    if (n < maxOf(10, (hi - lo) / 3)) return false
                    val shift = local + median(n)
                    if (base == null || n >= matches(lo, hi, base) + 5) candidates.add(shift)
                    return true
                }
                if (base != null && probe(base, 120_000)) return
                if (base == null || wide) probe(0, RANGE)
            }
            for (edge in breaks) {
                context.ensureActive()
                val wide = target[edge] - target[edge - 1] >= 45_000
                if (!anchored && !wide) continue
                consider(maxOf(0, edge - BLOCK), edge, wide)
                consider(edge, minOf(target.size, edge + BLOCK), wide)
            }
            if (!anchored && candidates.size < 2) continue
            val shifts = LongArray(target.size) { candidates.first() }
            for (b in 0 until blocks) {
                context.ensureActive()
                consider(maxOf(0, b * target.size / blocks - 24),
                    minOf(target.size, (b + 1) * target.size / blocks + 24))
            }
            if (candidates.size > 1) {
                // Best cumulative onset support for each possible offset. Penalize
                // switching to keep isolated sound effects from creating cuts.
                val count = candidates.size
                val path = ByteArray(target.size * count)
                val scores = IntArray(count)
                val next = IntArray(count)
                for (i in target.indices) {
                    if (i % 256 == 0) context.ensureActive()
                    val gap = if (i == 0) 0L else scaled[i] - scaled[i - 1]
                    val cost = if (gap >= 12_000) 900 else 2100
                    for (k in candidates.indices) {
                        val t = scaled[i] + candidates[k]
                        var best = scores[k]
                        var prev = k
                        for (p in candidates.indices) {
                            if (scores[p] - cost > best && candidates[p] - candidates[k] <= gap) {
                                best = scores[p] - cost
                                prev = p
                            }
                        }
                        val j = reference.binarySearch(t)
                        val pos = if (j >= 0) j else -j - 1
                        val distance = minOf(reference.getOrNull(pos)?.minus(t) ?: 300L,
                            t - (reference.getOrNull(pos - 1) ?: (t - 300)))
                        next[k] = best + (300 - distance).coerceAtLeast(0).toInt()
                        path[i * count + k] = prev.toByte()
                    }
                    next.copyInto(scores)
                }
                var k = scores.indices.maxBy { scores[it] }
                for (i in target.indices.reversed()) {
                    shifts[i] = candidates[k]
                    k = path[i * count + k].toInt()
                }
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
                if (n < 10) { score = 0.0; break }
                for (i in 0 until n) score += 1.0 - abs(residuals[i]) / 750.0
                sections++
                start = end
            }
            score /= minOf(reference.size, target.size)
            if (sections > 5 || score < .46) {
                if (score > bestRejected) {
                    bestRejected = score
                    rejectedSections = sections
                }
                continue
            }
            // Favor unit speed when tiny frame-rate differences are inconclusive.
            if (score <= (winner?.score ?: 0.0) + .025) continue
            winner = Fit(rate, score, shifts)
            if (rate == 1.0 && sections == 1 && score > .83) break
        }
        val fit = winner ?: return reject(when {
            bestRejected < 0 -> "no-anchor"
            rejectedSections > 5 -> "sections=$rejectedSections score=$bestRejected"
            bestRejected == 0.0 -> "insufficient-section-hits"
            else -> "low-score score=$bestRejected"
        })
        var k = 0
        val mapped = LongArray(raw.size) { i ->
            while (k < target.lastIndex && target[k + 1] <= raw[i]) k++
            fit.shifts[k]
        }
        if ((1 until raw.size).any { raw[it] * fit.rate + mapped[it] < raw[it - 1] * fit.rate + mapped[it - 1] }) return reject("time-reversal")
        return Fit(fit.rate, fit.score, mapped)
    }
}
