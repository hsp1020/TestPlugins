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
    private val stream: (suspend (List<LongRange>, suspend (Int, ByteArray, Int) -> Unit) -> Unit)? = null,
    private val read: suspend (List<LongRange>) -> List<ByteArray>
) {
    companion object {
        private const val MAX = 4 * 1024 * 1024
        private const val PARALLEL = 48
        private const val MERGE_GAP = 32 * 1024L
        private const val MERGE_MAX = 128 * 1024
        private const val GAP_BUDGET = 1024 * 1024L
        private val levels = intArrayOf(16, 24, 32, 48)
        private fun now() = System.nanoTime() / 1_000_000L

        // Retain server pressure limits across readers for 30 minutes.
        private data class RangeProfile(val limit: Int, val expires: Long)
        private val profiles = object : LinkedHashMap<String, RangeProfile>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RangeProfile>?) =
                size > 64
        }

        private fun profile(origin: String): RangeProfile? = synchronized(profiles) {
            profiles[origin]?.takeIf { it.expires > now() }.also {
                if (it == null) profiles.remove(origin)
            }
        }

        private fun rememberPressure(origin: String, safe: Int): RangeProfile =
            synchronized(profiles) {
                val limit = minOf(safe, profile(origin)?.limit ?: safe)
                RangeProfile(limit, now() + 30 * 60_000L).also { profiles[origin] = it }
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
            .build()

        private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        private val clock = "%02d:%02d:%02d,%03d"
        internal fun stamp(ms: Long) = String.format(Locale.ROOT, clock, ms / 3600000,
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
            return MatroskaText(cached, source::stream, { ranges ->
                // Follow-up headers and tails use the same client/worker budget.
                ranges.map { source.single(it) }
            }).also { it.remoteRanges = source }
        }
    }

    private var remoteRanges: HttpRanges? = null

    private class HttpRanges(val client: OkHttpClient, val request: Request,
                             val cached: (List<LongRange>) -> List<ByteArray?>) {
        // Keep only validated, consumed ranges of one exact native index and
        // request identity. Bounded to the existing per-track payload budget.
        private val memo = java.util.TreeMap<Long, ByteArray>()
        private var memoBytes = 0
        private var memoKey: String? = null
        @Synchronized fun beginResume(key: String?) {
            if (key == null || key != memoKey) {
                memo.clear()
                memoBytes = 0
                memoKey = key
            }
        }
        @Synchronized private fun memoRead(range: LongRange): ByteArray? {
            val entry = memo.floorEntry(range.first) ?: return null
            val offset = range.first - entry.key
            val length = range.last - range.first + 1
            if (offset < 0 || length <= 0 || offset > entry.value.size || length > entry.value.size - offset) return null
            return entry.value.copyOfRange(offset.toInt(), (offset + length).toInt())
        }
        @Synchronized private fun memoStore(range: LongRange, data: ByteArray) {
            if (memoKey == null || data.size.toLong() != range.last - range.first + 1 ||
                memo.containsKey(range.first) || memo.size >= 15000 || memoBytes + data.size > MAX) return
            memo[range.first] = data
            memoBytes += data.size
        }
        @Synchronized private fun memoSummary() = "${memo.size}:$memoBytes"

        // A reader owns one exact source request. Replay only the verified
        // destination's network request, never the wrapper's credentials.
        @Volatile private var directRequest: Request? = null
        private var directDisabled = false
        @Volatile private var redirectObserved = false
        private val directClient by lazy {
            client.newBuilder().apply {
                interceptors().clear()
                networkInterceptors().clear()
            }.cookieJar(okhttp3.CookieJar.NO_COOKIES).authenticator(okhttp3.Authenticator.NONE)
                .cache(null).followRedirects(false).followSslRedirects(false).build()
        }

        private fun rememberDirect(response: Response, redirects: Int) {
            if (redirects == 0 || response.code != 206) return
            val network = response.networkResponse ?: return
            val finalRequest = network.request
            if (network.code != 206 || finalRequest.method != "GET" ||
                finalRequest.url == request.url) return
            synchronized(identity) {
                if (!directDisabled && directRequest == null) {
                    directRequest = finalRequest.newBuilder()
                        .removeHeader("Range").removeHeader("If-Range")
                        .removeHeader("Host").removeHeader("Connection")
                        .removeHeader("Proxy-Authorization").removeHeader("Keep-Alive")
                        .removeHeader("Transfer-Encoding").removeHeader("TE")
                        .removeHeader("Trailer").removeHeader("Upgrade").build()
                }
            }
        }

        private fun disableDirect(route: Request) = synchronized(identity) {
            if (directRequest === route) {
                directDisabled = true
                directRequest = null
            }
        }

        private var size = Long.MAX_VALUE
        @Volatile private var batch = 0
        @Volatile private var parallel = PARALLEL
        private var multipartLimit = 4
        // The session serializes tracks per reader. Only aggregate once per extraction.
        private class Stats {
            val requests = AtomicInteger()
            val inFlight = AtomicInteger()
            val peak = AtomicLong()
            val payload = AtomicLong()
            val busy = AtomicInteger()
            val timeouts = AtomicInteger()
            val followUps = AtomicInteger()
            val slowest = AtomicLong()
            val fallbacks = AtomicInteger()
            val firstReason = java.util.concurrent.atomic.AtomicReference<String>()
            val redirects = AtomicInteger()
            val redirectCalls = AtomicInteger()
            val redirectMs = AtomicLong()
            val resumeHits = AtomicInteger()
            val directCalls = AtomicInteger()
            val directFallbacks = AtomicInteger()
            val original429 = AtomicInteger()
            val original503 = AtomicInteger()
            val direct429 = AtomicInteger()
            val direct503 = AtomicInteger()
            val retries = AtomicInteger()
            val recovered = AtomicInteger()
            val exhausted = AtomicInteger()
        }
        private var stats = Stats()
        private data class Attempt(val generation: Long, val limit: Int, val single: Boolean = true)
        private val controlLock = Any()
        @Volatile private var control = Attempt(0L, 1)
        private fun resetControl(limit: Int) = synchronized(controlLock) {
            control = Attempt(control.generation + 1, limit, batch == 1)
        }

        // Only a backoff invalidates errors from earlier requests.
        private fun promoteSingle(): Int = synchronized(controlLock) {
            if (batch == 1 && !control.single) {
                control = control.copy(limit = parallel, single = true)
                if (!draining) wakeAdmission()
            }
            control.limit
        }

        private fun takeBackoff(safe: Int, failed: Attempt): Int? =
            synchronized(controlLock) {
                val previous = control
                if (failed.generation != previous.generation || failed.limit <= 1)
                    return@synchronized null
                // Never store a multipart worker limit in the single-range origin profile.
                val limit = if (!failed.single) {
                    multipartLimit = maxOf(1, failed.limit / 2)
                    if (batch > 1) multipartLimit else safe
                } else rememberPressure(origin,
                    minOf(safe, previous.limit, lowerLimit(failed.limit))).limit
                control = Attempt(previous.generation + 1, limit, batch == 1)
                if (batch == 1) parallel = limit
                limit
            }

        private val cooldown = AtomicLong()
        private val retryGate = Semaphore(4)
        // A pressure wave closes admission until submitted calls drain.
        // Share one wakeup signal; no polling or second worker pool.
        private var draining = false
        private var admissionWaiter: CompletableDeferred<Unit>? = null

        // Called under controlLock.
        private fun wakeAdmission() {
            val waiter = admissionWaiter
            admissionWaiter = null
            waiter?.complete(Unit)
        }
        private var validator: String? = null
        private val identity = Any()
        private val origin = request.url.let { "${it.scheme}://${it.host}:${it.port}" }
        private fun sizeNow() = synchronized(identity) { size }
        private fun clamp(range: LongRange): LongRange {
            val end = sizeNow()
            require(range.first >= 0 && range.first < end) { "range-outside-file" }
            return range.first..minOf(range.last, end - 1)
        }

        private data class Span(var range: LongRange, val indices: MutableList<Int>)
        private data class Work(val spans: List<Span>)
        private data class Done(val cues: Int, val elapsed: Long, val network: Boolean, val attempt: Attempt)

        private fun recordMax(counter: AtomicLong, value: Long) {
            var previous = counter.get()
            while (value > previous && !counter.compareAndSet(previous, value)) previous = counter.get()
        }

        private class Busy(val status: Int, val retryMs: Long) : IOException("http-$status")

        private suspend fun admit(metrics: Stats): Attempt {
            while (true) {
                currentCoroutineContext().ensureActive()
                var remaining = 0L
                val waiter = synchronized(controlLock) {
                    if (draining || metrics.inFlight.get() >= control.limit) {
                        admissionWaiter ?: CompletableDeferred<Unit>().also { admissionWaiter = it }
                    } else {
                        remaining = cooldown.get() - now()
                        if (remaining <= 0) {
                            recordMax(metrics.peak, metrics.inFlight.incrementAndGet().toLong())
                            return control
                        }
                        null
                    }
                }
                if (waiter != null) waiter.await() else delay(remaining)
            }
        }

        private suspend fun fetch(group: List<LongRange>): List<ByteArray> {
            val metrics = stats
            suspend fun attempt(retry: Boolean): List<ByteArray> {
                val submitted = admit(metrics)
                val started = now()
                metrics.requests.incrementAndGet()
                if (retry) metrics.retries.incrementAndGet()
                return try {
                    get(group.map(::clamp))
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    val wait = when (e) {
                        is Busy -> { metrics.busy.incrementAndGet(); e.retryMs }
                        is java.io.InterruptedIOException -> { metrics.timeouts.incrementAndGet(); 1000L }
                        else -> throw e
                    }
                    synchronized(controlLock) {
                        // Close admission before releasing the failed call's slot.
                        // Old-generation failures extend cooldown but cannot
                        // repeatedly lower the learned limit.
                        draining = true
                        recordMax(cooldown, now() + wait.coerceIn(1000L, 11000L))
                        takeBackoff(parallel, submitted)
                    }
                    throw e
                } finally {
                    synchronized(controlLock) {
                        val active = metrics.inFlight.decrementAndGet()
                        if (active == 0) draining = false
                        if (!draining && active < control.limit) wakeAdmission()
                    }
                    recordMax(metrics.slowest, now() - started)
                }
            }
            var busyRetries = 0
            var timeoutRetries = 0
            while (true) {
                val retry = busyRetries + timeoutRetries > 0
                try {
                    val bytes = if (retry) retryGate.withPermit { attempt(true) } else attempt(false)
                    if (retry) metrics.recovered.incrementAndGet()
                    return bytes
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    // Cover the full 48->32->24->16->8->4 descent, bounded by
                    // the existing extraction deadline. Reject long Retry-After
                    // as before; never replay consume() or a completed block.
                    val allowed = when (e) {
                        is Busy -> e.retryMs <= 10000L && busyRetries++ < 5
                        is java.io.InterruptedIOException -> timeoutRetries++ < 1
                        else -> throw e
                    }
                    if (!allowed) {
                        metrics.exhausted.incrementAndGet()
                        throw e
                    }
                }
            }
        }

        suspend fun single(range: LongRange): ByteArray {
            memoRead(range)?.let { stats.resumeHits.incrementAndGet(); return it }
            cached(listOf(range)).firstOrNull()?.let { return it }
            stats.followUps.incrementAndGet()
            return fetch(listOf(range)).single().also { memoStore(range, it) }
        }

        private fun plan(ranges: List<LongRange>, ordered: List<Int>, gap: Long,
                         maxSpan: Int = MERGE_MAX, budget: Long = GAP_BUDGET): List<Span> {
            val spans = ArrayList<Span>()
            var overread = 0L
            for (i in ordered) {
                val range = ranges[i]
                val previous = spans.lastOrNull()
                val distance = if (previous == null) Long.MAX_VALUE
                    else (range.first - previous.range.last - 1).coerceAtLeast(0L)
                if (previous != null && distance <= gap &&
                    overread + distance <= budget &&
                    maxOf(previous.range.last, range.last) - previous.range.first < maxSpan) {
                    overread += distance
                    previous.range = previous.range.first..maxOf(previous.range.last, range.last)
                    previous.indices.add(i)
                } else spans.add(Span(range, mutableListOf(i)))
            }
            return spans
        }

        // A completed block can immediately read its own header/tail before returning
        // its worker slot. No global 64-cue barrier or separate header phase.
        suspend fun stream(ranges: List<LongRange>, consume: suspend (Int, ByteArray, Int) -> Unit): Unit = coroutineScope {
            resetControl(1)
            stats = Stats()
            val started = now()
            val resumed = ranges.map(::memoRead)
            stats.resumeHits.set(resumed.count { it != null })
            val nativeHits = cached(ranges)
            val hits = ranges.indices.map { resumed[it] ?: nativeHits[it] }
            val cacheMs = now() - started
            val missing = ranges.indices.filter { hits[it] == null }
            parallel = profile(origin)?.limit ?: PARALLEL
            var limit = parallel
            var completed = 0
            suspend fun deliver(span: Span, data: ByteArray) {
                for (i in span.indices) {
                    val range = ranges[i]
                    val start = (range.first - span.range.first).toInt()
                    check(start in data.indices)
                    // Keep any block tail already present in the merged response.
                    consume(i, data, start)
                    val length = (range.last - range.first + 1).toInt()
                    if (start <= data.size - length) memoStore(range, data.copyOfRange(start, start + length))
                }
            }
            fun backoff(slow: Attempt? = null): Boolean {
                val previous = limit
                synchronized(controlLock) {
                    if (slow != null) takeBackoff(parallel, slow)
                    limit = control.limit
                }
                return limit != previous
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
                        val probe = plan(ranges, missing.take(probeCount).sortedBy { ranges[it].first }, 0)
                        try {
                            val reply = fetch(probe.map { it.range })
                            probe.zip(reply).forEach { probes.add(it) }
                            remaining = missing.drop(probeCount)
                            batch = if (probe.size > 1) {
                                if (reduced) probe.size else 32
                            } else 1
                            break
                        } catch (e: UnsupportedBatch) {
                            stats.fallbacks.incrementAndGet()
                            stats.firstReason.compareAndSet(null, e.reason)
                            if (probe.size == 1) throw e
                            reduced = true
                            val next = if (e.singleOnly) 1 else Integer.highestOneBit(probe.size - 1)
                            if (next == 1) {
                                batch = 1
                                break
                            }
                            probeCount = next
                        }
                    }
                }
                val ordered = remaining.sortedBy { ranges[it].first }
                val spans = plan(ranges, ordered, if (batch > 1) 0L else MERGE_GAP)
                if (batch == 1 && ordered.size >= 1000) {
                    fun summary(items: List<Span>) =
                        "${items.size}:${items.sumOf { it.range.last - it.range.first + 1 }}"
                    val a = plan(ranges, ordered, 64 * 1024L, 256 * 1024, 2 * 1024 * 1024L)
                    val b = plan(ranges, ordered, 128 * 1024L, 512 * 1024, 4 * 1024 * 1024L)
                    val c = plan(ranges, ordered, 256 * 1024L, 1024 * 1024, 8 * 1024 * 1024L)
                    val d = plan(ranges, ordered, 512 * 1024L, 2 * 1024 * 1024, 32 * 1024 * 1024L)
                    val e = plan(ranges, ordered, 1024 * 1024L, 4 * 1024 * 1024, 64 * 1024 * 1024L)
                    SubtitleSwitchDiagnostics.log("RANGE_FILM_PLAN",
                        "reader=${System.identityHashCode(this@HttpRanges)} input=${ordered.size} calls:bytes base=${summary(spans)} a=${summary(a)} b=${summary(b)} c=${summary(c)} d=${summary(d)} e=${summary(e)}")
                }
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

                // The multipart probe may observe a redirect without returning
                // usable bytes. Resolve with the first required single span,
                // then deliver that same response instead of downloading it again.
                if (batch == 1 && work.isNotEmpty() && synchronized(identity) {
                        redirectObserved && !directDisabled && directRequest == null
                    }) {
                    val span = work.first().spans.single()
                    val bytes = fetch(listOf(span.range)).single()
                    probes.add(span to bytes)
                    work.removeAt(0)
                }

                // Cache hits and the probe result also join the pipeline. Each job
                // holds at most a bounded merged response; follow-ups don't spawn
                // another independent pool or wait for a global batch.
                val jobs = ArrayList<suspend () -> Int>()
                for (i in ranges.indices) if (hits[i] != null) jobs.add {
                    consume(i, checkNotNull(hits[i]), 0)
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
                        fetch(spans.map { it.range })
                    } catch (e: UnsupportedBatch) {
                        stats.fallbacks.incrementAndGet()
                        stats.firstReason.compareAndSet(null, e.reason)
                        if (spans.size == 1) throw e
                        val next = synchronized(identity) {
                            batch = minOf(batch, if (e.singleOnly) 1 else Integer.highestOneBit(spans.size - 1))
                            maxOf(1, batch)
                        }
                        for (part in spans.chunked(next)) readWork(part)
                        return
                    }
                    for ((i, span) in spans.withIndex()) deliver(span, reply[i])
                }
                val networkStart = jobs.size
                for (item in work) jobs.add {
                    readWork(item.spans)
                    item.spans.sumOf { it.indices.size }
                }
                val results = Channel<Done>(PARALLEL)
                var next = 0
                var active = 0
                limit = if (batch > 1) multipartLimit else parallel
                resetControl(limit)
                fun launchNext() {
                    val network = next >= networkStart
                    val job = jobs[next++]
                    val launchedAt = control
                    active++
                    launch {
                        val t = now()
                        val count = job()
                        results.send(Done(count, now() - t, network, launchedAt))
                    }
                }
                while (completed < ranges.size) {
                    backoff()
                    while (active < limit && next < jobs.size) launchNext()
                    check(active > 0)
                    val done = results.receive()
                    active--
                    completed += done.cues
                    if (backoff()) continue
                    if (batch == 1) {
                        limit = promoteSingle()
                        if (done.network && done.elapsed >= 10000 && limit > 16)
                            backoff(done.attempt)
                    }
                }
                results.close()
            } finally {
                backoff()
                SubtitleSwitchDiagnostics.log("MKV_RANGES", "reader=${System.identityHashCode(this@HttpRanges)} " +
                    "ms=${now() - started} cacheMs=$cacheMs hits=${ranges.size - missing.size}/${ranges.size} " +
                    "batch=$batch limit=$limit peak=${stats.peak} calls=${stats.requests} extra=${stats.followUps} " +
                    "fallbacks=${stats.fallbacks} first=${stats.firstReason.get() ?: "-"} " +
                    "payloadBytes=${stats.payload} busy=${stats.busy} timeouts=${stats.timeouts} maxMs=${stats.slowest} " +
                    "completed=$completed resumeHits=${stats.resumeHits} retained=${memoSummary()} " +
                    "redirects=${stats.redirects} redirectCalls=${stats.redirectCalls} redirectMs=${stats.redirectMs} directCalls=${stats.directCalls} directFallbacks=${stats.directFallbacks} " +
                    "original429=${stats.original429} original503=${stats.original503} direct429=${stats.direct429} direct503=${stats.direct503} " +
                    "retries=${stats.retries} recovered=${stats.recovered} exhausted=${stats.exhausted}")
            }
        }

        private class UnsupportedBatch(val reason: String, val singleOnly: Boolean = false) : IOException(reason)
        private suspend fun get(group: List<LongRange>): List<ByteArray> {
            // Leave multipart capability detection and fallback on the original route.
            val route = directRequest?.takeIf { group.size == 1 }
                ?: return getOnce(group, null)
            stats.directCalls.incrementAndGet()
            try {
                return getOnce(group, route)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Busy) {
                // Do not bypass a server's Retry-After or adaptive pressure control.
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                disableDirect(route)
                stats.directFallbacks.incrementAndGet()
                // Existing timeout retry/cooldown will use the original URL.
                if (e is java.io.InterruptedIOException) throw e
                stats.requests.incrementAndGet()
                return getOnce(group, null)
            }
        }

        private suspend fun getOnce(group: List<LongRange>, route: Request?): List<ByteArray> =
            suspendCancellableCoroutine { result ->
            val req = (route ?: request).newBuilder().header("Accept-Encoding", "identity")
                .header("Range", group.joinToString(",", "bytes=") { "${it.first}-${it.last}" })
                .apply { synchronized(identity) { validator }?.let { header("If-Range", it) } }.build()
            val call = (if (route == null) client else directClient).newCall(req)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    result.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    val parsed = runCatching {
                        response.use {
                            var prior = it.priorResponse
                            var redirects = 0
                            while (prior != null) {
                                val hop = prior
                                if (hop.code in 300..399) {
                                    redirects++
                                    stats.redirectMs.addAndGet((hop.receivedResponseAtMillis - hop.sentRequestAtMillis).coerceAtLeast(0))
                                }
                                prior = hop.priorResponse
                            }
                            if (redirects > 0) {
                                redirectObserved = true
                                stats.redirects.addAndGet(redirects)
                                stats.redirectCalls.incrementAndGet()
                            }
                            val bytes = parse(it, group)
                            if (route == null && group.size == 1 && result.isActive)
                                rememberDirect(it, redirects)
                            bytes
                        }
                    }
                    parsed.exceptionOrNull()?.let { error ->
                        if (error is Busy && result.isActive) {
                            val counter = if (route == null) {
                                if (error.status == 429) stats.original429 else stats.original503
                            } else {
                                if (error.status == 429) stats.direct429 else stats.direct503
                            }
                            counter.incrementAndGet()
                        }
                        // Normal multipart fallback and pressure retries already have aggregate counters.
                        if (result.isActive && error !is Busy &&
                            (error !is UnsupportedBatch || group.size == 1)) {
                            runCatching {
                                val range = response.header("Content-Range")?.let {
                                    if (contentRange.matches(it) ||
                                        (it.startsWith("bytes */") && it.substringAfter('/').toLongOrNull() != null))
                                        it else "invalid"
                                } ?: "missing"
                                SubtitleSwitchDiagnostics.log("MKV_HTTP_REJECT",
                                    "reader=${System.identityHashCode(this@HttpRanges)} status=${response.code} " +
                                        "ranges=${group.size} requested=${group.firstOrNull()} " +
                                        "contentRange=$range ifRange=${req.header("If-Range") != null} " +
                                        "etagPresent=${response.header("ETag") != null} " +
                                        SubtitleSwitchDiagnostics.failure(error))
                            }
                        }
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
                check(tag == null || validator == null || validator == tag) { "etag-changed" }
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
                stats.payload.addAndGet(data.size.toLong())
                remaining -= data.size
                for (span in covered) parts[span.first] = data.copyOfRange(
                    (span.first - start).toInt(), minOf(data.size.toLong(), span.last - start + 1).toInt())
                if (boundary == null && parts.size < group.size) throw UnsupportedBatch("missing-parts")
            }
            // Do not adopt a validator from a rejected direct response.
            synchronized(identity) {
                check(tag == null || validator == null || validator == tag) { "etag-changed" }
                if (validator == null) validator = tag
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
    internal data class TrackIndex(
        val codec: String, val scale: Long, val points: List<Point>, val codecPrivate: ByteArray? = null
    ) : EmbeddedTextIndex {
        val ass: Boolean get() = codec == "S_TEXT/ASS" || codec == "S_TEXT/SSA"
        override val count: Int get() = points.size
        override val extension: String get() = when (codec) {
            "S_TEXT/ASS" -> "ass"
            "S_TEXT/SSA" -> "ssa"
            else -> "srt"
        }
        override val mimeType: String get() = if (ass) "text/x-ssa" else "application/x-subrip"
    }

    // Matroska stores ReadOrder/Layer separately from timing. Restore a standalone
    // script rather than stripping the override tags or converting its dialogue.
    private fun assStamp(cs: Long) = String.format(Locale.ROOT, "%d:%02d:%02d.%02d",
        cs / 360000, cs / 6000 % 60, cs / 100 % 60, cs % 100)

    private fun assHeader(index: TrackIndex): String {
        val header = checkNotNull(index.codecPrivate).toString(Charsets.UTF_8)
            .trimStart('\uFEFF').trimEnd('\u0000', '\r', '\n')
        require(header.isNotBlank()) { "Missing ASS/SSA header" }
        val first = if (index.codec == "S_TEXT/SSA") "Marked" else "Layer"
        val format = "Format: $first, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text"
        // CodecPrivate normally ends with [Events]. Keep other sections intact
        // even if they follow it; restore the event section with canonical columns.
        val lines = header.lines()
        val events = lines.indexOfFirst { it.trim().equals("[Events]", true) }
        if (events < 0) return "$header\n\n[Events]\n$format\n"
        val end = (events + 1 until lines.size).firstOrNull { lines[it].trimStart().startsWith("[") }
            ?: lines.size
        val remaining = (lines.take(events) + lines.drop(end)).joinToString("\n").trimEnd()
        val eventHeader = lines.subList(events + 1, end).filterNot { it.trimStart().startsWith("Format:", true) }
        return buildString {
            append(remaining).append("\n\n[Events]\n").append(format).append('\n')
            for (line in eventHeader) if (line.isNotBlank()) append(line).append('\n')
        }
    }

    suspend fun extract(track: Int, index: EmbeddedTextIndex, progress: suspend (Int) -> Unit = {},
                        resumeKey: String? = null): ByteArray {
        remoteRanges?.beginResume(resumeKey)
        try {
            val bytes = when (index) {
                is TrackIndex -> extractMatroska(track, index, progress)
                is Mp4Text.Index -> Mp4Text.extract(index, read, stream, progress)
            }
            remoteRanges?.beginResume(null)
            return bytes
        } catch (e: CancellationException) {
            // The same reader/index may resume a timed-out or cancelled extraction.
            throw e
        } catch (e: Throwable) {
            remoteRanges?.beginResume(null)
            throw e
        }
    }

    private suspend fun extractMatroska(track: Int, index: TrackIndex, progress: suspend (Int) -> Unit): ByteArray {
        var lastProgress = -5
        suspend fun report(percent: Int) {
            if (percent == 100 || percent - lastProgress >= 5) {
                lastProgress = percent
                progress(percent)
            }
        }
        val (codec, scale, points) = index
        val scriptHeader = if (index.ass) assHeader(index) else null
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
        fun headerWidth(bytes: ByteArray): Int {
            val cluster = bytes.element(0)
            require(cluster.id == 0x1f43b675L && cluster.start in 5..12) { "cluster-id" }
            return cluster.start
        }
        val headerStart = now()
        val cachedHeaders = cached?.invoke(missing.map { it..it + 11 })
        if (cachedHeaders != null) {
            for ((i, pos) in missing.withIndex()) {
                val bytes = cachedHeaders[i] ?: continue
                runCatching { headerWidth(bytes) }.getOrNull()?.let {
                    clusterHeaders[pos] = it
                }
            }
        }
        val headerMs = now() - headerStart
        val tails = AtomicInteger()
        val payload = AtomicLong()
        val done = AtomicInteger()
        val pendingHeaders = ConcurrentHashMap<Long, CompletableDeferred<Int>>()
        val progressLock = Mutex()
        val lines = arrayOfNulls<String>(ordered.size)
        val readOrders = if (index.ass) LongArray(ordered.size) else null
        suspend fun width(pos: Long): Int {
            clusterHeaders[pos]?.let { return it }
            val mine = CompletableDeferred<Int>()
            val existing = pendingHeaders.putIfAbsent(pos, mine)
            if (existing != null) return existing.await()
            try {
                val value = clusterHeaders[pos] ?: headerWidth(read(listOf(pos..pos + 11)).single()).also {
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
        suspend fun consume(i: Int, window: ByteArray, from: Int) {
            currentCoroutineContext().ensureActive()
            val point = ordered[i]
            val span = blockRanges[i]
            val base = point.cluster + point.relative
            val exact = plannedWidths[i] ?: clusterHeaders[point.cluster]
            val start = from + if (exact != null) (base + exact - span.first).toInt() else {
                val markers = (0..7).filter { offset ->
                    val id = window.getOrNull(from + offset)?.toInt()?.and(255)
                    id == 0xa0 || id == 0xa3
                }
                // Reject false markers inside a complete window only. An incomplete
                // alternative must still participate in the exact-header fallback.
                val candidates = if (markers.size <= 1) markers else markers.filter { delta ->
                    val pos = from + delta
                    runCatching {
                        val group = window.element(pos)
                        if (group.end > window.size) return@runCatching true
                        val block = if (group.id == 0xa0L) group.child(0xa1) ?: return@runCatching false else group
                        val (id, offset) = window.vint(block.start, false)
                        id == track.toLong() && offset + 3 <= block.end &&
                            window[offset + 2].toInt() and 6 == 0
                    }.getOrDefault(true)
                }
                if (candidates.size == 1 && window.size - from >= 8) {
                    candidates.single()
                } else (base + width(point.cluster) - span.first).toInt()
            }
            val e = window.element(start)
            require(e.id in listOf(0xa0L, 0xa3L) && e.end - start <= 65536) { "subtitle-block-id-or-size" }
            require(payload.addAndGet((e.end - start).toLong()) <= MAX)
            val head = window.copyOfRange(start, minOf(e.end, window.size))
            val data = if (e.end > window.size) {
                tails.incrementAndGet()
                head + read(listOf(span.first - from + window.size until span.first - from + e.end)).single()
            } else head
            val group = data.element(0)
            require(group.end == data.size)
            val block = if (group.id == 0xa0L) group.child(0xa1)!! else group
            val (id, offset) = data.vint(block.start, false)
            require(id == track.toLong() && offset + 3 <= block.end && data[offset + 2].toInt() and 6 == 0) { "subtitle-block-track-or-lacing" }
            val duration = if (group.id == 0xa0L) group.child(0x9b)?.number()?.let(::ms) else null
            if (duration != null) {
                val raw = String(data, offset + 3, block.end - offset - 3, Charsets.UTF_8)
                if (readOrders != null) {
                    val fields = raw.trimEnd('\u0000', '\r', '\n').split(',', limit = 9)
                    require(fields.size == 9) { "Invalid ASS/SSA block" }
                    readOrders[i] = fields[0].trim().toLongOrNull() ?: i.toLong()
                    val layer = if (codec == "S_TEXT/SSA") "Marked=0" else fields[1].ifBlank { "0" }
                    val startCs = point.time / 10
                    val endCs = maxOf(startCs + 1, (point.time + duration.coerceAtLeast(1)) / 10)
                    lines[i] = "Dialogue: $layer,${assStamp(startCs)},${assStamp(endCs)}," +
                        fields.subList(2, 9).joinToString(",") + "\n"
                } else {
                    val line = raw.trim()
                    if (line.isNotBlank()) lines[i] = stamp(point.time) + " --> " +
                        stamp(point.time + duration.coerceAtLeast(1)) + "\n" + line + "\n\n"
                }
            }
            val completed = done.incrementAndGet()
            progressLock.withLock {
                report(completed * 100 / ordered.size)
            }
        }
        if (stream != null) stream.invoke(blockRanges, ::consume)
        else for ((i, span) in blockRanges.withIndex()) consume(i, read(listOf(span)).single(), 0)
        val out = StringBuilder()
        if (scriptHeader != null) out.append(scriptHeader)
        var count = 0
        val sequence: Iterable<Int> = if (readOrders != null) lines.indices.sortedBy { readOrders[it] } else lines.indices
        for (i in sequence) {
            val line = lines[i] ?: continue
            count++
            if (scriptHeader == null) out.append(count).append('\n')
            out.append(line)
            require(out.length <= MAX)
        }
        require(count > 0) { "no-valid-text-cues" }
        SubtitleSwitchDiagnostics.log("MKV_TEXT", "track=$track cues=$count/${points.size} tails=$tails " +
            "clusterCacheMs=$headerMs clusters=${clusters.size} blocksBytes=$payload")
        return out.toString().toByteArray().also { require(it.size in 1..MAX) { "no-valid-text-cues" } }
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
