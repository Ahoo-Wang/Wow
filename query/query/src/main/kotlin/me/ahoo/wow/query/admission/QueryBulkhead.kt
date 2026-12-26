/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.query.admission

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.query.backend.BackendFreshnessAware
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.RebuildingAware
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.error.QueryBusyException
import me.ahoo.wow.query.observe.QueryLogObserver
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How many queries one store runs at once: the queries of the snapshots and the `events` of every
 * aggregate type on the store share it, whichever entry asks, so a burst of list queries cannot take every connection
 * of a pool the store's appends draw from. A query beyond the [limit] waits briefly: in a FIFO
 * queue of at most [maxQueued] queries, for at most [maxWait], for a permit to free up; it fails with
 * [QueryBusyException] (`wow.query.busy`, 429 with `Retry-After`) when the queue is full (at once) or the wait runs
 * out, as a command beyond the node's in-flight limit is `wow.command.busy`. A [maxWait] of zero or
 * a [maxQueued] of zero refuses at once. A caller cancelled while it waits leaves its queue slot and takes no permit. A
 * permit the waiter has already received when its wait runs out is kept, and its query runs; one it has received when
 * its caller is cancelled is given back.
 *
 * A query holds its permit from the backend call to its end: a streamed list or aggregation until its last row is
 * emitted, or until it fails or its collector cancels it. A paged query takes one permit: a total it counts comes from
 * the same backend call as its page.
 *
 * The [limit] starts at [maxConcurrent] and may move between 1 and [ceiling] ([limit] it to another:
 * an [AdaptiveQueryLimit] gives way to the store's writes). Lowering it cancels no query: the permits of the queries
 * beyond it are kept back as those queries end. A bulkhead whose [ceiling] is its [maxConcurrent] keeps that limit.
 *
 * Refusals come in bursts while the store is at its limit, and the bulkhead logs them as one: the first refusal of a
 * burst as a warning naming the store and its limit, under [QueryLogObserver]'s category, which logs each refusal at
 * debug level only. Each refusal is counted. A burst ends at the first query admitted at once (a permit free) once
 * [BURST_QUIET] has passed since the last refusal, so a store that hovers at its limit, refusing and admitting by
 * turns, keeps one burst open; its end is logged with how many queries it refused and how long it lasted, and the next
 * refusal is a later burst's first. Outside a burst, an admission reads one counter; inside one, the clock as well.
 */
@InternalWowApi
class QueryBulkhead(
    /** The store the queries run on, `wow.stores.<name>`, for the logs. */
    val store: String,
    /** The limit the bulkhead starts with: the configured one, else the one its store's provider derives. */
    val maxConcurrent: Int,
    /** How long a query beyond the [limit] waits for a permit before it is refused. */
    val maxWait: Duration = DEFAULT_MAX_WAIT,
    /** How many queries may wait at once; one more is refused at once. */
    val maxQueued: Int = maxConcurrent * DEFAULT_QUEUE_FACTOR,
    /** The highest the [limit] may be raised to. */
    val ceiling: Int = maxConcurrent,
    /** The clock of the bursts of refusals, in nanoseconds: [System.nanoTime] by default. */
    private val nanoTime: () -> Long = System::nanoTime,
) {
    init {
        require(maxConcurrent >= 1) { "A store runs at least one query at once, not $maxConcurrent." }
        require(!maxWait.isNegative()) { "A query's wait for a permit is never negative, not $maxWait." }
        require(maxQueued >= 0) { "A store's query queue is never negative, not $maxQueued." }
        require(ceiling >= maxConcurrent) { "A store's query ceiling $ceiling is below its limit $maxConcurrent." }
    }

    /** One permit per query up to the [ceiling]; those above the [limit] are [reserved], or [owed] back. */
    private val permits = Semaphore(ceiling, ceiling - maxConcurrent)
    private val waiting = AtomicInteger()
    private val contended = AtomicInteger()

    /** The queries refused in the burst running now: zero outside a burst of refusals. */
    private val refusals = AtomicLong()

    /** When the running burst's first refusal and its latest one were made ([nanoTime]). */
    private val burstStart = AtomicLong()
    private val lastRefusal = AtomicLong()
    private val lock = Any()

    /** The permits above the [limit] kept back; guarded by [lock]. */
    private var reserved = ceiling - maxConcurrent

    /** The permits above the [limit] still held by running queries, kept back as they end; guarded by [lock]. */
    @Volatile
    private var owed = 0

    /** How many queries the store runs at once now. */
    @Volatile
    var limit: Int = maxConcurrent
        private set

    /** The queries running now. */
    val running: Int get() = synchronized(lock) { ceiling - permits.availablePermits - reserved }

    /** The queries waiting for a permit now. */
    val queued: Int get() = waiting.get()

    /**
     * Sets the [limit] to [to], from 1 to the [ceiling]. Lowering it lets every running query run on: the permits it
     * takes back are those free now, then those of the queries that end.
     */
    fun limit(to: Int) {
        require(to in 1..ceiling) { "A store's query limit is from 1 to $ceiling, not $to." }
        var released = 0
        synchronized(lock) {
            limit = to
            settleOwed()
            val target = ceiling - to
            val current = reserved + owed
            if (target > current) {
                owed += target - current
                settleOwed()
            } else if (target < current) {
                val forgiven = minOf(owed, current - target)
                owed -= forgiven
                released = current - target - forgiven
                reserved -= released
            }
        }
        repeat(released) { permits.release() }
    }

    /** How many queries had to wait or were refused since the last call: whether the [limit] held anyone back. */
    fun takeContended(): Int = contended.getAndSet(0)

    /** Runs [block] under one permit, or fails with [QueryBusyException] when none is free. */
    suspend fun <T> run(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    /** [source], collected under one permit taken when it is collected, or failing with [QueryBusyException]. */
    fun <T> run(source: Flow<T>): Flow<T> = flow {
        acquire()
        try {
            source.collect { emit(it) }
        } finally {
            release()
        }
    }

    /**
     * Takes a permit: at once when one is free, else after waiting in the queue at most [maxWait], or fails with
     * [QueryBusyException]. The semaphore hands a released permit to the longest waiter (FIFO) and gives it back when
     * that waiter was cancelled before it ran, a wait that ran out included. A permit the waiter has already received
     * when its wait runs out is kept; one it has received when its caller is cancelled is given back, with [release],
     * before the cancellation goes on. Each permit taken is given back with one [release]: a caller that reads in chunks
     * may give it back between two and take it again, so a lowered [limit] applies to it from its next chunk.
     */
    suspend fun acquire() {
        if (tryTake()) {
            admittedAtOnce()
            return
        }
        contended.incrementAndGet()
        if (maxWait == Duration.ZERO || !enqueue()) throw busy()
        awaitPermit()
    }

    /**
     * Takes a free permit, paying any [owed] permits first so a permit returned raw by a cancelled waiter never
     * lets a query run over a lowered limit (#7628). Lock-free when no permit is owed.
     */
    private fun tryTake(): Boolean {
        if (owed == 0) return permits.tryAcquire()
        return synchronized(lock) {
            settleOwed()
            permits.tryAcquire()
        }
    }

    /**
     * Waits in the queue, whose slot [enqueue] took, at most [maxWait] for the semaphore to hand over a permit, and
     * leaves the queue. The block records the hand-over: withTimeoutOrNull drops the block's result when its timer, or
     * the caller's cancellation, lands after the waiter received the permit and before the block's coroutine completes,
     * which is after the block's code returned. Called last in [acquire], so that a permit free at once allocates
     * nothing.
     */
    private suspend fun awaitPermit() {
        var taken = false
        try {
            withTimeoutOrNull(maxWait) {
                while (true) {
                    permits.acquire()
                    // A permit handed over by a cancelled waiter's raw semaphore release still owes a lowered limit (#7628).
                    if (payOwed()) continue
                    taken = true
                    break
                }
            }
        } catch (cancelled: CancellationException) {
            if (taken) release()
            throw cancelled
        } finally {
            if (!taken) synchronized(lock) { settleOwed() }
            waiting.decrementAndGet()
        }
        if (!taken) throw busy()
    }

    /** Claims free semaphore permits to pay [owed] permits; must be called holding [lock]. */
    private fun settleOwed() {
        while (owed > 0 && permits.tryAcquire()) {
            owed--
            reserved++
        }
    }

    /** Pays one [owed] permit with a permit just acquired from [permits], returning true if it was kept back. */
    private fun payOwed(): Boolean = synchronized(lock) {
        if (owed > 0) {
            owed--
            reserved++
            true
        } else {
            false
        }
    }

    /** Gives a permit [acquire] took back, or keeps it back when the [limit] was lowered below the running queries. */
    fun release() {
        synchronized(lock) {
            if (owed > 0) {
                owed--
                reserved++
                return
            }
        }
        permits.release()
    }

    /** Takes a queue slot, unless [maxQueued] queries wait already. */
    private fun enqueue(): Boolean {
        while (true) {
            val count = waiting.get()
            if (count >= maxQueued) return false
            if (waiting.compareAndSet(count, count + 1)) return true
        }
    }

    /** A refusal, counted in its burst: the first of a burst is logged as a warning. */
    private fun busy(): QueryBusyException {
        val now = nanoTime()
        lastRefusal.set(now)
        if (refusals.getAndIncrement() == 0L) {
            burstStart.set(now)
            log.warn {
                "Query store [$store] runs as many queries as it allows at once ($limit): it refuses queries (429 " +
                    "wow.query.busy). Later refusals are counted, and logged at debug level until it admits a query " +
                    "at once ${BURST_QUIET.inWholeSeconds} seconds after the last one."
            }
        }
        return QueryBusyException(store, limit)
    }

    /**
     * A query admitted with a permit free ends the running burst, if [BURST_QUIET] has passed since its last refusal,
     * logging how many queries it refused and how long it lasted.
     */
    private fun admittedAtOnce() {
        if (refusals.get() == 0L) {
            return
        }
        val last = lastRefusal.get()
        if (nanoTime() - last < BURST_QUIET_NANOS) {
            return
        }
        val refused = refusals.getAndSet(0)
        if (refused > 0) {
            val lasted = (last - burstStart.get()).nanoseconds
            log.info { "Query store [$store] admits queries at once again, after refusing $refused in $lasted." }
        }
    }

    override fun toString(): String =
        if (ceiling == maxConcurrent) {
            "QueryBulkhead(store=$store, maxConcurrent=$maxConcurrent, maxWait=$maxWait, maxQueued=$maxQueued)"
        } else {
            "QueryBulkhead(store=$store, maxConcurrent=$maxConcurrent, ceiling=$ceiling, maxWait=$maxWait, " +
                "maxQueued=$maxQueued)"
        }

    @InternalWowApi
    companion object {
        /** The log of the bursts of refusals: the query observer's, which logged each refusal before. */
        private val log = KotlinLogging.logger(QueryLogObserver::class.java.name)

        /** How long a store refuses no query, while it admits some at once, before its burst of refusals ends. */
        val BURST_QUIET: Duration = 10.seconds
        private val BURST_QUIET_NANOS = BURST_QUIET.inWholeNanoseconds

        /** How long a query waits for a permit by default. */
        val DEFAULT_MAX_WAIT: Duration = 200.milliseconds

        /** The default queue: this many waiting queries per permit. */
        const val DEFAULT_QUEUE_FACTOR: Int = 4
    }
}

/** [delegate] with each of its primitives run under [bulkhead]. */
internal class BulkheadQueryBackend(internal val delegate: QueryBackend, private val bulkhead: QueryBulkhead) :
    QueryBackend by delegate {
    override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = bulkhead.run(delegate.stream(query))

    override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
        bulkhead.run { delegate.page(query, window) }

    override suspend fun count(query: AdmittedQuery<CountQuery>): Long = bulkhead.run { delegate.count(query) }

    override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
        bulkhead.run(delegate.aggregate(query, window))
}

/** [this] backend under [bulkhead], or as it is without one. */
internal fun QueryBackend.under(bulkhead: QueryBulkhead?): QueryBackend =
    if (bulkhead == null) this else BulkheadQueryBackend(this, bulkhead)

/** Unwraps any [BulkheadQueryBackend] layer to inspect [RebuildingAware] status. */
internal fun QueryBackend.unwrapRebuilding(): RebuildingAware? = when (this) {
    is RebuildingAware -> this
    is BulkheadQueryBackend -> delegate.unwrapRebuilding()
    else -> null
}

/** Unwraps any [BulkheadQueryBackend] layer to inspect [BackendFreshnessAware] status. */
internal fun QueryBackend.unwrapFreshness(): BackendFreshnessAware? = when (this) {
    is BackendFreshnessAware -> this
    is BulkheadQueryBackend -> delegate.unwrapFreshness()
    else -> null
}
