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
import kotlinx.coroutines.flow.emptyFlow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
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
 * Verifies the [EventLogSpec] `unwritableType` contract case (#8172): a backend that answers [AppendOutcome.Unwritable]
 * for a refused aggregate type, in `append` and in `appendAll` (alone and mixed with writable types), passes, and one
 * that throws on either, or answers `Unknown`, fails.
 */
class UnwritableTypeTest {
    private enum class Mode { CONTRACT, THROWS_ONE, THROWS_ALL, UNKNOWN }

    private class FakeLog(
        override val partitions: Int,
        private val unwritable: AggregateType,
        private val mode: Mode,
    ) : EventLog {
        private val entries = mutableListOf<LogEntry>()
        private val failure = IllegalStateException("Table for $unwritable is missing.")

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            if (stream.ref.type == unwritable) {
                if (mode == Mode.THROWS_ONE) throw failure
                return AppendOutcome.Unwritable(failure)
            }
            val position = LogPosition(0, entries.size + 1L)
            entries += LogEntry(position, stream, transport)
            return AppendOutcome.Committed(position)
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = when (mode) {
            Mode.THROWS_ALL -> if (streams.any { it.stream.ref.type == unwritable }) {
                throw failure
            } else {
                streams.map { append(it.stream, it.transport) }
            }

            Mode.UNKNOWN -> streams.map { entry ->
                if (entry.stream.ref.type == unwritable) {
                    AppendOutcome.Unknown(failure)
                } else {
                    append(entry.stream, entry.transport)
                }
            }

            Mode.CONTRACT, Mode.THROWS_ONE -> streams.map { entry ->
                if (entry.stream.ref.type == unwritable) {
                    AppendOutcome.Unwritable(failure)
                } else {
                    append(entry.stream, entry.transport)
                }
            }
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            entries.filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }
                .map { it.stream }
                .asFlow()

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> =
            entries.filter { it.stream.ref == ref && it.stream.version >= fromVersion }
                .mapNotNull { it.stream.keyChanges }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            require(fromVersion >= 1) { "A stream has a version from 1." }
            require(earlier >= 0) { "At most a non-negative number of earlier requests." }
            val (tail, before) = entries.map { it.stream }.filter { it.ref == ref }.sortedBy { it.version }
                .partition { it.version >= fromVersion }
            val keys = before.takeLast(earlier).asReversed().map(CommittedRequest::of)
            return AggregateTail.of(tail.take(VersionPages.SIZE), keys)
        }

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

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup = error(
            "Not voided here."
        )

        override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
            one.type == other.type && one.tenantId == other.tenantId

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
            entries.filter { it.position.partition == partition && (after == null || it.position.sequence > after) }
                .asFlow()

        override suspend fun head(partition: Int): Long? =
            entries.lastOrNull { it.position.partition == partition }?.position?.sequence

        override suspend fun frontier(partition: Int): Long = head(partition) ?: 0L

        override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

        override suspend fun handedOff(partition: Int) = Unit
    }

    private fun spec(mode: Mode): EventLogSpec = object : HooklessLogSpec() {
        override fun createLog(context: String, partitions: Int): EventLog = error("Not used.")

        override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog =
            FakeLog(partitions, unwritable, mode)
    }

    @Test
    fun `the unwritable type case passes a compliant log and rejects throwing or Unknown logs (#8172)`() {
        spec(Mode.CONTRACT)
            .`a type the store cannot write is unwritable, alone and in appendAll, and the other types commit`()
        listOf(Mode.THROWS_ONE, Mode.THROWS_ALL).forEach { throwing ->
            assertThrows<IllegalStateException> {
                spec(throwing)
                    .`a type the store cannot write is unwritable, alone and in appendAll, and the other types commit`()
            }
        }
        assertThrows<AssertionError> {
            spec(Mode.UNKNOWN)
                .`a type the store cannot write is unwritable, alone and in appendAll, and the other types commit`()
        }
        // A spec whose unwritableType answers null skips the case, naming the hook.
        val answersNull = object : HooklessLogSpec() {
            override fun createLog(context: String, partitions: Int): EventLog = error("Not used.")
        }
        assertThrows<org.opentest4j.TestAbortedException> {
            answersNull.`a type the store cannot write is unwritable, alone and in appendAll, and the other types commit`()
        }.message.assert().startsWith("Assumption failed: unwritableType is null")
    }
}
