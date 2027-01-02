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

package me.ahoo.wow.runtime.health

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.tailFiltered
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration

private val logger = KotlinLogging.logger {}

/**
 * What a node saw of one store it calls: when a call last succeeded, since when the calls fail, and
 * how many failed lately. The node records it on every call of its event logs and lease stores
 * ([trackedLog], [trackedLeases]); [NodeHealth] reads it, so a probe never calls a store itself.
 *
 * A log's call fails when it throws [StorageUnavailableException], and an append of it when its outcome is
 * [AppendOutcome.Unknown], or [AppendOutcome.Unwritable] with a [StorageUnavailableException] (the backend's contract
 * for an unreachable store); any other exception is a defect, not an outage, and is not counted. An append that fails so
 * is no success of the call it was in: the call counts as one too only when another of its streams committed, so
 * [failingSince] keeps the outage's start. A lease store's call fails on any exception: the ownership retries them all
 * as transient.
 *
 * Times are `System.nanoTime()` values, [NONE] when there is none.
 */
@InternalWowApi
class StoreActivity internal constructor(
    /** What the store is to the node: [LOG], [LEASES], or a placed [STORE] instance. */
    val kind: String,
    /** Which one: the context, and the store instance of a log group other than the default (`context#store`). */
    val name: String,
    private val nanos: () -> Long = System::nanoTime,
) {
    @Volatile
    var lastSuccess: Long = NONE
        private set

    /** The first failure since the last success; [NONE] while the calls succeed. */
    @Volatile
    var failingSince: Long = NONE
        private set

    /** The class of the last failure's exception, never its message (it may name hosts). */
    @Volatile
    var lastError: String? = null
        private set

    /** When the probe [NodeHealth] runs now started; [NONE] when none runs. */
    @Volatile
    var probing: Long = NONE
        private set

    /** The times of the latest failures, at most [MAX_RECENT]; guarded by itself. */
    private val recent = ArrayDeque<Long>()

    /**
     * Whether the snapshot loads of this store are skipped ([SkippingSnapshots]): since [LOADS_TO_SKIP] of them in a
     * row failed or timed out, or its probe failed, until a load or a probe answers. Kept apart from the record above,
     * which the node's health reads: a load fails at the kernel's own bound, and the health reads the probe alone.
     */
    @Volatile
    var loadsSkipped: Boolean = false
        private set

    /** The loads that failed or timed out since one answered. */
    private val loadFailures = AtomicInteger()

    /**
     * A snapshot load answered: the loads' failures start over, and loads skipped for them resume. One read while the
     * loads answer.
     */
    internal fun loadAnswered() {
        if (loadFailures.get() != 0) {
            loadFailures.set(0)
            resumeLoads("a load answered")
        }
    }

    /** A snapshot load failed or timed out: the [LOADS_TO_SKIP]th in a row skips the next ones. */
    internal fun loadFailed() {
        if (loadFailures.incrementAndGet() == LOADS_TO_SKIP) {
            skipLoads("$LOADS_TO_SKIP loads in a row failed or timed out")
        }
    }

    /** Its probe answered: skipped loads resume. Only a placed [STORE]'s loads are gated; a log's or leases' are not. */
    internal fun probeAnswered() {
        if (kind == STORE) {
            loadFailures.set(0)
            resumeLoads("its health probe answered")
        }
    }

    /** Its probe failed or did not answer: a placed [STORE]'s loads are skipped until it answers. */
    internal fun probeFailed() {
        if (kind == STORE) {
            skipLoads("its health probe failed")
        }
    }

    private fun skipLoads(why: String) {
        if (!loadsSkipped) {
            loadsSkipped = true
            logger.warn {
                "Snapshot loads from the store $name are skipped, their states replayed from the log: $why. They " +
                    "resume when a load or its health probe answers; each skipped load is counted " +
                    "(wow.store.fallbacks, reason skipped)."
            }
        }
    }

    private fun resumeLoads(why: String) {
        if (loadsSkipped) {
            loadsSkipped = false
            logger.info { "Snapshot loads from the store $name resume: $why." }
        }
    }

    internal fun succeeded() {
        lastSuccess = nanos()
        if (failingSince != NONE) {
            failingSince = NONE
        }
    }

    internal fun failed(error: Throwable) {
        val now = nanos()
        if (failingSince == NONE) {
            failingSince = now
        }
        lastError = error::class.java.simpleName
        synchronized(recent) {
            if (recent.size == MAX_RECENT) {
                recent.removeFirst()
            }
            recent.addLast(now)
        }
    }

    /** The failures in the last [window], counted up to [MAX_RECENT]. */
    fun failuresWithin(window: Duration): Int {
        val since = nanos() - window.inWholeNanoseconds
        return synchronized(recent) { recent.count { it > since } }
    }

    /** Runs [call], recording its success, or its failure, which it throws again. */
    @Suppress("TooGenericExceptionCaught") // Whatever the call throws is the store's failure.
    internal suspend fun recorded(call: suspend () -> Unit) {
        try {
            call()
            succeeded()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failed(failure)
            throw failure
        }
    }

    internal fun probeStarted() {
        probing = nanos()
    }

    internal fun probeEnded() {
        probing = NONE
    }

    /** Runs [block] as one call of the store: a success unless it throws. */
    internal suspend inline fun <T> call(counts: (Throwable) -> Boolean, block: () -> T): T =
        failing(counts, block).also { succeeded() }

    /** Runs [block] as one call of the store, a failure when it throws one [counts]; the caller judges its result. */
    @Suppress("TooGenericExceptionCaught") // Recorded, then rethrown unchanged.
    internal suspend inline fun <T> failing(counts: (Throwable) -> Boolean, block: () -> T): T =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (counts(failure)) {
                failed(failure)
            }
            throw failure
        }

    override fun toString(): String = "StoreActivity($kind, $name)"

    @InternalWowApi
    companion object {
        const val LOG: String = "log"
        const val LEASES: String = "leases"
        const val STORE: String = "store"
        const val NONE: Long = Long.MIN_VALUE

        /** The latest failures remembered, so [failuresWithin] counts at most this many. */
        const val MAX_RECENT: Int = 256

        /**
         * The snapshot loads in a row that fail or time out before a store's loads are skipped. Not one: a single slow
         * load of a large aggregate, or one timeout in a burst, must not turn the loads of every aggregate on the store
         * into replays until the next probe, up to its interval later. Three with no answer between them is a store
         * that stopped answering; under traffic they come within one load timeout, since loads run side by side.
         */
        const val LOADS_TO_SKIP: Int = 3
    }
}

/** Whether a failure of a log's call is an outage: the backend says the store is unavailable. */
private fun unavailable(failure: Throwable): Boolean = failure is StorageUnavailableException

/** What kept the append of [outcome] from the store, or its answer from the append; null when the store answered. */
private fun outageOf(outcome: AppendOutcome): Throwable? = when (outcome) {
    is AppendOutcome.Unknown -> outcome.cause
    is AppendOutcome.Unwritable -> outcome.cause.takeIf(::unavailable)
    else -> null
}

/** Any failure of a lease store's call: the ownership retries them all. */
private fun anyFailure(failure: Throwable): Boolean = failure !is CancellationException

/**
 * [log], every call recorded in [activity], and each append's latency in [pressure] when there is one. When [log]
 * exposes [EventLog.accessWalks], the tracked log exposes a tracked [AccessWalks] whose [ClaimedLog] reads are tracked
 * too.
 */
internal fun trackedLog(
    log: EventLog,
    activity: StoreActivity,
    pressure: StoreWritePressure? = null,
): EventLog = TrackedEventLog(log, activity, pressure)

/** [leases], every call recorded in [activity]. */
internal fun trackedLeases(
    leases: LeaseStore,
    activity: StoreActivity
): LeaseStore = TrackedLeaseStore(leases, activity)

/** The record of [log]'s calls, when it is tracked. */
internal fun activityOf(log: EventLog): StoreActivity? = (log as? TrackedEventLog)?.activity

/** [reader], its calls recorded in [activity], the record of the log it reads with. */
internal fun trackedTails(reader: SnapshotTailReader, activity: StoreActivity): SnapshotTailReader =
    SnapshotTailReader { ref, earlier -> activity.call(::unavailable) { reader.readWithSnapshot(ref, earlier) } }

/** The record of [leases]' calls, when it is tracked. */
internal fun activityOf(leases: LeaseStore): StoreActivity? = (leases as? TrackedLeaseStore)?.activity

/** The lease store [leases] tracks, or [leases] itself: what two contexts' tracked lease stores share. */
internal fun untracked(leases: LeaseStore): LeaseStore = (leases as? TrackedLeaseStore)?.leases ?: leases

private class TrackedEventLog(
    private val log: EventLog,
    val activity: StoreActivity,
    private val pressure: StoreWritePressure?,
) : EventLog,
    AppendConcurrency,
    FilteredTailLog {
    override val partitions: Int get() = log.partitions

    override val appendsAcrossPartitions: Boolean get() = log.appendsAcrossPartitions

    override val catchUpAppendsInFlight: Int
        get() = (log as? AppendConcurrency)?.catchUpAppendsInFlight ?: 0

    override val accessWalks: AccessWalks? = log.accessWalks?.let { TrackedAccessWalks(it, activity) }

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
        timed { activity.failing(::unavailable) { log.append(stream, transport) } }.also { record(listOf(it)) }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
        timed { activity.failing(::unavailable) { log.appendAll(streams) } }.also(::record)

    /** [block], its latency recorded in [pressure] whether it succeeds or fails. */
    private inline fun <T> timed(block: () -> T): T {
        if (pressure == null) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            pressure.record(System.nanoTime() - start)
        }
    }

    /**
     * Records a call that answered [outcomes]: a failure for each append that did not reach the store or did not hear
     * back from it ([outageOf]), and a success when there is none, or when a stream beside them committed. A stream not
     * tried behind such an append is no answer of the store, whatever its outcome. A call that answers every stream
     * [AppendOutcome.Rejected], or [AppendOutcome.Unwritable] for its type, is a success: the store looked, and refused.
     */
    private fun record(outcomes: List<AppendOutcome>) {
        val outages = outcomes.mapNotNull(::outageOf)
        if (outages.isEmpty() || outcomes.any { it is AppendOutcome.Committed }) activity.succeeded()
        outages.forEach(activity::failed)
    }

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
        log.read(ref, fromVersion, toVersion).tracked(activity)

    override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
        activity.call(::unavailable) { log.readKeyChanges(ref, fromVersion) }

    override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
        activity.call(::unavailable) { log.readTail(ref, fromVersion, earlier) }

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        log.readEntries(ref, fromVersion, toVersion).tracked(activity)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        activity.call(::unavailable) { log.positionOf(ref, version) }

    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        activity.call(::unavailable) { log.findByRequestId(ref, requestId) }

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        activity.call(::unavailable) { log.findByRequestId(type, tenantId, requestId) }

    override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup =
        activity.call(::unavailable) { log.voidRequest(ref, requestId, sourceAppendId) }

    /** Reads nothing, so it is no call of the store and records none. */
    override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean = log.sharesRequestKey(one, other)

    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = activity.call(::unavailable) { log.claimCreation(type, tenantId, requestId, claim) }

    override suspend fun hasCreationClaims(type: AggregateType): Boolean =
        activity.call(::unavailable) { log.hasCreationClaims(type) }

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> = log.tail(partition, after).tracked(activity)

    /** [log]'s own filtered tail when it has one, else derived from its [EventLog.tail] ([tailFiltered]). */
    override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> =
        log.tailFiltered(partition, after, aggregates).tracked(activity)

    override suspend fun head(partition: Int): Long? = activity.call(::unavailable) { log.head(partition) }

    override suspend fun frontier(partition: Int): Long = activity.call(::unavailable) { log.frontier(partition) }

    override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> =
        activity.call(::unavailable) { log.heads(partitions) }

    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> =
        activity.call(::unavailable) { log.appendedElsewhere(cursors) }

    override suspend fun handedOff(partition: Int) = activity.call(::unavailable) { log.handedOff(partition) }

    override fun toString(): String = log.toString()
}

/** Each element read, and the end of the read, is a success; an unavailable store's failure is recorded. */
private fun <T> Flow<T>.tracked(activity: StoreActivity): Flow<T> = onEach { activity.succeeded() }
    .onCompletion { if (it == null) activity.succeeded() }
    .catch { failure ->
        if (unavailable(failure)) {
            activity.failed(failure)
        }
        throw failure
    }

/** A tracked [AccessWalks], recording each call and tracking every read performed through [ClaimedLog]. */
private class TrackedAccessWalks(
    private val walks: AccessWalks,
    private val activity: StoreActivity,
) : AccessWalks {
    override suspend fun stamp(stamp: AccessStamp): Int =
        activity.call(::unavailable) { walks.stamp(stamp) }

    override suspend fun stampAll(stamps: List<AccessStamp>): Int =
        activity.call(::unavailable) { walks.stampAll(stamps) }

    override suspend fun holds(type: AggregateType): Boolean = activity.call(::unavailable) { walks.holds(type) }

    override suspend fun aggregates(type: AggregateType, after: String?, limit: Int): AggregatePage =
        activity.call(::unavailable) { walks.aggregates(type, after, limit) }

    override suspend fun walk(type: AggregateType): AccessWalk? = activity.call(::unavailable) { walks.walk(type) }

    override suspend fun replace(type: AggregateType, before: AccessWalk?, after: AccessWalk): Boolean =
        activity.call(::unavailable) { walks.replace(type, before, after) }

    // Told once at assembly, before any call: nothing to track.
    override fun serve(schemas: Map<AggregateType, String>) = walks.serve(schemas)

    @Suppress("TooGenericExceptionCaught") // Recorded before block starts, then rethrown unchanged.
    override suspend fun <T> afterClaim(type: AggregateType, block: suspend (ClaimedLog) -> T): T {
        var insideBlock = false
        return try {
            walks.afterClaim(type) { claimed ->
                activity.succeeded()
                insideBlock = true
                block(TrackedClaimedLog(claimed, activity))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (!insideBlock && unavailable(failure)) {
                activity.failed(failure)
            }
            throw failure
        }
    }
}

private class TrackedClaimedLog(
    private val claimed: ClaimedLog,
    private val activity: StoreActivity,
) : ClaimedLog {
    override val walk: AccessWalk? get() = claimed.walk

    override fun read(ref: AggregateRef): Flow<EventStreamRecord> = claimed.read(ref).tracked(activity)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        activity.call(::unavailable) { claimed.positionOf(ref, version) }

    override suspend fun aggregates(after: String?, limit: Int): AggregatePage =
        activity.call(::unavailable) { claimed.aggregates(after, limit) }
}

private class TrackedLeaseStore(val leases: LeaseStore, val activity: StoreActivity) : LeaseStore {
    override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
        activity.call(::anyFailure) { leases.acquire(group, partition, owner, ttl) }

    override suspend fun renew(
        group: LeaseGroup,
        partitions: Collection<Int>,
        owner: String,
        ttl: Duration,
    ): List<Lease> =
        activity.call(::anyFailure) { leases.renew(group, partitions, owner, ttl) }

    override suspend fun release(group: LeaseGroup, partition: Int, owner: String): Boolean =
        activity.call(::anyFailure) { leases.release(group, partition, owner) }

    override suspend fun owners(group: LeaseGroup): List<Lease> = activity.call(::anyFailure) { leases.owners(group) }

    override suspend fun heartbeat(
        service: String,
        node: String,
        address: String,
        ttl: Duration,
        groups: Set<String>,
        membership: String,
    ): Member = activity.call(::anyFailure) { leases.heartbeat(service, node, address, ttl, groups, membership) }

    override suspend fun members(service: String, membership: String): List<Member> =
        activity.call(::anyFailure) { leases.members(service, membership) }

    override suspend fun leave(service: String, node: String, membership: String) =
        activity.call(::anyFailure) { leases.leave(service, node, membership) }

    override fun toString(): String = leases.toString()
}
