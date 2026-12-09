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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.subscription.LeaderBatches
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * The snapshot loads of a snapshot subscription's entries without a view, of all its partitions together (#8687): each
 * lane [load]s the snapshot of its aggregate through one queue, and the loads waiting together are read with one
 * [SnapshotStore.loadAll] of at most [maxBatch] distinct refs, by at most [inFlight] calls at once ([LeaderBatches]: who
 * leads, the hand-over, cancellation), never more while behind.
 *
 * - **Bounded**: without it each entry loads alone, so a subscription behind its handoff queued as many loads as its
 *   window holds on the store's pool (up to 65,536; 434 to 1,218 check-outs waiting on MongoDB's 100 connections,
 *   measured 2026-12-09). [inFlight] is the store's steady writes in flight: the loads hold at most that many
 *   connections, beside the writes' own, and cannot starve them, whose leaders are their own.
 * - **Read once**: a ref asked twice in a batch is read once, and both loads end with it. One aggregate's entries run
 *   in order on one lane, so that is rare; it is held anyway.
 * - **A failure lands on its own key**: a call that fails is retried key by key, once, so one snapshot that does not
 *   read fails its own load alone, as [SnapshotStore.load] would; and only while keys still read: after
 *   [FAILED_IN_A_ROW] keys in a row failed alone, the rest of the batch fails with that failure, untried. So a store that
 *   fails every call costs four calls, not a batch's worth, and the leader is not held for them. A store unavailable
 *   ([StorageUnavailableException]: on MongoDB and PostgreSQL a timeout or a lost connection) fails the batch at once. The
 *   leader's own cancellation is never retried and puts its batch back ([LeaderBatches]); a cancellation the store met
 *   while the leader runs is the store's failure, never the waiting lanes' own cancellation.
 * - **Counted** in [counts] when something reads them: each call's loads and the call ([SnapshotWriteCounts.loaded]).
 */
internal class SnapshotLoads(
    private val store: SnapshotStore,
    maxBatch: Int,
    inFlight: Int,
    /** The counts to add each call to, when something read them; null until then. */
    private val counts: () -> SnapshotWriteCounts? = { null },
) : LeaderBatches<SnapshotRecord?, SnapshotLoads.Load>(maxBatch, inFlight, inFlight, retireBelow = 0) {
    init {
        require(maxBatch >= 1) { "A snapshot load batch holds at least one ref." }
    }

    /** The snapshot of [ref], read with the loads waiting with it; null when the store holds none. */
    suspend fun load(ref: AggregateRef): SnapshotRecord? = submit(Load(ref))

    /** Reads [batch]'s distinct refs with one [SnapshotStore.loadAll], and ends each of its loads. */
    override suspend fun writeBatch(batch: List<Load>) {
        val refs = batch.mapTo(LinkedHashSet()) { it.ref }
        val found = try {
            store.loadAll(refs).also { counts()?.loaded(refs.size) }
        } catch (unavailable: StorageUnavailableException) {
            currentCoroutineContext().ensureActive()
            batch.forEach { it.fail(unavailable) }
            return
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the call throws, each key is read alone once.
            failure: Exception,
        ) {
            // The leader's own cancellation puts the batch back ([LeaderBatches]); a cancellation the store met is its
            // failure, read key by key as any other.
            currentCoroutineContext().ensureActive()
            alone(batch, refs)
            return
        }
        batch.forEach { it.result.complete(found[it.ref]) }
    }

    /**
     * Each of [refs] loaded alone, after the batch's call failed, so a failure is its own key's; once [FAILED_IN_A_ROW]
     * keys in a row failed, the rest fail with the last failure, untried: the store, not a key, is failing.
     */
    @Suppress("TooGenericExceptionCaught") // Any failure of one load is that key's.
    private suspend fun alone(batch: List<Load>, refs: Set<AggregateRef>) {
        val outcomes = LinkedHashMap<AggregateRef, Result<SnapshotRecord?>>()
        var failedInRow = 0
        var last: Exception? = null
        for (ref in refs) {
            val failing = last
            outcomes[ref] = if (failedInRow >= FAILED_IN_A_ROW && failing != null) {
                Result.failure(failing)
            } else {
                try {
                    Result.success(store.load(ref)).also {
                        counts()?.loaded(1)
                        failedInRow = 0
                    }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    failedInRow++
                    last = failure
                    Result.failure(failure)
                }
            }
        }
        batch.forEach { load ->
            outcomes.getValue(load.ref).fold({ load.result.complete(it) }, { load.fail(it) })
        }
    }

    internal companion object {
        /** The keys in a row that may fail alone before the rest of a failed batch fails untried. */
        const val FAILED_IN_A_ROW = 3
    }

    class Load(val ref: AggregateRef) : LeaderBatches.Request<SnapshotRecord?>() {
        override fun fail(cause: Throwable) {
            // A cancellation the store met is its failure, not the waiting lane's own cancellation.
            result.completeExceptionally(
                if (cause is CancellationException) IllegalStateException(cause.message, cause) else cause,
            )
        }
    }
}
