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

package me.ahoo.wow.tck

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.tck.log.EventLogSpec
import me.ahoo.wow.tck.log.HooklessLogSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Verifies the [EventLogSpec] bare-stream read-back case (#9112): a store that reads `access` back with its keys in
 * another iteration order passes, while one that reads `access` as null or alters its entries fails.
 */
class EventLogBareStreamAccessTest {
    private enum class Mode { REORDERED, NULL_ACCESS, NON_NULL_OWNER }

    private class FakeAccessLog(
        override val partitions: Int,
        private val mode: Mode,
    ) : EventLog {
        private val entries = mutableListOf<LogEntry>()

        private fun EventStreamRecord.readBack(): EventStreamRecord {
            val stored = when (mode) {
                Mode.REORDERED -> access?.entries?.reversed()?.associate { it.toPair() }
                Mode.NULL_ACCESS -> null
                Mode.NON_NULL_OWNER -> access?.let { it + ("owner" to "unexpected") }
            }
            return copyWith(access = stored)
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val position = LogPosition(0, entries.size + 1L)
            entries += LogEntry(position, stream, transport)
            return AppendOutcome.Committed(position)
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            entries.filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }
                .map { it.stream.readBack() }
                .asFlow()

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
            entries.filter { it.stream.ref == ref && it.stream.version >= fromVersion }
                .mapNotNull { it.stream.keyChanges }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            require(fromVersion >= 1) { "A stream has a version from 1." }
            require(earlier >= 0) { "At most a non-negative number of earlier requests." }
            val (tail, before) = entries.filter { it.stream.ref == ref }.map { it.stream.readBack() }
                .sortedBy { it.version }.partition { it.version >= fromVersion }
            val keys = before.takeLast(earlier).asReversed().map(CommittedRequest::of)
            return AggregateTail.of(tail.take(VersionPages.SIZE), keys)
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            entries.filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }
                .map { LogEntry(it.position, it.stream.readBack(), it.transport) }
                .asFlow()

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            entries.firstOrNull { it.stream.ref == ref && it.stream.version == version }?.position

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? = entries.firstOrNull {
            it.stream.ref.type == type && it.stream.ref.tenantId == tenantId && it.stream.requestId == requestId
        }?.stream?.readBack()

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

        override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
            one.type == other.type && one.tenantId == other.tenantId

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
            entries.filter { it.position.partition == partition && (after == null || it.position.sequence > after) }
                .map { LogEntry(it.position, it.stream.readBack(), it.transport) }
                .asFlow()

        override suspend fun head(partition: Int): Long? =
            entries.lastOrNull { it.position.partition == partition }?.position?.sequence

        override suspend fun frontier(partition: Int): Long = head(partition) ?: 0L

        override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

        override suspend fun handedOff(partition: Int) = Unit
    }

    private fun spec(mode: Mode): EventLogSpec = object : HooklessLogSpec() {
        override fun createLog(context: String, partitions: Int): EventLog = FakeAccessLog(partitions, mode)
    }

    @Test
    fun `a tail tells the latest earlier request keys across a version the log lost`(): Unit = runBlocking {
        val log = FakeAccessLog(partitions = 1, mode = Mode.REORDERED)
        val ref = AggregateType("ctx", "agg").ref("tenant", "a")
        listOf(1, 3, 4).forEach { version ->
            val stream = EventStreamRecord.of(
                ref,
                version,
                "command-$version",
                "request-$version",
                "ctx.agg.Act",
                0L,
                listOf(EventRecord.of("ctx.agg.Acted", 1, "{}")),
                Scope.NONE,
                appendId = "append-$version",
            )
            log.append(stream, null)
        }
        val tail = log.readTail(ref, fromVersion = 4, earlier = 2)
        tail.streams.map { it.version }.assert().containsExactly(4)
        tail.earlier.map { it.version }.assert().containsExactly(3, 1)
    }

    @Test
    fun `the bare-stream case passes when access map keys read back in another order (#9112)`() {
        spec(Mode.REORDERED).`a bare stream reads back the same from the tail and by version`()
    }

    @Test
    fun `the bare-stream case still rejects null access and altered access values (#9112)`() {
        listOf(Mode.NULL_ACCESS, Mode.NON_NULL_OWNER).forEach { mode ->
            assertThrows<AssertionError> {
                spec(mode).`a bare stream reads back the same from the tail and by version`()
            }
        }
    }
}
