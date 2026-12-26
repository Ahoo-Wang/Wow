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

package me.ahoo.wow.spi.snapshot

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.Fatals
import kotlin.coroutines.cancellation.CancellationException

/**
 * The snapshots of one bounded context: each aggregate's latest committed state, the default read model (axiom
 * A11, documentation/designs/03-log-and-snapshot.md §3). A snapshot is derived from the log and can be rebuilt
 * from it, so it is written outside the append. One lost once its subscription's checkpoint passed its entry is not
 * written again by itself: it stays behind until its aggregate's next event, or until it is rebuilt.
 *
 * It keeps the rules every port of a [Store][me.ahoo.wow.spi.store.Store] keeps, and this contract, checked by the TCK:
 * - the key is the `ref`, which includes the tenant: two tenants may hold a snapshot of the same aggregate id;
 * - [save] is version-guarded: a snapshot replaces the stored one only when its version is higher, so writers that
 *   race or arrive out of order always leave the highest version;
 * - a snapshot never replaces one of a higher state revision ([SnapshotRecord.stateRevision]): a node
 *   of the older code, during a rolling upgrade or after a rollback began, does not overwrite what the newer code
 *   wrote. The store marks the stored snapshot stale and answers [SnapshotSaveOutcome.RefusedPending];
 * - a snapshot that replaces a stored one with a lower claim epoch ([SnapshotRecord.epoch]) marks the row stale and
 *   answers [SnapshotSaveOutcome.WrittenPending];
 * - a refused snapshot at the same or lower version whose stored row is already stale, or has a strictly lower claim
 *   epoch than a positive incoming epoch, marks the row stale and answers [SnapshotSaveOutcome.RefusedPending];
 * - an incomplete snapshot ([SnapshotRecord.incomplete]) is stale from its write on: the store writes the snapshot and
 *   its stale mark, at the snapshot's version or a higher one it already carried, as one, so no reader and no crash
 *   finds the one without the other;
 * - [saveAll] saves several, each as [save] would, and says how each ended;
 * - [loadAll] loads several, each as [load] would;
 * - there is no delete: a deleted aggregate keeps its snapshot with [SnapshotRecord.deleted] set.
 *
 * What a backend must implement are the abstract members ([save], [load], [rebuilds]); [saveAll] and [loadAll] are
 * optional optimizations whose defaults are correct.
 */
@WowSpi
interface SnapshotStore {
    /**
     * The store's snapshot rebuild control plane: every snapshot store provides it.
     */
    val rebuilds: SnapshotRebuildStore

    /**
     * Stores [snapshot] if the store holds none for its ref, or holds a lower version of the same or a lower state
     * revision, and returns its [SnapshotSaveOutcome] (never [SnapshotSaveOutcome.Failed]: failures are thrown).
     *
     * - Inserting over no row writes [snapshot] (stale at its version if incomplete) and answers
     *   [SnapshotSaveOutcome.WrittenPending] if incomplete, or [SnapshotSaveOutcome.Written] otherwise.
     * - Updating a lower version with a same or higher state revision writes [snapshot]: when [snapshot]'s claim epoch
     *   is lower than the stored row's, it marks the row stale at `max(stored.staleVersion, snapshot.version)` and
     *   answers [SnapshotSaveOutcome.WrittenPending]; otherwise it clears any stale mark up to [snapshot]'s version
     *   (or marks it at [snapshot]'s version if incomplete) and answers [SnapshotSaveOutcome.WrittenPending] whenever
     *   the stored row still carries a stale mark (incomplete or a higher existing mark), or
     *   [SnapshotSaveOutcome.Written] when clean.
     * - A higher version refused by a higher stored state revision marks the stored row stale at
     *   `max(stored.staleVersion, stored.version, snapshot.version)` and answers [SnapshotSaveOutcome.RefusedPending].
     * - A same or lower version is refused: if the stored row is already stale, or [snapshot]'s claim epoch is positive
     *   and strictly higher than the stored row's claim epoch, the stored row is marked stale at
     *   `max(stored.staleVersion, stored.version)` and the call answers [SnapshotSaveOutcome.RefusedPending];
     *   otherwise the stored row is untouched and the call answers [SnapshotSaveOutcome.Refused].
     */
    suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome

    /**
     * Saves [snapshots], each exactly as [save] would, and returns their outcomes in the same order: the snapshot
     * subscription writes what it coalesced from a batch of entries with one call, so a backend may write them together
     * to share the round trips. A batch that holds a ref more than once is applied as saving its snapshots in that
     * order ([SnapshotSaveOutcome.rounds]). A snapshot the backend fails to save alone is [SnapshotSaveOutcome.Failed];
     * a failure of the whole call, the database unreachable say, is thrown. By default they are saved one by one.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever one save throws, a fatal error aside, is that snapshot's failure.
    suspend fun saveAll(snapshots: List<SnapshotRecord>): List<SnapshotSaveOutcome> = snapshots.map { snapshot ->
        try {
            save(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            SnapshotSaveOutcome.Failed(failure)
        }
    }

    /**
     * The snapshot of [ref], or null when there is none. The kernel cancels a cache-miss load at its deadline, and the
     * load ends for it at once; what the read holds is freed by the store's client, at once when the store can
     * interrupt its read, else when the server answers or at the client's own timeout.
     */
    suspend fun load(ref: AggregateRef): SnapshotRecord?

    /**
     * The snapshot of [ref] read under [consistency], or null when there is none. Backends that support replica reads
     * may serve [ReadConsistency.BOUNDED_STALE] without a leader round trip; by default this delegates to [load].
     */
    suspend fun load(ref: AggregateRef, consistency: ReadConsistency): SnapshotRecord? = load(ref)

    /**
     * The snapshots of [refs], by ref: each exactly as [load] would read it, a ref with no snapshot absent from the
     * result, a ref given more than once read once. The snapshot subscription reads the snapshots of the entries it holds
     * no view of with one call, so a backend may read them together to share the round trips (MongoDB's one `find` a
     * type, PostgreSQL's one statement a type; Elasticsearch could with `_mget`). A failure of the call is thrown, and a
     * cancelled call ends as [load] does. By default they are loaded one by one.
     */
    suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
        val found = LinkedHashMap<AggregateRef, SnapshotRecord>()
        for (ref in LinkedHashSet(refs)) {
            load(ref)?.let { found[ref] = it }
        }
        return found
    }

    /**
     * The snapshots of [refs] read under [consistency], by ref, each as [load] under [consistency] would read it.
     * By default this delegates to [loadAll].
     */
    suspend fun loadAll(
        refs: Collection<AggregateRef>,
        consistency: ReadConsistency,
    ): Map<AggregateRef, SnapshotRecord> = loadAll(refs)

    /**
     * How many of this store's [saveAll] calls one snapshot subscription may have in flight at once:
     * [DEFAULT_WRITES_IN_FLIGHT] by default, one call running while the next gathers what the partitions handed
     * meanwhile. That suits a store whose write returns once the server has done its work, where fewer and larger calls
     * share their fixed cost. A store whose write waits on a clock before it returns, as a search index that returns
     * only once its next refresh makes the write visible, raises it: its subscription's throughput is then these calls
     * times their batch per wait, whatever the load.
     */
    val writesInFlight: Int get() = DEFAULT_WRITES_IN_FLIGHT

    /**
     * How many of this store's [saveAll] calls one snapshot subscription may have in flight while it is behind: while
     * its writes keep taking full batches with saves still waiting, it starts more, up to this, and goes back to
     * [writesInFlight] once its batches are small again. [writesInFlight] by default, so a store that says nothing
     * keeps the same count whatever the load. A store whose calls cost its server about the same a snapshot whatever
     * their batch raises it: there, calls at once scale where a larger batch does not, and the default count keeps
     * calls large below the peak, where more of them would only cost the server their fixed part.
     */
    val catchUpWritesInFlight: Int get() = writesInFlight

    companion object {
        /** The calls in flight a store's snapshot subscription runs unless the store says otherwise ([writesInFlight]). */
        const val DEFAULT_WRITES_IN_FLIGHT: Int = 2
    }
}
