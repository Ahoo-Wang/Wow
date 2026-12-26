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

package me.ahoo.wow.runtime.ledger

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.runtime.snapshot.LruMap
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkAttempt
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.ledger.ParkingToken
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.truncateUtf16
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/** The failure ledger of a log group, whose log has [partitions] partitions: where its types' skips are parked. */
@InternalWowApi
class SkipLedger(val ledger: FailureLedger, val partitions: Int)

/**
 * Where one bounded context's background [work] on its aggregates' histories, its access walks or its snapshot
 * rewrites, records an aggregate it cannot read, so it goes on with the others instead of failing at that aggregate
 * on every run: in the failure ledger of the aggregate's log group ([ledgers]), under the subscription [subscription]
 * (`wow.access.walk`, `wow.snapshot.rewrite`, or `wow.snapshot.rewrite:<store>` for a named snapshot store). No worker
 * handles it and nothing retries it automatically: a history that does not replay does not replay again without a new
 * deployment, so an entry waits for an operator, who retries or skips it as any parked entry
 * ([me.ahoo.wow.runtime.node.ParkedOps]), on any node.
 *
 * What is skipped, by the phase that failed ([attempt]):
 * - **The replay** of the aggregate's history ([replaying]): computation over its own data alone, with no store, so
 *   it fails again whenever it runs: an event the kernel cannot read, a sourcing function that throws. Skipped at once.
 * - **A read or a write**: only a failure the node's [classification] calls [FailureClass.UNRECOVERABLE], one no retry
 *   changes. Any other, a store that is down or busy, a timeout, a failure nothing classifies, stops the work, which
 *   resumes where its cursor is on its next run: a store's outage never becomes a run of skips.
 *
 * An aggregate is parked once: the warning, the observer's [ObservedEvent.MaintenanceSkipped] and its count come with
 * the ledger's change alone, told by the run that made it or a later one of this node if the write went unanswered
 * (#10959); if the node stops or loses the walk during a ledger outage before the write is confirmed, the entry stands
 * untold. A later success on the same aggregate resolves only the `parkingId` that stood before [work] ran ([attempt]),
 * leaving any newer parking untouched. Without a ledger for the aggregate's type, nothing is skipped: the failure stops
 * the work, as it would with no ledger at all.
 */
@InternalWowApi
class MaintenanceSkips(
    val context: String,
    val work: Work,
    /** The ledger of each type's log group; none for a type whose failures stop the work. */
    private val ledgers: (AggregateType) -> SkipLedger?,
    private val classification: FailureClassification = RuntimeFailures.DEFAULT,
    private val observer: Observer = Observer.NONE,
    private val clock: Clock = Clock.systemUTC(),
    /** Ledger subscription name; defaults to [subscriptionOf] of [work] (per-store rewrites pass `snapshotRewriteOf`). */
    subscriptionName: String = subscriptionOf(work),
) {
    /** What the ledger parks the skipped aggregates under (`wow.access.walk`, `wow.snapshot.rewrite`, or per-store). */
    val subscription: SubscriptionId = SubscriptionId(context, subscriptionName)

    /** The aggregates parked under [subscription] in each ledger, mapped to their `parkingId`, read again after [refresh]. */
    private val parked = ConcurrentHashMap<FailureLedger, Parked>()

    /** Tries whose park write went unanswered, per aggregate: kept across [refresh] so a later run recognises its own entry (#10959). */
    private val unanswered = LruMap<AggregateRef, ParkAttempt>(MAX_UNANSWERED)

    /**
     * Forgets which aggregates are parked, so the next success lists them anew: a run of the work calls it first.
     * Unanswered park tries stay remembered so the next run still recognises its own entry (#10959).
     */
    fun refresh() = parked.clear()

    /**
     * Runs [work] on [ref]: true when it succeeded, after which only the parking standing before [work] began is
     * resolved; false when it failed in a way that skips the aggregate ([skippable]), which is then parked; any other
     * failure is thrown, and the work stops there. A failure is not skipped without its entry: a park that throws is
     * asked once more; one the ledger still does not answer stops the work. An entry made while it ran stays: it is of
     * another part of what this work does ([attemptPart]).
     *
     * Work that ended without a failure, but left the aggregate to another node, [resolves] nothing: the entry that
     * node parked stays.
     */
    suspend fun attempt(
        ref: AggregateRef,
        resolves: () -> Boolean = { true },
        work: suspend () -> Unit,
    ): Boolean {
        val standingParkingId = parkedId(ref)
        if (!attemptPart(ref, work)) {
            return false
        }
        if (standingParkingId != null && resolves()) {
            ledgers(ref.type)?.let { resolved(it.ledger, ref, standingParkingId) }
        }
        return true
    }

    /**
     * Runs [work] on [ref], a part of what this work does, as [attempt] does, save that an entry parking [ref] stays:
     * it waits for the whole of it.
     */
    internal suspend fun attemptPart(ref: AggregateRef, work: suspend () -> Unit): Boolean {
        try {
            work()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Only a failure of the aggregate's own data is skipped.
            failure: Exception,
        ) {
            val target = ledgers(ref.type)
            if (target == null || !skippable(failure)) {
                throw Fatals.fatalIn(failure) ?: failure
            }
            park(target, ref, reasonOf(failure), failure)
            return false
        }
        return true
    }

    /**
     * An operator's retry of [ref]: runs [work], which answers whether it did all of it here; true when it did, and
     * the entry is resolved. False when it did not (a snapshot left for the node of its table's revision, or written
     * incomplete and left for one of a newer release, whose rewrite resolves the entry), or failed again in a way that
     * skips the aggregate: its entry stays as it was parked. Any other failure is thrown.
     */
    suspend fun retry(ref: AggregateRef, work: suspend () -> Boolean): Boolean =
        retry(ref, parkingId = null, work) == RetryOutcome.RESOLVED

    /**
     * Like [retry], fenced to [parkingId] when given (#8996): returns [RetryOutcome.STALE] when the ledger holds
     * another parking, [RetryOutcome.NOT_PARKED] when none stands, [RetryOutcome.PARKED] when [work] did not complete
     * or another parking arrived while it ran, and [RetryOutcome.RESOLVED] once resolved.
     */
    @Suppress("TooGenericExceptionCaught") // Only a failure of the aggregate's own data leaves the entry as it is.
    internal suspend fun retry(
        ref: AggregateRef,
        parkingId: String?,
        work: suspend () -> Boolean,
    ): RetryOutcome {
        val ledger = ledgers(ref.type)?.ledger
        val standing = ledger?.parked(subscription, ref)
        if (parkingId != null && ledger != null) {
            if (standing == null) return RetryOutcome.NOT_PARKED
            if (standing.parkingId != parkingId) return RetryOutcome.STALE
        }
        val targetId = parkingId ?: standing?.parkingId
        val done = try {
            work()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!skippable(failure)) {
                throw Fatals.fatalIn(failure) ?: failure
            }
            logger.warn(failure) { "The retry of $ref under ${subscription.name} failed again; it stays parked." }
            false
        }
        if (!done) {
            return RetryOutcome.PARKED
        }
        return if (ledger == null) RetryOutcome.RESOLVED else resolveRetried(ledger, ref, parkingId, targetId)
    }

    private suspend fun resolveRetried(
        ledger: FailureLedger,
        ref: AggregateRef,
        parkingId: String?,
        targetId: String?,
    ): RetryOutcome {
        if (targetId == null) {
            parked[ledger]?.remove(ref)
            return RetryOutcome.RESOLVED
        }
        return when (ParkedAggregates(ledger).resolve(ParkingToken(subscription, ref, targetId))) {
            is Parking.Changed -> {
                parked[ledger]?.remove(ref, targetId)
                RetryOutcome.RESOLVED
            }
            Parking.Absent -> if (parkingId == null) {
                parked[ledger]?.remove(ref, targetId)
                RetryOutcome.RESOLVED
            } else {
                RetryOutcome.NOT_PARKED
            }
            is Parking.Refused -> RetryOutcome.PARKED
        }
    }

    /**
     * Parks [ref], whose log holds no stream of it while the work has something of it to rewrite (a snapshot the log
     * has nothing of): true when it is parked, false without a ledger for its type.
     */
    suspend fun absent(ref: AggregateRef): Boolean {
        val target = ledgers(ref.type) ?: return false
        park(target, ref, "The log holds no stream of it.", null)
        return true
    }

    /**
     * An operator's skip of [ref]: its entry is resolved in one conditional ledger write (#8949), and what the work
     * could not do stays undone. One that names [parkingId] resolves nothing unless the entry is that parking (#7422),
     * resolved since or resolved and parked again by the work: false then.
     */
    suspend fun skip(ref: AggregateRef, parkingId: String? = null): Boolean {
        val ledger = ledgers(ref.type)?.ledger ?: return true
        val targetId = parkingId ?: ledger.parked(subscription, ref)?.parkingId ?: return true
        val removed = ParkedAggregates(ledger).resolve(ParkingToken(subscription, ref, targetId))
        if (removed.changed || parkingId == null) {
            parked[ledger]?.remove(ref, targetId)
            return true
        }
        return false
    }

    /** Resolves [ref]'s standing [parkingId] in [ledger], and forgets it from the listing if removed or absent. */
    private suspend fun resolved(ledger: FailureLedger, ref: AggregateRef, parkingId: String) {
        val outcome = ParkedAggregates(ledger).resolve(ParkingToken(subscription, ref, parkingId))
        if (outcome.changed || outcome is Parking.Absent) {
            parked[ledger]?.remove(ref, parkingId)
        }
    }

    /**
     * Whether [ref] is parked under [subscription] now, as an in-place rebuild's check after its final mark asks of a
     * snapshot still pending: from the listing of this run when it holds every parked aggregate of the ledger, else read
     * from the ledger. False without a ledger for its type.
     */
    internal suspend fun parked(ref: AggregateRef): Boolean = parkedId(ref) != null

    /** The `parkingId` standing for [ref] under [subscription], if any. */
    private suspend fun parkedId(ref: AggregateRef): String? {
        val target = ledgers(ref.type) ?: return null
        val listed = parkedIn(target.ledger)
        return if (listed.all) listed.parkingIdOf(ref) else target.ledger.parked(subscription, ref)?.parkingId
    }

    /**
     * Whether [failure] skips its aggregate: its history did not replay, or the node classifies it unrecoverable. One
     * with a fatal error in it ([Fatals.fatalIn]) never does: that is the JVM's, not the aggregate's.
     */
    fun skippable(failure: Throwable): Boolean = when {
        Fatals.fatalIn(failure) != null -> false
        failure is UnreplayableHistoryException -> true
        else -> classification.classify(failure, null) == FailureClass.UNRECOVERABLE
    }

    private suspend fun park(target: SkipLedger, ref: AggregateRef, reason: String, failure: Exception?) {
        val partition = Partitioner.partitionOf(ref, target.partitions)
        val entries = ParkedAggregates(target.ledger)
        val outcome = parkedHere(entries, ref) { id, at ->
            ParkedAggregate.of(subscription, ref, partition, 1, reason, at, parkingId = id)
        }
        val standing = when (outcome) {
            is Parking.Changed -> outcome.after
            is Parking.Refused -> outcome.held
            Parking.Absent -> null
        }
        // Parked here or by another node since the listing: listed either way, so [parked] answers as the ledger does.
        standing?.let { parked[target.ledger]?.put(ref, it.parkingId) }
        if (!outcome.changed) {
            return
        }
        logger.warn(failure) {
            "The ${work.value} of ${ref.type} skipped $ref ($reason); it is parked under ${subscription.name} " +
                "for an operator to retry or skip."
        }
        observer.observed(ObservedEvent.MaintenanceSkipped(ref.type, work))
    }

    /**
     * Parks [ref] via [entries], asking once more when the write throws in case the ledger applied it and lost its
     * answer (#10959). Tries that still end without an answer are kept in [unanswered] so the next run recognises its
     * own entry (or re-parks with a fresh `parkingId` if resolved meanwhile, #10958).
     */
    private suspend fun parkedHere(
        entries: ParkedAggregates,
        ref: AggregateRef,
        entryWith: (String, Long) -> ParkedAggregate,
    ): Parking {
        val attempt = unanswered.remove(ref) ?: ParkAttempt()
        var answered = false
        try {
            val parking = try {
                attempt.run { id -> entries.park(entryWith(id, attempt.nextFailedAt(clock.millis()))) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever the write threw, it may have been applied.
                lost: Exception,
            ) {
                logger.debug(lost) {
                    "The park of $ref under ${subscription.name} went unanswered; asking once more."
                }
                attempt.run { id -> entries.park(entryWith(id, attempt.nextFailedAt(clock.millis()))) }
            }
            answered = true
            return parking
        } finally {
            if (!answered) {
                unanswered[ref] = attempt
            }
        }
    }

    /** The aggregates [ledger] parks under [subscription], listed once a run and kept as this node parks more. */
    private suspend fun parkedIn(ledger: FailureLedger): Parked {
        parked[ledger]?.let { return it }
        val refs = ConcurrentHashMap<AggregateRef, String>()
        var after: AggregateRef? = null
        var all = true
        do {
            val page = ledger.list(subscription, after)
            page.forEach { refs[it.ref] = it.parkingId }
            after = page.lastOrNull()?.ref
            if (refs.size >= MAX_LISTED && page.size == FailureLedger.DEFAULT_PAGE) {
                all = false
                break
            }
        } while (page.size == FailureLedger.DEFAULT_PAGE)
        return Parked(refs, all).also { parked[ledger] = it }
    }

    /**
     * The aggregates parked in a ledger, [all] of them, or the first of more than [MAX_LISTED]: then the ledger is asked
     * for each aggregate's entry.
     */
    private class Parked(private val refs: ConcurrentHashMap<AggregateRef, String>, val all: Boolean) {
        fun parkingIdOf(ref: AggregateRef): String? = refs[ref]

        fun put(ref: AggregateRef, parkingId: String) {
            refs[ref] = parkingId
        }

        fun remove(ref: AggregateRef) {
            refs.remove(ref)
        }

        fun remove(ref: AggregateRef, parkingId: String) {
            refs.remove(ref, parkingId)
        }
    }

    override fun toString(): String = "MaintenanceSkips($context, ${subscription.name})"

    /**
     * The reason [failure] parks the aggregate with: the phase it failed in, then the node's reason for what failed
     * ([FailureClassification.reasonOf]: its class and a value-free description, never its message).
     */
    private fun reasonOf(failure: Exception): String {
        val cause = (failure as? UnreplayableHistoryException)?.cause ?: failure
        val phase = if (failure is UnreplayableHistoryException) "Its history did not replay" else "It failed"
        return "$phase: ${classification.reasonOf(cause)}".truncateUtf16(MAX_REASON)
    }

    @InternalWowApi
    companion object {
        /** What the access walks park the aggregates they skip under. */
        const val ACCESS_WALK: String = "wow.access.walk"

        /** What the default snapshot store's rewrites park the aggregates they skip under. */
        const val SNAPSHOT_REWRITE: String = "wow.snapshot.rewrite"

        /** The most entries of a ledger listed to tell which successes resolve one. */
        private const val MAX_LISTED = 10_000

        /** The longest reason an entry keeps. */
        private const val MAX_REASON = 1_000

        /** The most aggregates whose unanswered park tries are remembered across runs (#10959). */
        private const val MAX_UNANSWERED = 1_024

        fun subscriptionOf(work: Work): String = when (work) {
            Work.ACCESS_WALK -> ACCESS_WALK
            Work.SNAPSHOT_REWRITE -> SNAPSHOT_REWRITE
        }

        /**
         * The ledger subscription name for [store]'s snapshot rewrite skips: [SNAPSHOT_REWRITE] for [defaultStore],
         * `$SNAPSHOT_REWRITE:$store` for any other store (matching [me.ahoo.wow.runtime.snapshot.SnapshotTargets.subscriptionOf]).
         */
        fun snapshotRewriteOf(store: String, defaultStore: String): String =
            if (store == defaultStore) SNAPSHOT_REWRITE else "$SNAPSHOT_REWRITE:$store"

        private val logger = KotlinLogging.logger {}
    }
}

/** The history of [ref] did not replay: the failure of its own data, which [MaintenanceSkips] skips at once. */
@InternalWowApi
class UnreplayableHistoryException(val ref: AggregateRef, cause: Throwable) :
    RuntimeException("The history of $ref did not replay: ${cause.message}", cause)

/**
 * Runs [replay], a replay of [ref]'s history with no store, any failure of it an [UnreplayableHistoryException], an
 * `Error` of the application's code too (a `NotImplementedError` in its `evolve`, a stack overflow on this history), as
 * a subscription's handler takes it: the aggregate is parked, and the walk or the rewrite goes on. But a cancellation,
 * the node stopping mid-replay, which is not the aggregate's data, and a fatal error in it ([Fatals.fatalIn]), which is
 * the JVM's, are thrown as they are, so the work stops and parks nothing.
 */
@InternalWowApi
@Suppress("TooGenericExceptionCaught") // Whatever else a replay throws, it is the aggregate's data that failed.
inline fun <T> replaying(ref: AggregateRef, replay: () -> T): T = try {
    replay()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    Fatals.fatalIn(failure)?.let { throw it }
    throw UnreplayableHistoryException(ref, failure)
}
