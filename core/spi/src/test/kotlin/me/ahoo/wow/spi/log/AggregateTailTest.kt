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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import org.junit.jupiter.api.Test

class AggregateTailTest {
    private val ref = AggregateType("ctx", "agg").ref("tenant", "a")
    private val stream = EventStreamRecord.of(
        ref,
        1,
        "command-1",
        "request-1",
        "ctx.agg.Act",
        0L,
        listOf(EventRecord.of("ctx.agg.Acted", 1, "{}")),
        Scope.NONE,
        appendId = "append-1",
    )

    @Test
    fun `a read without a snapshot is a page of streams, full past a version the log lost`(): Unit = runBlocking {
        val lost = 7
        val long = (1..VersionPages.SIZE + 5).filter { it != lost }
            .map { stream.copyWith(version = it, requestId = "request-$it") }
        // Cut at a range of versions, the page would be short: the end of the tail, to who reads it.
        val page = long.take(VersionPages.SIZE)
        page.last().version.assert().isEqualTo(VersionPages.SIZE + 1)
        StreamsLog(long).readWithoutSnapshot(ref)
            .assert().isEqualTo(SnapshotTail.of(null, AggregateTail.of(page, emptyList())))
    }

    @Test
    fun `a request key and a tail compare by value`() {
        val key = CommittedRequest.of(2, "request", "ctx.agg.Act")
        key.assert().isEqualTo(CommittedRequest.of(2, "request", "ctx.agg.Act"))
        key.assert().isNotEqualTo(CommittedRequest.of(3, "request", "ctx.agg.Act"))
        key.hashCode().assert().isEqualTo(CommittedRequest.of(2, "request", "ctx.agg.Act").hashCode())
        key.toString().assert().isEqualTo("CommittedRequest(version=2, requestId=request, commandType=ctx.agg.Act)")
        val tail = AggregateTail.of(listOf(stream), listOf(key))
        tail.assert().isEqualTo(AggregateTail.of(listOf(stream), listOf(key)))
        tail.assert().isNotEqualTo(AggregateTail.of(listOf(stream), emptyList()))
        tail.assert().isNotEqualTo(AggregateTail.of(emptyList(), listOf(key)))
        tail.hashCode().assert().isEqualTo(AggregateTail.of(listOf(stream), listOf(key)).hashCode())
        tail.toString().assert().startsWith("AggregateTail(streams=")
    }

    /** A log that reads [streams], and writes and tails nothing. */
    private class StreamsLog(private val streams: List<EventStreamRecord>) : EventLog {
        override val partitions: Int = 1

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome = error("unused")

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            streams.filter { it.ref == ref && it.version in fromVersion..toVersion }.asFlow()

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
            streams.filter { it.ref == ref && it.version >= fromVersion }.mapNotNull { it.keyChanges }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            error("unused")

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

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = emptyFlow()

        override suspend fun head(partition: Int): Long? = null

        override suspend fun frontier(partition: Int): Long = 0L

        override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

        override suspend fun handedOff(partition: Int) = Unit
    }
}
