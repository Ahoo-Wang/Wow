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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import org.junit.jupiter.api.Test

/** A filtered tail goes to the log's own when it has one, and is derived from [EventLog.tail] when it has none. */
class FilteredTailLogTest {
    private val entries = listOf(entry(1, "cart"), entry(2, "order"), entry(3, "cart"))

    @Test
    fun `a log without the capability tells each entry of another aggregate as an advance`(): Unit = runBlocking {
        val signals = PlainLog(entries).tailFiltered(0, aggregates = setOf("order")).toList()
        signals.assert().containsExactly(advanced(1), entries[1], advanced(3))
        // The matched entry is the signal itself.
        signals[1].assert().isSameAs(entries[1])
    }

    @Test
    fun `a filtered tail resumes after its position`(): Unit = runBlocking {
        PlainLog(entries).tailFiltered(0, after = 2L, aggregates = setOf("order")).toList()
            .assert().containsExactly(advanced(3))
    }

    @Test
    fun `no aggregate named is the log's plain tail, whatever the log can do`(): Unit = runBlocking {
        PlainLog(entries).tailFiltered(0, aggregates = emptySet()).toList().assert().isEqualTo(entries)
        CapableLog(entries).tailFiltered(0, aggregates = emptySet()).toList().assert().isEqualTo(entries)
    }

    @Test
    fun `a log with the capability is asked for its own filtered tail`(): Unit = runBlocking {
        CapableLog(entries).tailFiltered(0, after = 7L, aggregates = setOf("order")).toList()
            .assert().containsExactly(advanced(8))
    }

    @Test
    fun `a wrapper that overrides tail alone keeps its override`(): Unit = runBlocking {
        val inner: EventLog = CapableLog(entries)
        val wrapper = object : EventLog by inner {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flowOf(entries[1])
        }
        wrapper.tailFiltered(0, aggregates = setOf("order")).toList().assert().containsExactly(entries[1])
    }

    @Test
    fun `an advance is its position`() {
        advanced(4).assert().isEqualTo(advanced(4)).hasSameHashCodeAs(advanced(4)).isNotEqualTo(advanced(5))
        advanced(4).position.assert().isEqualTo(LogPosition(0, 4))
    }

    private fun advanced(sequence: Long): TailSignal = TailSignal.Advanced.of(LogPosition(0, sequence))

    private fun entry(sequence: Long, aggregate: String): LogEntry {
        val type = AggregateType("shop", aggregate)
        val stream = EventStreamRecord.of(
            ref = type.ref("tenant", "$aggregate-$sequence"),
            version = 1,
            commandId = "c-$sequence",
            requestId = "r-$sequence",
            commandType = "$type.Act",
            commitTime = 1L,
            events = listOf(EventRecord.of("$type.Acted", 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-$sequence",
        )
        return LogEntry.of(LogPosition(0, sequence), stream)
    }

    /** A log of [entries], whose tail ends after them. */
    private open class PlainLog(private val entries: List<LogEntry>) : EventLog {
        override val partitions: Int = 1

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome = error("unused")

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = emptyFlow()

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> = emptyList()

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            AggregateTail.of(emptyList(), emptyList())

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = emptyFlow()

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? = null

        override suspend fun claimCreation(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim = claim

        override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup = RequestLookup.Voided.of(
            null
        )

        override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean = false

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
            entries.filter { it.position.sequence > (after ?: 0L) }.asFlow()

        override suspend fun head(partition: Int): Long? = null

        override suspend fun frontier(partition: Int): Long = 0L

        override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

        override suspend fun handedOff(partition: Int) = Unit
    }

    /** One that answers a filtered tail itself: an advance to the sequence after the one asked. */
    private class CapableLog(entries: List<LogEntry>) :
        PlainLog(entries),
        FilteredTailLog {
        override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> =
            flowOf(TailSignal.Advanced.of(LogPosition(partition, (after ?: 0L) + 1)))
    }
}
