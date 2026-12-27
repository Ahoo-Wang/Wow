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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.runtime.state.SerializedState
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventRecord

/**
 * What a handler receives: one committed [stream] (its ref, version, scope and events), at its log [position], with
 * its [events] as the subscription's [EntryDecoder] read them and the [transport] metadata appended with it.
 *
 * [SubscriptionRuntime.retry] hands over the same [position] and [transport] as the tail: it reads the aggregate's
 * entries by version with [me.ahoo.wow.spi.log.EventLog.readEntries]. [position] is null only for an entry made by
 * hand. A handler that needs an idempotency key uses (`ref`, `version`).
 *
 * An entry made by [EntryDecoder.stateEvents] also reads the aggregate's [state] after the stream, when its handler
 * asks for it: a handler that does not need it (the snapshot subscription, when the store already holds the version)
 * never rebuilds it.
 *
 * An entry read from another context's published topic carries the record it was read as, [published]: the state after
 * the stream (null when the upstream publishes without it) and the events as published. [stream] holds the same facts;
 * [position] is then the record's partition and its offset plus one.
 *
 * An entry of a topic of commands or receipts carries the [message] it was read as: the command
 * the context's intake executes, or the receipt of a command another context rejected. Its [stream] only names the
 * aggregate whose lane it runs in; nothing was committed.
 *
 * [imported] marks history migrate-data imported from 9.x: a log entry at or before the context's cut-over
 * ([me.ahoo.wow.spi.subscription.ImportCutover]), or a record a peer published as imported. 9.x already acted on it.
 *
 * [replayed] marks an entry handled after the fact: imported history, one committed before the runtime started, or a
 * parked aggregate's retry's, which [retried] marks alone: no checkpoint to come hands that one over again.
 *
 * [incarnation] is the incarnation of the topic a message was read from ([EntrySource.incarnation]), in which its
 * [position] counts; null for a source that tells none.
 *
 * [awaitCommands] is set for the entry a saga's aggregate is parked at, as a retry hands it over: the saga tells it the
 * ids of the commands it is about to send to other contexts, whose receipts that parking then waits for
 * ([me.ahoo.wow.spi.ledger.AwaitedReceipts]). Null for every other entry: nothing waits for its receipts.
 */
@InternalWowApi
data class SubscribedEntry(
    val stream: EventStreamRecord,
    val position: LogPosition?,
    val events: List<Any>,
    val transport: Transport? = null,
    private val states: SharedStateReader? = null,
    val published: StateEventRecord? = null,
    val message: Any? = null,
    val imported: Boolean = false,
    val replayed: Boolean = false,
    val retried: Boolean = false,
    val incarnation: String? = null,
    internal val awaitCommands: (suspend (Set<String>) -> Unit)? = null,
) {
    val ref: AggregateRef get() = stream.ref
    val version: Int get() = stream.version

    /** The state after the stream ([SharedStateReader.read]): only an entry decoded by [EntryDecoder.stateEvents]. */
    suspend fun state(): SerializedState = reader().read(stream)

    /** The state after the stream, from [snapshot], the aggregate's snapshot the handler already loaded, if any. */
    internal suspend fun state(snapshot: SnapshotRecord?): SerializedState = reader().read(stream, snapshot)

    private fun reader(): SharedStateReader =
        checkNotNull(states) { "The entry ${stream.ref}@${stream.version} was not decoded with its state." }

    // The events named by their classes: they hold the domain's data.
    override fun toString(): String =
        "SubscribedEntry(stream=$stream, position=$position, events=${events.map { it.javaClass.name }}, " +
            "transport=$transport, published=$published, message=$message, imported=$imported, " +
            "replayed=$replayed, retried=$retried, incarnation=$incarnation, awaits=${awaitCommands != null})"
}
