package com.hsp1020.elevate

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import java.security.MessageDigest
import java.nio.ByteBuffer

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

    // Version the fitting algorithm, not the subtitle URL. Identical cue
    // timestamps and reference tracks fully determine the same fit.
    internal fun cacheKey(raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(8)
        fun add(value: Long) {
            buffer.clear()
            buffer.putLong(value)
            hash.update(buffer.array())
        }
        fun times(values: LongArray) {
            add(values.size.toLong())
            values.forEach(::add)
        }
        add(1L)
        times(raw)
        add(refs.size.toLong())
        for (ref in refs) {
            add(ref.id.toLong())
            add(if (ref.info.sdh) 1 else 0)
            add(if (ref.info.forced) 1 else 0)
            times(ref.starts)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    internal fun encodeFit(track: ElevateHostAccess.SyncTrack, fit: Fit): String =
        listOf(track.id, fit.rate, fit.score, fit.shifts.joinToString(",")).joinToString("\n")

    internal fun decodeFit(body: String, raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>):
        Pair<ElevateHostAccess.SyncTrack, Fit>? {
        val lines = body.split('\n')
        if (lines.size != 4) return null
        val id = lines[0].toIntOrNull() ?: return null
        val ref = refs.singleOrNull { it.id == id } ?: return null
        val rate = lines[1].toDoubleOrNull()?.takeIf { value -> rates.any { it == value } } ?: return null
        val score = lines[2].toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..3.0 } ?: return null
        val parts = lines[3].split(',')
        if (parts.size != raw.size) return null
        val shifts = LongArray(parts.size) { i ->
            parts[i].toLongOrNull()?.takeIf { it in -2L * RANGE..2L * RANGE } ?: return null
        }
        val fit = Fit(rate, score, shifts)
        if ((1 until raw.size).any { fit.time(raw[it], it) < fit.time(raw[it - 1], it - 1) }) return null
        return ref to fit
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
            // Every fit owns its scratch arrays. Keep ranking and early-exit
            // decisions in original candidate order, independent of job completion order.
            val cpu = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val parallelism = (cpu - 1).coerceAtLeast(1).coerceAtMost(candidates.size.coerceAtLeast(1))
            trace("tier=$tier candidates=${candidates.size} cpu=$cpu parallelism=$parallelism")
            coroutineScope {
                // Fixed workers claim the next ranked candidate as soon as
                // their previous calculation completes. No batch barrier.
                val next = AtomicInteger()
                val results = List(candidates.size) { CompletableDeferred<Fit?>() }
                val workers = List(parallelism.coerceAtMost(candidates.size)) {
                    launch(Dispatchers.Default) {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val index = next.getAndIncrement()
                            if (index >= candidates.size) break
                            val track = candidates[index].track
                            val begun = System.nanoTime()
                            trace("track=${track.id} computeStart=true")
                            val fit = alignPrepared(raw, target, track.onsets) { reason ->
                                trace("track=${track.id} rejected=$reason")
                            }
                            trace("track=${track.id} computeMs=${(System.nanoTime() - begun) / 1_000_000}")
                            results[index].complete(fit)
                        }
                    }
                }
                try {
                    // Consume by rank, not completion order: exactly the old
                    // winner/tie-break and confidence rule. On early success
                    // cancel queued and running lower-ranked work cooperatively.
                    for ((index, job) in results.withIndex()) {
                        context.ensureActive()
                        val fit = job.await() ?: continue
                        val candidate = candidates[index]
                        val track = candidate.track
                        trace("track=${track.id} tier=$tier sdh=${track.info.sdh} score=${fit.score} rate=${fit.rate}")
                        fits += candidate to fit
                        if (fit.score >= .90 && index < candidates.lastIndex && !track.info.sdh) {
                            val mapped = onsets(LongArray(raw.size) { fit.time(raw[it], it) })
                            if ((index + 1..candidates.lastIndex).all { i ->
                                    context.ensureActive()
                                    sameSource(mapped, candidates[i].track.onsets)
                                }) break
                        }
                    }
                } finally {
                    workers.forEach { if (!it.isCompleted) it.cancel() }
                }
            }
            if (fits.isEmpty()) continue
            fun quality(pair: Pair<Candidate, Fit>) = pair.second.score -
                (if (pair.first.track.info.sdh) .010 else 0.0)
            val best = fits.maxWithOrNull(compareBy<Pair<Candidate, Fit>> { quality(it) }
                .thenBy { !it.first.track.info.sdh }.thenBy { it.first.suitability }) ?: continue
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
        val bins = IntArray(2 * RANGE / BIN + 15)
        val residuals = LongArray(target.size)
        val scaled = LongArray(target.size)
        val context = currentCoroutineContext()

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
        fun quality(n: Int): Double {
            var error = 0L
            for (i in 0 until n) error += abs(residuals[i])
            return n - error / 750.0
        }
        data class Offset(val shift: Long, val score: Double, val hits: Int)

        // Evaluate every supported histogram bin, not just a dominant peak.
        // A candidate can move by at most 300ms during median refinement and
        // then match within 300ms. Count ALL pairs in that +/-600ms envelope
        // as a conservative upper bound; a real one-to-one score cannot exceed it.
        fun bestOffset(from: Int, to: Int, center: Long, radius: Int, baseline: Double, existing: List<Long> = emptyList()): Offset? {
            if (from >= to) return null
            val length = to - from
            val count = 2 * radius / BIN + 1
            val padding = 7
            val size = count + 2 * padding
            val origin = center - radius - padding * BIN
            bins.fill(0, 0, size)
            var left = reference.binarySearch(scaled[from] + origin).let { if (it < 0) -it - 1 else it }
            for (i in from until to) {
                if (i % 32 == 0) context.ensureActive()
                val low = scaled[i] + origin
                while (left < reference.size && reference[left] < low) left++
                var j = left
                while (j < reference.size && reference[j] < low + size * BIN) {
                    bins[((reference[j++] - low) / BIN).toInt()]++
                }
            }
            // Bucket by the integer score bound, avoiding a sort of thousands of bins.
            val heads = IntArray(length + 1) { -1 }
            val links = IntArray(count)
            var bound = 0
            for (j in padding - 6..padding + 6) bound += bins[j]
            for (i in 0 until count) {
                val j = i + padding
                val cap = minOf(length, bound)
                if (cap > baseline && bins[j - 1] + bins[j] + bins[j + 1] > 0) {
                    links[i] = heads[cap]
                    heads[cap] = i
                }
                if (i + 1 < count) bound += bins[j + 7] - bins[j - 6]
            }
            var best: Offset? = null
            var bestScore = baseline
            for (cap in length downTo 1) {
                if (cap <= bestScore) break
                context.ensureActive()
                var i = heads[cap]
                while (i >= 0 && cap > bestScore) {
                    val shift = center - radius + i * BIN + BIN / 2
                    val n = matches(from, to, shift)
                    if (n > 0) {
                        val score = quality(n)
                        val refined = shift + median(n)
                        val refinedHits = matches(from, to, refined)
                        val refinedScore = quality(refinedHits)
                        val candidate = if (refinedScore >= score) Offset(refined, refinedScore, refinedHits)
                            else Offset(shift, score, n)
                        if (candidate.score > bestScore && existing.none { abs(it - candidate.shift) < 650 }) {
                            best = candidate
                            bestScore = candidate.score
                        }
                    }
                    i = links[i]
                }
            }
            return best
        }

        // A short pre-title scene can be outvoted by the dialogue after a break.
        val breaks = (1 until target.size).filter { target[it] - target[it - 1] >= 12_000 }
            .sortedByDescending { target[it] - target[it - 1] }.take(12)
        var winner: Fit? = null
        for (rate in rates) {
            context.ensureActive()
            for (i in target.indices) scaled[i] = (target[i] * rate).roundToLong()
            val global = bestOffset(0, target.size, 0, RANGE, 0.0)
            val anchored = global != null && global.hits >= maxOf(16, minOf(reference.size, target.size) / 4)
            val candidates = mutableListOf<Long>()
            if (global != null && anchored) candidates.add(global.shift)
            if (!anchored && breaks.isEmpty()) continue
            val blocks = maxOf(1, target.size / BLOCK)

            // Keep one new winner per window, only if it improves actual matches.
            // Existing candidates also compete, so a duplicate cannot fill a slot.
            fun consider(lo: Int, hi: Int, wide: Boolean = false) {
                if (lo >= hi) return
                val base = candidates.firstOrNull()
                var baseline = 0.0
                for (shift in candidates) baseline = maxOf(baseline, quality(matches(lo, hi, shift)))
                if (baseline >= hi - lo) return
                val local = if (base != null) bestOffset(lo, hi, base, 120_000, baseline, candidates) else null
                val best = local ?: if (base == null || wide) bestOffset(lo, hi, 0, RANGE, baseline, candidates) else null
                if (best != null) candidates.add(best.shift)
            }
            for (edge in breaks) {
                context.ensureActive()
                val wide = target[edge] - target[edge - 1] >= 45_000
                if (!anchored && !wide) continue
                consider(maxOf(0, edge - BLOCK), edge, wide)
                consider(edge, minOf(target.size, edge + BLOCK), wide)
            }
            if (!anchored && candidates.size < 2) continue
            for (b in 0 until blocks) {
                context.ensureActive()
                consider(maxOf(0, b * target.size / blocks - 24),
                    minOf(target.size, (b + 1) * target.size / blocks + 24))
            }
            candidates.sort()
            val shifts = LongArray(target.size) { candidates.first() }
            if (candidates.size > 1) {
                // The sorted offsets make every legal predecessor a prefix.
                // Prefix maxima preserve the time-order constraint in O(candidates).
                val count = candidates.size
                val path = IntArray(target.size * count)
                val scores = IntArray(count)
                val next = IntArray(count)
                val prefix = IntArray(count)
                for (i in target.indices) {
                    if (i % 256 == 0) context.ensureActive()
                    val gap = if (i == 0) 0L else scaled[i] - scaled[i - 1]
                    val cost = if (gap >= 12_000) 0 else 2100
                    var top = 0
                    for (k in candidates.indices) {
                        if (scores[k] > scores[top]) top = k
                        prefix[k] = top
                    }
                    var end = 0
                    for (k in candidates.indices) {
                        val t = scaled[i] + candidates[k]
                        var best = scores[k]
                        var prev = k
                        while (end + 1 < count && candidates[end + 1] - candidates[k] <= gap) end++
                        val p = prefix[end]
                        if (scores[p] - cost > best) {
                            best = scores[p] - cost
                            prev = p
                        }
                        val j = reference.binarySearch(t)
                        val pos = if (j >= 0) j else -j - 1
                        val distance = minOf(reference.getOrNull(pos)?.minus(t) ?: 300L,
                            t - (reference.getOrNull(pos - 1) ?: (t - 300)))
                        next[k] = best + (300 - distance).coerceAtLeast(0).toInt()
                        path[i * count + k] = prev
                    }
                    next.copyInto(scores)
                }
                var k = scores.indices.maxBy { scores[it] }
                for (i in target.indices.reversed()) {
                    shifts[i] = candidates[k]
                    k = path[i * count + k]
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
                for (i in 0 until n) score += 1.0 - abs(residuals[i]) / 750.0
                sections++
                start = end
            }
            score /= minOf(reference.size, target.size)
            // Favor unit speed when tiny frame-rate differences are inconclusive.
            if (winner != null && score <= winner.score + .025) continue
            winner = Fit(rate, score, shifts)
            if (rate == 1.0 && sections == 1 && score > .83) break
        }
        val fit = winner ?: return reject("no-anchor")
        var k = 0
        val mapped = LongArray(raw.size) { i ->
            while (k < target.lastIndex && target[k + 1] <= raw[i]) k++
            fit.shifts[k]
        }
        if ((1 until raw.size).any { raw[it] * fit.rate + mapped[it] < raw[it - 1] * fit.rate + mapped[it - 1] }) return reject("time-reversal")
        return Fit(fit.rate, fit.score, mapped)
    }
}
