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

package me.ahoo.wow.query.observe

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Sees the outcome of every query a gateway runs: the hook a host's metrics (9.x `QueryMetricsObserver`, wired by the
 * host in 6.2c), logs ([QueryLogObserver]) and audit trail implement. A query ends in exactly one of [onComplete],
 * [onError] and [onCancel]; when [audits] is set, [onAudit] follows with its [QueryAudit]. A cross-tenant query
 * is audited whatever the observers: its audit is logged at INFO
 * ([QueryAudit.CROSS_TENANT_LOGGER]).
 *
 * [start] observes the query of a [QueryModelRef] as a stage of work: its span and its time, from its admission to its
 * end; the gateway ends the [Observation] it returns once the query ends, telling it the failure it ended with.
 */
@WowSpi
interface QueryObserver {
    fun start(ref: QueryModelRef, queryType: QueryType): Observation = Observation.NONE

    fun onComplete(ref: QueryModelRef, queryType: QueryType) = Unit
    fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) = Unit
    fun onCancel(ref: QueryModelRef, queryType: QueryType) = Unit

    /** Whether this observer wants [onAudit]; the gateway builds audits only when one is wanted or must be logged. */
    val audits: Boolean
        get() = false

    /** One [QueryAudit] per query, when it ends. */
    fun onAudit(audit: QueryAudit) = Unit

    companion object {
        /** Sees nothing. */
        @JvmField
        val NONE: QueryObserver = object : QueryObserver {}

        /** Every observer of [observers], each isolated from the others' failures. */
        @JvmStatic
        fun of(observers: List<QueryObserver>): QueryObserver = when (observers.size) {
            0 -> NONE
            1 -> observers.single()
            else -> CompositeQueryObserver(observers.toList())
        }
    }
}

/**
 * Counts failures of [QueryObserver] callbacks (start, completion, error, cancellation, audit, and observation hooks)
 * and keeps the class name of the most recent failure, surfaced by the `queries` health component (#11565).
 */
@InternalWowApi
class QueryObserverFailures {
    private val count = AtomicLong()

    @Volatile
    private var last: String? = null

    /** Total number of query observer callback failures recorded since start. */
    val failures: Long get() = count.get()

    /** Full class name of the most recent observer failure (never its message), or null while none has failed. */
    val lastFailure: String? get() = last

    internal fun record(failure: Throwable) {
        last = failure.javaClass.name
        count.incrementAndGet()
    }
}

/**
 * Every observer of [observers] flattened so nested composites report into [failures], each isolated from the others'
 * failures.
 */
@OptIn(InternalWowApi::class)
internal fun trackedQueryObserver(
    observers: List<QueryObserver>,
    failures: QueryObserverFailures = QueryObserverFailures(),
): QueryObserver = CompositeQueryObserver(flattenObservers(observers), failures)

@OptIn(InternalWowApi::class)
internal fun observerFailuresOf(observer: QueryObserver): QueryObserverFailures =
    (observer as? CompositeQueryObserver)?.failures ?: QueryObserverFailures()

private fun flattenObservers(observers: List<QueryObserver>): List<QueryObserver> = observers.flatMap {
    when (it) {
        QueryObserver.NONE -> emptyList()
        is CompositeQueryObserver -> flattenObservers(it.observers)
        else -> listOf(it)
    }
}

private class CompositeQueryObserver(
    val observers: List<QueryObserver>,
    @property:OptIn(InternalWowApi::class)
    val failures: QueryObserverFailures? = null,
) : QueryObserver {
    override val audits: Boolean = observers.any { it.audits }

    @OptIn(InternalWowApi::class)
    override fun start(ref: QueryModelRef, queryType: QueryType): Observation = withActiveFailures(failures) {
        val started = observers.map { it.started(ref, queryType, failures) }.filter { it !== Observation.NONE }
        when (started.size) {
            0 -> Observation.NONE
            1 -> started.single()
            else -> CompositeObservation(started)
        }
    }

    @OptIn(InternalWowApi::class)
    override fun onComplete(ref: QueryModelRef, queryType: QueryType) = withActiveFailures(failures) {
        observers.forEach { it.isolated(failures) { onComplete(ref, queryType) } }
    }

    @OptIn(InternalWowApi::class)
    override fun onError(ref: QueryModelRef, queryType: QueryType, error: Throwable) = withActiveFailures(failures) {
        observers.forEach { it.isolated(failures) { onError(ref, queryType, error) } }
    }

    @OptIn(InternalWowApi::class)
    override fun onCancel(ref: QueryModelRef, queryType: QueryType) = withActiveFailures(failures) {
        observers.forEach { it.isolated(failures) { onCancel(ref, queryType) } }
    }

    @OptIn(InternalWowApi::class)
    override fun onAudit(audit: QueryAudit) = withActiveFailures(failures) {
        observers.filter { it.audits }.forEach { it.isolated(failures) { onAudit(audit) } }
    }
}

/**
 * Every observation of [observations]: the first one's context and trace, each one told the outcome and the end. Each
 * is [guarded][GuardedObservation], so one that fails neither fails the query nor keeps the others from being told.
 */
private class CompositeObservation(private val observations: List<Observation>) : Observation {
    override val context: CoroutineContext = observations.first().context

    override fun outcome(outcome: ObservedOutcome) = observations.forEach { it.outcome(outcome) }

    override fun failed(error: Throwable) = observations.forEach { it.failed(error) }

    override fun end() = observations.forEach { it.end() }
}

/**
 * The [observation] of [observer], told the outcome, the failure and the end [isolated][isolated] as its other
 * callbacks are: an observation that throws is logged, recorded in [failures], and fails no query. Its context is read
 * when it is made, inside the observer's start, so an observation whose context throws counts as one the observer
 * failed to start.
 */
@OptIn(InternalWowApi::class)
private class GuardedObservation(
    private val observer: QueryObserver,
    private val observation: Observation,
    private val failures: QueryObserverFailures?,
) : Observation {
    override val context: CoroutineContext = observation.context

    override val trace: Map<String, String>
        get() = observation.trace

    override fun outcome(outcome: ObservedOutcome) = observer.isolated(failures) { observation.outcome(outcome) }

    override fun failed(error: Throwable) = observer.isolated(failures) { observation.failed(error) }

    override fun end() = observer.isolated(failures) { observation.end() }
}

private val log = KotlinLogging.logger { }

private val crossTenantAudit = KotlinLogging.logger(QueryAudit.CROSS_TENANT_LOGGER)

/**
 * Carries the enclosing engine's [QueryObserverFailures] across synchronous observer delegation, including
 * application-wrapped `QueryObserver.of(...)` composites whose own `failures` is null.
 */
@OptIn(InternalWowApi::class)
private val activeFailures = ThreadLocal<QueryObserverFailures>()

@OptIn(InternalWowApi::class)
private inline fun <T> withActiveFailures(failures: QueryObserverFailures?, block: () -> T): T {
    if (failures == null) return block()
    val previous = activeFailures.get()
    if (previous === failures) return block()
    activeFailures.set(failures)
    return try {
        block()
    } finally {
        if (previous == null) activeFailures.remove() else activeFailures.set(previous)
    }
}

/** Whether a query of [caller] builds its audit: an observer audits, or it reads across tenants and is logged. */
internal fun QueryObserver.audits(caller: QueryCaller): Boolean = audits || caller.crossTenant != null

/**
 * Tells this observer how a query or a state read of [ref] ended, then audits it on [trail]: a completion,
 * a cancellation (the collector stopped early) or an error.
 */
internal fun QueryObserver.finished(
    ref: QueryModelRef,
    queryType: QueryType,
    trail: QueryAuditTrail?,
    error: Throwable?,
) {
    val outcome = when (error) {
        null -> {
            isolated { onComplete(ref, queryType) }
            QueryAudit.Outcome.COMPLETE
        }
        is CancellationException -> {
            isolated { onCancel(ref, queryType) }
            QueryAudit.Outcome.CANCEL
        }
        else -> {
            trail?.error(error)
            isolated { onError(ref, queryType, error) }
            QueryAudit.Outcome.ERROR
        }
    }
    val audit = trail?.audit(outcome) ?: return
    if (audit.crossTenant != null) {
        val caller = audit.caller.caller
        crossTenantAudit.info { "Cross-tenant query by ${caller?.subject} of tenant ${caller?.tenantId}: $audit" }
    }
    if (audits) {
        isolated { onAudit(audit) }
    }
}

/**
 * The observation [start] returns, [guarded][GuardedObservation], or none when the observer fails to start one: an
 * observer never fails a query, and its failure is counted in [failures].
 */
@OptIn(InternalWowApi::class)
@Suppress("TooGenericExceptionCaught")
internal fun QueryObserver.started(
    ref: QueryModelRef,
    queryType: QueryType,
    failures: QueryObserverFailures? = null,
): Observation {
    val target = failures ?: (this as? CompositeQueryObserver)?.failures ?: activeFailures.get()
    return try {
        when (val observation = start(ref, queryType)) {
            Observation.NONE, is GuardedObservation, is CompositeObservation -> observation
            else -> GuardedObservation(this, observation, target)
        }
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        target?.record(failure)
        log.error(failure) { "Query observer [${javaClass.name}] failed to start." }
        Observation.NONE
    }
}

/**
 * Runs [callback] on this observer so that its failure, any non-fatal [Throwable] (an [AssertionError], a Kotlin
 * [NotImplementedError], or a [StackOverflowError] included), is logged, counted in [failures], and goes no further:
 * an observer never fails the query or stops another observer. A fatal error ([Fatals.isFatal]) and a cancellation
 * still propagate.
 */
@OptIn(InternalWowApi::class)
@Suppress("TooGenericExceptionCaught")
internal fun QueryObserver.isolated(
    failures: QueryObserverFailures? = null,
    callback: QueryObserver.() -> Unit,
) {
    val target = failures ?: (this as? CompositeQueryObserver)?.failures ?: activeFailures.get()
    try {
        callback()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        target?.record(failure)
        log.error(failure) { "Query observer [${javaClass.name}] failed." }
    }
}
