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
 * serves it no more: a save, a batch's snapshots and a [rewrite] of it write nothing and answer not written, [markStale]
 * answers false, [pending] lists none and a load answers null, so a load reads the log. The record keeps `removed`
 * through every [claim] and [mark]. A store whose structures it does not manage (`ddl: none`) cannot tell, and a
 * structure emptied in place is not missing.
 */
@WowSpi
interface SnapshotRebuildStore {
    /**
     * Stores [snapshot], rebuilt from the log, in place of the stored one: when the store holds none
     * for its ref, or holds the same or a lower version, whatever its state revision; returns whether it was written.
     * A stored version above [snapshot]'s, written meanwhile, stays. Writing clears a stale mark of a version up to
     * [snapshot]'s.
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
) {
    init {
        require(revision >= 1) { "A state revision starts at 1." }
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
    ): SnapshotTable = SnapshotTable(revision, rebuilding, backfilled, fill, removed)

    override fun equals(other: Any?): Boolean =
        this === other || other is SnapshotTable && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "SnapshotTable(revision=$revision, rebuilding=$rebuilding, backfilled=$backfilled, fill=$fill, removed=$removed)"

    private fun valueFields(): List<Any?> = listOf(revision, rebuilding, backfilled, fill, removed)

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
        ): SnapshotTable = SnapshotTable(revision, rebuilding, backfilled, fill, removed)
    }
}
