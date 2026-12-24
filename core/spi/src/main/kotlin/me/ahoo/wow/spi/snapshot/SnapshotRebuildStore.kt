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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi

/**
 * The snapshot rebuild control plane of a [SnapshotStore], its own port: a store
 * offers it through [SnapshotStore.rebuilds]. The snapshot subscriptions never use it; the node's snapshot maintenance
 * does.
 *
 * Rebuilds work per aggregate type, its table: the store records the state revision the table is claimed at ([claim],
 * [table]), and the snapshots of another revision or marked stale ([markStale]) are [pending] until a rebuild
 * [rewrite]s them from the log, in place, whatever their revision. The TCK's `SnapshotStoreSpec` checks it for a store
 * that has it.
 *
 * **A table removed under its record**: the store creates a table's structure (its index, table or collection) before
 * the first [claim] records it, and never again after that. So a structure missing while its record is kept was removed
 * (an operator deleted the index, dropped the table or the collection): it holds nothing the log committed before. The
 * store records it [SnapshotTable.removed] when it finds it so, at its first use of the table, or later on a path it
 * already takes (a statement that misses the structure, its maintenance round), never by the structure's identity, and
 * writes it on the record it checked alone, while that record is at the same [SnapshotTable.generation] and not
 * removed: a [renew] between the check and the write made the structure and reset the record, which stays served. It
 * serves a removed table no more: a save, a batch's snapshots and a [rewrite] of it write nothing and answer not
 * written, [markStale] answers false, [pending] lists none and a load answers null, so a load reads the log. The record
 * keeps `removed` through every [claim] and [mark]. A store whose structures it does not manage (`ddl: none`) records
 * nothing it finds missing, and its writes and loads take it as any missing structure; its queries are refused as every
 * store's are, by the record read alone. A structure emptied in place is not missing.
 */
@WowSpi
interface SnapshotRebuildStore {
    /**
     * Stores [snapshot], rebuilt from the log, in place of the stored one: when the store holds none
     * for its ref, or holds the same or a lower version, whatever its state revision; returns whether it was written.
     * A stored version above [snapshot]'s, written meanwhile, stays. Writing clears a stale mark of a version up to
     * [snapshot]'s, but for an incomplete one ([SnapshotRecord.incomplete]): its write leaves the snapshot marked stale
     * at its version, or at a higher one it already carried, so it stays [pending] until a node that knows the missing
     * fields rewrites it. A write that clears a mark in a step of its own clears none that another write set meanwhile
     * with its snapshot.
     */
    suspend fun rewrite(snapshot: SnapshotRecord): Boolean

    /**
     * Marks the snapshot of [ref] stale, so a rebuild rewrites it from the log ([pending]) whatever its state
     * revision; false when there is none.
     */
    suspend fun markStale(ref: AggregateRef): Boolean

    /**
     * The refs of [type]'s snapshots a rebuild at state [revision] has to rewrite: those of another state revision,
     * and those marked stale; at most [limit] of them, in key order (tenant, then aggregate id, by code point), after
     * [after] when it is given.
     *
     * A scan from the first (no [after]) lists every snapshot whose save, batch, rewrite or stale mark returned before
     * the call, and a page after [after] at least those of them that sort after it: the rebuild's scan after its final
     * mark rests on it, so a write that came before the mark is never hidden under a table marked rebuilt. A store whose
     * searches see a write only later refreshes first, whatever its own configuration: the writes may be another
     * node's, configured otherwise (Elasticsearch, whatever `refresh` its writers use).
     *
     * No statement of it grows with the table: a store that has to read past the snapshots that are not pending does so
     * in statements of a bounded number of snapshots each, one after another, so none meets the store's operation
     * timeout however large the table is. The call as a whole may take as long as the table is large, longer than a
     * lease: a caller that holds one renews it meanwhile. Cancelled, it ends with the statement under way.
     */
    suspend fun pending(type: AggregateType, revision: Int, after: AggregateRef? = null, limit: Int): List<AggregateRef>

    /** The record of [type]'s table: the state revision it is claimed at and how far it is; null before any [claim]. */
    suspend fun table(type: AggregateType): SnapshotTable?

    /**
     * Claims [type]'s table at state [revision] and returns its record after the claim. The first
     * claim records the table, not yet backfilled, filled by [fill], and rebuilding unless [revision] is 1 (a snapshot
     * written before revisions is of revision 1). A later claim raises a lower revision; it lowers a higher one only
     * when [lower] says so (a rollback, once no node of the higher revision is left); either change starts a rebuild.
     * A later claim never changes the [SnapshotTable.fill] the first one recorded, whatever its own [fill]. Claims are
     * atomic: concurrent claims leave one revision and one fill.
     */
    suspend fun claim(type: AggregateType, revision: Int, fill: SnapshotFill, lower: Boolean = false): SnapshotTable

    /**
     * Sets [rebuilding] and [backfilled], each when given, on [type]'s table while it is claimed at [revision]; returns
     * the record after, or null when the table is claimed at another revision or not at all.
     */
    suspend fun mark(
        type: AggregateType,
        revision: Int,
        rebuilding: Boolean? = null,
        backfilled: Boolean? = null,
    ): SnapshotTable?

    /**
     * Marks [type]'s table [SnapshotTable.backfilled] while it is claimed at [revision] and at [generation], the one
     * whose backfill the caller checked; returns the record after, or null when it is claimed at another revision or
     * generation, or not at all. A renewal between the check and the mark so leaves the renewed table unmarked.
     *
     * The default marks at [revision] alone ([mark]) for generation 1, which holds for a store that does not [renew]:
     * its tables stay at generation 1. Above it the default marks nothing and answers null, so a store that renews and
     * does not override this leaves a renewed table visibly not caught up, never marked at a generation nobody checked.
     * A store that renews overrides it, with [generation] in its write's condition.
     */
    suspend fun markBackfilled(type: AggregateType, revision: Int, generation: Int): SnapshotTable? =
        if (generation == 1) mark(type, revision, backfilled = true) else null

    /**
     * Fills [type]'s table again from the log's beginning at [generation], the operator's step for a table removed under
     * its record (or emptied in place): a claim whose configured generation is above its record's renews it. While the
     * record's [SnapshotTable.generation] is lower, the store makes the table's structure (its index, table or
     * collection) when it is missing, the one moment beside a first [claim] that the store creates it, and then resets
     * the record, in that order: not [SnapshotTable.backfilled], filled by [SnapshotFill.BACKFILL], not
     * [SnapshotTable.removed], at [generation]; its revision and [SnapshotTable.rebuilding] stay as they are, so the
     * reset needs no revision. A record at [generation] or above is left as it is (a lowered generation is the
     * record's to keep, and renewals of one generation by several nodes are one). It returns the record after, or null
     * when the table has no record (a first claim comes first) or the store cannot renew.
     *
     * It empties nothing: a raised key never deletes data. The backfill writes through the version-guarded save, so
     * every aggregate of the log ends at its latest version over an older kept row, a kept row the log does not
     * exceed stays as it is, and a row of an aggregate the log does not hold stays for good: a table that may hold
     * what the log does not is removed before its generation is raised.
     *
     * A fresh table under a generation above 1 (a store changed while its key stays raised) is so a claim, then a
     * renewal: one more pass of a backfill over the type's log, which writes what the store's subscription writes, so
     * it is harmless.
     *
     * The default cannot (null). A store that records a table [SnapshotTable.removed] and does not override this keeps
     * that table removed for good: a store that tells removal renews. The TCK's `SnapshotStoreSpec` checks every store
     * whose renewal of a claimed table answers its record, asking the store itself.
     */
    suspend fun renew(type: AggregateType, generation: Int): SnapshotTable? = null
}

/**
 * The record of one aggregate type's snapshot table: the state [revision] it is claimed at, whether
 * snapshots of another revision or marked stale may remain to be rewritten ([rebuilding]), and whether the table has
 * caught up with the log since it was first claimed ([backfilled]): a snapshot target added to a running service is
 * filled from the beginning of the log, by the subscription its first claim recorded ([fill]). A query of a table
 * that is [catchingUp] answers with `rebuilding`.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class SnapshotTable @InternalWowApi constructor(
    val revision: Int,
    val rebuilding: Boolean = false,
    val backfilled: Boolean = true,
    /** Who fills the table from the log's beginning, recorded by its first claim and never changed. */
    val fill: SnapshotFill,
    /**
     * Whether the table's structure was removed under this record ([SnapshotRebuildStore]'s **A table removed under its
     * record**): the store serves it no more, and a query of it is refused.
     */
    val removed: Boolean = false,
    /**
     * The generation the table was last filled at from the log's beginning ([SnapshotRebuildStore.renew]): 1 from its
     * first claim, raised by each renewal, never lowered. Its backfill subscription carries it above 1.
     */
    val generation: Int = 1,
) {
    init {
        require(revision >= 1) { "A state revision starts at 1." }
        require(generation >= 1) { "A snapshot table's generation starts at 1." }
    }

    /** Whether the table is rebuilding or not backfilled yet: a query of it answers with `rebuilding`. */
    val catchingUp: Boolean get() = rebuilding || !backfilled

    /** This SnapshotTable with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        revision: Int = this.revision,
        rebuilding: Boolean = this.rebuilding,
        backfilled: Boolean = this.backfilled,
        fill: SnapshotFill = this.fill,
        removed: Boolean = this.removed,
        generation: Int = this.generation,
    ): SnapshotTable = SnapshotTable(revision, rebuilding, backfilled, fill, removed, generation)

    companion object {
        /**
         * A SnapshotTable of the given fields; parameters added later come last, with a default, but for [fill]:
         * every record states who fills its table.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            revision: Int,
            rebuilding: Boolean = false,
            backfilled: Boolean = true,
            fill: SnapshotFill,
            removed: Boolean = false,
            generation: Int = 1,
        ): SnapshotTable = SnapshotTable(revision, rebuilding, backfilled, fill, removed, generation)
    }
}
