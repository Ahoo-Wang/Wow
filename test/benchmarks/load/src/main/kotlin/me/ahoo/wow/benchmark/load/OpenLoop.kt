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

package me.ahoo.wow.benchmark.load

import java.net.URI
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.LockSupport
import kotlin.math.ceil

/**
 * The open-loop driver: operations are scheduled at a fixed arrival rate, the `i`th at
 * `start + i / rate`, whether or not the earlier ones have completed, so a slow server cannot slow the arrivals down
 * (coordinated omission). Each operation's latency is measured from its scheduled time, not from when it was sent,
 * so a late send counts against it too.
 *
 * The first [warmUpSeconds] are not recorded; the next [measureSeconds] are, into [Measured]. An operation belongs to
 * the phase and the second its scheduled time falls in. At most [inFlight] operations are outstanding ([InFlightCap]):
 * one scheduled beyond that is not sent and is counted as `generator-overload`, which marks the run as not keeping up.
 * Operation `i` runs the scenario [mix] picks for it; a mix also records each scenario's latencies and errors apart.
 * The operations go round robin to the [targets] that are up ([Targets]): a node that refuses a connection, such as one
 * a hand-over run stopped, is left out for a moment, and an operation it refused runs on the next node.
 *
 * [onPhase] hears `warm-up`, then `edge` [edgeLeadSeconds] before the measured phase (at once when the warm-up is
 * shorter), where the clean mode reads the phase's start edge before its clock starts ([Resources.edge]), then
 * `measure` and `drain`.
 */
class OpenLoop(
    private val client: Client,
    private val mix: Mix,
    private val keys: KeyChooser,
    targets: List<URI>,
    private val rate: Double,
    private val warmUpSeconds: Int,
    private val measureSeconds: Int,
    private val inFlight: InFlightCap = InFlightCap.of(rate, TransferApi.REQUEST_TIMEOUT, targets.size),
    private val edgeLeadSeconds: Int = EDGE_LEAD_SECONDS,
    router: PartitionRouter? = null,
    private val pacers: Int = pacerCount(rate),
    private val onPhase: (String) -> Unit = {},
) {
    init {
        require(rate > 0) { "The rate is positive." }
        require(pacers >= 1) { "At least one pacer." }
    }

    private val nodes = Targets(targets, router = router)

    /** What the measured phase recorded. */
    class Measured(seconds: Int) {
        val latency = Histogram()
        val errorLatency = Histogram()
        val perSecond = AtomicReferenceArray<Histogram>(seconds)
        val errors = ConcurrentHashMap<String, LongAdder>()
        val scheduled = AtomicLong()
        val maxSendLagNanos = AtomicLong()

        /** The operations of the run a refused connection moved to another node ([Targets.rerouted]). */
        var rerouted = 0L

        /**
         * Every operation sent, the warm-up's too, that reached its completion point, and every one that failed: what
         * the run asked the servers to store, which a check of the store afterwards counts against.
         */
        val sentOk = LongAdder()
        val sentFailed = LongAdder()

        /** Each scenario's latencies and failures, apart (a mix's). */
        val byScenario = ConcurrentHashMap<Scenario, Histogram>()
        val failedByScenario = ConcurrentHashMap<Scenario, LongAdder>()

        fun second(index: Int): Histogram {
            perSecond.get(index)?.let { return it }
            perSecond.compareAndSet(index, null, Histogram())
            return perSecond.get(index)
        }

        fun error(kind: String) = errors.computeIfAbsent(kind) { LongAdder() }.increment()

        /**
         * Records the operation scheduled at [scheduled] in [second] of the measured phase, which completed with
         * [error] (null when it reached its completion point) or failed with [failure].
         */
        fun complete(second: Int, scheduled: Long, error: String?, failure: Throwable?, scenario: Scenario? = null) {
            val latencyMicros = (System.nanoTime() - scheduled) / NANOS_PER_MICRO
            val kind = error ?: failure?.let { "exception-${rootCause(it).javaClass.simpleName}" }
            if (kind == null) {
                latency.record(latencyMicros)
                second(second).record(latencyMicros)
                scenario?.let { byScenario.computeIfAbsent(it) { Histogram() }.record(latencyMicros) }
            } else {
                errorLatency.record(latencyMicros)
                // A mix's error kinds say which scenario failed: `E4-list:read-http-503`.
                error(scenario?.let { "${it.label}:$kind" } ?: kind)
                scenario?.let { failedByScenario.computeIfAbsent(it) { LongAdder() }.increment() }
            }
        }
    }

    /** Runs the warm-up and the measured phase, and waits for the operations still in flight. */
    fun run(): Measured {
        val measured = Measured(measureSeconds)
        val interval = NANOS_PER_SECOND / rate
        val total = ((warmUpSeconds + measureSeconds) * rate).toLong()
        val warmUpEnd = warmUpSeconds * NANOS_PER_SECOND
        val outgoing = AtomicInteger()
        val done = CountDownLatch(1)
        val outstanding = AtomicLong(1)
        val cancelled = AtomicBoolean(false)
        val start = System.nanoTime() + START_DELAY_NANOS
        onPhase("warm-up")
        val phases = Phases(edgeAt = warmUpEnd - edgeLeadSeconds * NANOS_PER_SECOND, measureAt = warmUpEnd)
        val activePacers = minOf(pacers, total.coerceAtLeast(1L).toInt())
        if (activePacers == 1) {
            paceShard(
                shard = 0,
                stride = 1,
                total = total,
                interval = interval,
                start = start,
                warmUpEnd = warmUpEnd,
                shardKeys = keys,
                phases = phases,
                measured = measured,
                outgoing = outgoing,
                outstanding = outstanding,
                done = done,
                cancelled = cancelled,
            )
        } else {
            runSharded(activePacers, total, interval, start, warmUpEnd, phases, measured, outgoing, outstanding, done, cancelled)
        }
        onPhase("drain")
        if (outstanding.decrementAndGet() == 0L) done.countDown()
        if (!cancelled.get() && !Thread.currentThread().isInterrupted) {
            try {
                done.await(TransferApi.REQUEST_TIMEOUT.toSeconds() + DRAIN_MARGIN_SECONDS, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        measured.rerouted = nodes.rerouted.get()
        return measured
    }

    /**
     * Runs [activePacers] phase-staggered pacer threads sharing [start] and atomic in-flight accounting, stopping all
     * pacers cleanly on interruption or failure before returning.
     */
    @Suppress("LongParameterList")
    private fun runSharded(
        activePacers: Int,
        total: Long,
        interval: Double,
        start: Long,
        warmUpEnd: Long,
        phases: Phases,
        measured: Measured,
        outgoing: AtomicInteger,
        outstanding: AtomicLong,
        done: CountDownLatch,
        cancelled: AtomicBoolean,
    ) {
        val shardKeys = Array(activePacers) { shard -> if (shard == 0) keys else keys.split() }
        val failure = AtomicReference<Throwable?>(null)
        lateinit var workers: Array<Thread>
        workers = Array(activePacers) { shard ->
            Thread({
                try {
                    paceShard(
                        shard = shard,
                        stride = activePacers,
                        total = total,
                        interval = interval,
                        start = start,
                        warmUpEnd = warmUpEnd,
                        shardKeys = shardKeys[shard],
                        phases = phases,
                        measured = measured,
                        outgoing = outgoing,
                        outstanding = outstanding,
                        done = done,
                        cancelled = cancelled,
                    )
                } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
                    failure.compareAndSet(null, thrown)
                    cancelled.set(true)
                    workers.forEach { if (it !== Thread.currentThread()) it.interrupt() }
                }
            }, "open-loop-pacer-$shard").apply { isDaemon = true }
        }
        workers.forEach(Thread::start)
        var interrupted = false
        for (worker in workers) {
            while (worker.isAlive) {
                try {
                    worker.join()
                } catch (_: InterruptedException) {
                    interrupted = true
                    cancelled.set(true)
                    workers.forEach(Thread::interrupt)
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        failure.get()?.let { throw it }
    }

    /**
     * Dispatches operations `shard, shard + stride, ...` under `< total` at exact global timestamps
     * `start + (op * interval).toLong()`, eliminating cumulative drift across pacers.
     */
    @Suppress("LongParameterList")
    private fun paceShard(
        shard: Int,
        stride: Int,
        total: Long,
        interval: Double,
        start: Long,
        warmUpEnd: Long,
        shardKeys: KeyChooser,
        phases: Phases,
        measured: Measured,
        outgoing: AtomicInteger,
        outstanding: AtomicLong,
        done: CountDownLatch,
        cancelled: AtomicBoolean,
    ) {
        var localScheduled = 0L
        var localMaxLag = 0L
        try {
            var i = shard.toLong()
            val step = stride.toLong()
            while (i < total) {
                val op = i
                i += step
                val offset = (op * interval).toLong()
                val scheduled = start + offset
                if (!waitUntil(scheduled, cancelled)) break
                val inMeasure = phases.at(offset)
                if (inMeasure) {
                    localScheduled++
                    val lag = System.nanoTime() - scheduled
                    if (lag > localMaxLag) localMaxLag = lag
                }
                dispatchOp(
                    op = op,
                    offset = offset,
                    scheduled = scheduled,
                    warmUpEnd = warmUpEnd,
                    inMeasure = inMeasure,
                    shardKeys = shardKeys,
                    measured = measured,
                    outgoing = outgoing,
                    outstanding = outstanding,
                    done = done,
                )
            }
        } finally {
            if (localScheduled > 0L) measured.scheduled.addAndGet(localScheduled)
            if (localMaxLag > 0L) measured.maxSendLagNanos.accumulateAndGet(localMaxLag, ::maxOf)
        }
    }

    @Suppress("LongParameterList")
    private fun dispatchOp(
        op: Long,
        offset: Long,
        scheduled: Long,
        warmUpEnd: Long,
        inMeasure: Boolean,
        shardKeys: KeyChooser,
        measured: Measured,
        outgoing: AtomicInteger,
        outstanding: AtomicLong,
        done: CountDownLatch,
    ) {
        val scenario = mix.pick(op)
        val account = shardKeys.next()
        val other = if (scenario.transfers) shardKeys.nextOtherThan(account) else account
        if (outgoing.incrementAndGet() > inFlight.cap) {
            outgoing.decrementAndGet()
            if (inMeasure) measured.error(OVERLOAD)
            return
        }
        outstanding.incrementAndGet()
        val second = if (inMeasure && measureSeconds > 0) {
            ((offset - warmUpEnd) / NANOS_PER_SECOND).toInt().coerceIn(0, measureSeconds - 1)
        } else {
            0
        }
        nodes.run(scenario, client.pinned(op), op, account, other).handle { error, failure ->
            if (error == null && failure == null) measured.sentOk.increment() else measured.sentFailed.increment()
            if (inMeasure) measured.complete(second, scheduled, error, failure, scenario.takeIf { mix.mixed })
            outgoing.decrementAndGet()
            if (outstanding.decrementAndGet() == 0L) done.countDown()
        }
    }

    /** Says `edge` and then `measure` once each, in order, as the scheduled offsets reach them across pacers. */
    private inner class Phases(private val edgeAt: Long, private val measureAt: Long) {
        @Volatile
        private var edged = false

        @Volatile
        private var measuring = false

        /** Whether [offset] lies in the measured phase, after saying any phase it reached. */
        fun at(offset: Long): Boolean {
            if (!edged && offset >= edgeAt) {
                synchronized(this) {
                    if (!edged) {
                        edged = true
                        onPhase("edge")
                    }
                }
            }
            if (!measuring && offset >= measureAt) {
                synchronized(this) {
                    if (!edged) {
                        edged = true
                        onPhase("edge")
                    }
                    if (!measuring) {
                        measuring = true
                        onPhase("measure")
                    }
                }
            }
            return offset >= measureAt
        }
    }

    /** Waits until [deadline], returning false immediately when cancelled or interrupted. */
    private fun waitUntil(deadline: Long, cancelled: AtomicBoolean): Boolean {
        while (true) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) return false
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return true
            if (remaining > SPIN_NANOS) LockSupport.parkNanos(remaining - SPIN_NANOS) else Thread.onSpinWait()
        }
    }

    companion object {
        const val OVERLOAD = "generator-overload"
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MICRO = 1_000L
        private const val START_DELAY_NANOS = 100_000_000L

        /** How long before the measured phase the `edge` phase comes: time for the clean mode's start-edge reads. */
        const val EDGE_LEAD_SECONDS = 5

        /** Maximum target ops/s driven by a single pacer thread before sharding automatically across threads. */
        const val MAX_RATE_PER_PACER = 15_000.0
        private const val SPIN_NANOS = 100_000L
        private const val DRAIN_MARGIN_SECONDS = 5L

        /**
         * Number of pacer threads for [rate] on a host with [availableProcessors] CPUs: 1 at or below
         * [MAX_RATE_PER_PACER] (preserving deterministic single-threaded execution), scaling by
         * `ceil(rate / MAX_RATE_PER_PACER)` up to [availableProcessors].
         */
        fun pacerCount(
            rate: Double,
            availableProcessors: Int = Runtime.getRuntime().availableProcessors(),
        ): Int {
            require(rate > 0) { "The rate is positive." }
            require(availableProcessors >= 1) { "At least one processor." }
            return minOf(availableProcessors, maxOf(1, ceil(rate / MAX_RATE_PER_PACER).toInt()))
        }

        fun rootCause(failure: Throwable): Throwable {
            var cause = failure
            while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
            return cause
        }
    }
}

/**
 * How many operations of an open-loop run may be outstanding: as many as its rate sends within one request's timeout
 * (one sent beyond that could only time out), at most [InFlightCap.PER_TARGET] per target. Each one outstanding holds
 * a connection, so the ceiling keeps an overloaded server's answer `generator-overload` or 429, never a storm of
 * connections it refuses. [boundBy] names the bound that applied, which the run's result records.
 */
class InFlightCap private constructor(val cap: Int, val boundBy: String) {
    override fun toString(): String = "InFlightCap(cap=$cap, boundBy=$boundBy)"

    companion object {
        /**
         * The most operations outstanding per target: a few thousand connections a node accepts at once. The paired
         * suites' closed-loop search stops at the same number (bench-calibration.mjs IN_FLIGHT_PER_TARGET), so a
         * saturation is never found at a concurrency the open loop cannot hold.
         */
        const val PER_TARGET: Int = 2_048
        const val BY_RATE: String = "rate x request timeout"
        const val BY_CEILING: String = "per-target ceiling"
        const val BY_OVERRIDE: String = "max-in-flight override"

        /**
         * The cap of a run at [rate] a second, of requests timing out after [timeout], over [targets] targets,
         * clamped to [perTarget] per target, or overridden directly when [maxInFlight] is provided.
         */
        fun of(
            rate: Double,
            timeout: Duration,
            targets: Int,
            perTarget: Int = PER_TARGET,
            maxInFlight: Int? = null,
        ): InFlightCap {
            require(rate > 0) { "The rate is positive." }
            require(targets >= 1) { "A run has a target." }
            require(perTarget >= 1) { "A target takes at least one operation at a time." }
            if (maxInFlight != null) {
                require(maxInFlight >= 1) { "The max in-flight override is at least one." }
                return InFlightCap(maxInFlight, BY_OVERRIDE)
            }
            val derived = ceil(rate * timeout.toNanos() / OpenLoop.NANOS_PER_SECOND).toLong().coerceAtLeast(1)
            val ceiling = perTarget.toLong() * targets
            return if (derived <= ceiling) {
                InFlightCap(derived.toInt(), BY_RATE)
            } else {
                InFlightCap(ceiling.toInt(), BY_CEILING)
            }
        }
    }
}
