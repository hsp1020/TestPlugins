package com.hsp1020.elevate

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.security.MessageDigest
import java.nio.ByteBuffer

/** Match dialogue onsets only. A split or merged line can skip either side without
 * changing the alignment of subsequent lines. Times are always source milliseconds. */
internal object AutomaticSubtitleSync {
    const val MAX_CUES = 25_000
    // Only the bounded solver handles inputs outside the original search budget.
    private const val LEGACY_LIMIT = 10_000
    internal val rates = doubleArrayOf(1.0, 1.001, 1 / 1.001, 25 / 24.0, 24 / 25.0,
        25 * 1.001 / 24, 24 / (25 * 1.001))
    internal const val BIN = 100
    internal const val RANGE = 600_000
    internal const val BLOCK = 50

    class Fit(
        val rate: Double, val score: Double, val shifts: LongArray,
        private val starts: LongArray? = null, val localRates: ByteArray? = null
    ) {
        // Anchor both endpoints to the same cue. Interpolating end times across
        // an edit would leave the preceding subtitle visible through the cut.
        fun time(t: Long, index: Int): Long {
            val local = localRates ?: return (t * rate).roundToLong() + shifts[index]
            val start = starts!![index]
            return (start * rate).roundToLong() + shifts[index] +
                ((t - start) * rates[local[index].toInt()]).roundToLong()
        }

        fun offsetAt(position: Long, index: Int): Long {
            val local = localRates ?: return ((position - shifts[index]) / rate - position).roundToLong()
            val start = starts!![index]
            return start - position +
                ((position - time(start, index)) / rates[local[index].toInt()]).roundToLong()
        }

        fun alreadyAligned() = rate == 1.0 && localRates == null && shifts.all { abs(it) < 250 }
    }

    // Version 1 is also persisted as ManualSubtitleSync.Saved.reference.
    // Freeze its exact byte stream independently of automatic fit revisions.
    fun referenceKey(raw: LongArray, track: ElevateHostAccess.SyncTrack) =
        fingerprint(1L, raw, listOf(track))

    fun cacheKey(raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>) =
        fingerprint(3L, raw, refs)

    private fun fingerprint(version: Long, raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>): String {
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
        add(version)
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
        buildString {
            append(track.id).append('\n').append(fit.rate).append('\n').append(fit.score).append('\n')
            fit.shifts.joinTo(this, ",")
            // One digit per cue, indexing the seven supported rates.
            fit.localRates?.let { indices ->
                append('\n')
                for (index in indices) append(index.toInt())
            }
        }

    internal fun decodeFit(body: String, raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>):
        Pair<ElevateHostAccess.SyncTrack, Fit>? {
        if (raw.size !in 40..MAX_CUES) return null
        val lines = body.split('\n', limit = 6)
        if (lines.size !in 4..5) return null
        val id = lines[0].toIntOrNull() ?: return null
        val ref = refs.singleOrNull { it.id == id } ?: return null
        if (ref.starts.size !in 40..MAX_CUES) return null
        val target = onsets(raw)
        if (!eligible(target, ref.onsets)) return null
        val rate = lines[1].toDoubleOrNull()?.takeIf { value -> rates.any { it == value } } ?: return null
        val score = lines[2].toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 } ?: return null
        val parts = lines[3].split(',', limit = raw.size + 1)
        if (parts.size != raw.size) return null
        val center = SubtitleAlignment.originShift(target, ref.onsets)
        val shifts = LongArray(raw.size) { i ->
            parts[i].toLongOrNull()?.takeIf { it in center - 2L * RANGE..center + 2L * RANGE } ?: return null
        }
        val local = lines.getOrNull(4)?.let { digits ->
            if (digits.length != raw.size) return null
            ByteArray(digits.length) { i ->
                val index = digits[i] - '0'
                if (index !in rates.indices) return null
                index.toByte()
            }
        }
        val fit = Fit(rate, score, shifts, raw, local)
        if ((1 until raw.size).any { fit.time(raw[it], it) < fit.time(raw[it - 1], it - 1) }) return null
        return ref to fit
    }

    // Never alter the embedded reference fingerprint or the manual reference
    // format. Voice references use separate versioned inputs in the same cache.
    fun audioReferenceKey(starts: LongArray, ends: LongArray, profile: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("audio-reference-v1:".toByteArray())
        hash.update(profile.toByteArray())
        val buffer = ByteBuffer.allocate(16)
        for(i in starts.indices){
            buffer.clear();buffer.putLong(starts[i]).putLong(ends[i]);hash.update(buffer.array())
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun encodeAudioFit(fit: Fit): String =
        listOf("audio-v1",fit.rate.toString(),fit.score.toString(),fit.shifts.joinToString(",")).joinToString("\n")

    fun decodeAudioFit(body: String, starts: LongArray, ends: LongArray): Fit? {
        val parts=body.split('\n',limit=5)
        if(parts.size!=4||parts[0]!="audio-v1"||starts.size!=ends.size||starts.size !in 10..2048)return null
        val rate=parts[1].toDoubleOrNull()?.takeIf{r->rates.any{it==r}}?:return null
        val score=parts[2].toDoubleOrNull()?.takeIf{it.isFinite()&&it in 0.0..1.0}?:return null
        val values=parts[3].split(',',limit=starts.size+1)
        if(values.size!=starts.size)return null
        val shifts=LongArray(values.size){values[it].toLongOrNull()?.takeIf{v->v in -120000L..120000L}?:return null}
        val fit=Fit(rate,score,shifts)
        var previous=-1L
        for(i in starts.indices){
            val start=fit.time(starts[i],i);val end=fit.time(ends[i],i)
            if(start<0||start<previous||end<=start)return null
            previous=start
        }
        return fit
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

    suspend fun choose(raw: LongArray, refs: List<ElevateHostAccess.SyncTrack>): Pair<ElevateHostAccess.SyncTrack, Fit>? {
        if (raw.size !in 40..MAX_CUES) return null
        val target = onsets(raw)
        if (target.size !in 40..MAX_CUES) {
            return null
        }
        val span = (target.last() - target.first()).coerceAtLeast(1L).toDouble()
        if (span < 90_000) {
            return null
        }
        val context = currentCoroutineContext()
        fun ratio(a: Double, b: Double) = minOf(a, b) / maxOf(a, b).coerceAtLeast(1e-9)
        val ranked = refs.mapNotNull { track ->
            context.ensureActive()
            if (track.starts.size !in 40..MAX_CUES) return@mapNotNull null
            val a = track.onsets
            if (a.size !in 40..MAX_CUES) return@mapNotNull null
            val count = ratio(a.size.toDouble(), target.size.toDouble())
            if (count < 1.0 / 3) return@mapNotNull null
            val duration = (a.last() - a.first()).toDouble()
            val density = ratio(a.size / duration, target.size / span)
            // Rank by cheap timing agreement at several plausible anchors,
            // not just zero delay (the selected file may need a large shift).
            val anchors = longArrayOf(0, a.first() - target.first(),
                a[a.size / 2] - target[target.size / 2], a.last() - target.last())
            val timing = anchors.distinct().maxOf { shift ->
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
            .thenBy { it.track.info.sdh }.thenBy { it.track.id })

        val groups = mutableListOf<Candidate>()
        for (candidate in ranked) {
            context.ensureActive()
            if (!groups.any { sameSource(it.track.onsets, candidate.track.onsets) }) groups += candidate
        }

        val regular = groups.filter { it.tier == 0 }
        // Agreement can break a tie, but two similar tracks can be from
        // the same wrong cut. Never discard a source before scoring it.
        val confirmed = hashSetOf<Int>()
        if (regular.size >= 3) for (i in regular.indices) {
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

        for (tier in 0..2) {
            val candidates = groups.filter { it.tier == tier }
            if (candidates.isEmpty()) continue
            var winner: Pair<Candidate, Fit>? = null
            fun quality(pair: Pair<Candidate, Fit>) = pair.second.score -
                (if (pair.first.track.info.sdh) .010 else 0.0)
            val order = compareBy<Pair<Candidate, Fit>> { quality(it) }
                .thenBy { !it.first.track.info.sdh }
                .thenBy { it.first.track.id in confirmed }
                .thenBy { it.first.suitability }
            // Every fit owns its scratch arrays. Keep ranking and early-exit
            // decisions in original candidate order, independent of job completion order.
            val cpu = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            // Keep only a bounded window of completed results. Long tracks
            // run serially so concurrent traceback buffers stay bounded too.
            val large = raw.size > LEGACY_LIMIT || candidates.any { it.track.starts.size > LEGACY_LIMIT }
            val parallelism = if (large) 1 else (cpu - 1).coerceIn(1, 2)
            coroutineScope {
                fun start(index: Int) = async(Dispatchers.Default) {
                    alignPrepared(raw, target, candidates[index].track.onsets)
                }
                val pending = ArrayDeque<Deferred<Fit?>>()
                repeat(minOf(parallelism, candidates.size)) { pending.addLast(start(it)) }
                try {
                    for ((index, candidate) in candidates.withIndex()) {
                        context.ensureActive()
                        val fit = pending.removeFirst().await()
                        if (fit != null) {
                            val result = candidate to fit
                            val current = winner
                            if (current == null || order.compare(result, current) > 0) winner = result
                            // A later confirmed track can still win a perfect tie.
                            if (fit.score == 1.0 && !candidate.track.info.sdh &&
                                (confirmed.isEmpty() || candidate.track.id in confirmed)) break
                        }
                        val next = index + parallelism
                        if (next < candidates.size) pending.addLast(start(next))
                    }
                } finally {
                    for (job in pending) job.cancel()
                }
            }
            val best = winner ?: continue
            return best.first.track to best.second
        }
        return null
    }

    private fun eligible(target: LongArray, reference: LongArray): Boolean =
        target.size in 40..MAX_CUES && reference.size in 40..MAX_CUES &&
            minOf(target.size, reference.size) * 3 >= maxOf(target.size, reference.size) &&
            target.last() - target.first() >= 90_000

    suspend fun align(raw: LongArray, starts: LongArray, rejected: ((String) -> Unit)? = null): Fit? =
        if (raw.size > MAX_CUES || starts.size > MAX_CUES) null
        else alignPrepared(raw, onsets(raw), onsets(starts), rejected)

    private suspend fun alignPrepared(raw: LongArray, target: LongArray, reference: LongArray,
                                      rejected: ((String) -> Unit)? = null): Fit? {
        fun reject(reason: String): Fit? {
            rejected?.invoke(reason)
            return null
        }
        if (!eligible(target, reference)) return reject("onsets-or-duration")
        val proposal = SubtitleAlignment.fit(raw, target, reference)
            ?: return reject("insufficient-timing-evidence")
        // The legacy solver refines a supported pair. Its in-sample score
        // cannot establish that two unrelated tracks belong together.
        if (proposal.confident || maxOf(target.size, reference.size) > LEGACY_LIMIT)
            return proposal.fit
        val prior = legacy(raw, target, reference)
        return SubtitleAlignment.choose(raw, target, reference, prior, proposal)
    }

    private suspend fun legacy(raw: LongArray, target: LongArray, reference: LongArray): Fit? {
        val bins = IntArray(2 * RANGE / BIN + 15)
        // Reuse histogram links across rates and windows. Only the heads
        // need clearing, since each reachable link is written before use.
        val heads = IntArray(target.size + 1)
        val links = IntArray(2 * RANGE / BIN + 1)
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
        val frequencies = IntArray(601)
        fun median(n: Int): Long {
            // Residuals are integral milliseconds in [-300, 300].
            if (n < frequencies.size) {
                residuals.sort(0, n)
                return residuals[n / 2]
            }
            frequencies.fill(0)
            for (i in 0 until n) frequencies[residuals[i].toInt() + 300]++
            var rank = n / 2
            for (i in frequencies.indices) {
                rank -= frequencies[i]
                if (rank < 0) return i - 300L
            }
            error("Missing median")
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
        fun bestOffset(from: Int, to: Int, center: Long, radius: Int, baseline: Double, existing: List<Long> = emptyList(),
                       requiredHits: Int = 0): Offset? {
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
            // Every actual match lies in a single inclusive 600 ms interval
            // of pair differences, even after refinement. If no such window
            // could anchor this rate, its global winner would be discarded.
            if (requiredHits > 0) {
                val width = 600 / BIN + 1
                var hits = 0
                for (i in 0 until size) {
                    hits += bins[i]
                    if (i >= width) hits -= bins[i - width]
                    if (hits >= requiredHits) break
                }
                if (hits < requiredHits) return null
            }
            // Bucket by the integer score bound, avoiding a sort of thousands of bins.
            heads.fill(-1, 0, length + 1)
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
                    context.ensureActive()
                    val shift = center - radius + i * BIN + BIN / 2
                    val n = matches(from, to, shift)
                    if (n > 0) {
                        val score = quality(n)
                        val refined = shift + median(n)
                        val refinedHits = matches(from, to, refined)
                        val refinedScore = quality(refinedHits)
                        val candidateScore = maxOf(refinedScore, score)
                        if (candidateScore > bestScore) {
                            val useRefined = refinedScore >= score
                            val candidateShift = if (useRefined) refined else shift
                            if (existing.none { abs(it - candidateShift) < 650 }) {
                                best = Offset(candidateShift, candidateScore, if (useRefined) refinedHits else n)
                                bestScore = candidateScore
                            }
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
            val required = maxOf(16, minOf(reference.size, target.size) / 4)
            val global = bestOffset(0, target.size, 0, RANGE, 0.0, requiredHits = required)
            val anchored = global != null && global.hits >= required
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
                // One global, at most 24 break neighbors and 200 blocks.
                check(count <= 256)
                val path = ByteArray(target.size * count)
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
                        path[i * count + k] = prev.toByte()
                    }
                    next.copyInto(scores)
                }
                var k = scores.indices.maxBy { scores[it] }
                for (i in target.indices.reversed()) {
                    shifts[i] = candidates[k]
                    k = path[i * count + k].toInt() and 255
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
