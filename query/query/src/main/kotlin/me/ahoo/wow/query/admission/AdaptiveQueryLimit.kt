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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.store.WritePressure
import me.ahoo.wow.spi.store.WritePressureSample
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How an [AdaptiveQueryLimit] reads its store's write pressure: a period presses when the appends'
 * 90th percentile latency is above [latencyFactor] times its baseline and at least [minRise] above it, or when at
 * least [connectionWaits] callers wait for a connection; [periods] pressing periods in a row in which the queries
 * contend halve the limit, down to [floor]. A period is [interval] long.
 */
@InternalWowApi
class AdaptiveLimitOptions(
    val floor: Int = DEFAULT_FLOOR,
    val interval: Duration = DEFAULT_INTERVAL,
    val latencyFactor: Double = DEFAULT_LATENCY_FACTOR,
    val minRise: Duration = DEFAULT_MIN_RISE,
    val connectionWaits: Int = DEFAULT_CONNECTION_WAITS,
    val periods: Int = DEFAULT_PERIODS,
) {
    init {
        require(floor >= 1) { "A store's query limit falls to 1 at the lowest, not $floor." }
        require(interval.isPositive()) { "The evaluation interval is positive, not $interval." }
        require(latencyFactor > 1.0) { "The latency factor is above 1, not $latencyFactor." }
        require(!minRise.isNegative()) { "The least pressing rise of the latency is never negative, not $minRise." }
        require(connectionWaits >= 1) { "At least one connection wait presses, not $connectionWaits." }
        require(periods >= 1) { "At least one pressing period lowers the limit, not $periods." }
    }

    override fun toString(): String =
        "AdaptiveLimitOptions(floor=$floor, interval=$interval, latencyFactor=$latencyFactor, " +
            "minRise=$minRise, connectionWaits=$connectionWaits, periods=$periods)"

    @InternalWowApi
    companion object {
        /** The queries of a store run one at a time at the least: a limit of 0 would refuse every query. */
        const val DEFAULT_FLOOR: Int = 1

        /** One second: short enough to give way within a few seconds of a slow write, long enough to sample it. */
        val DEFAULT_INTERVAL: Duration = 1.seconds

        /**
         * Half again the baseline: the period-to-period spread of a store's p90 under a steady load stays within it,
         * so a period above it is slower than the store's normal latency.
         */
        const val DEFAULT_LATENCY_FACTOR: Double = 1.5

        /**
         * The p90 presses only this far above its baseline, whatever the factor: a factor alone is relative, and a
         * store whose appends take a millisecond (PostgreSQL on a near network) would press on noise of a millisecond
         * or two, as one of a few milliseconds would on the jitter of a busy pool. Twenty milliseconds is about one
         * more round trip queued on a pool under load, a delay the writes feel.
         */
        val DEFAULT_MIN_RISE: Duration = 20.milliseconds

        /** One caller waiting for a connection: the pool the queries share with the appends is used up. */
        const val DEFAULT_CONNECTION_WAITS: Int = 1

        /** Two periods in a row: one slow second is no trend. */
        const val DEFAULT_PERIODS: Int = 2

        @JvmField
        val DEFAULT: AdaptiveLimitOptions = AdaptiveLimitOptions()
    }
}

/**
 * The [bulkhead]'s limit, adapted to its store's write [pressure] (the writes come first), by
 * additive increase and multiplicative decrease, one [evaluate] per period. The queries contend in a period when the
 * limit held one back (it waited or was refused), or when it ends with queries waiting or running at the limit.
 *
 * - [AdaptiveLimitOptions.periods] pressing periods in a row in which the queries contend: the limit halves, down to
 *   the floor, and the count starts over, so the next halving waits as long. A pressing period in which they do not
 *   contend leaves the limit as it is and starts the count over: lowering a limit the queries do not reach would
 *   relieve no write, and would hold back the next queries for writes that did not wait on them.
 * - A period that does not press: the limit rises by one, up to the bulkhead's ceiling when the queries contend,
 *   else up to the limit the bulkhead started with. So a limit lowered under load climbs back once the writes are
 *   calm, whether queries come or not; only a demand that the limit holds back takes it above its start, toward the
 *   ceiling, which is room for that demand rather than where an idle store rests.
 * - Otherwise it stays.
 *
 * Lowering the limit cancels no running query (see [QueryBulkhead.limit]).
 */
@InternalWowApi
class AdaptiveQueryLimit(
    val bulkhead: QueryBulkhead,
    private val pressure: WritePressure,
    val options: AdaptiveLimitOptions = AdaptiveLimitOptions.DEFAULT,
) {
    /** The lowest limit: the floor, or the ceiling when that is lower. */
    val floor: Int = minOf(options.floor, bulkhead.ceiling)

    private var streak = 0
    private val evaluationFailureCount = AtomicLong(0)

    /** Whether the last period pressed. */
    @Volatile
    var pressed: Boolean = false
        private set

    /** How many times the limit was lowered. */
    @Volatile
    var decreases: Long = 0
        private set

    /** The last period's sample of the write pressure. */
    @Volatile
    var lastSample: WritePressureSample = WritePressureSample.NONE
        private set

    /** How many periodic evaluations of this limit failed with a non-fatal error. */
    val evaluationFailures: Long
        get() = evaluationFailureCount.get()

    /** Value-free failure class name of the most recent failed evaluation, or null when the last evaluation succeeded. */
    @Volatile
    var lastEvaluationFailure: String? = null
        private set

    /** Ends one period: reads the pressure and the bulkhead's contention, and moves the limit. */
    @Synchronized
    fun evaluate() {
        val sample = pressure.sample()
        val contended = bulkhead.takeContended() > 0 || bulkhead.queued > 0 || bulkhead.running >= bulkhead.limit
        lastSample = sample
        pressed = presses(sample)
        val limit = bulkhead.limit
        if (!pressed) {
            streak = 0
            val top = if (contended) bulkhead.ceiling else bulkhead.maxConcurrent
            if (limit < top) {
                bulkhead.limit(limit + 1)
            }
        } else if (!contended) {
            streak = 0
        } else if (++streak >= options.periods) {
            streak = 0
            val lowered = maxOf(floor, limit / 2)
            if (lowered < limit) {
                bulkhead.limit(lowered)
                decreases++
                logger.info {
                    "The queries of store ${bulkhead.store} give way to its writes: $limit at once, now $lowered."
                }
            }
        }
        lastEvaluationFailure = null
    }

    @Synchronized
    internal fun recordEvaluationFailure(failureType: String) {
        evaluationFailureCount.incrementAndGet()
        lastEvaluationFailure = failureType
    }

    private fun presses(sample: WritePressureSample): Boolean {
        if (sample.waitingForConnection >= options.connectionWaits) return true
        val p90 = sample.appendP90 ?: return false
        val baseline = sample.baseline ?: return false
        return p90 > baseline * options.latencyFactor && p90 - baseline >= options.minRise
    }

    override fun toString(): String =
        "AdaptiveQueryLimit(store=${bulkhead.store}, limit=${bulkhead.limit}, floor=$floor, " +
            "ceiling=${bulkhead.ceiling})"

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

/**
 * Evaluates every one of [limits] each [interval], from [start] to [close]. An evaluation that fails is
 * recorded in [evaluationFailures] / [failingStores] (and on the failing [AdaptiveQueryLimit]) and logged; the next
 * one runs all the same. A fatal error ([Fatals.fatalIn]) is not: it is thrown on, and ends the evaluations.
 */
@InternalWowApi
class AdaptiveQueryLimits(
    val limits: List<AdaptiveQueryLimit>,
    private val interval: Duration = AdaptiveLimitOptions.DEFAULT_INTERVAL,
    context: CoroutineContext = Dispatchers.Default,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + context)
    private val evaluationFailureCount = AtomicLong(0)
    private val failingByStore = ConcurrentHashMap<String, String>()

    @Volatile
    private var evaluating: Job? = null

    /** Total number of non-fatal evaluation failures observed across all managed [limits]. */
    val evaluationFailures: Long
        get() = evaluationFailureCount.get()

    /** Stores whose most recent evaluation failed, mapped to the value-free failure class name. */
    val failingStores: Map<String, String>
        get() = failingByStore.toMap()

    init {
        require(interval.isPositive()) { "The evaluation interval is positive, not $interval." }
    }

    /**
     * Starts evaluating, the first one [interval] from now; starting twice, or with no limits, does nothing. The
     * evaluations run with [context] added to the scope's, as a handler of the fatal error that ends them.
     */
    @Synchronized
    @JvmOverloads
    fun start(context: CoroutineContext = EmptyCoroutineContext) {
        if (evaluating != null || limits.isEmpty()) return
        evaluating = scope.launch(context) {
            while (true) {
                delay(interval)
                evaluate()
            }
        }
    }

    /** Evaluates every limit once. */
    @Suppress("TooGenericExceptionCaught") // A failed evaluation is recorded and logged; later periods still run.
    fun evaluate() {
        limits.forEach { limit ->
            try {
                limit.evaluate()
                failingByStore.remove(limit.bulkhead.store)
            } catch (failure: Throwable) {
                Fatals.fatalIn(failure)?.let { throw it }
                val failureType = failure.javaClass.name
                evaluationFailureCount.incrementAndGet()
                failingByStore[limit.bulkhead.store] = failureType
                limit.recordEvaluationFailure(failureType)
                logger.warn(failure) { "Failed to evaluate $limit; evaluating again in $interval." }
            }
        }
    }

    override fun close() {
        scope.cancel()
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
