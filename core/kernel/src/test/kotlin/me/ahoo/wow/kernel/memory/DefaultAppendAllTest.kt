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

package me.ahoo.wow.kernel.memory

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.EventLogSpec

/** The whole contract of a log that implements [EventLog.append] alone and leaves [EventLog.appendAll] its default (#10880). */
class DefaultAppendAllTest : EventLogSpec() {
    override fun createLog(context: String, partitions: Int): EventLog = OneByOne(InMemoryEventLog(partitions, context))

    override fun createSnapshots(context: String): SnapshotStore = InMemorySnapshotStore()

    override val opensOneStorePerContext: Boolean = false

    override val requestKeySpansType: Boolean = true

    override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog? = null

    override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

    override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog =
        Refusing(InMemoryEventLog(partitions, context), unwritable)

    override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

    /** The log below is in memory: there is no answer to lose. */
    override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? = null

    /** The log below is in memory: there is no connection to cut mid-write. */
    override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog? = null

    /** The log below is its own store and takes no committed entry back. */
    override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean = false

    /** [log], but for its own [EventLog.appendAll], which cannot take [unwritable]. */
    private class Refusing(private val log: InMemoryEventLog, private val unwritable: AggregateType) : EventLog by log {
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            if (stream.ref.type == unwritable) {
                AppendOutcome.Unwritable.of(IllegalStateException("The table of $unwritable does not exist."))
            } else {
                log.append(stream, transport)
            }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = super<EventLog>.appendAll(streams)
    }

    /** [log], but for its own [EventLog.appendAll]. */
    private class OneByOne(private val log: InMemoryEventLog) : EventLog by log {
        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = super<EventLog>.appendAll(streams)
    }
}
