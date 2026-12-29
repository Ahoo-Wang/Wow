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

package me.ahoo.wow.kernel

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import tools.jackson.core.JacksonException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

// How the kernel reads an aggregate's snapshot: only a cache, so a store that fails or a snapshot that does not fit
// costs a replay of the log, never the command.

private val logger = KotlinLogging.logger {}

/**
 * How a cache miss reads an aggregate's snapshot and the tail after it: in one round trip through the reader
 * [readers] gives its type, the one of a store holding both ([me.ahoo.wow.spi.store.Store.snapshotTails]), else apart
 * ([readApart]). Either gives the first page of the tail, and the caller reads on when it is full
 * ([me.ahoo.wow.spi.log.AggregateTail]). When reading apart finds no snapshot, returns null so the caller streams the
 * log directly; a one-round-trip reader without a snapshot instead returns a [SnapshotTail] with a null snapshot and
 * the first page of the history, already fetched within [timeout]. When the reader fails, the read is done apart. When
 * it gives no answer within [timeout], it is cancelled and null is returned so the log is streamed alone: the reader's
 * store is the log's, so reading the snapshot apart would wait on the same store again. Each is counted with
 * [ObservedEvent.StoreFellBack], `failed` or `timed-out`, and the first of each outage is logged as a warning
 * ([OutageWarnings]). A snapshot the caller `discards` is returned all the same, its load observed as discarded.
 */
internal class SnapshotTailReads(
    private val log: EventLog,
    private val readers: (AggregateType) -> SnapshotTailReader?,
    private val observer: Observer,
    private val timeout: Duration = KernelOptions.DEFAULT_SNAPSHOT_LOAD_TIMEOUT,
    private val warnings: OutageWarnings = OutageWarnings("a read answers"),
) {
    /** These reads, their tail read apart from [log], this log as one load reads it ([forLoad]). */
    fun over(log: EventLog): SnapshotTailReads = SnapshotTailReads(log, readers, observer, timeout, warnings)

    suspend fun read(
        ref: AggregateRef,
        snapshots: TolerantSnapshots,
        earlier: Int,
        discards: (SnapshotRecord) -> Boolean,
    ): SnapshotTail? {
        val reader = readers(ref.type) ?: return readApart(ref, snapshots, earlier, discards)
        val started = System.nanoTime()
        try {
            // Null only when this read's own deadline passed: a caller's cancellation is thrown on.
            withTimeoutOrNull(timeout) { reader.readWithSnapshot(ref, earlier) }?.let {
                val elapsed = System.nanoTime() - started
                warnings.answered()
                observer.observed(ObservedEvent.SnapshotLoaded(ref.type, outcomeOf(it.snapshot, discards), elapsed))
                return it
            }
            observer.observed(
                ObservedEvent.SnapshotLoaded(
                    ref.type,
                    ObservedEvent.SnapshotLoaded.Outcome.TIMED_OUT,
                    System.nanoTime() - started,
                ),
            )
            fellBack(ref, ObservedEvent.StoreFellBack.Reason.TIMED_OUT)
            warnings.failed(null) {
                "Reading the snapshot of $ref with its tail in one round trip gave no answer within $timeout: " +
                    "replaying its log."
            }
            return null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the one read throws, the reads apart decide the outcome.
            failure: Exception,
        ) {
            observer.observed(
                ObservedEvent.SnapshotLoaded(
                    ref.type,
                    ObservedEvent.SnapshotLoaded.Outcome.FAILED,
                    System.nanoTime() - started,
                ),
            )
            fellBack(ref, ObservedEvent.StoreFellBack.Reason.FAILED)
            warnings.failed(failure) {
                "Reading the snapshot of $ref with its tail in one round trip failed: reading them apart."
            }
        }
        return readApart(ref, snapshots, earlier, discards)
    }

    private suspend fun readApart(
        ref: AggregateRef,
        snapshots: TolerantSnapshots,
        earlier: Int,
        discards: (SnapshotRecord) -> Boolean,
    ): SnapshotTail? {
        require(earlier >= 0) { "At most a non-negative number of earlier requests." }
        val snapshot = snapshots.load(ref, discards) ?: return null
        return SnapshotTail(snapshot, log.readTail(ref, snapshot.version, earlier))
    }

    private fun fellBack(ref: AggregateRef, reason: ObservedEvent.StoreFellBack.Reason) = observer.observed(
        ObservedEvent.StoreFellBack(
            ref.type.context,
            ObservedEvent.StoreFellBack.Capability.SNAPSHOT_TAIL_READ,
            reason
        ),
    )
}

/**
 * [store] as a cache-miss load reads it with the log ([SnapshotTailReads]): a snapshot that fails to load is none, a
 * snapshot being only a cache, so a failing store costs a full replay and only the log's failure fails the command.
 * A load that gives no answer within [timeout] is failed the same way: cancelled, its store call interrupted, and
 * counted as timed out, so a store that stops answering costs a replay, not the command's wait. Cancellation from
 * the caller still propagates. A load the store's gate skipped ([SnapshotLoadSkippedException]: the store does not
 * answer lately) is none at once, counted as skipped. Each failure is counted with [ObservedEvent.StoreFellBack], and
 * the first of each outage is logged as a warning ([OutageWarnings]): a store that is down fails every load. A
 * [loadAll] is one call under one [timeout], and a call that fails, times out or is skipped is none for each of its
 * refs, each counted as its own load would be. A snapshot that [discards] tells, or the caller's own of [load], is
 * returned all the same, and its load observed as discarded: who asked for it replays the log.
 */
internal class TolerantSnapshots(
    private val store: SnapshotStore,
    private val observer: Observer,
    private val timeout: Duration = KernelOptions.DEFAULT_SNAPSHOT_LOAD_TIMEOUT,
    private val discards: (SnapshotRecord) -> Boolean = { false },
) : SnapshotStore by store {
    private val warnings = OutageWarnings("a load succeeds")

    override suspend fun load(ref: AggregateRef): SnapshotRecord? = load(ref, discards)

    suspend fun load(ref: AggregateRef, discards: (SnapshotRecord) -> Boolean): SnapshotRecord? {
        val started = System.nanoTime()
        return try {
            // Null only when this load's own deadline passed: a caller's cancellation is thrown on.
            val loaded = withTimeoutOrNull(timeout) { Loaded(store.load(ref)) }
            val elapsed = System.nanoTime() - started
            if (loaded == null) {
                observer.observed(
                    ObservedEvent.SnapshotLoaded(ref.type, ObservedEvent.SnapshotLoaded.Outcome.TIMED_OUT, elapsed),
                )
                fellBack(ref, ObservedEvent.StoreFellBack.Reason.TIMED_OUT, null) {
                    "Loading the snapshot of $ref gave no answer within $timeout; replaying its log."
                }
            } else {
                warnings.answered()
                observer.observed(
                    ObservedEvent.SnapshotLoaded(ref.type, outcomeOf(loaded.snapshot, discards), elapsed),
                )
                loaded.snapshot
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (skipped: SnapshotLoadSkippedException) {
            observer.observed(
                ObservedEvent.SnapshotLoaded(
                    ref.type,
                    ObservedEvent.SnapshotLoaded.Outcome.SKIPPED,
                    System.nanoTime() - started,
                ),
            )
            fellBack(ref, ObservedEvent.StoreFellBack.Reason.SKIPPED, null) {
                "Loading the snapshot of $ref was skipped (${skipped.message}); replaying its log."
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the store throws, the log still holds the state.
            failure: Exception,
        ) {
            observer.observed(
                ObservedEvent.SnapshotLoaded(
                    ref.type,
                    ObservedEvent.SnapshotLoaded.Outcome.FAILED,
                    System.nanoTime() - started,
                ),
            )
            fellBack(ref, ObservedEvent.StoreFellBack.Reason.FAILED, failure) {
                "Loading the snapshot of $ref failed; replaying its log."
            }
        }
    }

    override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
        val started = System.nanoTime()
        return try {
            // Null only when this call's own deadline passed: a caller's cancellation is thrown on.
            val loaded = withTimeoutOrNull(timeout) { LoadedAll(store.loadAll(refs)) }
            val elapsed = System.nanoTime() - started
            if (loaded == null) {
                recordLoaded(refs, ObservedEvent.SnapshotLoaded.Outcome.TIMED_OUT, elapsed)
                fellBack(refs, ObservedEvent.StoreFellBack.Reason.TIMED_OUT, null) {
                    "Loading the snapshots of ${refs.size} aggregates gave no answer within $timeout; " +
                        "replaying their logs."
                }
            } else {
                warnings.answered()
                refs.distinct().forEach { ref ->
                    val outcome = outcomeOf(loaded.snapshots[ref], discards)
                    observer.observed(ObservedEvent.SnapshotLoaded(ref.type, outcome, elapsed))
                }
                loaded.snapshots
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (skipped: SnapshotLoadSkippedException) {
            recordLoaded(refs, ObservedEvent.SnapshotLoaded.Outcome.SKIPPED, System.nanoTime() - started)
            fellBack(refs, ObservedEvent.StoreFellBack.Reason.SKIPPED, null) {
                "Loading the snapshots of ${refs.size} aggregates was skipped (${skipped.message}); " +
                    "replaying their logs."
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the store throws, the log still holds the states.
            failure: Exception,
        ) {
            recordLoaded(refs, ObservedEvent.SnapshotLoaded.Outcome.FAILED, System.nanoTime() - started)
            fellBack(refs, ObservedEvent.StoreFellBack.Reason.FAILED, failure) {
                "Loading the snapshots of ${refs.size} aggregates failed; replaying their logs."
            }
        }
    }

    private fun recordLoaded(
        refs: Collection<AggregateRef>,
        outcome: ObservedEvent.SnapshotLoaded.Outcome,
        elapsed: Long,
    ) {
        refs.distinct().forEach { ref ->
            observer.observed(ObservedEvent.SnapshotLoaded(ref.type, outcome, elapsed))
        }
    }

    /** No snapshots: [failure] counted for each of [refs], as their loads would be, and warned of once. */
    private fun fellBack(
        refs: Collection<AggregateRef>,
        reason: ObservedEvent.StoreFellBack.Reason,
        failure: Exception?,
        message: () -> String,
    ): Map<AggregateRef, SnapshotRecord> {
        refs.distinct().forEach { ref ->
            observer.observed(
                ObservedEvent.StoreFellBack(
                    ref.type.context,
                    ObservedEvent.StoreFellBack.Capability.SNAPSHOT_LOAD,
                    reason
                ),
            )
        }
        warnings.failed(failure, message)
        return emptyMap()
    }

    /** No snapshot: [failure] counted, and logged as a warning when it is this outage's first. */
    private fun fellBack(
        ref: AggregateRef,
        reason: ObservedEvent.StoreFellBack.Reason,
        failure: Exception?,
        message: () -> String,
    ): SnapshotRecord? {
        observer.observed(
            ObservedEvent.StoreFellBack(ref.type.context, ObservedEvent.StoreFellBack.Capability.SNAPSHOT_LOAD, reason),
        )
        warnings.failed(failure, message)
        return null
    }

    /** A load's answer, null when there is no snapshot: told apart from a load that gave none in time. */
    private class Loaded(val snapshot: SnapshotRecord?)

    /** A [loadAll]'s answer: told apart from a call that gave none in time. */
    private class LoadedAll(val snapshots: Map<AggregateRef, SnapshotRecord>)
}

/** How a load that answered [snapshot] ended: one that [discards] tells is not gone on from. */
private fun outcomeOf(
    snapshot: SnapshotRecord?,
    discards: (SnapshotRecord) -> Boolean,
): ObservedEvent.SnapshotLoaded.Outcome = when {
    snapshot == null -> ObservedEvent.SnapshotLoaded.Outcome.MISS
    discards(snapshot) -> ObservedEvent.SnapshotLoaded.Outcome.DISCARDED
    else -> ObservedEvent.SnapshotLoaded.Outcome.HIT
}

/**
 * A snapshot load its store's gate did not make, the store not answering lately: the cache-miss load
 * ([TolerantSnapshots]) replays the log at once, counted as skipped. [reason] says why, never a host. It carries no stack
 * trace: it is thrown for every load while the store is skipped, as a signal, not a fault.
 */
@InternalWowApi
class SnapshotLoadSkippedException(reason: String) : StorageUnavailableException(reason) {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * The warnings of the outages of one capability of a store: the first failure of an outage is logged as a warning, the
 * later ones at debug level, until [until] (a call that answers, [answered]) ends it, so the next failure, a later
 * outage's first, is a warning again. Every failure is counted besides ([ObservedEvent.StoreFellBack]).
 */
internal class OutageWarnings(private val until: String) {
    private val warned = AtomicBoolean()

    /** A call answered: the outage, if any, is over. */
    fun answered() {
        if (warned.get()) {
            warned.set(false)
        }
    }

    /**
     * A failure of the outage: [message] logged as a warning when it is the outage's first, else at debug level, with
     * [failure] as the node's log takes it ([FailureReasons.forLog]), and its reason when that is a copy.
     */
    fun failed(failure: Exception?, message: () -> String) {
        val first = warned.compareAndSet(false, true)
        if (!first && !logger.isDebugEnabled()) return
        val logged = failure?.let(FailureReasons.DEFAULT::forLog)
        val why = if (logged === failure) "" else " It failed with ${FailureReasons.DEFAULT.reasonOf(failure!!)}."
        if (first) {
            logger.warn(logged) {
                "${message()}$why Later failures are counted (wow.store.fallbacks), and logged at debug level until $until."
            }
        } else {
            logger.debug(logged) { "${message()}$why" }
        }
    }
}

/**
 * Why this node does not go on from a snapshot, as the snapshot's header alone says, its state not decoded
 * ([misfitOf]). [rewritten] says whether that one snapshot is worth writing again from the log, so that a later load on
 * this node may go on from it. It promises neither: a log that ends before the snapshot, or does not replay to its end,
 * leaves it as it is, and so does a node that leaves out a field of the events the snapshot was computed with; and a
 * node that notes no more left-out names ([LeftOutFields]) may not accept its own mark.
 */
@InternalWowApi
enum class SnapshotMisfit(val rewritten: Boolean) {
    /** Written at another state revision: the rebuild of that revision's table writes it, not a load. */
    REVISION(false),

    /** Written for another state schema at the same revision. */
    SCHEMA(true),

    /**
     * Computed without a field of its events that this node does not leave out itself ([EventCodec.lacksFields]), as far
     * as it knows: one it reads, or one of a class or an event that has moved since, which no node leaves out by that
     * name any more. This node's own state tells the fields by the names they have here.
     */
    LEFT_OUT(true),

    /** Computed without more fields than a mark names, which no node accepts, the one that wrote it included. */
    MANY_LEFT_OUT(false),
}

/** Why this node does not go on from [snapshot], one of [model]; null when it does, if the state decodes. */
@InternalWowApi
fun EventCodec.misfitOf(model: AggregateModel<*>, snapshot: SnapshotRecord): SnapshotMisfit? {
    val fingerprint = snapshot.schemaFingerprint
    return when {
        snapshot.stateRevision != model.stateRevision -> SnapshotMisfit.REVISION
        LeftOutFields.fingerprintOf(fingerprint) != stateSchemaFingerprint(model) -> SnapshotMisfit.SCHEMA
        !lacksFields(model, snapshot) -> null
        LeftOutFields.namesOf(fingerprint) == LeftOutFields.MANY -> SnapshotMisfit.MANY_LEFT_OUT
        else -> SnapshotMisfit.LEFT_OUT
    }
}

/**
 * Whether this snapshot's state lacks less of its events than [other]'s: the fields it was computed without are a proper
 * part of those the other was ([LeftOutFields.fewer]), so a complete one lacks less than any incomplete one.
 */
@InternalWowApi
fun SnapshotRecord.lacksLessThan(other: SnapshotRecord): Boolean =
    LeftOutFields.fewer(LeftOutFields.namesOf(schemaFingerprint), LeftOutFields.namesOf(other.schemaFingerprint))

/**
 * The event fields this snapshot's state was computed without ([LeftOutFields.namesOf]); empty when complete, or
 * `setOf("*")` when more than [LeftOutFields.MAX_NAMES] were left out.
 */
@InternalWowApi
fun SnapshotRecord.leftOutFields(): Set<String> = LeftOutFields.namesOf(schemaFingerprint)

/**
 * The log of [ref] ends at version [head], before its stored snapshot's [version], as after a restore of the log to an
 * earlier point: the snapshot cannot be written again from it, for no store lets a lower version replace a higher one.
 * [message] names the aggregate and both versions, and nothing of its data; so does the reason it parks with
 * ([FailureReasons]).
 */
@InternalWowApi
class SnapshotPastLogException(val ref: AggregateRef, val head: Int, val version: Int) :
    IllegalStateException("The log of $ref ends at version $head, before its snapshot's $version.")

/** What this node reads a snapshot back as ([decodeFitting]). */
internal sealed interface DecodedSnapshot<out S : Any> {
    /** The [state] it holds. */
    class State<out S : Any>(val state: S) : DecodedSnapshot<S>

    /** It does not fit, as its header alone says, its state not decoded ([misfitOf]). */
    class Misfit(val misfit: SnapshotMisfit) : DecodedSnapshot<Nothing>

    /**
     * It fits, but its state does not decode, for [reason]: it does not read as the state class, or, when [whole], what
     * was read does not write back as the same JSON ([EventCodec.decodeState]).
     */
    class Undecodable(val reason: String, val whole: Boolean) : DecodedSnapshot<Nothing>
}

/** What this node reads [snapshot], one of [model], back as. It logs and tells nothing: its caller does. */
internal fun <S : Any> EventCodec.decodeFitting(
    model: AggregateModel<S>,
    snapshot: SnapshotRecord,
): DecodedSnapshot<S> {
    misfitOf(model, snapshot)?.let { return DecodedSnapshot.Misfit(it) }
    return try {
        DecodedSnapshot.State(decodeState(model, snapshot.state))
    } catch (failure: JacksonException) {
        DecodedSnapshot.Undecodable(FailureReasons.DEFAULT.reasonOf(failure), whole = false)
    } catch (failure: IllegalArgumentException) {
        DecodedSnapshot.Undecodable(FailureReasons.DEFAULT.reasonOf(failure), whole = true)
    }
}

/**
 * Whether [snapshot], one of [model], fits this node by its header but its state does not decode. Writing it again from
 * the log mends it, unless the state this node replays does not decode either.
 */
@InternalWowApi
fun EventCodec.isUndecodable(model: AggregateModel<*>, snapshot: SnapshotRecord): Boolean =
    decodeFitting(model, snapshot) is DecodedSnapshot.Undecodable

/** The state [snapshot] holds, decoded, or null, logged, when it does not fit ([misfitOf]) or does not decode. */
internal fun <S : Any> EventCodec.fitting(model: AggregateModel<S>, snapshot: SnapshotRecord): S? {
    val decoded = decodeFitting(model, snapshot)
    decoded.logUnread(snapshot)
    return (decoded as? DecodedSnapshot.State)?.state
}

/**
 * Logs why this is not the state of [snapshot], if it is not: at debug level when it does not fit, which a rollout has
 * every snapshot do, and as a warning when it does not decode.
 */
internal fun DecodedSnapshot<*>.logUnread(snapshot: SnapshotRecord) {
    when (this) {
        is DecodedSnapshot.State -> Unit
        is DecodedSnapshot.Misfit -> logger.debug {
            "The snapshot of ${snapshot.ref} does not fit ($misfit): state revision ${snapshot.stateRevision}, " +
                "schema ${snapshot.schemaFingerprint}; replaying its log."
        }
        is DecodedSnapshot.Undecodable -> logger.warn {
            "The snapshot of ${snapshot.ref} does not decode${if (whole) " whole" else ""} ($reason); replaying its log."
        }
    }
}
