package com.hsp1020.elevate

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.Dispatcher
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/** Random access only. Never consume a full response from a server ignoring Range. */
internal class MatroskaText(
    private val cached: ((List<LongRange>) -> List<ByteArray?>)? = null,
    private val stream: (suspend (List<LongRange>, suspend (Int, ByteArray) -> Unit) -> Unit)? = null,
    private val read: suspend (List<LongRange>) -> List<ByteArray>
) {
    companion object {
        private const val MAX = 4 * 1024 * 1024
        private const val PARALLEL = 48
        private const val MERGE_GAP = 32 * 1024L
        private const val MERGE_MAX = 128 * 1024
        private const val GAP_BUDGET = 1024 * 1024L
        private val levels = intArrayOf(16, 24, 32, 48)
        private const val TAG = "ElevateMkvSub"
        private fun now() = System.nanoTime() / 1_000_000L

        // Origin-scoped, process-wide and bounded. Successful samples expire
        // independently of source/episode changes; pressure entries cannot be
        // overwritten by another reader finishing a successful measurement.
        private data class RangeProfile(val limit: Int, val expires: Long, val blockedAt: Int? = null)
        private val profiles = object : LinkedHashMap<String, RangeProfile>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RangeProfile>?) =
                size > 64
        }

        private fun profile(origin: String): RangeProfile? = synchronized(profiles) {
            profiles[origin]?.takeIf { it.expires > now() }.also {
                if (it == null) profiles.remove(origin)
            }
        }

        private fun remember(origin: String, limit: Int): RangeProfile = synchronized(profiles) {
            val existing = profile(origin)
            if (existing?.blockedAt != null) existing
            else RangeProfile(limit, now() + 10 * 60_000L).also { profiles[origin] = it }
        }

        private fun rememberPressure(origin: String, failed: Int, safe: Int): RangeProfile =
            synchronized(profiles) {
                val existing = profile(origin)
                val limit = minOf(safe, existing?.limit ?: safe)
                val blocked = minOf(failed, existing?.blockedAt ?: failed)
                RangeProfile(limit, now() + 30 * 60_000L, blocked).also { profiles[origin] = it }
            }

        private fun lowerLimit(limit: Int): Int =
            levels.lastOrNull { it < limit } ?: maxOf(4, limit / 2)

        // Keep the host connection pool, headers, cookies and interceptors, but not its busy dispatcher.
        fun rangeClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .dispatcher(Dispatcher().apply {
                maxRequests = PARALLEL
                maxRequestsPerHost = PARALLEL
            })
            .callTimeout(20L, TimeUnit.SECONDS)
            .apply {
                interceptors().add(0, okhttp3.Interceptor { chain ->
                    chain.request().tag(RangeTiming::class.java)?.let { it.started = now() }
                    chain.proceed(chain.request())
                })
            }.build()

        private class RangeTiming(val queued: Long = now()) {
            @Volatile var started = 0L
        }
        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
        private val tags = Regex("""\{\\[^}]*\}""")
        private val clock = "%02d:%02d:%02d,%03d"
        private fun stamp(ms: Long) = String.format(Locale.ROOT, clock, ms / 3600000,
            ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

        fun local(channel: FileChannel) = MatroskaText { ranges ->
            ranges.map { range ->
                currentCoroutineContext().ensureActive()
                val length = minOf(range.last + 1, channel.size()) - range.first
                require(length in 1L..MAX.toLong())
                val buf = ByteBuffer.allocate(length.toInt())
                while (buf.hasRemaining()) check(channel.read(buf, range.first + buf.position()) > 0)
                buf.array()
            }
        }

        fun remote(client: OkHttpClient, request: Request,
                   cached: (List<LongRange>) -> List<ByteArray?>): MatroskaText {
            val source = HttpRanges(client, request, cached)
            return MatroskaText(cached, source::stream) { ranges ->
                // Follow-up headers and tails use the same client/worker budget.
                ranges.map { source.single(it) }
            }
        }
    }

    private class HttpRanges(val client: OkHttpClient, val request: Request,
                             val cached: (List<LongRange>) -> List<ByteArray?>) {
        private var size = Long.MAX_VALUE
        @Volatile private var batch = 0
        private var parallel = 16
        private data class Attempt(val generation: Long, val limit: Int)
        private val controlLock = Any()
        @Volatile private var control = Attempt(0L, 1)
        private var pendingPressure: Attempt? = null

        private fun resetControl(limit: Int) = synchronized(controlLock) {
            control = Attempt(control.generation + 1, limit)
            pendingPressure = null
        }

        // Promotions retain the generation. Only a backoff invalidates errors
        // from earlier requests, including those still draining at a higher limit.
        private fun setLimit(limit: Int) = synchronized(controlLock) {
            control = control.copy(limit = limit)
        }

        private fun recordPressure(attempt: Attempt): String = synchronized(controlLock) {
            when {
                attempt.generation != control.generation -> "stale"
                attempt.limit == 1 -> "probe"
                pendingPressure != null -> {
                    if (attempt.limit < checkNotNull(pendingPressure).limit) pendingPressure = attempt
                    "coalesced"
                }
                else -> {
                    pendingPressure = attempt
                    "accepted"
                }
            }
        }

        private data class Backoff(val previous: Attempt, val failed: Attempt, val saved: RangeProfile)

        private fun takeBackoff(safe: Int, slow: Attempt? = null): Backoff? =
            synchronized(controlLock) {
                val previous = control
                val failed = listOfNotNull(pendingPressure, slow)
                    .filter { it.generation == previous.generation && it.limit > 1 }
                    .minByOrNull { it.limit } ?: return@synchronized null
                val saved = rememberPressure(origin, failed.limit,
                    minOf(safe, previous.limit, lowerLimit(failed.limit)))
                pendingPressure = null
                control = Attempt(previous.generation + 1, saved.limit)
                Backoff(previous, failed, saved)
            }

        private fun logBackoff(backoff: Backoff, reason: String) {
            val saved = backoff.saved
            android.util.Log.i(TAG, "RANGE_PARALLEL_BACKOFF source=$sourceId from=${backoff.previous.limit} limit=${saved.limit} failedAt=${backoff.failed.limit} generation=${backoff.failed.generation} reason=$reason")
            android.util.Log.i(TAG, "RANGE_PROFILE_PRESSURE source=$sourceId origin=$originId limit=${saved.limit} blockedAt=${saved.blockedAt} ttlMs=${saved.expires - now()}")
        }
        private val cooldown = AtomicLong()
        private val retryGate = Semaphore(4)
        private var validator: String? = null
        private val identity = Any()
        private val sourceId = request.url.toString().hashCode()
        private val origin = request.url.let { "${it.scheme}://${it.host}:${it.port}" }
        private val originId = origin.hashCode()
        private data class Reply(val data: List<ByteArray>, val queueMs: Long, val totalMs: Long)
        private fun sizeNow() = synchronized(identity) { size }
        private fun clamp(range: LongRange): LongRange {
            val end = sizeNow()
            require(range.first >= 0 && range.first < end) { "range-outside-file" }
            return range.first..minOf(range.last, end - 1)
        }

        private data class Span(var range: LongRange, val indices: MutableList<Int>)
        private data class Work(val spans: List<Span>)
        private data class Done(val cues: Int, val elapsed: Long, val network: Boolean, val level: Int, val attempt: Attempt)
        private val calls = AtomicInteger()
        private val bytes = AtomicLong()
        private val maxCall = AtomicLong()
        private val maxQueue = AtomicLong()

        private fun recordMax(counter: AtomicLong, value: Long) {
            var previous = counter.get()
            while (value > previous && !counter.compareAndSet(previous, value)) previous = counter.get()
        }

        private class Busy(val status: Int, val retryMs: Long) : IOException("http-$status")

        private suspend fun waitCooldown() {
            while (true) {
                val remaining = cooldown.get() - now()
                if (remaining <= 0) return
                delay(remaining)
            }
        }

        private suspend fun measured(group: List<LongRange>): Reply {
            var submitted = control
            suspend fun attempt(): Reply {
                waitCooldown()
                currentCoroutineContext().ensureActive()
                // Capture after cooldown and retry-gate acquisition, immediately
                // before enqueue. A retry is a new attempt, not an old response.
                submitted = control
                calls.incrementAndGet()
                val reply = get(group.map(::clamp))
                bytes.addAndGet(reply.data.sumOf { it.size }.toLong())
                recordMax(maxCall, reply.totalMs)
                recordMax(maxQueue, reply.queueMs)
                return reply
            }
            var retry = false
            while (true) {
                try {
                    return if (retry) retryGate.withPermit { attempt() } else attempt()
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    val wait = when (e) {
                        is Busy -> e.retryMs
                        is java.io.InterruptedIOException -> 1000L
                        else -> throw e
                    }
                    val disposition = recordPressure(submitted)
                    android.util.Log.w(TAG, "RANGE_PRESSURE source=$sourceId reason=${if (e is Busy) e.status.toString() else e.javaClass.simpleName} retry=$retry waitMs=$wait limit=${submitted.limit} generation=${submitted.generation} disposition=$disposition")
                    // Retry at most once; a long Retry-After must not be shortened.
                    if (retry || wait > 10000L) throw e
                    recordMax(cooldown, now() + wait.coerceAtLeast(1000L))
                    retry = true
                }
            }
        }

        suspend fun single(range: LongRange): ByteArray =
            cached(listOf(range)).firstOrNull() ?: measured(listOf(range)).data.single()

        private fun plan(ranges: List<LongRange>, indices: List<Int>, gap: Long): List<Span> {
            val spans = ArrayList<Span>()
            var overread = 0L
            for (i in indices.sortedBy { ranges[it].first }) {
                val range = ranges[i]
                val previous = spans.lastOrNull()
                val distance = if (previous == null) Long.MAX_VALUE
                    else (range.first - previous.range.last - 1).coerceAtLeast(0L)
                if (previous != null && distance <= gap &&
                    overread + distance <= GAP_BUDGET &&
                    maxOf(previous.range.last, range.last) - previous.range.first < MERGE_MAX) {
                    overread += distance
                    previous.range = previous.range.first..maxOf(previous.range.last, range.last)
                    previous.indices.add(i)
                } else spans.add(Span(range, mutableListOf(i)))
            }
            android.util.Log.i(TAG, "RANGE_MERGE source=$sourceId input=${indices.size} output=${spans.size} gap=$gap overread=$overread")
            return spans
        }

        // A completed block can immediately read its own header/tail before returning
        // its worker slot. No global 64-cue barrier or separate header phase.
        suspend fun stream(ranges: List<LongRange>, consume: suspend (Int, ByteArray) -> Unit): Unit = coroutineScope {
            val started = now()
            val beforeCalls = calls.get()
            val beforeBytes = bytes.get()
            resetControl(1)
            maxCall.set(0)
            maxQueue.set(0)
            val hits = cached(ranges)
            val missing = ranges.indices.filter { hits[it] == null }
            val prior = if (missing.isNotEmpty()) profile(origin) else null
            parallel = prior?.limit ?: 16
            if (prior != null) android.util.Log.i(TAG,
                "RANGE_PROFILE_HIT source=$sourceId origin=$originId limit=$parallel blockedAt=${prior.blockedAt} ttlMs=${prior.expires - now()}")
            var limit = parallel
            var mergedCount = 0
            var completed = 0
            suspend fun deliver(span: Span, data: ByteArray) {
                for (i in span.indices) {
                    val range = ranges[i]
                    val start = (range.first - span.range.first).toInt()
                    val end = minOf(data.size.toLong(), range.last - span.range.first + 1).toInt()
                    check(start < end)
                    consume(i, data.copyOfRange(start, end))
                }
            }
            val work = ArrayList<Work>()
            val probes = ArrayList<Pair<Span, ByteArray>>()
            try {
                var remaining = missing
                // Determine multipart support once, using actual required ranges, not
                // an extra test request on every batch.
                if (batch == 0 && missing.isNotEmpty()) {
                    var probeCount = minOf(8, missing.size)
                    var reduced = false
                    while (true) {
                        val probe = plan(ranges, missing.take(probeCount), 0)
                        try {
                            val reply = measured(probe.map { it.range })
                            probe.zip(reply.data).forEach { probes.add(it) }
                            remaining = missing.drop(probeCount)
                            mergedCount += probe.size
                            batch = if (probe.size > 1) {
                                if (reduced) probe.size else 32
                            } else 1
                            break
                        } catch (e: UnsupportedBatch) {
                            if (probe.size == 1) throw e
                            reduced = true
                            val next = if (e.singleOnly) 1 else Integer.highestOneBit(probe.size - 1)
                            android.util.Log.i(TAG, "RANGE_MODE source=$sourceId requested=${probe.size} next=$next reason=${e.reason}")
                            if (next == 1) {
                                batch = 1
                                break
                            }
                            probeCount = next
                        }
                    }
                }
                val spans = plan(ranges, remaining, MERGE_GAP)
                mergedCount += spans.size
                var group = ArrayList<Span>()
                var groupBytes = 0L
                for (span in spans) {
                    val length = span.range.last - span.range.first + 1
                    if (group.isNotEmpty() && (group.size >= maxOf(1, batch) || groupBytes + length > MAX)) {
                        work.add(Work(group))
                        group = ArrayList()
                        groupBytes = 0
                    }
                    group.add(span)
                    groupBytes += length
                }
                if (group.isNotEmpty()) work.add(Work(group))

                // Cache hits and the probe result also join the pipeline. Each job
                // holds at most a bounded merged response; follow-ups don't spawn
                // another independent pool or wait for a global batch.
                val jobs = ArrayList<suspend () -> Int>()
                for (i in ranges.indices) if (hits[i] != null) jobs.add {
                    consume(i, checkNotNull(hits[i]))
                    1
                }
                for ((span, data) in probes) jobs.add {
                    deliver(span, data)
                    span.indices.size
                }
                suspend fun readWork(spans: List<Span>) {
                    val allowed = maxOf(1, batch)
                    if (spans.size > allowed) {
                        for (part in spans.chunked(allowed)) readWork(part)
                        return
                    }
                    val reply = try {
                        measured(spans.map { it.range })
                    } catch (e: UnsupportedBatch) {
                        if (spans.size == 1) throw e
                        val next = synchronized(identity) {
                            batch = minOf(batch, if (e.singleOnly) 1 else Integer.highestOneBit(spans.size - 1))
                            maxOf(1, batch)
                        }
                        android.util.Log.i(TAG, "RANGE_MODE source=$sourceId requested=${spans.size} next=$next reason=${e.reason}")
                        for (part in spans.chunked(next)) readWork(part)
                        return
                    }
                    for ((i, span) in spans.withIndex()) deliver(span, reply.data[i])
                }
                val networkStart = jobs.size
                for (item in work) jobs.add {
                    readWork(item.spans)
                    item.spans.sumOf { it.indices.size }
                }
                val results = Channel<Done>(PARALLEL)
                var next = 0
                var active = 0
                limit = if (batch > 1) 4 else parallel
                resetControl(limit)
                var phase = levels.indexOf(limit).coerceAtLeast(0)
                var bestLimit = parallel
                var bestRate = 0.0
                var sampled = 0
                var launched = 0
                var sampleStart = 0L
                // Measure network work only; neither cache hits nor the probe are
                // representative. Never add requests just to finish a benchmark.
                var compare = batch == 1 && prior == null && work.size >= maxOf(64, limit)
                fun choose(reason: String) {
                    limit = bestLimit
                    parallel = bestLimit
                    setLimit(limit)
                    compare = false
                    android.util.Log.i(TAG, "RANGE_PARALLEL_CHOSEN source=$sourceId limit=$limit jobsPerSec=$bestRate reason=$reason")
                }
                fun backoff(reason: String, slow: Attempt? = null): Boolean {
                    val change = takeBackoff(parallel, slow) ?: return false
                    limit = change.saved.limit
                    parallel = limit
                    bestLimit = parallel
                    compare = false
                    logBackoff(change, reason)
                    return true
                }
                fun launchNext() {
                    val network = next >= networkStart
                    val job = jobs[next++]
                    val level = if (network && compare) limit else 0
                    if (level != 0) {
                        if (sampleStart == 0L) sampleStart = now()
                        launched++
                    }
                    val launchedAt = control
                    active++
                    launch {
                        val t = now()
                        results.send(Done(job(), now() - t, network, level, launchedAt))
                    }
                }
                while (completed < ranges.size) {
                    if (batch == 1) backoff("http-or-timeout")
                    while (active < limit && next < jobs.size) launchNext()
                    check(active > 0)
                    val done = results.receive()
                    active--
                    completed += done.cues
                    if (batch == 1) {
                        if (backoff("http-or-timeout")) continue
                        if (limit < parallel) {
                            limit = parallel
                            setLimit(limit)
                        }
                        if (done.network && done.elapsed >= 10000 && limit > 16 &&
                            backoff("slow-${done.elapsed}ms", done.attempt)) continue
                    }
                    if (compare && done.network && done.level == limit) {
                        sampled++
                        val minimum = maxOf(32, limit / 2)
                        // Require at least one full launch window and enough actual
                        // completions; overlapping earlier work is not counted.
                        if (launched >= limit && sampled >= minimum) {
                            val elapsed = (now() - sampleStart).coerceAtLeast(1)
                            val rate = sampled * 1000.0 / elapsed
                            android.util.Log.i(TAG, "RANGE_PARALLEL_SAMPLE source=$sourceId limit=$limit jobs=$sampled launched=$launched ms=$elapsed jobsPerSec=$rate")
                            val previousBest = bestRate
                            if (rate > bestRate) {
                                bestRate = rate
                                bestLimit = limit
                                parallel = limit
                            }
                            if (phase == levels.lastIndex) choose("ceiling")
                            else if (previousBest > 0 && rate < previousBest * 0.95) choose("throughput-decreased")
                            else if (jobs.size - next < levels[phase + 1]) choose("insufficient-remaining")
                            else {
                                phase++
                                limit = levels[phase]
                                setLimit(limit)
                                sampled = 0
                                launched = 0
                                sampleStart = 0L
                            }
                        }
                    }
                }
                if (batch == 1) backoff("terminal-pressure")
                if (compare) choose("incomplete-sample")
                if (batch == 1 && prior == null && bestRate > 0.0) {
                    val saved = remember(origin, bestLimit)
                    android.util.Log.i(TAG, "RANGE_PROFILE_STORE source=$sourceId origin=$originId limit=${saved.limit} blockedAt=${saved.blockedAt} ttlMs=${saved.expires - now()}")
                }
                results.close()
            } finally {
                if (batch == 1) takeBackoff(parallel)?.let {
                    parallel = it.saved.limit
                    logBackoff(it, "terminal-pressure")
                }
                android.util.Log.i(TAG, "RANGE_PLAN source=$sourceId requested=${ranges.size} cacheHits=${ranges.size - missing.size} merged=$mergedCount done=$completed calls=${calls.get() - beforeCalls} bytes=${bytes.get() - beforeBytes} elapsedMs=${now() - started} maxQueueMs=${maxQueue.get()} maxCallMs=${maxCall.get()} mode=$batch")
            }
        }

        private class UnsupportedBatch(val reason: String, val singleOnly: Boolean = false) : IOException(reason)
        private suspend fun get(group: List<LongRange>): Reply = suspendCancellableCoroutine { result ->
            val timing = RangeTiming()
            val req = request.newBuilder().header("Accept-Encoding", "identity")
                .header("Range", group.joinToString(",", "bytes=") { "${it.first}-${it.last}" })
                .tag(RangeTiming::class.java, timing)
                .apply { synchronized(identity) { validator }?.let { header("If-Range", it) } }.build()
            val call = client.newCall(req)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    android.util.Log.w(TAG, "RANGE_IO source=$sourceId ranges=${group.size} queueMs=${if (timing.started == 0L) now() - timing.queued else timing.started - timing.queued} elapsedMs=${now() - timing.queued} canceled=${call.isCanceled()} type=${e.javaClass.simpleName}")
                    result.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val parsed = runCatching {
                        response.use { Reply(parse(it, group),
                            (timing.started - timing.queued).coerceAtLeast(0L), now() - timing.queued) }
                    }
                    parsed.exceptionOrNull()?.let {
                        android.util.Log.w(TAG, "RANGE_RESPONSE_FAILED source=$sourceId code=${response.code} ranges=${group.size} queueMs=${(timing.started - timing.queued).coerceAtLeast(0L)} elapsedMs=${now() - timing.queued} type=${it.javaClass.simpleName} reason=${(it as? UnsupportedBatch)?.reason ?: if (it is Busy) "server-pressure" else "validation-or-read"}")
                    }
                    result.resumeWith(parsed)
                }
            })
        }

        private fun parse(response: Response, group: List<LongRange>): List<ByteArray> {
            if (group.size > 1 && response.code in listOf(200, 400, 416, 431, 501))
                throw UnsupportedBatch("http-${response.code}", response.code == 200)
            if (response.code == 429 || response.code == 503) {
                val retryAfter = response.header("Retry-After")
                val wait = retryAfter?.toLongOrNull()?.let { it.coerceIn(0L, 11L) * 1000L }
                    ?: retryAfter?.let {
                        runCatching {
                            val date = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                            date.isLenient = false
                            (checkNotNull(date.parse(it)).time - System.currentTimeMillis()).coerceAtLeast(0L)
                        }.getOrNull()
                    } ?: 1000L
                throw Busy(response.code, wait)
            }
            check(response.code == 206) { "http-${response.code}" }
            val tag = response.header("ETag")?.takeUnless { it.startsWith("W/") }
            synchronized(identity) {
                if (validator == null) validator = tag
                check(tag == null || validator == tag) { "etag-changed" }
            }
            val source = checkNotNull(response.body).source()
            val boundary = response.header("Content-Type")?.substringAfter("boundary=", "")
                ?.substringBefore(';')?.trim()?.trim('"')?.takeIf { it.length in 1..100 }
            if (group.size > 1 && boundary == null) throw UnsupportedBatch("single-part-206", true)
            val parts = mutableMapOf<Long, ByteArray>()
            var remaining = group.sumOf { it.last - it.first + 1 } + 4096L
            while (parts.size < group.size) {
                var value = response.header("Content-Range")
                if (boundary != null) {
                    var line = source.readUtf8LineStrict(256)
                    if (line.isEmpty()) line = source.readUtf8LineStrict(256)
                    if (line != "--$boundary") throw UnsupportedBatch("multipart-boundary")
                    value = null
                    for (i in 0..15) {
                        val header = source.readUtf8LineStrict(1024)
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Range:", true)) value = header.substringAfter(':').trim()
                    }
                }
                val (a, b, total) = contentRange.matchEntire(value.orEmpty())?.destructured
                    ?: throw UnsupportedBatch("content-range")
                val start = a.toLong()
                val end = b.toLong()
                val length = total.toLong()
                synchronized(identity) {
                    if (size == Long.MAX_VALUE) size = length
                    check(length == size && start in 0..end && end < size) { "range-size-changed" }
                }
                val covered = group.filter { it.first >= start && minOf(it.last, length - 1) <= end }
                if (covered.isEmpty() || end - start >= remaining || covered.any { it.first in parts })
                    throw UnsupportedBatch("range-coverage")
                val data = source.readByteArray(end - start + 1)
                remaining -= data.size
                for (span in covered) parts[span.first] = data.copyOfRange(
                    (span.first - start).toInt(), minOf(data.size.toLong(), span.last - start + 1).toInt())
                if (boundary == null && parts.size < group.size) throw UnsupportedBatch("missing-parts")
            }
            return group.map { parts.getValue(it.first) }
        }
    }

    private inner class Element(val id: Long, val start: Int, val end: Int, val bytes: ByteArray) {
        fun number(): Long {
            require(end - start in 1..8)
            var n = 0L
            for (i in start until end) n = (n shl 8) or (bytes[i].toLong() and 255)
            return n.also { require(it >= 0) }
        }
        fun children() = sequence {
            var p = start
            while (p < end) {
                val child = bytes.element(p)
                require(child.end <= end)
                yield(child)
                p = child.end
            }
        }
        fun child(id: Long) = children().firstOrNull { it.id == id }
    }

    private fun ByteArray.element(p: Int): Element {
        val (id, offset) = vint(p, true)
        val (size, start) = vint(offset, false)
        return Element(id, start, minOf(Int.MAX_VALUE.toLong(), start + size).toInt(), this)
    }

    // Reader is serialized by EmbeddedTextSession; headers are reusable across tracks.
    private val clusterHeaders = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<Long, Int>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Int>?) = size > 10000
        })

    internal data class Point(val time: Long, val cluster: Long, val relative: Long)
    internal data class TrackIndex(val codec: String, val scale: Long, val points: List<Point>)

    suspend fun extract(track: Int, index: TrackIndex, progress: suspend (Int) -> Unit = {}): ByteArray {
        val started = now()
        var stage = "clusters"
        var lastProgress = -5
        suspend fun report(percent: Int) {
            if (percent == 100 || percent - lastProgress >= 5) {
                lastProgress = percent
                progress(percent)
            }
        }
        try {
            val (codec, scale, points) = index
            require(codec in listOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA", "S_TEXT/WEBVTT"))
            require(scale in 1..1000000000L && points.size in 1..10000)
            require(points.all { it.time >= 0 && it.cluster > 0 && it.cluster < Long.MAX_VALUE - MAX &&
                it.relative >= 0 && it.relative < Long.MAX_VALUE - it.cluster - MAX })
            fun ms(n: Long): Long {
                require(n <= Long.MAX_VALUE / scale)
                return n * scale / 1000000
            }
            // A conforming cue points to BlockGroup (A0) or SimpleBlock (A3).
            // With the 4-byte Cluster ID and 1..8-byte size, its start MUST be
            // one of eight offsets. A unique marker identifies it without guessing
            // header width. Ambiguous/missing markers use the exact Cluster header.
            // Only exact headers are cached; never extrapolate from a block probe.
            val ordered = points.sortedWith(compareBy<Point> { it.cluster }.thenBy { it.relative })
            require(ordered.distinctBy { it.cluster to it.relative }.size == points.size)
            val clusters = ordered.map { it.cluster }.distinct()
            val missing = clusters.filter { it !in clusterHeaders }
            val headerHits = clusters.size - missing.size
            var nativeHeaderHits = 0
            fun headerWidth(bytes: ByteArray): Int {
                val cluster = bytes.element(0)
                require(cluster.id == 0x1f43b675L && cluster.start in 5..12) { "cluster-id" }
                return cluster.start
            }
            val cachedHeaders = cached?.invoke(missing.map { it..it + 11 })
            if (cachedHeaders != null) {
                for ((i, pos) in missing.withIndex()) {
                    val bytes = cachedHeaders[i] ?: continue
                    runCatching { headerWidth(bytes) }.getOrNull()?.let {
                        clusterHeaders[pos] = it
                        nativeHeaderHits++
                    }
                }
            }
            val headerReads = AtomicInteger()
            val direct = AtomicInteger()
            val skippedDuration = AtomicInteger()
            val skippedBlank = AtomicInteger()
            val payload = AtomicLong()
            val done = AtomicInteger()
            val pendingHeaders = ConcurrentHashMap<Long, CompletableDeferred<Int>>()
            val progressLock = Mutex()
            val lines = arrayOfNulls<String>(ordered.size)
            suspend fun width(pos: Long): Int {
                clusterHeaders[pos]?.let { return it }
                val mine = CompletableDeferred<Int>()
                val existing = pendingHeaders.putIfAbsent(pos, mine)
                if (existing != null) return existing.await()
                try {
                    val value = clusterHeaders[pos] ?: headerWidth(read(listOf(pos..pos + 11)).single()).also {
                        headerReads.incrementAndGet()
                        clusterHeaders[pos] = it
                    }
                    mine.complete(value)
                    return value
                } catch (e: Throwable) {
                    mine.completeExceptionally(e)
                    throw e
                } finally {
                    pendingHeaders.remove(pos, mine)
                }
            }
            // Local reads use exact headers. Remote reads can resolve a unique
            // A0/A3 marker; ambiguous positions read the exact header on demand.
            if (cached == null) for (pos in missing) width(pos)
            val plannedWidths = ordered.map { clusterHeaders[it.cluster] }
            val blockRanges = ordered.mapIndexed { i, point ->
                val base = point.cluster + point.relative
                val width = plannedWidths[i]
                if (width != null) base + width..base + width + 127
                else base + 5..base + 12 + 127
            }
            stage = "blocks"
            suspend fun consume(i: Int, window: ByteArray) {
                currentCoroutineContext().ensureActive()
                val point = ordered[i]
                val span = blockRanges[i]
                val base = point.cluster + point.relative
                val exact = plannedWidths[i] ?: clusterHeaders[point.cluster]
                val start = if (exact != null) (base + exact - span.first).toInt() else {
                    val markers = (0..7).filter { offset ->
                        val id = window.getOrNull(offset)?.toInt()?.and(255)
                        id == 0xa0 || id == 0xa3
                    }
                    if (markers.size == 1 && window.size >= 8) {
                        direct.incrementAndGet()
                        markers[0]
                    } else (base + width(point.cluster) - span.first).toInt()
                }
                val e = window.element(start)
                require(e.id in listOf(0xa0L, 0xa3L) && e.end - start <= 65536) { "subtitle-block-id-or-size" }
                require(payload.addAndGet((e.end - start).toLong()) <= MAX)
                val head = window.copyOfRange(start, minOf(e.end, window.size))
                val data = if (e.end > window.size)
                    head + read(listOf(span.first + window.size until span.first + e.end)).single()
                else head
                val group = data.element(0)
                require(group.end == data.size)
                val block = if (group.id == 0xa0L) group.child(0xa1)!! else group
                val (id, offset) = data.vint(block.start, false)
                require(id == track.toLong() && offset + 3 <= block.end && data[offset + 2].toInt() and 6 == 0) { "subtitle-block-track-or-lacing" }
                val duration = if (group.id == 0xa0L) group.child(0x9b)?.number()?.let(::ms) else null
                if (duration == null) skippedDuration.incrementAndGet()
                else {
                    var line = String(data, offset + 3, block.end - offset - 3, Charsets.UTF_8).trim()
                    if (codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA") {
                        line = line.split(',', limit = 9).getOrNull(8)?.replace(tags, "")
                            ?.replace("\\N", "\n")?.replace("\\n", "\n")?.replace("\\h", " ") ?: error("ASS")
                    }
                    if (line.isBlank()) skippedBlank.incrementAndGet()
                    else lines[i] = stamp(point.time) + " --> " +
                        stamp(point.time + duration.coerceAtLeast(1)) + "\n" + line + "\n\n"
                }
                val completed = done.incrementAndGet()
                progressLock.withLock {
                    if (completed % 64 == 0 || completed == ordered.size)
                        android.util.Log.i(TAG, "BLOCK_BATCH track=$track done=$completed total=${ordered.size} direct=${direct.get()} headerReads=${headerReads.get()} ms=${now() - started}")
                    report(completed * 100 / ordered.size)
                }
            }
            if (stream != null) stream.invoke(blockRanges, ::consume)
            else for ((i, span) in blockRanges.withIndex()) consume(i, read(listOf(span)).single())
            val out = StringBuilder()
            var count = 0
            for (line in lines) if (line != null) {
                out.append(++count).append('\n').append(line)
                require(out.length <= MAX)
            }
            android.util.Log.i(TAG, "BLOCK_PLAN track=$track points=${points.size} direct=${direct.get()} headerReads=${headerReads.get()} headerHits=$headerHits nativeHeaderHits=$nativeHeaderHits")
            val bytes = out.toString().toByteArray().also { require(it.size in 1..MAX) { "no-valid-text-cues" } }
            android.util.Log.i(TAG, "BLOCKS_READY track=$track cues=$count skippedDuration=${skippedDuration.get()} skippedBlank=${skippedBlank.get()} bytes=${bytes.size} ms=${now() - started}")
            return bytes
        } catch (e: Exception) {
            android.util.Log.w(TAG, "PARSE_END track=$track stage=$stage percent=$lastProgress type=${e.javaClass.simpleName} ms=${now() - started} reason=${e.message?.takeIf { it in setOf("cluster-id", "subtitle-block-id-or-size", "subtitle-block-track-or-lacing", "no-valid-text-cues", "range-outside-file", "etag-changed", "range-size-changed") } ?: "see-origin"} origin=${e.stackTrace.firstOrNull { it.className.startsWith("com.hsp1020.elevate.") }?.let { "${it.fileName}:${it.lineNumber}" }}")
            throw e
        }
    }
}

private fun ByteArray.vint(p: Int, id: Boolean): Pair<Long, Int> {
    val first = this[p].toInt() and 255
    val width = Integer.numberOfLeadingZeros(first) - 23
    require(width in 1..(if (id) 4 else 8))
    var n = (if (id) first else first and (255 shr width)).toLong()
    for (i in 1 until width) n = (n shl 8) or (this[p + i].toLong() and 255)
    return n to p + width
}
