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

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.HooklessLogSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies the [me.ahoo.wow.tck.log.EventLogSpec] missing-entry contract cases: a compliant log stalls `tail` at a
 * removed committed sequence while exposing the version gap on aggregate reads, whereas a log whose tail skips the
 * hole, in settled history or in a block still open, or whose reads hide the gap fails.
 */
class RemovedEntryTest {
    private enum class Mode {
        CONTRACT,
        SKIPPING_TAIL,
        DELAYED_SKIPPING_TAIL,

        /** A tail that stalls at a hole in settled history, and seals one in a block no hand-off closed. */
        SEALING_OPEN_BLOCK,
        TRUNCATING_READ,
        EMPTY_TAIL_FROM_HOLE,

        /** A tail whose earlier requests are those of a range of versions, one short for each version missing in it. */
        EARLIER_BY_RANGE,
    }

    private class FakeLog(private val mode: Mode) : EventLog by unused {
        private val nextSequence = AtomicLong()
        private val entries = LinkedHashMap<Long, LogEntry>()
        private var settled = false

        fun remove(entry: LogEntry): Boolean = entries.remove(entry.position.sequence) != null

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val position = LogPosition(0, nextSequence.incrementAndGet())
            entries[position.sequence] = LogEntry(position, stream, transport)
            return AppendOutcome.Committed(position)
        }

        override suspend fun handedOff(partition: Int) {
            settled = true
        }

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
            val floor = after ?: 0L
            if (mode == Mode.SKIPPING_TAIL) {
                entries.values.filter { it.position.sequence > floor }.sortedBy { it.position.sequence }
                    .forEach { emit(it) }
                awaitCancellation()
            }
            var expected = floor + 1
            while (true) {
                val next = entries[expected]
                if (next == null) {
                    if (mode == Mode.DELAYED_SKIPPING_TAIL || mode == Mode.SEALING_OPEN_BLOCK && !settled) {
                        // Simulates a tail that stalls briefly, then resolves/skips over the hole on a later poll.
                        delay(DELAYED_SKIP_MS)
                        entries.values.filter { it.position.sequence > expected }.sortedBy { it.position.sequence }
                            .forEach { emit(it) }
                    }
                    awaitCancellation()
                }
                emit(next)
                expected++
            }
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            val ofRef = entries.values.map { it.stream }
                .filter { it.ref == ref && it.version in fromVersion..toVersion }
                .sortedBy { it.version }
            val result = if (mode == Mode.TRUNCATING_READ) {
                var expected = fromVersion
                ofRef.takeWhile { it.version == expected++ }
            } else {
                ofRef
            }
            return result.asFlow()
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            entries.values.filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }
                .sortedBy { it.stream.version }
                .asFlow()

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            val ofRef = entries.values.map { it.stream }.filter { it.ref == ref }.sortedBy { it.version }
            val tail = if (mode == Mode.EMPTY_TAIL_FROM_HOLE && ofRef.none { it.version == fromVersion }) {
                emptyList()
            } else {
                ofRef.filter { it.version >= fromVersion }
            }
            val before = ofRef.filter { it.version < fromVersion }
            val prior = if (mode == Mode.EARLIER_BY_RANGE) {
                before.filter { it.version >= fromVersion - earlier }
            } else {
                before.takeLast(earlier)
            }
            return AggregateTail(tail, prior.asReversed().map(CommittedRequest::of))
        }

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            entries.values.firstOrNull { it.stream.ref == ref && it.stream.version == version }?.position
    }

    private class FakeSnapshots : SnapshotStore by unusedSnapshots {
        private val saved = LinkedHashMap<AggregateRef, SnapshotRecord>()

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = saved[ref]

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
            val current = saved[snapshot.ref]
            if (current != null && current.version >= snapshot.version) return SnapshotSaveOutcome.Refused
            saved[snapshot.ref] = snapshot
            return SnapshotSaveOutcome.Written
        }
    }

    private fun spec(
        mode: Mode,
        remove: Boolean = true,
        withSnapshots: Boolean = false,
        sharedStore: Boolean = false,
    ): HooklessLogSpec {
        val shared = FakeLog(mode)
        val snapshots = if (withSnapshots) FakeSnapshots() else null
        return object : HooklessLogSpec() {
            override val opensOneStorePerContext: Boolean = sharedStore

            override val holeStallWait: Duration = SELF_TEST_STALL_WAIT

            override fun createLog(context: String, partitions: Int): EventLog =
                if (sharedStore) shared else FakeLog(mode)

            override fun createSnapshots(context: String): SnapshotStore? = snapshots

            override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean =
                if (remove) (log as FakeLog).remove(entry) else false
        }
    }

    @Test
    fun `a compliant log stalls tail at the hole and exposes the version gap on reads`() {
        val contract = spec(Mode.CONTRACT, withSnapshots = true, sharedStore = true)
        contract.`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
    }

    @Test
    fun `a log whose tail skips over a removed entry fails, immediately or after a stall grace`() {
        listOf(Mode.SKIPPING_TAIL, Mode.DELAYED_SKIPPING_TAIL).forEach { mode ->
            assertThrows<AssertionError> {
                spec(mode)
                    .`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
            }.message.assert().contains("tail must stop at missing sequence")
        }
    }

    @Test
    fun `a log whose read truncates at the hole and hides later versions fails`() {
        assertThrows<AssertionError> {
            spec(Mode.TRUNCATING_READ)
                .`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
        }.message.assert().contains("read exposes version gap")
    }

    @Test
    fun `a log whose readTail from the missing version returns empty fails`() {
        assertThrows<AssertionError> {
            spec(Mode.EMPTY_TAIL_FROM_HOLE)
                .`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
        }.message.assert().contains("readTail from missing version exposes later versions")
    }

    @Test
    fun `a log whose readTail counts the earlier requests by a range of versions fails`() {
        assertThrows<AssertionError> {
            spec(Mode.EARLIER_BY_RANGE)
                .`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
        }.message.assert().contains("readTail counts earlier requests past the missing version")
    }

    @Test
    fun `a backend whose removeEntry returns false skips, naming the hook`() {
        assertThrows<TestAbortedException> {
            spec(Mode.CONTRACT, remove = false)
                .`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
        }.message.assert().contains("removeEntry returned false")
        assertThrows<TestAbortedException> {
            spec(Mode.CONTRACT, remove = false)
                .`removing a committed entry from an open block stalls tail at the hole and leaves the version gap visible to reads`()
        }.message.assert().contains("removeEntry returned false")
    }

    @Test
    fun `a compliant log stalls tail at a hole in an open block, on every node that reads it`() {
        listOf(true, false).forEach { sharedStore ->
            spec(Mode.CONTRACT, sharedStore = sharedStore)
                .`removing a committed entry from an open block stalls tail at the hole and leaves the version gap visible to reads`()
        }
    }

    @Test
    fun `a log whose tail seals a removed entry of an open block fails, though it stalls in settled history`() {
        spec(Mode.SEALING_OPEN_BLOCK)
            .`removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`()
        listOf(Mode.SEALING_OPEN_BLOCK, Mode.SKIPPING_TAIL, Mode.DELAYED_SKIPPING_TAIL).forEach { mode ->
            assertThrows<AssertionError> {
                spec(mode)
                    .`removing a committed entry from an open block stalls tail at the hole and leaves the version gap visible to reads`()
            }.message.assert().contains("tail must stop at missing sequence")
        }
    }

    @Test
    fun `a log whose read truncates at a hole in an open block fails`() {
        assertThrows<AssertionError> {
            spec(Mode.TRUNCATING_READ)
                .`removing a committed entry from an open block stalls tail at the hole and leaves the version gap visible to reads`()
        }.message.assert().contains("read exposes version gap")
    }

    private companion object {
        const val DELAYED_SKIP_MS = 200L
        val SELF_TEST_STALL_WAIT: Duration = 500.milliseconds

        val unused: EventLog = EventLog::class.java.cast(
            Proxy.newProxyInstance(EventLog::class.java.classLoader, arrayOf(EventLog::class.java)) { _, method, _ ->
                throw UnsupportedOperationException("The fake log has no ${method.name}.")
            },
        )

        val unusedSnapshots: SnapshotStore = SnapshotStore::class.java.cast(
            Proxy.newProxyInstance(
                SnapshotStore::class.java.classLoader,
                arrayOf(SnapshotStore::class.java),
            ) { _, method, _ ->
                throw UnsupportedOperationException("The fake snapshot store has no ${method.name}.")
            },
        )
    }
}
