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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.log.AppendIds

/**
 * The compare-and-set tag of a stored snapshot row ([SnapshotRebuildStore.rewrite]): its [version], its claim [epoch],
 * its [schemaFingerprint], and its [staleVersion] (so a stale mark made after the read refuses the write).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class SnapshotTag @InternalWowApi constructor(
    val version: Int,
    val epoch: Int,
    val schemaFingerprint: String,
    /** In the tag, so that a mark made after the read refuses the write. */
    val staleVersion: Int? = null,
) {
    init {
        require(version >= 1) { "A snapshot's version starts at 1." }
        require(epoch >= 0) { "A snapshot's claim epoch is never negative." }
        require(schemaFingerprint.isNotBlank()) { "A snapshot tag needs its state's schema fingerprint." }
        require(staleVersion == null || staleVersion >= 1) { "A stale version starts at 1." }
    }

    companion object {
        /** A SnapshotTag of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            version: Int,
            epoch: Int,
            schemaFingerprint: String,
            staleVersion: Int? = null,
        ): SnapshotTag = SnapshotTag(version, epoch, schemaFingerprint, staleVersion)
    }
}

/**
 * An aggregate's latest committed state as the snapshot store keeps it: a cache derived from the log, never a fact.
 *
 * - [version] is the version of the last event stream folded into [state];
 * - [schemaFingerprint] identifies the state's schema: a reader whose fingerprint differs discards the snapshot and
 *   rebuilds the state from the log. When the state was computed without fields of its events, which the classes of the
 *   node that wrote it do not know, their names follow it: `0123456789abcdef without
 *   OrderPlaced:com.shop.OrderPlaced.discount, ...`, sorted, or `without *` for more than 128. A character the form
 *   itself uses is percent-escaped in a name. Only a reader that leaves out every one of them too goes on from such a
 *   snapshot, which is [incomplete];
 * - [stateRevision] is the revision of the state's structure the snapshot was written at
 *   (`@AggregateRoot(stateRevision)`): a reader of another revision does not read it back, and a store never lets a
 *   snapshot of a lower revision replace one of a higher revision;
 * - [state] is the serialized state, a JSON document;
 * - [scope] is the aggregate's owner and space, the scope of the last event stream folded, and
 *   [access] its declared access attributes after it, in their stored form ([me.ahoo.wow.spi.access.AccessValues]),
 *   the built-in owner and space being [scope]'s; the query side filters on the same fields;
 * - [deleted] marks an aggregate that is deleted; its snapshot stays, so it can be queried and restored;
 * - [firstEventTime] and [lastEventTime] are the commit times (epoch milliseconds) of its first and last streams, each
 *   exactly as the log holds it: the last may be before the first when nodes whose clocks differ committed them.
 *   Neither is adjusted, and neither tells a snapshot of a history the log lost, since two histories may share a time:
 *   [appendId] does;
 * - [operator] and [firstOperator] are the operators of its last stream and of its first, the one
 *   that created it; each null when that stream's caller was anonymous. Both are queryable system fields.
 * - [schedules] are the schedules the aggregate keeps, each rule by its key: those its streams set
 *   (`wow.schedule.ScheduleSet`) and did not cancel (`wow.schedule.ScheduleCancelled`), fired or not; a deleted aggregate keeps none.
 * - [epoch] is the table's claim epoch under which the snapshot was written (0 when unclaimed or imported);
 * - [staleVersion] is the read-only stale mark version stored on the row, populated on load and ignored on write;
 * - [appendId] is the append of the last stream folded ([me.ahoo.wow.spi.log.EventStreamRecord.appendId]): a snapshot
 *   whose own is not that of the stream the log holds at [version] is of a history the log lost, and is not used.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class SnapshotRecord @InternalWowApi constructor(
    val ref: AggregateRef,
    val version: Int,
    val schemaFingerprint: String,
    val state: String,
    val scope: Scope = Scope.NONE,
    val deleted: Boolean = false,
    val firstEventTime: Long,
    val lastEventTime: Long,
    val access: Map<String, Any?> = emptyMap(),
    val operator: Operator? = null,
    val firstOperator: Operator? = null,
    val schedules: Map<String, ScheduleRule> = emptyMap(),
    val stateRevision: Int = 1,
    val epoch: Int = 0,
    /** Read-only stale mark version populated on load; ignored by writes. */
    val staleVersion: Int? = null,
    val appendId: String = AppendIds.next(),
) {
    init {
        require(version >= 1) { "A snapshot's version starts at 1: it folds at least one event stream." }
        require(stateRevision >= 1) { "A snapshot's state revision starts at 1." }
        require(epoch >= 0) { "A snapshot's claim epoch is never negative." }
        require(staleVersion == null || staleVersion >= 1) { "A stale version starts at 1." }
        require(schemaFingerprint.isNotBlank()) { "A snapshot needs its state's schema fingerprint." }
        require(state.isNotBlank()) { "A snapshot needs a state." }
        require(access.keys.none { it.isBlank() }) { "An access attribute needs a name." }
        require(appendId.isNotBlank()) { "A snapshot names the append of its last stream: its appendId is blank." }
    }

    /**
     * Whether the state was computed without fields of its events, as the [schemaFingerprint] says. A store marks such
     * a snapshot stale as it writes it ([SnapshotStore.save]), so a node that knows the fields rebuilds it from the log.
     */
    val incomplete: Boolean get() = WITHOUT in schemaFingerprint

    /** The compare-and-set tag of this snapshot row ([SnapshotRebuildStore.rewrite]). */
    val tag: SnapshotTag get() = SnapshotTag(version, epoch, schemaFingerprint, staleVersion)

    /** This SnapshotRecord with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        ref: AggregateRef = this.ref,
        version: Int = this.version,
        schemaFingerprint: String = this.schemaFingerprint,
        state: String = this.state,
        scope: Scope = this.scope,
        deleted: Boolean = this.deleted,
        firstEventTime: Long = this.firstEventTime,
        lastEventTime: Long = this.lastEventTime,
        access: Map<String, Any?> = this.access,
        operator: Operator? = this.operator,
        firstOperator: Operator? = this.firstOperator,
        schedules: Map<String, ScheduleRule> = this.schedules,
        stateRevision: Int = this.stateRevision,
        epoch: Int = this.epoch,
        staleVersion: Int? = this.staleVersion,
        appendId: String = this.appendId,
    ): SnapshotRecord =
        SnapshotRecord(
            ref,
            version,
            schemaFingerprint,
            state,
            scope,
            deleted,
            firstEventTime,
            lastEventTime,
            access,
            operator,
            firstOperator,
            schedules,
            stateRevision,
            epoch,
            staleVersion,
            appendId = appendId,
        )

    /**
     * Its fields without the state, the declared access attributes by their names, and the scope by its ids, the
     * owner's and the space's, as the ref's are: no value of the state or of a declared attribute, since the text goes
     * to logs and exceptions (#7529).
     */
    override fun toString(): String =
        "SnapshotRecord(ref=$ref, version=$version, schemaFingerprint=$schemaFingerprint, " +
            "scope=$scope, deleted=$deleted, firstEventTime=$firstEventTime, lastEventTime=$lastEventTime, " +
            "access=${access.keys}, operator=$operator, firstOperator=$firstOperator, schedules=$schedules, " +
            "stateRevision=$stateRevision, epoch=$epoch, staleVersion=$staleVersion)"

    companion object {
        /** What stands between the fingerprint of an [incomplete] snapshot's state and the names of its missing fields. */
        @InternalWowApi
        const val WITHOUT: String = " without "

        /**
         * A SnapshotRecord of the given fields; parameters added later come last, with a default. [appendId] has none:
         * it is that of the last stream the state folds, or the one a stored snapshot holds, never a new one.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            ref: AggregateRef,
            version: Int,
            schemaFingerprint: String,
            state: String,
            scope: Scope = Scope.NONE,
            deleted: Boolean = false,
            firstEventTime: Long,
            lastEventTime: Long,
            access: Map<String, Any?> = emptyMap(),
            operator: Operator? = null,
            firstOperator: Operator? = null,
            schedules: Map<String, ScheduleRule> = emptyMap(),
            stateRevision: Int = 1,
            epoch: Int = 0,
            staleVersion: Int? = null,
            appendId: String,
        ): SnapshotRecord =
            SnapshotRecord(
                ref,
                version,
                schemaFingerprint,
                state,
                scope,
                deleted,
                firstEventTime,
                lastEventTime,
                access,
                operator,
                firstOperator,
                schedules,
                stateRevision,
                epoch,
                staleVersion,
                appendId = appendId,
            )
    }
}
