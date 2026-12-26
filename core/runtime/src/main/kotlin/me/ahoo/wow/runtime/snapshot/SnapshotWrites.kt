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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.subscription.LeaderBatches
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.StoreCallMarks
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * The snapshot writes of a snapshot subscription, of all its partitions together:
 * the subscription's lanes, one per aggregate, each [save] the snapshot they built into one queue, and the saves
 * waiting together are written with one [SnapshotStore.saveAll], at most [maxBatch] at a time, by at most
 * [committers] writes at once, or [catchUp] while the writes are behind ([LeaderBatches]: who leads, the hand-over,
 * cancellation).
 *
 * - **Two writes at once**: with two committers, the store's default ([SnapshotStore.writesInFlight]), one write is
 *   in flight while the next gathers what the partitions hand meanwhile, as the log's appends merge across partitions
 *   ([me.ahoo.wow.runtime.log.AppendQueueOptions.mergers], measured 2026-10-24: with more, each call carries too
 *   little to share its fixed cost).
 * - **Behind, more writes**: a take that was full ([maxBatch]) with saves still waiting raises the writes' limit from
 *   [committers] to [catchUp] (the store's [SnapshotStore.catchUpWritesInFlight]), and a take of fewer than
 *   [retireBelow] lowers it again. So below the peak the writes stay at [committers] with their calls large, and at
 *   the peak, where every take is full, they grow to [catchUp]. At a sustained peak the limit swings between the two:
 *   a leader started for a full take first takes only what arrived since, often under [retireBelow], which lowers the
 *   limit until the next full take raises it. That is harmless: a lowered limit takes no write away (a leader over it
 *   finishes its write, then gives its place up), a leader costs one hand-over to start or end, and the writes keep up
 *   as with [catchUp] always (measured 2026-11-13). A store whose two counts are equal does none of this: its takes
 *   only compare the counts.
 * - **Coalesced**: of one aggregate's snapshots in a batch only the highest version is written; the lower ones end as
 *   it does, not written (a version-guarded save of them would change nothing). It is saved alone when any of them asks
 *   to be.
 * - **One aggregate in one write at a time**: the subscription handles an aggregate's entries one at a time, and a
 *   save returns only once written, so two versions of one aggregate are never in two writes at once from it. Two
 *   writers of one store (a backfill beside the store's subscription, two owners during a hand-over) can still meet:
 *   the version guard then ends the earlier version `Refused` whichever lands first.
 * - **Written before it returns**: a save returns, or fails, only once the write that covers it did, so the handler
 *   returns, and its entry is signalled and checkpointed, only after its snapshot is in the store, and after its
 *   table is marked rebuilding when the write left a snapshot to a rebuild ([tableMarks]).
 * - **Alone when nothing covers it**: a batch may be durable only with the checkpoint saved after it
 *   ([me.ahoo.wow.spi.store.CoveredSnapshots]). A save no checkpoint comes after, a parked aggregate's retry's, asks to
 *   be saved alone: with [SnapshotStore.save], which waits for its own durability, and never in a batch's call.
 * - **Failures stay each lane's**: a snapshot the store failed alone ([SnapshotSaveOutcome.Failed]) fails its own save.
 *   A batch whose call failed fails every save of it when the store is unavailable
 *   ([StorageUnavailableException]: systemic) or with an error; otherwise its snapshots are saved again one by one,
 *   so a snapshot the store refuses, or fails with anything, parks only its own aggregate.
 * - **Stopping**: a partition stopping ([abandon]) fails its saves that wait, and a save of it that a cancelled leader
 *   would put back, with [SnapshotSaveAbandoned].
 */
internal class SnapshotWrites(
    private val store: SnapshotStore,
    maxBatch: Int,
    committers: Int = SnapshotStore.DEFAULT_WRITES_IN_FLIGHT,
    /** The most writes at once while the writes are behind: [committers] keeps the count whatever the load. */
    catchUp: Int = committers,
    /**
     * A take of fewer saves than this ends being behind: a quarter of [maxBatch], so with a write batch under four it is
     * zero, and a limit once raised stays raised.
     */
    retireBelow: Int = maxBatch / RETIRE_FRACTION,
    /** When given, stamps each saved snapshot with this node's current claim epoch for this store and aggregate type. */
    private val epochOf: ((AggregateType) -> Int)? = null,
    /** Whether this node's model membership is still live; false refuses saves and checkpoint advancement. */
    private val membershipHeld: () -> Boolean = { true },
) : LeaderBatches<SnapshotWriteOutcome, SnapshotWrites.Write>(maxBatch, committers, catchUp, retireBelow) {
    init {
        require(maxBatch >= 1) { "A snapshot write batch holds at least one snapshot." }
    }

    /** The marks of the tables for what the writes leave to a rebuild, each made before its writes end. */
    val tableMarks = SnapshotTableMarks(store)

    private val counted = SnapshotWriteCounts()

    /** Whether something read the [counts]: until then the writes count nothing. */
    @Volatile
    private var counting = false

    /**
     * What the writes took, wrote and spent ([SnapshotWriteCounts]), counted from the first call of this on. Until then
     * the writes count nothing: their only cost is reading that no one asked.
     */
    fun counts(): SnapshotWriteCounts {
        counted.limited(leadersAllowed)
        counting = true
        return counted
    }

    /** The [counts], once something read them; null until then, when nothing is counted. */
    internal val countsIfRead: SnapshotWriteCounts? get() = if (counting) counted else null

    override fun limited(leaders: Int) {
        if (counting) counted.limited(leaders)
    }

    /**
     * The partitions stopping ([abandon]): a save of one fails at once. Read under the writes' monitor, and changed
     * before [refuseWaiting] takes it, so a save either sees its partition stopping or is queued before the refusal.
     */
    private val stopping: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    override fun refusal(request: Write): Throwable? =
        request.partition?.takeIf { it in stopping }?.let { SnapshotSaveAbandoned(it) }

    /**
     * Saves [snapshot], of [partition], with the saves waiting with it; whether it was written, as [SnapshotStore.save]
     * says. A save of a partition stopping fails with [SnapshotSaveAbandoned]; one of no partition (null: an entry
     * made by hand, with no log position) never stops. One [alone] is saved by itself, with [SnapshotStore.save].
     */
    suspend fun save(snapshot: SnapshotRecord, partition: Int? = null, alone: Boolean = false): Boolean =
        saveOutcome(snapshot, partition, alone).written

    /**
     * Saves [snapshot], distinguishing a write accepted by the store ([SnapshotWriteOutcome.WRITTEN]), one covered by a
     * higher version of the same aggregate in the same batch ([SnapshotWriteOutcome.COALESCED]), and one refused by the
     * store itself ([SnapshotWriteOutcome.REFUSED]).
     */
    suspend fun saveOutcome(
        snapshot: SnapshotRecord,
        partition: Int? = null,
        alone: Boolean = false,
    ): SnapshotWriteOutcome = submit(Write(snapshot, partition, alone))

    /**
     * Fails the saves of [partitions] that wait and lead nothing with [SnapshotSaveAbandoned], and every save of them
     * from now until [resume]: a stop, which waits for the writes in flight alone. A save handed the lead and the
     * writes running end as they would; the saves of other partitions are untouched.
     */
    fun abandon(partitions: Set<Int>) {
        stopping += partitions
        refuseWaiting()
    }

    /** Saves [partitions] again, once stopped: one started here again writes as before. */
    fun resume(partitions: Set<Int>) {
        stopping -= partitions
    }

    /** Writes [batch] with one [SnapshotStore.saveAll], the highest version of each aggregate only, and ends its saves. */
    override suspend fun writeBatch(batch: List<Write>) {
        val (writes, latest) = coalesceBatch(batch)
        if (!membershipHeld()) {
            failBatch(batch, "Model membership is not held; snapshot save will be retried once a heartbeat succeeds.")
            return
        }
        val stamped = epochOf?.let { epochs ->
            writes.map { write -> write.withEpoch(epochs(write.snapshot.ref.type)) }
        } ?: writes
        val counts = if (counting) counted else null
        val call = counts?.start(batch.size, stamped.size)
        try {
            val savedOutcomes = savedEach(stamped, call?.marks)
            call?.marks?.returned()
            val outcomes = tableMarks.after(stamped, savedOutcomes)
            if (!membershipHeld()) {
                failBatch(batch, "Model membership lapsed during snapshot save; refusing checkpoint advancement.")
                return
            }
            settleBatch(batch, writes, latest, outcomes)
            call?.done()
        } finally {
            counts?.ended()
        }
    }

    private fun failBatch(batch: List<Write>, message: String) {
        val failure = StorageUnavailableException(message)
        batch.forEach { it.fail(failure) }
    }

    private fun coalesceBatch(batch: List<Write>): Pair<List<Write>, LinkedHashMap<AggregateRef, Write>?> {
        if (batch.size == 1) return batch to null
        val byRef = LinkedHashMap.newLinkedHashMap<AggregateRef, Write>(batch.size)
        var coalesced = false
        for (i in batch.indices) {
            val write = batch[i]
            val ref = write.snapshot.ref
            val held = byRef.putIfAbsent(ref, write)
            if (held != null) {
                coalesced = true
                byRef[ref] = held.mergedWith(write)
            }
        }
        return if (coalesced) ArrayList(byRef.values) to byRef else batch to null
    }

    private fun settleBatch(
        batch: List<Write>,
        writes: List<Write>,
        latest: LinkedHashMap<AggregateRef, Write>?,
        outcomes: List<SnapshotSaveOutcome>,
    ) {
        for (index in writes.indices) {
            writes[index].end(outcomes[index])
        }
        if (latest == null) return
        for (i in batch.indices) {
            val write = batch[i]
            val covering = latest.getValue(write.snapshot.ref)
            if (covering !== write) {
                val outcome = outcomes[writes.indexOf(covering)]
                if (outcome is SnapshotSaveOutcome.Failed) write.end(outcome) else write.coalesced()
            }
        }
    }

    /**
     * The outcomes of [writes]: those to be saved [Write.alone] each with a [SnapshotStore.save] of its own, after the
     * others together ([saved]).
     */
    private suspend fun savedEach(writes: List<Write>, marks: StoreCallMarks?): List<SnapshotSaveOutcome> {
        if (writes.none { it.alone }) return saved(writes, marks)
        val (single, together) = writes.partition { it.alone }
        val batched = if (together.isEmpty()) emptyList() else saved(together, marks)
        val outcomes = IdentityHashMap<Write, SnapshotSaveOutcome>(writes.size)
        together.forEachIndexed { index, write -> outcomes[write] = batched[index] }
        alone(single).forEachIndexed { index, outcome -> outcomes[single[index]] = outcome }
        return writes.map(outcomes::getValue)
    }

    /**
     * [writes] saved with one [SnapshotStore.saveAll], their outcomes; [marks], when the write is clocked, in the call's
     * context. A failure of the call is each save's, or, but for the store unavailable, each saved alone.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the store throws ends the saves of the batch, never the leader.
    private suspend fun saved(writes: List<Write>, marks: StoreCallMarks?): List<SnapshotSaveOutcome> = try {
        val snapshots = writes.map { it.snapshot }
        if (marks == null) store.saveAll(snapshots) else withContext(marks) { store.saveAll(snapshots) }
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        // The leader's own cancellation puts the batch back (ensureActive); anything else is the store's failure.
        currentCoroutineContext().ensureActive()
        when (failure) {
            is StorageUnavailableException -> writes.map { SnapshotSaveOutcome.Failed(failure) }
            is Exception -> if (writes.size > 1) alone(writes) else listOf(SnapshotSaveOutcome.Failed(failure))
            else -> writes.map { SnapshotSaveOutcome.Failed(failure) }
        }
    }

    /** Each of [writes] saved alone, as it asks or after the batch's call failed: a failure is then the snapshot's own. */
    @Suppress("TooGenericExceptionCaught") // Any failure of one save is that snapshot's.
    private suspend fun alone(writes: List<Write>): List<SnapshotSaveOutcome> = writes.map { write ->
        try {
            store.save(write.snapshot)
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            currentCoroutineContext().ensureActive()
            SnapshotSaveOutcome.Failed(failure)
        }
    }

    /** A save of [snapshot], of [partition]; one [alone] is in no batch's call, whatever batch takes it. */
    class Write(val snapshot: SnapshotRecord, val partition: Int?, alone: Boolean = false) :
        LeaderBatches.Request<SnapshotWriteOutcome>() {
        /** Whether it is saved by itself; read and set by the leader whose batch it is in alone. */
        var alone: Boolean = alone
            private set

        /** A copy of this write carrying [epoch] on its snapshot for the store call (sharing no result future). */
        internal fun withEpoch(epoch: Int): Write =
            if (snapshot.epoch == epoch) this else Write(snapshot.copyWith(epoch = epoch), partition, alone)

        /**
         * Of this and [other], two saves of one aggregate, the one written for both: the higher version, and [alone]
         * when either is, since what the other asked for then rests on this write.
         */
        fun mergedWith(other: Write): Write {
            val written = if (other.snapshot.version > snapshot.version) other else this
            written.alone = alone || other.alone
            return written
        }

        fun coalesced() {
            result.complete(SnapshotWriteOutcome.COALESCED)
        }

        fun end(outcome: SnapshotSaveOutcome) {
            if (outcome is SnapshotSaveOutcome.Failed) {
                // A cancellation the store met is its failure, not the waiting lane's own cancellation.
                val cause = outcome.cause
                result.completeExceptionally(
                    if (cause is CancellationException) IllegalStateException(cause.message, cause) else cause,
                )
            } else {
                result.complete(
                    if (outcome.written) SnapshotWriteOutcome.WRITTEN else SnapshotWriteOutcome.REFUSED,
                )
            }
        }

        override fun fail(cause: Throwable) = end(SnapshotSaveOutcome.Failed(cause))
    }

    private companion object {
        /** Caught up once a take is under a quarter of a batch: four's steady take at the peak is about half of one. */
        const val RETIRE_FRACTION = 4
    }
}

/** Outcome of one [SnapshotWrites.saveOutcome] call. */
internal enum class SnapshotWriteOutcome(val written: Boolean) {
    /** The store wrote the snapshot. */
    WRITTEN(true),

    /** Covered by a higher version of the same aggregate in the same batch; not sent to the store. */
    COALESCED(false),

    /** Sent to the store and refused by its version or state-revision guard. */
    REFUSED(false),
}

/** A save of [partition] given up as its partition stops: not written, so its entry's checkpoint stays before it. */
internal class SnapshotSaveAbandoned(partition: Int?) :
    IllegalStateException("The snapshot writes stop in partition $partition: the save was not written.")
