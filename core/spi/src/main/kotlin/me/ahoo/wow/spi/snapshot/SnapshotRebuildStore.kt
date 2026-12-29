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
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The snapshot rebuild control plane of a [SnapshotStore], its own port: every store offers it through
 * [SnapshotStore.rebuilds].
 *
 * Rebuilds work per aggregate type, its table: the store keeps one control record ([SnapshotTable]) per type, updated
 * atomically by whole-record compare-and-set ([replace]), and lists rows whose claim epoch differs from the table's
 * or that carry a stale mark ([pending]), each with its [SnapshotTag], until a rebuild [rewrite]s them in place under
 * tag compare-and-set. A row ahead of a log restored to an earlier point is found by its commit time
 * ([committedAfter]) and, once marked stale, moved back to what the log holds ([retract]), the one write that lowers a
 * row's version or deletes it. The TCK's `SnapshotStoreSpec` checks it for every snapshot store.
 *
 * **A table removed under its record**: the store creates a table's structure (its index, table or collection) when
 * [prepare] is called (before a first claim and before a renewal), and never again implicitly after that. So a
 * structure missing while its record is kept was removed: it holds nothing the log committed before. The store records
 * it [SnapshotTable.removed] when it finds it so, at its first use of the table or later on a path it already takes,
 * writing it on the record it checked alone while that record is at the same [SnapshotTable.generation] and not
 * removed. It serves a removed table no more: a save, a batch's snapshots and a [rewrite] of it write nothing and
 * answer not written, a [retract] writes and deletes nothing and answers false, [markStale] answers false, [pending] and
 * [committedAfter] list none, [newest] answers [SnapshotNewest.None] (or [SnapshotNewest.Unsupported]) and a load
 * answers null, so a load reads the log.
 * A renewal calls [prepare] to recreate the structure and then [replace]s the record with [SnapshotTable.renewed].
 */
@WowSpi
interface SnapshotRebuildStore {
    /** Makes [type]'s structure when it is missing: before a first claim and before a renewal. */
    suspend fun prepare(type: AggregateType)

    /**
     * The record of [type]'s table; null before any first claim ([replace] from null). Returns a record no older than
     * any [replace] that returned before this call.
     */
    suspend fun table(type: AggregateType): SnapshotTable?

    /**
     * Atomically replaces [type]'s table record when every field of the stored record equals [before] (or inserts
     * [after] when [before] is null and no record exists); returns whether it did. Stored fields it does not know are
     * kept.
     */
    suspend fun replace(type: AggregateType, before: SnapshotTable?, after: SnapshotTable): Boolean

    /**
     * The [PendingSnapshot] entries of [type] whose claim epoch is not [epoch] or that carry a stale mark; at most
     * [limit] of them, in key order (tenant, then aggregate id, by code point), after [after] when given.
     *
     * A scan from the first (no [after]) lists every snapshot whose save, batch, rewrite or stale mark returned before
     * the call. A store whose searches see a write only later refreshes first, whatever its own configuration. No
     * statement grows with the table.
     */
    suspend fun pending(
        type: AggregateType,
        epoch: Int,
        after: AggregateRef? = null,
        limit: Int,
    ): List<PendingSnapshot>

    /**
     * Writes [snapshot] over the stored row [before] names (all four fields of [SnapshotTag] matching), at no lower
     * version and with `before.epoch <= snapshot.epoch`; never inserts. Returns whether it was written.
     *
     * Writing clears a stale mark up to [snapshot]'s version, except for an [SnapshotRecord.incomplete] snapshot, which
     * stays marked stale at `max(before.staleVersion, snapshot.version)`.
     */
    suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean

    /**
     * Moves the stored snapshot of [ref] back to [snapshot], of a lower version, or deletes its row when [snapshot] is
     * null: for a row folded from commits the log no longer holds. Returns whether the row was updated or deleted; it
     * never inserts one.
     *
     * It changes only a row marked stale that [before] names: `before.staleVersion` is not null, and all four fields of
     * [SnapshotTag] match the stored row as it is written. So a row nobody marked is left as it is, and so is one whose
     * tag moved since [before] was read: by a save that wrote the row or raised its mark, or by a rewrite that changed
     * any of the four. What leaves the tag as it was refuses nothing: a save refused over a row already stale whose
     * mark does not rise ([SnapshotSaveOutcome.RefusedPending]), or a repeated [markStale]. It also changes nothing,
     * answering false, for a [snapshot] of `before.version` or above, or of a lower claim epoch than `before.epoch`.
     *
     * The row stays marked stale, at [snapshot]'s own version whatever its mark was: a rebuild visits it again
     * ([pending]), confirms it against the log, and clears the mark with its [rewrite].
     *
     * No row is left to visit when [snapshot] is null, so the caller confirms the delete itself: once it answered true,
     * it reads the log of [ref] again and saves a snapshot if the log now holds a commit. A new first commit's save may
     * have been refused over the row just before it was deleted, and nothing else writes that snapshot again before the
     * aggregate's next commit.
     *
     * @throws IllegalArgumentException when [snapshot] is of another aggregate than [ref].
     */
    suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean

    /**
     * Marks the snapshot of [ref] stale, so a rebuild rewrites it ([pending]) whatever its claim epoch; false when
     * there is none.
     */
    suspend fun markStale(ref: AggregateRef): Boolean

    /**
     * The newest stored snapshot of [type] by [SnapshotRecord.lastEventTime] (breaking ties by higher
     * [SnapshotRecord.version]), when this store can answer without scanning the table: [SnapshotNewest.Found] with
     * that snapshot, [SnapshotNewest.None] when the table holds none (or is missing or removed), or
     * [SnapshotNewest.Unsupported] when reading it would require a table scan (for example PostgreSQL and MongoDB).
     *
     * Used before a node starts or activates to refuse a snapshot store ahead of a restored event log (#10329). Must
     * never implicitly create a missing table, collection or index.
     */
    suspend fun newest(type: AggregateType): SnapshotNewest

    /**
     * Whether [type]'s snapshot table holds at least one snapshot whose [SnapshotRecord.schemaFingerprint], stripped of
     * any [SnapshotRecord.WITHOUT] suffix (`LeftOutFields`), differs from [fingerprint].
     *
     * Used by background read-freshness sampling at startup and hourly so queries answer `behind` when a state gained a
     * field without raising `stateRevision` (#10343). Must never implicitly create a missing table, collection, or
     * index; returns `false` when the table is empty, missing, or recorded removed.
     */
    suspend fun outdated(type: AggregateType, fingerprint: String): Boolean

    /**
     * The aggregates of [type] whose stored snapshot's [SnapshotRecord.lastEventTime] is above [commitTime], not at it;
     * at most [limit] of them, in key order (tenant, then aggregate id, by code point), after [after] when given.
     *
     * It pages as [pending] does: a scan from the first (no [after]) sees every write that returned before the call, no
     * statement grows with the table, and a page of fewer than [limit] refs is the last. Must never implicitly create a
     * missing table, collection or index; lists none when the table is empty, missing, or recorded removed.
     *
     * @throws IllegalArgumentException when [limit] is below 1.
     */
    suspend fun committedAfter(
        type: AggregateType,
        commitTime: Long,
        after: AggregateRef? = null,
        limit: Int,
    ): List<AggregateRef>
}

/** What a [SnapshotRebuildStore.retract] refuses before it reads the stored row: the same in every store of Wow. */
@InternalWowApi
object SnapshotRetraction {
    /**
     * Whether a retract of [ref] from [before] to [snapshot] may change the row [before] names: that row is marked
     * stale, and [snapshot], unless it is null, is of a lower version and of no lower claim epoch. Fails when [snapshot]
     * is of another aggregate.
     */
    fun admits(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean {
        require(snapshot == null || snapshot.ref == ref) {
            "A retract of $ref takes a snapshot of its own, not of ${snapshot?.ref}."
        }
        if (before.staleVersion == null) return false
        return snapshot == null || (snapshot.version < before.version && before.epoch <= snapshot.epoch)
    }
}

/**
 * The answer to [SnapshotRebuildStore.newest]: the newest stored snapshot of an aggregate type when the store can
 * answer without scanning the table.
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
@WowSpi
sealed interface SnapshotNewest {
    /**
     * The newest stored [snapshot] the store holds for the aggregate type. Used for comparing against the event log
     * (`ref`, `version`, `lastEventTime`, `scope`, `operator`); `schedules` may be empty when stored by a later version
     * of Wow whose schedule rule or misfire this version cannot read.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Found @InternalWowApi constructor(val snapshot: SnapshotRecord) : SnapshotNewest {
        companion object {
            /** A Found of the given [snapshot]; parameters added later come last, with a default. */
            @JvmStatic
            fun of(snapshot: SnapshotRecord): Found = Found(snapshot)
        }
    }

    /** The store supports [SnapshotRebuildStore.newest], and the table holds no snapshot (or is missing or removed). */
    data object None : SnapshotNewest

    /** The store does not support [SnapshotRebuildStore.newest] without scanning the table. */
    data object Unsupported : SnapshotNewest
}

/**
 * One pending snapshot returned by [SnapshotRebuildStore.pending]: its [ref] and the [tag] the store held when scanned.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class PendingSnapshot @InternalWowApi constructor(
    val ref: AggregateRef,
    val tag: SnapshotTag,
) {
    companion object {
        /** A PendingSnapshot of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(ref: AggregateRef, tag: SnapshotTag): PendingSnapshot = PendingSnapshot(ref, tag)
    }
}

/**
 * The record of one aggregate type's snapshot table: the state [revision] and [accessSchema] it is claimed at, its
 * monotonic claim [epoch], whether rows of another epoch or marked stale may remain ([rebuilding]), whether the table
 * has caught up with the log since it was first claimed or renewed ([backfilled]), who fills it ([fill]), whether its
 * structure was removed under this record ([removed]), its [generation], and its monotonic mark counter ([marks]).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class SnapshotTable @InternalWowApi constructor(
    val revision: Int,
    val accessSchema: String = "",
    val epoch: Int = 1,
    val rebuilding: Boolean = false,
    val backfilled: Boolean = true,
    /** Who fills the table from the log's beginning, recorded by its first claim and reset on renewal. */
    val fill: SnapshotFill,
    /**
     * Whether the table's structure was removed under this record ([SnapshotRebuildStore]'s **A table removed under its
     * record**): the store serves it no more, and a query of it is refused.
     */
    val removed: Boolean = false,
    /**
     * The generation the table was last filled at from the log's beginning: 1 from its first claim, raised by each
     * renewal, never lowered. Its backfill subscription carries it above 1.
     */
    val generation: Int = 1,
    /** Raised by every mark, never lowered: a seal is refused when one came since its scan began. */
    val marks: Long = 0,
) {
    init {
        require(revision >= 1) { "A state revision starts at 1." }
        require(epoch >= 1) { "A snapshot table's claim epoch starts at 1." }
        require(generation >= 1) { "A snapshot table's generation starts at 1." }
        require(marks >= 0) { "A snapshot table's mark count is never negative." }
    }

    /** Whether the table is rebuilding or not backfilled yet: a query of it answers with `rebuilding`. */
    val catchingUp: Boolean get() = rebuilding || !backfilled

    /** Claims the table at [revision] and [accessSchema], raising [epoch] by 1 and marking it rebuilding. */
    fun claimed(revision: Int, accessSchema: String): SnapshotTable = copyWith(
        revision = revision,
        accessSchema = accessSchema,
        epoch = Math.addExact(epoch, 1),
        rebuilding = true,
    )

    /** Marks the table rebuilding and raises [marks] by 1 so any seal under way is refused. */
    fun marked(): SnapshotTable = copyWith(rebuilding = true, marks = marks + 1)

    /** Seals the table as no longer rebuilding. */
    fun finished(): SnapshotTable = copyWith(rebuilding = false)

    /** Marks the table as backfilled with the log. */
    fun filled(): SnapshotTable = copyWith(backfilled = true)

    /** Renews the table at [generation], raising [epoch] by 1 and resetting it to backfill from the log's beginning. */
    fun renewed(generation: Int): SnapshotTable {
        require(generation > this.generation) { "A renewal raises the generation." }
        return copyWith(
            generation = generation,
            epoch = Math.addExact(epoch, 1),
            rebuilding = true,
            backfilled = false,
            fill = SnapshotFill.BACKFILL,
            removed = false,
        )
    }

    /** This SnapshotTable with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        revision: Int = this.revision,
        accessSchema: String = this.accessSchema,
        epoch: Int = this.epoch,
        rebuilding: Boolean = this.rebuilding,
        backfilled: Boolean = this.backfilled,
        fill: SnapshotFill = this.fill,
        removed: Boolean = this.removed,
        generation: Int = this.generation,
        marks: Long = this.marks,
    ): SnapshotTable = SnapshotTable(
        revision,
        accessSchema,
        epoch,
        rebuilding,
        backfilled,
        fill,
        removed,
        generation,
        marks,
    )

    companion object {
        /**
         * A SnapshotTable of the given fields; parameters added later come last, with a default, but for [fill]:
         * every record states who fills its table.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            revision: Int,
            accessSchema: String = "",
            epoch: Int = 1,
            rebuilding: Boolean = false,
            backfilled: Boolean = true,
            fill: SnapshotFill,
            removed: Boolean = false,
            generation: Int = 1,
            marks: Long = 0,
        ): SnapshotTable = SnapshotTable(
            revision,
            accessSchema,
            epoch,
            rebuilding,
            backfilled,
            fill,
            removed,
            generation,
            marks,
        )
    }
}

/**
 * Coroutine context marker attached by `SnapshotRebuildLoop` around background [SnapshotRebuildStore.rewrite] calls so
 * backends that delay writes for search visibility (such as Elasticsearch `refresh: wait-for`) do not stall background
 * rebuilds while still honoring `wait-for` on live subscription rewrites.
 */
@InternalWowApi
object SnapshotRebuildContext : AbstractCoroutineContextElement(Key) {
    /** Key for [SnapshotRebuildContext] in a [CoroutineContext]. */
    @InternalWowApi
    object Key : CoroutineContext.Key<SnapshotRebuildContext>
}
