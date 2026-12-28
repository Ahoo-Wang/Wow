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

package me.ahoo.wow.spring.boot.node

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.runtime.subscription.BackpressureOptions
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.checkStalledAfter
import me.ahoo.wow.spi.config.configNotNull
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.transport.PortProviders.Companion.configured
import java.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/** The runtime's own defaults, which these keys default to. */
internal val DEFAULT_SUBSCRIPTION = SubscriptionOptions()
private val DEFAULT_PARKED = ParkedRetryOptions()
private val DEFAULT_SYSTEMIC = SystemicFailureOptions()
private val DEFAULT_BACKPRESSURE = BackpressureOptions()

/** How the node's subscriptions run, retry their failures and park what keeps failing. */
@InternalWowApi
class SubscriptionProperties {
    /**
     * The live entries one subscription may hold in one partition from the first it has not finished to the last it
     * took (a crash replays them, and those finished since the checkpoint was last saved), and the separate cap on
     * concurrent automatic or requested parked retries in that partition (each streaming its aggregate's entries in a
     * bounded 512-entry window, not its whole history).
     */
    var maxInFlight: Int = DEFAULT_SUBSCRIPTION.maxInFlight

    /** How often each subscription saves its checkpoint; a stop saves it too. */
    var checkpointInterval: Duration = DEFAULT_SUBSCRIPTION.checkpointInterval.toJavaDuration()

    /**
     * How long a stop waits for the handlers in flight before abandoning them; an abandoned entry is handled
     * again after the restart.
     */
    var stopTimeout: Duration = DEFAULT_SUBSCRIPTION.stopTimeout.toJavaDuration()

    /**
     * How a failing handler is retried in process before its aggregate is parked; a subscription's
     * `wow.subscriptions.[<context>.<name>].retry.*` and its handler's `@Retry` come before it.
     */
    var retry: RetryProperties = RetryProperties.of(DEFAULT_SUBSCRIPTION.retry)

    /**
     * How a failing read of the log, or write of a store, is retried: until the node stops, the backoff growing
     * for `error-after-attempts` (5) attempts, after which each failure is logged as an error and retried at
     * `max-backoff`, so a long outage does not stop the subscription.
     */
    var readRetry: ReadRetryProperties = ReadRetryProperties.of(DEFAULT_SUBSCRIPTION.readRetry)

    /** How the parked entries are retried automatically, over minutes and hours. */
    var parked: ParkedProperties = ParkedProperties()

    /**
     * When a partition pauses on a systemic failure, such as a database that is down, instead of parking every
     * aggregate that fails.
     */
    var systemic: SystemicProperties = SystemicProperties()

    /** How a handler whose downstream pushes back is retried, and its partition throttled. */
    var backpressure: BackpressureProperties = BackpressureProperties()

    /**
     * The partitions the node catches up at once, all its subscriptions together: this many of its own logs, and apart
     * from them this many of the topics it reads, so neither waits for the other's backlog; 0 for no bound. In a
     * partition, the subscriptions that start behind the head by more than 512 entries (a history migrate-data
     * imported, a long stop) wait for its turn before they read, so the node keeps its store for its commands while it
     * catches up; those behind by less, as a hand-over leaves them, read at once. More do not catch up sooner on one
     * store, and raise the latency of the commands meanwhile.
     */
    var maxCatchUps: Int = DEFAULT_SUBSCRIPTION.maxCatchUps

    /**
     * How long one attempt of a handler runs before its partition is reported stalled: `wow.subscription.stalled` gives
     * how long, the health a `stalled` detail, and the log one line as it starts and one as it clears.
     * `wow.subscriptions.[<context>.<name>].stalled-after`, and a job's `wow.schedules.<job>.stalled-after`, give it
     * apart.
     */
    var stalledAfter: Duration = DEFAULT_SUBSCRIPTION.stalledAfter.toJavaDuration()

    /** These options, with the starts, the parked retry specs and the retry budgets [subscriptions] configure. */
    fun options(subscriptions: Map<String, SubscriptionSettingsProperties> = emptyMap()): SubscriptionOptions {
        val spec = parked.spec()
        val global = retry.policy()
        val byId = subscriptions.mapKeys { (key, _) -> subscriptionOf(key) }
        // Each entry's settings are read under its own key, so a value one refuses names it, not wow.subscription.
        val entries = subscriptions.map { (key, settings) ->
            configured("wow.subscriptions.[$key]") {
                // The budget over the global one, as each subscription's is: a conflict of the two is this entry's.
                val retry = settings.retry.handlerRetry()?.also { global.with(it) }
                settings.stalledAfter?.let { checkStalledAfter(it.toKotlinDuration()) }
                Triple(subscriptionOf(key), settings.parked.specOver(spec), retry)
            }
        }
        val stalledAfters = byId.mapNotNull { (id, settings) ->
            settings.stalledAfter?.let { id to it.toKotlinDuration() }
        }
        return SubscriptionOptions(
            maxInFlight = maxInFlight,
            retry = global,
            checkpointInterval = checkpointInterval.toKotlinDuration(),
            stopTimeout = stopTimeout.toKotlinDuration(),
            readRetry = readRetry.policy(),
            starts = subscriptions.mapNotNull { (key, settings) ->
                settings.start?.takeIf { it.isNotBlank() }?.let { raw ->
                    subscriptionOf(key) to configured("wow.subscriptions.[$key].start") { SubscriptionStart.parse(raw) }
                }
            }.toMap(),
            parked = ParkedRetryOptions(
                spec = spec,
                specs = entries.mapNotNull { (id, parked, _) -> parked?.let { id to it } }.toMap(),
                scanInterval = parked.scanInterval.toKotlinDuration(),
            ),
            retries = entries.mapNotNull { (id, _, retry) -> retry?.let { id to it } }.toMap(),
            systemic = systemic.options(),
            backpressure = backpressure.options(),
            maxCatchUps = maxCatchUps,
            stalledAfter = stalledAfter.toKotlinDuration(),
            stalledAfters = stalledAfters.toMap(),
        )
    }

    /**
     * The subscription `wow.subscriptions.[<key>]` configures, refused unless it reads `<context>.<name>`: a
     * [WowConfigurationException] of the key.
     */
    private fun subscriptionOf(key: String): SubscriptionId = configNotNull(
        SubscriptionId.parse(key),
        "wow.subscriptions.[$key]",
        "Name it by its context and name, wow.subscriptions.[<context>.<name>], such as " +
            "wow.subscriptions.[shop.CartSaga.onOrderCreated].",
        key,
    ) { "wow.subscriptions.[$key] names no subscription: a subscription is configured by its context and name." }
}

/**
 * How a subscription answers backpressure: a downstream that is up but asks to be called later
 * (`wow.command.busy`, `wow.wait.timeout`, `wow.query.busy`, a 429 with `Retry-After`). The entry is retried, then
 * its aggregate parks; it never pauses the partition. Live handlings and parked retries throttle apart: each
 * backpressure halves the handlings its side runs at once, and each success raises them again.
 */
@InternalWowApi
class BackpressureProperties {
    /** The most attempts of an entry that meets backpressure before its aggregate parks. */
    var maxAttempts: Int = DEFAULT_BACKPRESSURE.maxAttempts

    /** The wait before the first retry; it doubles at each next one. */
    var initialBackoff: Duration = DEFAULT_BACKPRESSURE.initialBackoff.toJavaDuration()

    /** The longest wait between two retries; a downstream's longer `Retry-After` still counts. */
    var maxBackoff: Duration = DEFAULT_BACKPRESSURE.maxBackoff.toJavaDuration()

    /**
     * The share of each wait, 0 to 1, by which it is shortened at random, so that retries do not come in step.
     */
    var jitter: Double = DEFAULT_BACKPRESSURE.jitter

    /** The fewest live handlings, and separately parked retries, a throttled partition runs at once. */
    var minConcurrency: Int = DEFAULT_BACKPRESSURE.minConcurrency

    fun options(): BackpressureOptions = BackpressureOptions(
        maxAttempts = maxAttempts,
        initialBackoff = initialBackoff.toKotlinDuration(),
        maxBackoff = maxBackoff.toKotlinDuration(),
        jitter = jitter,
        minConcurrency = minConcurrency,
    )
}

/**
 * When a subscription pauses its partition on a systemic failure: at once on a failure classified systemic, or
 * when enough different aggregates failed within a window with no handling succeeding since. While paused, one
 * attempt at a time probes until a handling succeeds, or until `max-inferred-pause` passes with no failure classified
 * systemic. Failures are classified by Wow's own rules first, then a handler's
 * `@Retry(recoverable, unrecoverable, systemic)`, then the `FailureClassifier` beans, then the modules' on the
 * classpath, then the built-in SPI rules.
 */
@InternalWowApi
class SystemicProperties {
    /**
     * How many different aggregates failing within `window` pause the partition, a handler's timeout not counted; 0
     * turns that off.
     */
    var failingAggregates: Int = DEFAULT_SYSTEMIC.failingAggregates

    /** The window in which `failing-aggregates` failures pause the partition. */
    var window: Duration = DEFAULT_SYSTEMIC.window.toJavaDuration()

    /** The wait before the first probe of a paused partition; it doubles at each next one. */
    var initialBackoff: Duration = DEFAULT_SYSTEMIC.initialBackoff.toJavaDuration()

    /** The longest wait between two probes of a paused partition. */
    var maxBackoff: Duration = DEFAULT_SYSTEMIC.maxBackoff.toJavaDuration()

    /**
     * How long a paused partition waits with no handling succeeding and no failure classified systemic: the next
     * failure past it ends the pause, and each failure is then charged to its aggregate, which parks once its budget is
     * spent, until a handling succeeds. An outage whose probes keep failing systemic stays paused.
     */
    var maxInferredPause: Duration = DEFAULT_SYSTEMIC.maxInferredPause.toJavaDuration()

    fun options(): SystemicFailureOptions = SystemicFailureOptions(
        failingAggregates = failingAggregates,
        window = window.toKotlinDuration(),
        initialBackoff = initialBackoff.toKotlinDuration(),
        maxBackoff = maxBackoff.toKotlinDuration(),
        maxInferredPause = maxInferredPause.toKotlinDuration(),
    )
}

/**
 * The automatic retries of parked entries over minutes and hours; per subscription,
 * `wow.subscriptions.[<context>.<name>].parked.*` overrides them.
 */
@InternalWowApi
class ParkedProperties {
    /** The most automatic retries of a parked entry; 0 turns them off. */
    var maxRetries: Int = DEFAULT_PARKED.spec.maxRetries

    /**
     * The wait before the first retry after the failure; each next one waits twice as long after the previous one
     * started.
     */
    var initialBackoff: Duration = DEFAULT_PARKED.spec.initialBackoff.toJavaDuration()

    /**
     * How long a claim on the entry holds before another owner may act on it, such as the partition's next owner: a
     * retry's, before another retry may start, and that of an operator's request the owner took, before it is run
     * again. It cancels nothing.
     */
    var claimTtl: Duration = DEFAULT_PARKED.spec.claimTtl.toJavaDuration()

    /** How often each node scans its subscriptions' parked entries for retries that are due. */
    var scanInterval: Duration = DEFAULT_PARKED.scanInterval.toJavaDuration()

    fun spec(): ParkedRetrySpec =
        ParkedRetrySpec(maxRetries, initialBackoff.toKotlinDuration(), claimTtl.toKotlinDuration())
}

/**
 * One subscription's retry spec of its parked entries, each setting not given being `wow.subscription.parked`'s.
 */
@InternalWowApi
class ParkedSpecProperties {
    /** How many automatic retries a parked entry of the subscription gets, over `wow.subscription.parked`'s. */
    var maxRetries: Int? = null

    /** The wait before the first automatic retry, over `wow.subscription.parked`'s. */
    var initialBackoff: Duration? = null

    /** How long a claim on the entry holds (a retry's, an operator's request's), over `wow.subscription.parked`'s. */
    var claimTtl: Duration? = null

    /** The spec these settings give over [base], null when none is given. */
    fun specOver(base: ParkedRetrySpec): ParkedRetrySpec? {
        if (maxRetries == null && initialBackoff == null && claimTtl == null) {
            return null
        }
        return ParkedRetrySpec(
            maxRetries ?: base.maxRetries,
            initialBackoff?.toKotlinDuration() ?: base.initialBackoff,
            claimTtl?.toKotlinDuration() ?: base.claimTtl,
        )
    }
}

/**
 * One subscription's settings. [start] is where it starts in a partition it has no checkpoint in yet: `beginning`,
 * `end`, or an ISO-8601 instant (`2026-10-01T00:00:00Z`), the first entry committed at or after it; unset, its
 * kind's default (a projection from the beginning, a reactor or a saga from the end). A subscription that has a
 * checkpoint goes on from it. [parked] is how its parked entries are retried, over `wow.subscription.parked`.
 * [retry] is its in-process retry budget before it parks, over its handler's `@Retry` and `wow.subscription.retry`.
 * A name the node has no subscription of is refused at startup, and so is the subscription of an `@OnSchedule` job,
 * whose settings are its job's, `wow.schedules.<job>.*`.
 */
@InternalWowApi
class SubscriptionSettingsProperties {
    /** Where the subscription starts in a partition it has no checkpoint in: `beginning`, `end` or an instant. */
    var start: String? = null
    var parked: ParkedSpecProperties = ParkedSpecProperties()
    var retry: RetrySpecProperties = RetrySpecProperties()

    /** How long one of its attempts runs before its partition is reported stalled, over `wow.subscription.stalled-after`. */
    var stalledAfter: Duration? = null
}

/**
 * One subscription's in-process retry budget: each setting given replaces its handler's `@Retry`
 * one, each one not given is the handler's, else `wow.subscription.retry`'s. [timeout] bounds one attempt: one
 * that runs longer is cancelled and counts as failed.
 */
@InternalWowApi
class RetrySpecProperties {
    /** The most attempts of the handler in all, before its aggregate parks. */
    var maxAttempts: Int? = null

    /** The wait after the first failure. */
    var initialBackoff: Duration? = null

    /** The longest wait between two attempts. */
    var maxBackoff: Duration? = null

    /** How many times longer each wait is than the one before; at least 1. */
    var multiplier: Double? = null

    /** How long one attempt may run before it is cancelled and counts as failed; `0`, as long as it takes. */
    var timeout: Duration? = null

    /** How long an entry may spend retrying in place before its aggregate parks; `0`, no time bound. */
    var maxInPlaceDuration: Duration? = null

    /** The budget these settings give, null when none is given. */
    fun handlerRetry(): HandlerRetry? = HandlerRetry(
        maxAttempts = maxAttempts,
        initialBackoff = initialBackoff?.toKotlinDuration(),
        maxBackoff = maxBackoff?.toKotlinDuration(),
        multiplier = multiplier,
        timeout = timeout?.let { if (it.isZero) kotlin.time.Duration.INFINITE else it.toKotlinDuration() },
        maxInPlace = maxInPlaceDuration?.let { if (it.isZero) kotlin.time.Duration.INFINITE else it.toKotlinDuration() },
    ).takeUnless { it.isEmpty }
}
