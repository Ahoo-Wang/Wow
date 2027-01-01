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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.wait.WaitContext

/**
 * One event as the log stores it: its type [name] (`context.aggregate.event`, not a class name), the [revision] of
 * its schema, and its serialized [body].
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class EventRecord @InternalWowApi constructor(val name: String, val revision: Int, val body: String) {
    init {
        require(name.isNotBlank()) { "An event record needs a name." }
        require(revision >= 1) { "An event revision starts at 1." }
    }

    // The event's name and revision alone: the body is the domain's data, which a text in a log or a message does not show.
    override fun toString(): String = "EventRecord(name=$name, revision=$revision)"

    companion object {
        /** An EventRecord of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(name: String, revision: Int, body: String): EventRecord = EventRecord(name, revision, body)
    }
}

/**
 * The events one command produced, committed together by one append: the unit of fact
 * (documentation/designs/08-data-protocols.md §4).
 *
 * - [version] is the aggregate's version after this stream; the first stream of an aggregate is version 1 and each
 *   next one is exactly one more.
 * - [commandType] is the model's name of the command that produced it (`context.aggregate.Command`, not a class
 *   name): a request id reused by another known command type is told apart from a retry by it (an unknown name on
 *   either side is undecided during a rolling upgrade, #11246).
 * - [scope] is the aggregate's owner and space **after** this commit, not the caller's: every fact carries it,
 *   so projections and query authorization read it without replaying history.
 * - [causation] and [headers] come from the command: the chain it belongs to and the request facts admission kept.
 * - [operator] comes from the command too: whose name the commit is recorded in, the primary record of
 *   an audit; null for an anonymous caller.
 * - [access] are the aggregate's access attributes, the built-in owner and space always among them (null without a
 *   value; a record refuses attributes without them), in their stored form
 *   ([me.ahoo.wow.spi.access.AccessValues]): those **after** this commit when it is appended, and then always the
 *   aggregate's current ones, which a stamp writes over its earlier streams when they change, so the events model
 *   authorizes a timeline by what the aggregate is now. Null when not stamped: a stream appended before the log
 *   recorded them, or imported without them, until a stamp gives them. [accessVersion] is the version they are of:
 *   the stream's own when appended with them (the default when [access] is given), the stamp's after a stamp, null
 *   with [access]. A writer of a copy of them keeps the one of the later version, which values cannot tell.
 * - The schedules a decision set or cancelled are among its [events], as the system events `wow.schedule.ScheduleSet` and
 *   `wow.schedule.ScheduleCancelled`, from which the built-in `timers` subscription derives the timer store.
 * - [rejection] is the rejection whose events this stream holds, when a decision rejected its command with events,
 *   from the headers under [REJECTION_PREFIX] (`wow.rejection.code`, `.message`, `.extensions`); null for a commit.
 *   Its events are ordinary events of the aggregate, which projections and sagas handle as any; a retry of the
 *   command is answered with the same rejection.
 * - [keyChanges] are the keys its decision reserved, by which hold, and those it released ([KeyChanges]);
 *   null when it changed none, and on a stream that records a [rejection], whose decision keeps none of its keys.
 *   They are for the log alone: no query and no published record shows them.
 * - [appendId] names the one append that wrote it ([AppendIds]): new for each decision, kept by every retry of that
 *   append, by a stamp and by a copy of the log. It alone tells this commit from another of the same request, and a
 *   snapshot or a sink's mark of this history from one of a history the log lost: two of them may agree on the
 *   version, the time, the scope and the operator. It is for Wow's own checks: no query shows it, and a reader still
 *   deduplicates by `ref@version`. Blank only on a stream that stands for no commit, which no log takes.
 * - [sourceAppendId] is the [appendId] of the commit that set the schedule its command was sent for; null for a command
 *   no timer sent. A later command of the request that names another source is no retry of this one. Like [appendId] it
 *   is for Wow's own checks, and no query shows it.
 *
 * It is the committed answer of a request's lookup ([RequestLookup]) as it is.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class EventStreamRecord @InternalWowApi constructor(
    val ref: AggregateRef,
    val version: Int,
    val commandId: String,
    val requestId: String,
    val commandType: String,
    val commitTime: Long,
    val events: List<EventRecord>,
    val scope: Scope,
    val causation: Causation? = null,
    val headers: Map<String, String> = emptyMap(),
    val operator: Operator? = null,
    val access: Map<String, Any?>? = null,
    val accessVersion: Int? = if (access == null) null else version,
    val keyChanges: KeyChanges? = null,
    val accessEpoch: Int = 0,
    val appendId: String = AppendIds.next(),
    val sourceAppendId: String? = null,
) : RequestLookup {
    init {
        require(version >= 1) { "An event stream's version starts at 1." }
        require(commandType.isNotBlank()) { "An event stream names the type of its command." }
        require(events.isNotEmpty()) { "An event stream holds at least one event." }
        require(accessEpoch >= 0) { "An access epoch is never negative." }
        require(access == null || AccessValues.OWNER in access && AccessValues.SPACE in access) {
            "A stamped stream's access attributes hold the built-in owner and space, null when it has none."
        }
        require(sourceAppendId == null || sourceAppendId.isNotBlank()) { "A stream's sourceAppendId is never blank." }
    }

    /** This EventStreamRecord with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        ref: AggregateRef = this.ref,
        version: Int = this.version,
        commandId: String = this.commandId,
        requestId: String = this.requestId,
        commandType: String = this.commandType,
        commitTime: Long = this.commitTime,
        events: List<EventRecord> = this.events,
        scope: Scope = this.scope,
        causation: Causation? = this.causation,
        headers: Map<String, String> = this.headers,
        operator: Operator? = this.operator,
        access: Map<String, Any?>? = this.access,
        accessVersion: Int? = this.accessVersion,
        keyChanges: KeyChanges? = this.keyChanges,
        accessEpoch: Int = this.accessEpoch,
        appendId: String = this.appendId,
        sourceAppendId: String? = this.sourceAppendId,
    ): EventStreamRecord =
        EventStreamRecord(
            ref,
            version,
            commandId,
            requestId,
            commandType,
            commitTime,
            events,
            scope,
            causation,
            headers,
            operator,
            access,
            accessVersion,
            keyChanges,
            accessEpoch,
            appendId = appendId,
            sourceAppendId = sourceAppendId,
        )

    // The access attributes by name: their values are the domain's. The ids of the append and of its source are left
    // out, as they say nothing of the commit to who reads a log line.
    override fun toString(): String =
        "EventStreamRecord(ref=$ref, version=$version, commandId=$commandId, requestId=$requestId, " +
            "commandType=$commandType, commitTime=$commitTime, events=$events, scope=$scope, causation=$causation, " +
            "headers=$headers, operator=$operator, access=${access?.keys}, accessVersion=$accessVersion, " +
            "keyChanges=$keyChanges, accessEpoch=$accessEpoch)"

    /**
     * When this stream was actually written (epoch milliseconds): [commitTime], unless its creation command declared
     * the commit's time ([WRITTEN_AT]), which the time it was written then follows.
     */
    val writtenAt: Long
        get() = headers[WRITTEN_AT]?.toLongOrNull() ?: commitTime

    /** The rejection whose events this stream holds; null for a commit ([REJECTION_PREFIX]). */
    val rejection: Rejection?
        get() = headers[REJECTION_CODE]?.let { code ->
            Rejection(
                code,
                headers[REJECTION_MESSAGE].orEmpty(),
                headers[REJECTION_EXTENSIONS]?.let(::extensionsOf).orEmpty(),
            )
        }

    companion object {
        /**
         * The prefix of the headers a rejection's stream records its rejection under: the framework's, so a command's
         * headers may not set any (admission refuses them).
         */
        const val REJECTION_PREFIX: String = "wow.rejection."

        /** The rejection's code. */
        const val REJECTION_CODE: String = REJECTION_PREFIX + "code"

        /** The rejection's message. */
        const val REJECTION_MESSAGE: String = REJECTION_PREFIX + "message"

        /** The rejection's extensions, as a JSON object; absent when it has none. */
        const val REJECTION_EXTENSIONS: String = REJECTION_PREFIX + "extensions"

        /**
         * The time a commit was actually written (epoch milliseconds, in decimal), on a commit whose time its creation
         * command declared (`@OccurredAt`): the commit's own time is then the declared one. Absent on every other
         * commit, whose time is when it was written; a command derived from the stream does not inherit it.
         */
        const val WRITTEN_AT: String = "wow.commit.written-at"

        /**
         * The full type name of the command its request named, on the stream of a command that admission transformed
         * from it. With [TRANSFORMED_FROM_ID] it says of two commands of one request id that they are one request
         * (#10876). Only admission writes it and the two below: it refuses a request or a transformer that names one.
         */
        @InternalWowApi
        const val TRANSFORMED_FROM: String = "wow.transformed-from"

        /** The aggregate id that request named; absent when it named none ([TRANSFORMED_FROM]). */
        @InternalWowApi
        const val TRANSFORMED_FROM_ID: String = "wow.transformed-from-id"

        /**
         * `true` on the stream of a creation the transformer named no aggregate for, whose id admission gave it: it was
         * authorized without one, and so is its retry. Absent, the transformer, or the owner whose aggregate it is,
         * named the aggregate ([TRANSFORMED_FROM]), which every attempt is authorized on.
         */
        @InternalWowApi
        const val TRANSFORMED_ASSIGNED: String = "wow.transformed-assigned"

        /** The headers that record [rejection] on the stream of its events. */
        @InternalWowApi
        @JvmStatic
        fun rejectionHeaders(rejection: Rejection): Map<String, String> = buildMap {
            put(REJECTION_CODE, rejection.code)
            put(REJECTION_MESSAGE, rejection.message)
            if (rejection.extensions.isNotEmpty()) {
                put(REJECTION_EXTENSIONS, WowJson.mapper.writeValueAsString(rejection.extensions))
            }
        }

        @Suppress("UNCHECKED_CAST") // A JSON object reads as a map of its members.
        private fun extensionsOf(json: String): Map<String, Any?> =
            WowJson.mapper.readValue(json, Map::class.java) as Map<String, Any?>

        /**
         * An EventStreamRecord of the given fields; parameters added later come last, with a default. [appendId] has
         * none: a stream made of stored facts is given back with the id they hold, never with a new one.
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
            events: List<EventRecord>,
            scope: Scope,
            causation: Causation? = null,
            headers: Map<String, String> = emptyMap(),
            operator: Operator? = null,
            access: Map<String, Any?>? = null,
            accessVersion: Int? = if (access == null) null else version,
            keyChanges: KeyChanges? = null,
            accessEpoch: Int = 0,
            appendId: String,
            sourceAppendId: String? = null,
        ): EventStreamRecord {
            require(appendId.isNotBlank()) { "An event stream names its append: its appendId is blank." }
            return EventStreamRecord(
                ref,
                version,
                commandId,
                requestId,
                commandType,
                commitTime,
                events,
                scope,
                causation,
                headers,
                operator,
                access,
                accessVersion,
                keyChanges,
                accessEpoch,
                appendId = appendId,
                sourceAppendId = sourceAppendId,
            )
        }
    }
}

/**
 * The ids of the appends ([EventStreamRecord.appendId]): how one is given, and the checks that no stream is written
 * and no stored commit is read without one.
 */
@InternalWowApi
object AppendIds {
    /** The id of a new append: one for each decision, which every retry of its append keeps. */
    fun next(): String = GlobalIdGenerator.UUID_V7.next()

    /** Refuses [stream] when it names no append, before a log writes anything of its call. */
    fun require(stream: EventStreamRecord) {
        require(stream.appendId) { "The stream of ${stream.ref}@${stream.version}" }
    }

    /** Refuses a blank [appendId] of what [holder] names, before anything of it is written. */
    inline fun require(appendId: String, holder: () -> String) {
        kotlin.require(appendId.isNotBlank()) { "${holder()} names no append: its appendId is blank." }
    }

    /**
     * The id [value] a store holds in its [field] for what [holder] names. One without it is refused, never read as of
     * no append: two that name none would agree, and one would prove a history it is not of.
     */
    inline fun stored(value: String?, field: String, holder: () -> String): String {
        check(!value.isNullOrBlank()) { "${holder()} names no append: its $field is missing, blank or not a text." }
        return value
    }

    /**
     * The id [value] a store holds in its [field] of the source of what [holder] names: null when it has none, as
     * every command no timer sent. One that is there and is no id is refused, never read as no source: a command of
     * another source would then be told from it by nothing.
     */
    inline fun storedSource(value: Any?, field: String, holder: () -> String): String? {
        if (value == null) return null
        kotlin.require(value is String && value.isNotBlank()) {
            "${holder()} names no source commit it can take: its $field is blank or not a text."
        }
        return value
    }
}

/** A position in the log: a partition and a sequence within it, in the order commits became visible. */
@WowSpi
data class LogPosition(val partition: Int, val sequence: Long) {
    init {
        require(partition >= 0) { "A partition is never negative." }
        require(sequence >= 1) { "A log sequence starts at 1." }
    }
}

/**
 * A committed event stream at its [position] in the log, with the [transport] section appended with it, if any.
 * Only [EventLog.tail], [FilteredTailLog.tail] and [EventLog.readEntries] return entries: the transport serves the
 * subscriptions and signals that read the log, never the domain. It is itself the [TailSignal] of a filtered tail.
 *
 * [transport] is the bytes [TransportCodec] wrote, which a backend stores as they are and gives back unchanged:
 * it never reads them, so a field a newer version added survives a backend that does not know it.
 * The runtime reads them as [decodedTransport].
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class LogEntry @InternalWowApi constructor(
    override val position: LogPosition,
    val stream: EventStreamRecord,
    val transport: ByteArray? = null,
) : TailSignal {
    /** [transport] decoded, once per entry however many subscriptions read it: Wow's own reading. */
    @InternalWowApi
    val decodedTransport: Transport? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        transport?.let(TransportCodec::decode)
    }

    /** This LogEntry with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        position: LogPosition = this.position,
        stream: EventStreamRecord = this.stream,
        transport: ByteArray? = this.transport,
    ): LogEntry = LogEntry(position, stream, transport)

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is LogEntry &&
            position == other.position &&
            stream == other.stream &&
            transport.contentEquals(other.transport)

    override fun hashCode(): Int = 31 * (31 * position.hashCode() + stream.hashCode()) + transport.contentHashCode()

    // The transport is opaque bytes: its size, not its content.
    override fun toString(): String =
        "LogEntry(position=$position, stream=$stream, transport=${transport?.let { "${it.size} bytes" }})"

    companion object {
        /** A LogEntry of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(position: LogPosition, stream: EventStreamRecord, transport: ByteArray? = null): LogEntry =
            LogEntry(position, stream, transport)
    }
}

/**
 * What an append carries for delivery, not as fact (§4): domain code and queries never see it, and nothing correct
 * depends on it. A migration or a replay drops it, and so may any copy of the log: at most an open wait then times out.
 * What a commit decides for good is in its stream, the keys it reserved and released included
 * ([EventStreamRecord.keyChanges]). The runtime appends it encoded ([TransportCodec]), and a backend stores those
 * bytes apart from the stream (its own column or field), never reading them.
 *
 * - [wait] is the wait context of a command whose caller waits beyond COMMITTED: the subscription named
 *   by its next hop signals the waiting node once it has handled the entry.
 * - [trace] is tracing context such as the W3C `traceparent`.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class Transport @InternalWowApi constructor(
    val wait: WaitContext? = null,
    val trace: Map<String, String> = emptyMap(),
) {
    companion object {
        /** A Transport of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(wait: WaitContext? = null, trace: Map<String, String> = emptyMap()): Transport = Transport(wait, trace)
    }
}
