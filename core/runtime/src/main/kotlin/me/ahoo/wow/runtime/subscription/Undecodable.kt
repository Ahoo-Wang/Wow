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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition

/**
 * A message of a topic this version cannot decode (another format or kind, a malformed value, a payload of a shape it
 * cannot read), whose key names the aggregate it is about: failure is data, not a skip. The source
 * hands it to the subscriptions as the entry [entryOf] makes, in the aggregate's lane at the message's position; a
 * subscription that takes the aggregate fails on it ([UndecodableEntryException]) and parks the aggregate there, so an
 * operator sees it and decides: retry it once a version reads it, or skip it. A message whose key names no aggregate
 * cannot be parked: its source passes over it ([PassedOverMessage]), counted
 * ([me.ahoo.wow.spi.observation.ObservedEvent.Undecodable]).
 */
internal class UndecodableMessage(val failure: Throwable) {
    companion object {
        /** The event name of the entry of an undecodable message: no model has it. */
        const val EVENT: String = "wow.undecodable"

        /**
         * The aggregate a message's [key] names, the text its ref writes ([AggregateRef.parse]), or null: no key, or
         * one no ref writes (a foreign or hand-published message, a malformed escape), whose message is passed over.
         */
        fun refOf(key: String?): AggregateRef? = key?.let(AggregateRef::parse)

        /** The entry of an undecodable message about [ref] at [position] (and [version] when known), which [failure] decoding it threw. */
        fun entryOf(
            ref: AggregateRef,
            position: LogPosition,
            failure: Throwable,
            version: Int = 1,
            leaderEpoch: Int? = null,
        ): SourcedEntry = SourcedEntry(
            position,
            EventStreamRecord(
                ref = ref,
                version = version,
                commandId = UNDECODABLE,
                requestId = UNDECODABLE,
                commandType = UNDECODABLE,
                commitTime = 0L,
                events = EVENTS,
                scope = Scope.NONE,
                // It stands for a message, not a commit: no append wrote it.
                appendId = "",
            ),
            null,
            message = UndecodableMessage(failure),
            leaderEpoch = leaderEpoch,
        )

        /** Whether [entry] is that of an undecodable message. */
        fun isUndecodable(entry: SourcedEntry): Boolean = entry.message is UndecodableMessage

        /**
         * Whether [stream] is the stream of an undecodable message's entry: one of [EVENTS] itself, so the check every
         * subscription makes of every entry ([Subscription.takes]) is one comparison of references.
         */
        fun isUndecodable(stream: EventStreamRecord): Boolean = stream.events === EVENTS

        /** The events of every undecodable message's entry: one list, which [isUndecodable] tells by its identity. */
        private val EVENTS: List<EventRecord> = listOf(EventRecord(EVENT, 1, "{}"))

        private const val UNDECODABLE = "(undecodable)"
    }
}

/**
 * An undecodable message whose key names no aggregate, for which nothing can be parked. Its entry stands for its
 * position alone: every subscription passes over it ([Subscription.takes]), and its checkpoint moves past it as past any
 * entry it does not take, so that one that has read up to such a message has caught up.
 */
internal object PassedOverMessage {
    /** The entry of such a message at [position]. */
    fun entryOf(position: LogPosition, leaderEpoch: Int?, clearLeaderEpoch: Boolean = false): SourcedEntry =
        SourcedEntry(position, STREAM, null, leaderEpoch = leaderEpoch, clearLeaderEpoch = clearLeaderEpoch)

    /** Whether [stream] is that of such a message's entry: one comparison of references. */
    fun isPassedOver(stream: EventStreamRecord): Boolean = stream === STREAM

    private const val PASSED_OVER = "passed-over"

    /** The stream of every such entry: of no aggregate, so of a ref nothing has. */
    private val STREAM = EventStreamRecord(
        ref = AggregateType("wow", PASSED_OVER).ref(PASSED_OVER, PASSED_OVER),
        version = 1,
        commandId = PASSED_OVER,
        requestId = PASSED_OVER,
        commandType = PASSED_OVER,
        commitTime = 0L,
        events = listOf(EventRecord("wow.$PASSED_OVER", 1, "{}")),
        scope = Scope.NONE,
        // It stands for a message, not a commit: no append wrote it.
        appendId = "",
    )
}

/**
 * A subscription met an undecodable message about an aggregate it takes: it parks the aggregate there. What decoding it
 * threw is its [cause]: its message, which may quote the message's values, is no part of its own (#6588).
 *
 * It is its aggregate's own failure ([AggregateOwnFailure]): encountering undecodable records (such as a newer minor's
 * format or kind) across several aggregates must park each aggregate individually, never pause the whole partition.
 */
internal class UndecodableEntryException(cause: Throwable) :
    IllegalStateException("The message cannot be decoded by this version.", cause),
    AggregateOwnFailure
