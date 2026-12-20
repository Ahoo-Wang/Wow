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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AttemptWatch
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.RetryDefaults
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How a failing call is retried: at most [maxAttempts] calls in all, waiting [initialBackoff] after the first
 * failure and [multiplier] times longer after each next one, never longer than [maxBackoff]. A handler's attempt
 * that runs longer than [timeout] is cancelled and counts as failed; infinite by default, for a policy that applies
 * no timeout (a read's, a timer's). A subscription's handlers have [SubscriptionOptions.retry]'s, 5 minutes by
 * default ([DEFAULT_HANDLER_TIMEOUT]).
 */
class RetryPolicy @InternalWowApi constructor(
    val maxAttempts: Int = HandlerRetry.DEFAULT_MAX_ATTEMPTS,
    val initialBackoff: Duration = 100.milliseconds,
    val maxBackoff: Duration = 5.seconds,
    val multiplier: Double = 2.0,
    val timeout: Duration = Duration.INFINITE,
) {
    init {
        require(maxAttempts >= 1) { "A call is attempted at least once." }
        require(!initialBackoff.isNegative() && initialBackoff <= maxBackoff) {
            "The initial backoff lies between zero and the maximum backoff."
        }
        require(multiplier >= 1.0) { "A backoff never shrinks." }
        require(timeout.isPositive()) { "The timeout of an attempt is positive." }
    }

    /**
     * This policy with the settings [retry] gives in place of its own. An initial backoff longer than this
     * policy's maximum raises the maximum to it, unless [retry] gives the maximum too.
     */
    fun with(retry: HandlerRetry?): RetryPolicy {
        if (retry == null || retry.isEmpty) {
            return this
        }
        val initial = retry.initialBackoff ?: initialBackoff
        return RetryPolicy(
            maxAttempts = retry.maxAttempts ?: maxAttempts,
            initialBackoff = initial,
            maxBackoff = retry.maxBackoff ?: maxBackoff.coerceAtLeast(initial),
            multiplier = retry.multiplier ?: multiplier,
            timeout = retry.timeout ?: timeout,
        )
    }

    /** The wait after [failures] failed calls (1 for the first). */
    fun backoff(failures: Int): Duration = RetryDefaults.backoff(initialBackoff, maxBackoff, multiplier, failures)

    override fun equals(other: Any?): Boolean =
        this === other || other is RetryPolicy && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "RetryPolicy(" +
        "maxAttempts=$maxAttempts, initialBackoff=$initialBackoff, maxBackoff=$maxBackoff, multiplier=$multiplier, timeout=$timeout)"

    private fun valueFields(): List<Any?> = listOf(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)

    /** This RetryPolicy with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        maxAttempts: Int = this.maxAttempts,
        initialBackoff: Duration = this.initialBackoff,
        maxBackoff: Duration = this.maxBackoff,
        multiplier: Double = this.multiplier,
        timeout: Duration = this.timeout,
    ): RetryPolicy = RetryPolicy(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)

    companion object {
        /** A RetryPolicy of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            maxAttempts: Int = HandlerRetry.DEFAULT_MAX_ATTEMPTS,
            initialBackoff: Duration = 100.milliseconds,
            maxBackoff: Duration = 5.seconds,
            multiplier: Double = 2.0,
            timeout: Duration = Duration.INFINITE
        ): RetryPolicy = RetryPolicy(maxAttempts, initialBackoff, maxBackoff, multiplier, timeout)
    }
}

/**
 * The tuning of a [SubscriptionRuntime].
 *
 * - [maxInFlight]: the live entries one subscription may hold in one partition between its checkpoint and the last
 *   entry it took, bounding what a crash replays, and the separate cap on concurrent automatic or requested parked
 *   retries in that partition (each streaming its aggregate's entries in a bounded 512-entry window, not its whole
 *   history); a subscription that reaches its live bound stops taking entries from the shared tail and catches up on
 *   its own once it has room.
 * - [retry]: how a failing handler is retried before its aggregate is parked, unless its subscription has a budget of
 *   its own ([retryOf]); an attempt runs at most [DEFAULT_HANDLER_TIMEOUT] (5 minutes) by default, and
 *   [Duration.INFINITE] asks for none. An attempt past its timeout is ended by its worker's watch ([AttemptWatch]),
 *   which sweeps the worker's lanes every tenth of the timeout, at least every 100 ms: no sooner than the timeout,
 *   no later than the timeout and that period (a 10-second timeout by 11 seconds, 5 minutes by 5 and a half).
 * - [checkpointInterval]: how often each subscription saves its checkpoint; [SubscriptionRuntime.stop] saves too.
 * - [stopTimeout]: how long a stop waits for the handlers in flight before abandoning them; an abandoned entry is
 *   above the saved checkpoint, so it is handled again after the restart.
 * - [readRetry]: the backoff of a log read or a store write that failed; they are retried until the runtime stops.
 *   Its [RetryPolicy.maxAttempts] is the attempts after which the failure is logged as an error and retried at the
 *   maximum backoff ([retryForever]).
 * - [starts]: by subscription ([SubscriptionId]), where a subscription without a checkpoint in a partition starts
 *   instead of where its handler says (a projection from the beginning, a reactor or a saga from the end), as
 *   `wow.subscriptions.[<context>.<name>].start` configures it. A subscription with a checkpoint goes on from it.
 * - [parked]: how the parked entries are retried over the long horizon.
 * - [retries]: by subscription ([SubscriptionId]), the in-process retry budget the host gives it, as
 *   `wow.subscriptions.[<context>.<name>].retry.*` configures it: each setting given replaces the handler's own (`@Retry`,
 *   [Subscription.retry]), each one not given is the handler's, else [retry]'s.
 * - [systemic]: when a subscription takes its failures for systemic and pauses its partition instead of charging and
 *   parking the aggregates.
 * - [backpressure]: how a subscription retries an entry whose downstream asked it to come back later, and throttles
 *   its partition meanwhile.
 * - [maxCatchUps]: the partitions a node catches up at once, all its subscription runtimes together; 0 for no bound.
 *   A partition whose subscriptions start behind the head of its source by more than 512 entries (a history
 *   migrate-data imported, a long stop, a node that died with its subscriptions lagging) waits for a permit before it
 *   reads, in the order the partitions asked, and gives it back once each of its subscriptions has taken every entry
 *   up to that head, paused on a systemic failure, or taken nothing for 30 seconds. So a node catching up on a large
 *   backlog keeps its store for its commands. One behind by 512 or less is not catching up and reads at once: the gap
 *   a hand-over or a fail-over leaves fits, so such a partition never waits for another's catch-up.
 * - [stalledAfter]: how long one attempt of a handler runs before its partition is reported stalled
 *   ([StalledPartition]): its age in `wow.subscription.stalled`, a `stalled` detail in the health, one log line as it
 *   starts and one as it clears. By subscription ([SubscriptionId]), [stalledAfters] gives it apart, as
 *   `wow.subscriptions.[<context>.<name>].stalled-after` and a job's `wow.schedules.<job>.stalled-after` configure it.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class SubscriptionOptions @InternalWowApi constructor(
    val maxInFlight: Int = 1_024,
    val retry: RetryPolicy = RetryPolicy(timeout = DEFAULT_HANDLER_TIMEOUT),
    val checkpointInterval: Duration = 1.seconds,
    val stopTimeout: Duration = 10.seconds,
    val readRetry: RetryPolicy = RetryPolicy(
        maxAttempts = 5,
        initialBackoff = 100.milliseconds,
        maxBackoff = 5.seconds
    ),
    @property:InternalWowApi
    val starts: Map<SubscriptionId, SubscriptionStart> = emptyMap(),
    val parked: ParkedRetryOptions = ParkedRetryOptions(),
    val retries: Map<SubscriptionId, HandlerRetry> = emptyMap(),
    val systemic: SystemicFailureOptions = SystemicFailureOptions(),
    val backpressure: BackpressureOptions = BackpressureOptions(),
    val maxCatchUps: Int = DEFAULT_MAX_CATCH_UPS,
    val stalledAfter: Duration = DEFAULT_STALLED_AFTER,
    val stalledAfters: Map<SubscriptionId, Duration> = emptyMap(),
) {
    init {
        require(maxInFlight >= 1) { "A subscription holds at least one entry in flight." }
        (stalledAfters.values + stalledAfter).forEach(::checkStalledAfter)
        require(maxCatchUps >= 0) { "The partitions a node catches up at once are never negative; 0 bounds none." }
        require(checkpointInterval.isPositive()) { "The checkpoint interval is positive." }
        require(!stopTimeout.isNegative()) { "The stop timeout is never negative." }
    }

    /**
     * How [subscription]'s failing handler is retried before its aggregate is parked: the host's
     * [retries] for its name, over its handler's own [Subscription.retry], over [retry].
     */
    @InternalWowApi
    fun retryOf(subscription: Subscription): RetryPolicy {
        val configured = retries[subscription.id]
        val own = configured?.over(subscription.retry) ?: subscription.retry
        return try {
            retry.with(own)
        } catch (invalid: IllegalArgumentException) {
            throw IllegalArgumentException(
                "The retry budget of subscription ${subscription.name}: ${invalid.message}",
                invalid
            )
        }
    }

    /** How long one attempt of [subscription]'s handler runs before its partition is reported stalled. */
    @InternalWowApi
    fun stalledAfterOf(subscription: SubscriptionId): Duration = stalledAfters[subscription] ?: stalledAfter

    /** This SubscriptionOptions with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        maxInFlight: Int = this.maxInFlight,
        retry: RetryPolicy = this.retry,
        checkpointInterval: Duration = this.checkpointInterval,
        stopTimeout: Duration = this.stopTimeout,
        readRetry: RetryPolicy = this.readRetry,
        starts: Map<SubscriptionId, SubscriptionStart> = this.starts,
        parked: ParkedRetryOptions = this.parked,
        retries: Map<SubscriptionId, HandlerRetry> = this.retries,
        systemic: SystemicFailureOptions = this.systemic,
        backpressure: BackpressureOptions = this.backpressure,
        maxCatchUps: Int = this.maxCatchUps,
        stalledAfter: Duration = this.stalledAfter,
        stalledAfters: Map<SubscriptionId, Duration> = this.stalledAfters,
    ): SubscriptionOptions = SubscriptionOptions(
        maxInFlight,
        retry,
        checkpointInterval,
        stopTimeout,
        readRetry,
        starts,
        parked,
        retries,
        systemic,
        backpressure,
        maxCatchUps,
        stalledAfter,
        stalledAfters,
    )

    override fun equals(other: Any?): Boolean =
        this === other || other is SubscriptionOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "SubscriptionOptions(maxInFlight=$maxInFlight, retry=$retry, checkpointInterval=$checkpointInterval, " +
            "stopTimeout=$stopTimeout, readRetry=$readRetry, starts=$starts, parked=$parked, retries=$retries, " +
            "systemic=$systemic, backpressure=$backpressure, maxCatchUps=$maxCatchUps, stalledAfter=$stalledAfter, " +
            "stalledAfters=$stalledAfters)"

    private fun valueFields(): List<Any?> = listOf(
        maxInFlight,
        retry,
        checkpointInterval,
        stopTimeout,
        readRetry,
        starts,
        parked,
        retries,
        systemic,
        backpressure,
        maxCatchUps,
        stalledAfter,
        stalledAfters,
    )
}

/** The partitions a node catches up at once by default ([SubscriptionOptions.maxCatchUps]). */
private const val DEFAULT_MAX_CATCH_UPS = 2

/**
 * How long an attempt runs before its partition is reported stalled by default ([SubscriptionOptions.stalledAfter]):
 * well past what a handler that keeps up takes, and well before the handler's timeout (5 minutes) ends it, so an
 * operator sees an attempt that hangs minutes before it is retried, and about 24 minutes before its aggregate parks.
 */
private val DEFAULT_STALLED_AFTER: Duration = 1.minutes

/**
 * How long one attempt of a subscription's handler runs by default before it is cancelled and counts as a failed,
 * recoverable attempt ([me.ahoo.wow.kernel.HandlerTimeoutException]): retried, then parked, so a handler that never
 * returns no longer holds its partition's watermark for good.
 *
 * Do not lower it below what Wow's own work in a handler may legitimately take before it fails in its own class. A
 * subscription that sends to Kafka (the transport sink, the command intake's receipts, a saga's commands to another
 * context) waits for the broker up to the producer's `delivery.timeout.ms` (2 minutes, Kafka's default, which Wow
 * keeps) plus up to `max.block.ms` (1 minute): about 3 minutes before the send fails as the transport's systemic
 * failure, which pauses the partition for as long as the broker is out. A handler timeout below that ends the attempt
 * first, as its aggregate's own failure ([me.ahoo.wow.kernel.AggregateOwnFailure]), which pauses nothing: every
 * aggregate of the sink parks on its own budget during the outage. The rest of Wow's work in a handler is bounded
 * lower: a store call at 30 seconds (`operation-timeout`), a saga's call to a peer at 30 seconds (`wow.peer.timeout`),
 * a wait at 60 seconds (`wow.wait.max-timeout`).
 *
 * What it costs: a handler that hangs parks its aggregate after its attempts, 5 × 5 minutes and the backoffs, about
 * 25 minutes, during which its entry holds the watermark (the partition stops taking entries once `maxInFlight` wait
 * behind it). A parked aggregate's retry, automatic or an operator's, costs up to the same again for each entry it
 * replays, every entry of the aggregate from its parked version on (the backlog its parking held back), and stops at
 * the first that fails; the aggregate's new entries that arrive while it runs from a ledger entry hold no window slot:
 * they are held as a parked one's are and read on to by the retry ([ParkStates], #9782), so the partition goes on.
 * Entries queued before it runs, and those arriving after its last read until it resolves, wait behind it in their
 * slots. A subscription whose handlers are known to be quick sets a shorter one (`@Retry(timeout)`).
 */
internal val DEFAULT_HANDLER_TIMEOUT: Duration = 5.minutes

/**
 * How a subscription answers backpressure: a failure classified
 * [me.ahoo.wow.spi.subscription.FailureClass.BACKPRESSURE], a downstream that is up but asked to be called later. The
 * entry is retried at most [maxAttempts] times, then its aggregate parks as after any spent budget; it never pauses the
 * partition. The wait before the next attempt starts at [initialBackoff], doubles to at most [maxBackoff], is shortened
 * by up to [jitter] (a share, 0 to 1) at random so the lanes do not retry in step, and is at least the downstream's
 * `Retry-After`. Meanwhile the partition is throttled: each backpressure halves the handlings it runs at once, down to
 * [minConcurrency], and each success raises it by half again, back to the in-flight bound (at once when no handling
 * waits under the limit).
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class BackpressureOptions @InternalWowApi constructor(
    val maxAttempts: Int = RetryDefaults.BACKPRESSURE_MAX_ATTEMPTS,
    val initialBackoff: Duration = 100.milliseconds,
    val maxBackoff: Duration = 10.seconds,
    val jitter: Double = 0.5,
    val minConcurrency: Int = 1,
) {
    init {
        require(maxAttempts >= 1) { "A backpressured entry is attempted at least once." }
        require(initialBackoff.isPositive() && initialBackoff <= maxBackoff) {
            "The backpressure backoff is positive and at most the maximum backoff."
        }
        require(jitter in 0.0..1.0) { "The jitter is a share of the backoff, from 0 to 1." }
        require(minConcurrency >= 1) { "A throttled partition still runs at least one handling at once." }
    }

    private val retries = RetryPolicy(initialBackoff = initialBackoff, maxBackoff = maxBackoff)

    /**
     * The wait after the [failures]th backpressure in a row (1 for the first): the backoff, shortened by [jitter] times
     * [random] (from 0 to 1), and at least [retryAfter].
     */
    internal fun backoff(failures: Int, retryAfter: Duration?, random: Double): Duration {
        val backoff = retries.backoff(failures)
        return (backoff * (1 - jitter * random)).coerceAtLeast(retryAfter ?: Duration.ZERO)
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is BackpressureOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "BackpressureOptions(maxAttempts=$maxAttempts, initialBackoff=$initialBackoff, maxBackoff=$maxBackoff, " +
            "jitter=$jitter, minConcurrency=$minConcurrency)"

    private fun valueFields(): List<Any?> = listOf(maxAttempts, initialBackoff, maxBackoff, jitter, minConcurrency)
}

/**
 * When a subscription pauses a partition on a systemic failure: at once on a failure classified
 * [me.ahoo.wow.spi.subscription.FailureClass.SYSTEMIC]; and when [failingAggregates] different aggregates failed with a
 * recoverable one within [window], with no handling succeeding since (0 turns that off), a failure Wow has established
 * is its aggregate's own not counted ([me.ahoo.wow.kernel.AggregateOwnFailure]: a handler's timeout, say). While
 * paused, one attempt at a time probes whether what failed is back, the first [initialBackoff] after the pause, each
 * next one twice as long after the previous one failed, at most [maxBackoff].
 *
 * No pause rests on inference alone for longer than [maxInferredPause]: a handler defect that several aggregates meet
 * looks like an outage, and no success may come to end it. Once [maxInferredPause] has passed with no handling
 * succeeding and no failure classified systemic (since the pause began, or since the last one during it), the next
 * failure ends the pause; from then on, until a handling succeeds, each failure is charged to its aggregate, which
 * parks once its budget is spent, and no count pauses the partition. An outage whose probes keep failing systemic stays
 * paused as long as it lasts.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class SystemicFailureOptions @InternalWowApi constructor(
    val failingAggregates: Int = 3,
    val window: Duration = 10.seconds,
    val initialBackoff: Duration = 1.seconds,
    val maxBackoff: Duration = 30.seconds,
    val maxInferredPause: Duration = 1.minutes,
) {
    init {
        require(failingAggregates == 0 || failingAggregates >= 2) {
            "A pause takes at least two failing aggregates, or 0 for none; not $failingAggregates."
        }
        require(window.isPositive()) { "The window of the failing aggregates is positive." }
        require(initialBackoff.isPositive() && initialBackoff <= maxBackoff) {
            "The probe backoff is positive and at most the maximum backoff."
        }
        require(maxInferredPause.isPositive() && maxInferredPause.isFinite()) {
            "The longest pause with no systemic failure is positive and finite."
        }
    }

    private val probes = RetryPolicy(initialBackoff = initialBackoff, maxBackoff = maxBackoff)

    /** The wait before the probe after [failures] failed probes and the one that paused (1 for the first probe). */
    internal fun backoff(failures: Int): Duration = probes.backoff(failures)

    override fun equals(other: Any?): Boolean =
        this === other || other is SystemicFailureOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "SystemicFailureOptions(failingAggregates=$failingAggregates, window=$window, initialBackoff=$initialBackoff, " +
            "maxBackoff=$maxBackoff, maxInferredPause=$maxInferredPause)"

    private fun valueFields(): List<Any?> =
        listOf(failingAggregates, window, initialBackoff, maxBackoff, maxInferredPause)
}

/**
 * How a [SubscriptionRuntime] retries its parked entries over the long horizon (9.x
 * `CompensationScheduler`): every [scanInterval] it reads its subscriptions' ledger entries and, in each partition it
 * runs, retries those whose next retry is due ([me.ahoo.wow.spi.ledger.ParkedAggregate.nextRetryAt]) and runs the
 * requests an operator left on them.
 *
 * An entry's retry spec is the one an operator applied to it, else its subscription's in [specs] (by
 * [SubscriptionId], as `wow.subscriptions.[<context>.<name>].parked.*` configures it), else [spec]
 * (`wow.subscription.parked.*`).
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
class ParkedRetryOptions @InternalWowApi constructor(
    val spec: ParkedRetrySpec = ParkedRetrySpec(),
    val specs: Map<SubscriptionId, ParkedRetrySpec> = emptyMap(),
    val scanInterval: Duration = 10.seconds,
) {
    init {
        require(scanInterval.isPositive()) { "The scan interval of the parked entries is positive." }
    }

    /** The retry spec of [subscription]'s entries that no operator applied one to. */
    @InternalWowApi
    fun specOf(subscription: SubscriptionId): ParkedRetrySpec = specs[subscription] ?: spec

    /** The retry spec [entry] is retried by: its own, else its subscription's. */
    fun specOf(entry: ParkedAggregate): ParkedRetrySpec = entry.retrySpec ?: specOf(entry.subscription)

    /** This ParkedRetryOptions with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        spec: ParkedRetrySpec = this.spec,
        specs: Map<SubscriptionId, ParkedRetrySpec> = this.specs,
        scanInterval: Duration = this.scanInterval,
    ): ParkedRetryOptions = ParkedRetryOptions(spec, specs, scanInterval)

    override fun equals(other: Any?): Boolean =
        this === other || other is ParkedRetryOptions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "ParkedRetryOptions(spec=$spec, specs=$specs, scanInterval=$scanInterval)"

    private fun valueFields(): List<Any?> = listOf(spec, specs, scanInterval)
}

/**
 * Calls [block] until it succeeds, waiting [policy]'s backoff between failures and logging each one as a failure
 * to [action]; cancellation stops it.
 *
 * [failed] hears each failure, before the backoff.
 *
 * [RetryPolicy.maxAttempts] is the budget of attempts before the failure is taken as lasting
 * (`wow.subscription.read-retry.error-after-attempts`): until it is spent, each failure is a warning and the backoff grows; once
 * it is, each further failure is an error, for an operator to see, and the call is retried at the maximum backoff. It
 * is never given up: nothing would read the partition again, and the node keeps its lease.
 */
@Suppress("TooGenericExceptionCaught") // Whatever failed is retried; only cancellation stops.
internal suspend fun <T> retryForever(
    policy: RetryPolicy,
    action: () -> String,
    failed: (Exception) -> Unit = {},
    block: suspend () -> T,
): T {
    var failures = 0
    while (true) {
        try {
            return block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failures++
            failed(failure)
            val backoff = readBackoff(policy, failures)
            if (failures < policy.maxAttempts) {
                logger.warn(failure) { "Failed to ${action()} (attempt $failures); retrying in $backoff." }
            } else {
                logger.error(failure) {
                    "Failed to ${action()} $failures times, spending its ${policy.maxAttempts} attempts; still " +
                        "retrying, every $backoff."
                }
            }
            delay(backoff)
        }
    }
}

/**
 * The wait after [failures] failed calls under [policy] in [retryForever]: its backoff while attempts are left, its
 * maximum backoff once [RetryPolicy.maxAttempts] are spent.
 */
internal fun readBackoff(policy: RetryPolicy, failures: Int): Duration =
    if (failures < policy.maxAttempts) policy.backoff(failures) else policy.maxBackoff

private val logger = KotlinLogging.logger {}
