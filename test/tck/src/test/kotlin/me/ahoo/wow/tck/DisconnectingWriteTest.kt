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
import kotlinx.coroutines.flow.flow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.tck.log.HooklessLogSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.opentest4j.TestAbortedException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies the [me.ahoo.wow.tck.log.EventLogSpec] mid-write disconnect atomicity case: compliant logs that either roll
 * back cleanly (none) or commit the whole multi-event + schedule stream (all) pass, while logs that leave partial
 * events/schedules, misreport outcomes, or fail to trigger the disconnect fail.
 */
class DisconnectingWriteTest {
    private enum class Mode {
        ROLLBACK_THROWS,
        ROLLBACK_UNKNOWN,
        COMMITTED_THROWS,
        COMMITTED_FIRST_ONLY_THROWS,
        COMMITTED_UNKNOWN,
        PARTIAL_DROPPED_SCHEDULES,
        COMMITTED_WHEN_ABSENT,
        ALREADY_COMMITTED_WHEN_ABSENT,
        UNWRITABLE_WHEN_STANDING,
        NO_DISCONNECT,
    }

    private class FakeStore {
        private val sequences = AtomicLong()
        val entries = mutableListOf<LogEntry>()

        fun store(stream: EventStreamRecord, transport: ByteArray?): LogPosition {
            val pos = LogPosition(0, sequences.incrementAndGet())
            entries += LogEntry(pos, stream, transport)
            return pos
        }
    }

    private class FakeLog(
        private val store: FakeStore,
        private val mode: Mode? = null,
        private val disconnected: (() -> Unit)? = null,
    ) : EventLog by unused {
        private val faulted = AtomicBoolean(false)

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            if (mode == null || !faulted.compareAndSet(false, true)) {
                return AppendOutcome.Committed(store.store(stream, transport))
            }
            return applyFault(listOf(Append.of(stream, transport))).single()
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            if (mode == null || !faulted.compareAndSet(false, true)) {
                return streams.map { AppendOutcome.Committed(store.store(it.stream, it.transport)) }
            }
            return applyFault(streams)
        }

        private fun applyFault(streams: List<Append>): List<AppendOutcome> {
            val failure = IllegalStateException("connection dropped mid-write")
            if (mode != Mode.NO_DISCONNECT) disconnected?.invoke()
            return when (checkNotNull(mode)) {
                Mode.ROLLBACK_THROWS -> failAfter(emptyList(), failure)
                Mode.ROLLBACK_UNKNOWN -> streams.map { AppendOutcome.Unknown(failure) }
                Mode.COMMITTED_THROWS -> failAfter(streams, failure)
                Mode.COMMITTED_FIRST_ONLY_THROWS -> failAfter(streams.take(1), failure)
                Mode.COMMITTED_UNKNOWN -> {
                    storeAll(streams)
                    streams.map { AppendOutcome.Unknown(failure) }
                }
                Mode.PARTIAL_DROPPED_SCHEDULES -> storeWithoutSchedules(streams, failure)
                Mode.COMMITTED_WHEN_ABSENT -> streams.map { AppendOutcome.Committed(LogPosition(0, 999L)) }
                Mode.ALREADY_COMMITTED_WHEN_ABSENT -> streams.map { AppendOutcome.AlreadyCommitted(it.stream) }
                Mode.UNWRITABLE_WHEN_STANDING -> {
                    storeAll(streams)
                    streams.map { AppendOutcome.Unwritable(failure) }
                }
                Mode.NO_DISCONNECT -> storeAll(streams).map { AppendOutcome.Committed(it) }
            }
        }

        private fun failAfter(written: List<Append>, failure: Exception): Nothing {
            storeAll(written)
            throw failure
        }

        private fun storeAll(streams: List<Append>): List<LogPosition> =
            streams.map { store.store(it.stream, it.transport) }

        private fun storeWithoutSchedules(streams: List<Append>, failure: Exception): List<AppendOutcome> {
            streams.forEach { append ->
                val partial = append.stream.copyWith(
                    events = append.stream.events.filterNot { it.name.startsWith("wow.schedule.") },
                )
                store.store(partial, append.transport)
            }
            return streams.map { AppendOutcome.Unknown(failure) }
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            store.entries.filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }
                .map { it.stream }
                .asFlow()

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            store.entries.filter { it.stream.ref == ref && it.stream.version in fromVersion..toVersion }.asFlow()

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            val ofRef = store.entries.filter { it.stream.ref == ref }.map { it.stream }
            val tail = ofRef.filter { it.version >= fromVersion }
            val prior = ofRef.filter { it.version < fromVersion }.takeLast(earlier).asReversed()
                .map(CommittedRequest::of)
            return AggregateTail(tail, prior)
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
            findByRequestId(ref.type, ref.tenantId, requestId)

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? = store.entries.firstOrNull {
            it.stream.ref.type == type && it.stream.ref.tenantId == tenantId && it.stream.requestId == requestId
        }?.stream

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            store.entries.firstOrNull { it.stream.ref == ref && it.stream.version == version }?.position

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
            val floor = after ?: 0L
            store.entries.filter { it.position.partition == partition && it.position.sequence > floor }
                .forEach { emit(it) }
        }

        override suspend fun handedOff(partition: Int) = Unit
    }

    private fun runCase(
        mode: Mode,
        withLosingAnswer: Boolean = false,
        losingMode: Mode = Mode.COMMITTED_THROWS,
        sharedStore: Boolean = true,
    ) {
        val shared = FakeStore()
        fun storeFor(): FakeStore = if (sharedStore) shared else FakeStore()
        val spec = object : HooklessLogSpec() {
            override val opensOneStorePerContext: Boolean = sharedStore

            override fun createLog(context: String, partitions: Int): EventLog = FakeLog(storeFor())

            override fun disconnectingWrite(
                context: String,
                partitions: Int,
                disconnected: () -> Unit,
            ): EventLog = FakeLog(storeFor(), mode, disconnected)

            override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? =
                if (withLosingAnswer) FakeLog(storeFor(), losingMode, lost) else null
        }
        spec.`a multi-event stream with schedules whose write disconnects mid-flight reads back whole or not at all`()
    }

    @Test
    fun `compliant logs that roll back cleanly or commit whole pass`() {
        runCase(Mode.ROLLBACK_THROWS, withLosingAnswer = true, losingMode = Mode.COMMITTED_THROWS)
        runCase(Mode.ROLLBACK_THROWS, withLosingAnswer = true, losingMode = Mode.COMMITTED_FIRST_ONLY_THROWS)
        runCase(Mode.ROLLBACK_THROWS, sharedStore = false)
        runCase(Mode.ROLLBACK_UNKNOWN)
        runCase(Mode.COMMITTED_THROWS)
        runCase(Mode.COMMITTED_UNKNOWN)
    }

    @Test
    fun `losingAnswer whose stream did not commit or dropped schedules fails the committed-path check`() {
        assertThrows<AssertionError> {
            runCase(Mode.ROLLBACK_THROWS, withLosingAnswer = true, losingMode = Mode.ROLLBACK_THROWS)
        }.message.assert().contains("must stand whole")
        assertThrows<AssertionError> {
            runCase(Mode.ROLLBACK_THROWS, withLosingAnswer = true, losingMode = Mode.PARTIAL_DROPPED_SCHEDULES)
        }.message.assert().contains("wow.schedule.ScheduleSet")
    }

    @Test
    fun `a log that leaves partial events without schedules fails`() {
        assertThrows<AssertionError> { runCase(Mode.PARTIAL_DROPPED_SCHEDULES) }.message.assert()
            .contains("wow.schedule.ScheduleSet")
    }

    @Test
    fun `a log that reports Committed or AlreadyCommitted for an absent stream fails`() {
        assertThrows<AssertionError> { runCase(Mode.COMMITTED_WHEN_ABSENT) }.message.assert()
            .contains("must not be reported committed")
        assertThrows<AssertionError> { runCase(Mode.ALREADY_COMMITTED_WHEN_ABSENT) }.message.assert()
            .contains("must not be reported committed")
    }

    @Test
    fun `a log that reports Unwritable for a standing stream fails`() {
        assertThrows<AssertionError> { runCase(Mode.UNWRITABLE_WHEN_STANDING) }.message.assert()
            .contains("standing stream")
    }

    @Test
    fun `a hook that never disconnects fails`() {
        assertThrows<AssertionError> { runCase(Mode.NO_DISCONNECT) }.message.assert()
            .contains("disconnected its first write")
    }

    @Test
    fun `a backend without disconnectingWrite skips, naming the hook`() {
        val spec = object : HooklessLogSpec() {
            override fun createLog(context: String, partitions: Int): EventLog = error("Not used.")
        }
        assertThrows<TestAbortedException> {
            spec.`a multi-event stream with schedules whose write disconnects mid-flight reads back whole or not at all`()
        }.message.assert().contains("disconnectingWrite is null")
    }

    private companion object {
        val unused: EventLog = EventLog::class.java.cast(
            Proxy.newProxyInstance(EventLog::class.java.classLoader, arrayOf(EventLog::class.java)) { _, method, _ ->
                throw UnsupportedOperationException("The fake log has no ${method.name}.")
            },
        )
    }
}
