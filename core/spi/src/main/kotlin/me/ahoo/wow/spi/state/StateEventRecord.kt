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

package me.ahoo.wow.spi.state

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Transport
import tools.jackson.databind.JsonNode

/**
 * One event of a [StateEventRecord]: its type [name] (`context.aggregate.Event`) and the [body] as a JSON tree,
 * both of the current [revision] of its schema: a stored event of an older revision is upgraded before it is
 * published, and one stored under a former name is published under the current one. An event the model retired is not
 * published, so one that followed it in its commit carries its stored position ([index]).
 *
 * A sink makes one from the body's JSON text, the codec's own, which it holds already ([ofText]): the tree is then
 * parsed on its first read, once, and a writer of the record writes the text as it is ([bodyText]).
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class StateEventPayload private constructor(
    val name: String,
    val revision: Int,
    @Volatile private var tree: JsonNode?,
    /** The body as the JSON text it was made from; null when it was made from a tree. */
    @property:InternalWowApi val bodyText: String?,
    /** Its 0-based position in the stored commit; null when that is its place in the record's events. */
    val index: Int?,
) {
    @InternalWowApi
    constructor(name: String, revision: Int, body: JsonNode, index: Int? = null) :
        this(name, revision, body, null, index)

    /** The body as a JSON tree, numbers exact: the one it was made from, or its text parsed on first read, once. */
    val body: JsonNode
        get() = tree ?: synchronized(this) { tree ?: WowJson.mapper.readTree(bodyText).also { tree = it } }

    init {
        require(name.isNotBlank()) { "An event needs a name." }
        require(revision >= 1) { "An event revision starts at 1." }
        require(index == null || index >= 0) { "An event's stored position starts at 0." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is StateEventPayload && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    /** The event, never its body: a payload printed in a log or an exception holds no value of it. */
    override fun toString(): String =
        if (index == null) {
            "StateEventPayload(name=$name, revision=$revision)"
        } else {
            "StateEventPayload(name=$name, revision=$revision, index=$index)"
        }

    private fun valueFields(): List<Any?> = listOf(name, revision, body, index)

    companion object {
        /** A StateEventPayload of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(name: String, revision: Int, body: JsonNode, index: Int? = null): StateEventPayload =
            StateEventPayload(name, revision, body, index)

        /**
         * A StateEventPayload of the body's JSON [text], the codec's own: a writer of the record writes it as it is,
         * and [body] parses it on its first read.
         */
        @InternalWowApi
        @JvmStatic
        fun ofText(name: String, revision: Int, text: String, index: Int? = null): StateEventPayload =
            StateEventPayload(name, revision, null, text, index)
    }
}

/**
 * The published unit of a context: one committed event stream of an aggregate
 * with the aggregate's state after it, what the Kafka Sink writes to the aggregate type's topic and what another
 * context's subscription reads. It lives in `:spi` because the backends that write or read it depend on `:spi` only.
 *
 * - [ref] and [version] identify the commit; [id] (`ref@version`) is what a reader deduplicates by
 *   (publishing is at least once).
 * - [commandId], [requestId], [commandType], [commitTime], [scope], [causation], [headers] and [operator] are the
 *   stream's facts; [events] are its events at their current revision, none when the model retired every event of
 *   the commit: the transport sink publishes every commit, so an aggregate's versions on its state topic are
 *   contiguous from its first record. Their stored positions in the commit ([StateEventPayload.index], else their
 *   place in the list) rise strictly.
 * - [state] is the aggregate's state after the stream; null when the sink is given the stream without it and does
 *   not ask for it (the warehouse's does): the aggregate type is published so (`PublishedManifest.includeState`), or
 *   the sink writes a store's event search, which takes the events alone however the type is published. [deleted] is
 *   the aggregate's after the stream, as the kernel evolved it, and [access] its access attributes, the built-in owner
 *   and space among them, in their stored form ([me.ahoo.wow.spi.access.AccessValues]): the stream's, which a stamp
 *   keeps current; null when the stream has none and the state is not at hand. Both are published either way,
 *   [access] with [accessVersion], the version it is of (the stream's own by default; a later one's when a stamp
 *   wrote them), null with it.
 * - [transport] is the stream's transport metadata: the wait context and the trace. It is not a fact:
 *   the envelope carries it beside the record ([me.ahoo.wow.spi.transport.Envelope.transport]), never inside it. A
 *   record the transport sink publishes carries the wait context only while a reader of the stream may answer it:
 *   the wait is not past its deadline, and the hop it reaches next is a subscription of another context than the
 *   stream's, or names no context.
 * - [imported] marks a commit migrate-data imported from 9.x, at or before the context's cut-over
 *   ([me.ahoo.wow.spi.subscription.ImportCutover]): 9.x already acted on it, so a peer's saga or reactor passes over
 *   it, while a projection or a sink takes it. False for every commit a V10 service made.
 * - [appendId] is the stream's ([EventStreamRecord.appendId]): the append that wrote the commit, for Wow's own checks.
 *   A reader deduplicates by [id].
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class StateEventRecord @InternalWowApi constructor(
    val ref: AggregateRef,
    val version: Int,
    val commandId: String,
    val requestId: String,
    val commandType: String,
    val commitTime: Long,
    val events: List<StateEventPayload>,
    val state: PublishedState? = null,
    val scope: Scope = Scope.NONE,
    val deleted: Boolean = false,
    val access: Map<String, Any?>? = null,
    val causation: Causation? = null,
    val headers: Map<String, String> = emptyMap(),
    val operator: Operator? = null,
    val transport: Transport? = null,
    val imported: Boolean = false,
    val accessVersion: Int? = if (access == null) null else version,
    val accessEpoch: Int = 0,
    val appendId: String = AppendIds.next(),
) {
    init {
        require(version >= 1) { "A committed version starts at 1." }
        require(commandId.isNotBlank()) { "A state event names its command." }
        require(commandType.isNotBlank()) { "A state event names the type of its command." }
        require(accessEpoch >= 0) { "An access epoch is never negative." }
        require(appendId.isNotBlank()) { "A state event names the append of its commit: its appendId is blank." }
        require(state == null || state.version == version) {
            "The state of $ref@$version is of version ${state?.version}."
        }
        var previous = -1
        for (at in events.indices) {
            val position = events[at].index ?: at
            require(position > previous) {
                "Event $at of $ref@$version is at stored position $position, not after $previous."
            }
            previous = position
        }
    }

    /** The identity of the commit, `ref@version`: what a reader deduplicates by. */
    val id: String get() = idOf(ref, version)

    /**
     * When the commit was actually written (epoch milliseconds): [commitTime], unless its creation command declared
     * the commit's time ([EventStreamRecord.WRITTEN_AT] among [headers]), which the time it was written then follows.
     */
    val writtenAt: Long
        get() = headers[EventStreamRecord.WRITTEN_AT]?.toLongOrNull() ?: commitTime

    /** The stored position of each of [events]; null when each is at its place in the list. */
    @InternalWowApi
    fun storedPositions(): List<Int>? =
        if (events.indices.none { (events[it].index ?: it) != it }) {
            null
        } else {
            List(events.size) { at -> events[at].index ?: at }
        }

    /** This StateEventRecord with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        ref: AggregateRef = this.ref,
        version: Int = this.version,
        commandId: String = this.commandId,
        requestId: String = this.requestId,
        commandType: String = this.commandType,
        commitTime: Long = this.commitTime,
        events: List<StateEventPayload> = this.events,
        state: PublishedState? = this.state,
        scope: Scope = this.scope,
        deleted: Boolean = this.deleted,
        access: Map<String, Any?>? = this.access,
        causation: Causation? = this.causation,
        headers: Map<String, String> = this.headers,
        operator: Operator? = this.operator,
        transport: Transport? = this.transport,
        imported: Boolean = this.imported,
        accessVersion: Int? = this.accessVersion,
        accessEpoch: Int = this.accessEpoch,
        appendId: String = this.appendId,
    ): StateEventRecord =
        StateEventRecord(
            ref,
            version,
            commandId,
            requestId,
            commandType,
            commitTime,
            events,
            state,
            scope,
            deleted,
            access,
            causation,
            headers,
            operator,
            transport,
            imported,
            accessVersion,
            accessEpoch,
            appendId = appendId,
        )

    /**
     * Its fields, the events by their names, the state by its version, the declared access attributes by their names,
     * and the scope by its ids, the owner's and the space's, as the ref names the aggregate by its: no value of a body,
     * of the state or of a declared attribute, since the text goes to logs and exceptions (#7529).
     */
    override fun toString(): String =
        "StateEventRecord(ref=$ref, version=$version, commandId=$commandId, requestId=$requestId, " +
            "commandType=$commandType, commitTime=$commitTime, events=$events, state=$state, scope=$scope, " +
            "deleted=$deleted, access=${access?.keys}, causation=$causation, headers=$headers, operator=$operator, " +
            "transport=$transport, imported=$imported, accessVersion=$accessVersion, accessEpoch=$accessEpoch)"

    companion object {
        /** The identity of [ref]'s commit at [version]: `ref@version`. */
        fun idOf(ref: AggregateRef, version: Int): String = "$ref@$version"

        /**
         * A StateEventRecord of the given fields; parameters added later come last, with a default. [appendId] has
         * none: it is that of the stream the record is of.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            ref: AggregateRef,
            version: Int,
            commandId: String,
            requestId: String,
            commandType: String,
            commitTime: Long,
            events: List<StateEventPayload>,
            state: PublishedState? = null,
            scope: Scope = Scope.NONE,
            deleted: Boolean = false,
            access: Map<String, Any?>? = null,
            causation: Causation? = null,
            headers: Map<String, String> = emptyMap(),
            operator: Operator? = null,
            transport: Transport? = null,
            imported: Boolean = false,
            accessVersion: Int? = if (access == null) null else version,
            accessEpoch: Int = 0,
            appendId: String,
        ): StateEventRecord =
            StateEventRecord(
                ref,
                version,
                commandId,
                requestId,
                commandType,
                commitTime,
                events,
                state,
                scope,
                deleted,
                access,
                causation,
                headers,
                operator,
                transport,
                imported,
                accessVersion,
                accessEpoch,
                appendId = appendId,
            )
    }
}
