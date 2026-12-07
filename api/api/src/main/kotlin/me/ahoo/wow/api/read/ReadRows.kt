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

package me.ahoo.wow.api.read

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule

/**
 * An aggregate's latest committed state as a snapshot query and a state read answer it: the
 * aggregate [ref] at [version], its [scope] (owner and space), its [access] attributes (`@Access`, by name: a single
 * one's value or null, a multiple one's values as a list), whether it is [deleted], the [operator] of
 * its last commit and the [firstOperator] of its first, the one that created it (each null for an anonymous caller),
 * the times of its first and last events (epoch milliseconds), the [schedules] it keeps, each rule by its key, and
 * its [state], masked as the schema says.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class Snapshot<out S : Any> @InternalWowApi constructor(
    val ref: AggregateRef,
    val version: Int,
    val scope: Scope,
    val access: Map<String, Any?>,
    val deleted: Boolean,
    val operator: Operator?,
    val firstEventTime: Long,
    val lastEventTime: Long,
    val state: S,
    val firstOperator: Operator? = null,
    val schedules: Map<String, ScheduleRule> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Snapshot<*> && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // The state by class and the access attributes by name: their values are the domain's.
    override fun toString(): String =
        "Snapshot(ref=$ref, version=$version, scope=$scope, access=${access.keys}, deleted=$deleted, " +
            "operator=$operator, firstEventTime=$firstEventTime, lastEventTime=$lastEventTime, " +
            "state=${state.javaClass.name}, firstOperator=$firstOperator, schedules=$schedules)"

    private fun valueFields(): List<Any?> =
        listOf(
            ref,
            version,
            scope,
            access,
            deleted,
            operator,
            firstEventTime,
            lastEventTime,
            state,
            firstOperator,
            schedules,
        )

    companion object {
        /** A Snapshot of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun <S : Any> of(
            ref: AggregateRef,
            version: Int,
            scope: Scope,
            access: Map<String, Any?>,
            deleted: Boolean,
            operator: Operator?,
            firstEventTime: Long,
            lastEventTime: Long,
            state: S,
            firstOperator: Operator? = null,
            schedules: Map<String, ScheduleRule> = emptyMap(),
        ): Snapshot<S> = Snapshot(
            ref,
            version,
            scope,
            access,
            deleted,
            operator,
            firstEventTime,
            lastEventTime,
            state,
            firstOperator,
            schedules,
        )
    }
}

/**
 * The commit of [ref] at [version], at [commitTime] (epoch
 * milliseconds), of the command [commandId] of type [commandType] sent with [requestId] in the name of [operator],
 * in the aggregate's [scope], and its [events] in order: one row of an events query, and the commit a sourcing
 * function reads beside its event ([me.ahoo.wow.api.annotation.OnSourcing]), as the log records it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class EventStream @InternalWowApi constructor(
    val ref: AggregateRef,
    val version: Int,
    val commitTime: Long,
    val commandId: String,
    val requestId: String,
    val commandType: String,
    val scope: Scope,
    val operator: Operator?,
    val events: List<CommittedEvent>,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is EventStream && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "EventStream(ref=$ref, version=$version, commitTime=$commitTime, commandId=$commandId, " +
            "requestId=$requestId, commandType=$commandType, scope=$scope, operator=$operator, events=$events)"

    private fun valueFields(): List<Any?> =
        listOf(ref, version, commitTime, commandId, requestId, commandType, scope, operator, events)

    companion object {
        /** An EventStream of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(
            ref: AggregateRef,
            version: Int,
            commitTime: Long,
            commandId: String,
            requestId: String,
            commandType: String,
            scope: Scope,
            operator: Operator?,
            events: List<CommittedEvent>,
        ): EventStream =
            EventStream(ref, version, commitTime, commandId, requestId, commandType, scope, operator, events)
    }
}

/**
 * One event of an [EventStream]: its [name] and [revision] as the model reads it now (upgraded) and its
 * [body], masked as the Manifest declares: an instance of the model's event class, or an `ObjectNode` of an event the
 * reader has no class for, or a JSON `null` (`NullNode`) for one the node's Manifest does not know, masked whole. The
 * commit a sourcing function reads holds the events as the model's classes, unmasked.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class CommittedEvent @InternalWowApi constructor(val name: String, val revision: Int, val body: Any) {
    override fun equals(other: Any?): Boolean =
        this === other || other is CommittedEvent && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // Its name and revision alone: the body holds the domain's data.
    override fun toString(): String = "CommittedEvent(name=$name, revision=$revision)"

    private fun valueFields(): List<Any?> = listOf(name, revision, body)

    companion object {
        /** A CommittedEvent of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(name: String, revision: Int, body: Any): CommittedEvent = CommittedEvent(name, revision, body)
    }
}

/**
 * A row of a resumable stream and its [position]: the opaque token of its place in the stream's
 * order, after which the same query streams on. `null` in a stream that cannot be resumed.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
class Positioned<out R : Any> @InternalWowApi constructor(val row: R, val position: String?) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Positioned<*> && row == other.row && position == other.position

    override fun hashCode(): Int = listOf(row, position).hashCode()

    // The row named by its class and the position by its length alone: a cursor encodes sort values (#8124).
    override fun toString(): String =
        "Positioned(row=${row.javaClass.name}, position=${position?.let { "${it.length} chars" }})"

    companion object {
        /** A Positioned of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun <R : Any> of(row: R, position: String?): Positioned<R> = Positioned(row, position)
    }
}
