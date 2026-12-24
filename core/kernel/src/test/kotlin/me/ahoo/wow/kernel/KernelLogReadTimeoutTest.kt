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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SnapshotLoaded.Outcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Event log reads in the command and `/state` paths are bounded by [KernelOptions.logReadTimeout], and cache-miss
 * snapshot loads emit [ObservedEvent.SnapshotLoaded] with their elapsed time and outcome (#8923).
 */
class KernelLogReadTimeoutTest {
    private val backing = InMemoryEventLog()
    private val codec = EventCodec()
    private val ref = cartModel.type.ref("tenant", "cart-1")
    private val ref2 = cartModel.type.ref("tenant", "cart-2")
    private val loadedEvents = ArrayList<ObservedEvent.SnapshotLoaded>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.SnapshotLoaded) loadedEvents += event
        }
    }

    /** An [EventLog] whose selected read operations hang until cancelled, counting cancellations. */
    private class HungLog(private val delegate: EventLog) : EventLog by delegate {
        var hangRead = false
        var hangReadTail = false
        var hangFindByRef = false
        var hangFindByType = false
        var hangPositionOf = false
        var hangReadEntries = false

        /** Every append answers unknown, as a store does that timed out on it. */
        var unknownAppends = false
        var cancelled = 0

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            if (unknownAppends) {
                AppendOutcome.Unknown(IOException("append timed out"))
            } else {
                delegate.append(stream, transport)
            }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (!hangReadEntries) {
                delegate.readEntries(ref, fromVersion, toVersion)
            } else {
                flow {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled++
                    }
                }
            }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            if (!hangRead) {
                delegate.read(ref, fromVersion, toVersion)
            } else {
                flow {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled++
                    }
                }
            }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            if (!hangReadTail) {
                delegate.readTail(ref, fromVersion, earlier)
            } else {
                try {
                    awaitCancellation()
                } finally {
                    cancelled++
                }
            }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
            if (!hangFindByRef) {
                delegate.findByRequestId(ref, requestId)
            } else {
                try {
                    awaitCancellation()
                } finally {
                    cancelled++
                }
            }

        override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
            if (!hangFindByType) {
                delegate.findByRequestId(type, tenantId, requestId)
            } else {
                try {
                    awaitCancellation()
                } finally {
                    cancelled++
                }
            }

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
            if (!hangPositionOf) {
                delegate.positionOf(ref, version)
            } else {
                try {
                    awaitCancellation()
                } finally {
                    cancelled++
                }
            }
    }

    private fun kernel(
        log: EventLog,
        snapshots: SnapshotStore? = null,
        readTimeout: Duration = 1.seconds,
        snapshotTimeout: Duration = 1.seconds,
        recentRequests: Int = Kernel.DEFAULT_RECENT_REQUESTS,
        tailReaders: (AggregateType) -> SnapshotTailReader? = { null },
    ) = Kernel(
        log,
        codec,
        snapshots = snapshots,
        observer = observer,
        options = KernelOptions(
            recentRequests = recentRequests,
            snapshotLoadTimeout = snapshotTimeout,
            logReadTimeout = readTimeout,
        ),
        snapshotTailReaders = tailReaders,
    )

    private fun snapshotOf(aggregate: AggregateRef, version: Int = 1): SnapshotRecord = SnapshotRecord(
        ref = aggregate,
        version = version,
        schemaFingerprint = codec.stateSchemaFingerprint(cartModel),
        state = """{"id":"${aggregate.id}","items":{}}""",
        firstEventTime = 1L,
        lastEventTime = 1L,
    )

    @Test
    fun `a replay read hanging past logReadTimeout fails as unavailable at the deadline`() = runTest {
        val log = HungLog(backing).apply { hangRead = true }
        val failure = assertThrows<StorageUnavailableException> {
            kernel(log).execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        }
        failure.message.assert().contains("1s", "reading streams")
        currentTime.assert().isEqualTo(1_000L)
        log.cancelled.assert().isEqualTo(1)
    }

    @Test
    fun `the version-slot read of an unknown append hanging past logReadTimeout leaves it unknown at the deadline`() =
        runTest {
            val log = HungLog(backing).apply {
                unknownAppends = true
                hangReadEntries = true
            }
            // The slot read runs non-cancellable: unbounded, it would hang the test, so the test bounds its own wait.
            val executing = backgroundScope.async {
                kernel(log).execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
            }
            val unknown = withTimeout(5.seconds) { executing.await() } as CommandOutcome.Unknown
            unknown.cause.suppressed.single().message.assert().contains("1s", "reading the entries")
            currentTime.assert().isEqualTo(1_000L)
            log.cancelled.assert().isEqualTo(1)
        }

    @Test
    fun `a tail read hanging past logReadTimeout fails as unavailable at the deadline`() = runTest {
        val seed = Kernel(backing, codec)
        seed.execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        val snapshots = InMemorySnapshotStore().apply { save(snapshotOf(ref)) }
        val log = HungLog(backing).apply { hangReadTail = true }
        val failure = assertThrows<StorageUnavailableException> {
            kernel(log, snapshots = snapshots).execute(cartModel, Command("c-2", "r-2", ref, AddItem("apple", 1)))
        }
        failure.message.assert().contains("1s", "reading the tail")
        currentTime.assert().isEqualTo(1_000L)
        log.cancelled.assert().isEqualTo(1)
    }

    @Test
    fun `a duplicate lookup hanging past logReadTimeout fails as unavailable at the deadline`() = runTest {
        val log = HungLog(backing).apply { hangFindByRef = true }
        val failure = assertThrows<StorageUnavailableException> {
            kernel(log, recentRequests = 0).execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        }
        failure.message.assert().contains("1s", "looking up request")
        currentTime.assert().isEqualTo(1_000L)
        log.cancelled.assert().isEqualTo(1)
    }

    @Test
    fun `state reads hanging past logReadTimeout fail as unavailable at the deadline`() = runTest {
        val log = HungLog(backing).apply { hangRead = true }
        val k = kernel(log, readTimeout = 1.seconds)
        assertThrows<StorageUnavailableException> { k.stateAt(cartModel, ref, 1) }
        currentTime.assert().isEqualTo(1_000L)
        assertThrows<StorageUnavailableException> { k.stateAt(cartModel, ref, Instant.ofEpochMilli(100)) }
        currentTime.assert().isEqualTo(2_000L)
        assertThrows<StorageUnavailableException> { k.trace(cartModel, ref, 1, 1, 10) }
        currentTime.assert().isEqualTo(3_000L)
        assertThrows<StorageUnavailableException> { k.streamAt(ref, 1) }
        currentTime.assert().isEqualTo(4_000L)
        log.cancelled.assert().isEqualTo(4)
    }

    @Test
    fun `BoundedEventLog preserves nullable answers, bounds positionOf and findByRequestId, and propagates caller cancel`() =
        runTest {
            val log = HungLog(backing)
            val bounded = BoundedEventLog(log, 1.seconds)
            bounded.findByRequestId(cartModel.type, "tenant", "missing").assert().isNull()
            bounded.positionOf(ref, 1).assert().isNull()

            log.hangFindByType = true
            assertThrows<StorageUnavailableException> { bounded.findByRequestId(cartModel.type, "tenant", "r-1") }
            currentTime.assert().isEqualTo(1_000L)

            log.hangPositionOf = true
            assertThrows<StorageUnavailableException> { bounded.positionOf(ref, 1) }
            currentTime.assert().isEqualTo(2_000L)

            // Caller cancellation propagates as TimeoutCancellationException, not StorageUnavailableException.
            log.hangReadTail = true
            assertThrows<TimeoutCancellationException> {
                withTimeout(Duration.parse("500ms")) { bounded.readTail(ref, 1, 0) }
            }
            currentTime.assert().isEqualTo(2_500L)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BoundedEventLog read excludes slow downstream consumption from logReadTimeout`() = runTest {
        val seed = Kernel(backing, codec)
        seed.execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        seed.execute(cartModel, Command("c-2", "r-2", ref, AddItem("apple", 1)))
        seed.execute(cartModel, Command("c-3", "r-3", ref, AddItem("pear", 2)))

        val bounded = BoundedEventLog(backing, 1.seconds, testScheduler.timeSource)
        val versions = mutableListOf<Int>()
        bounded.read(ref).collect { stream ->
            // Each downstream step takes twice logReadTimeout; upstream already delivered immediately.
            delay(2.seconds)
            versions += stream.version
        }
        versions.assert().containsExactly(1, 2, 3)
        currentTime.assert().isEqualTo(6_000L)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BoundedEventLog read times out and cancels upstream on mid-stream hang and cumulative slow pulls`() = runTest {
        val seed = Kernel(backing, codec)
        seed.execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        seed.execute(cartModel, Command("c-2", "r-2", ref, AddItem("apple", 1)))
        val seeded = backing.read(ref).toList()

        // Fast first item + slow downstream exceeding timeout, then upstream hangs on the second item.
        var midStreamCancelled = 0
        val midStreamHang = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                emit(seeded[0])
                try {
                    awaitCancellation()
                } finally {
                    midStreamCancelled++
                }
            }
        }
        val received = mutableListOf<Int>()
        val midFailure = assertThrows<StorageUnavailableException> {
            BoundedEventLog(midStreamHang, 1.seconds, testScheduler.timeSource).read(ref).collect { stream ->
                received += stream.version
                delay(2.seconds)
            }
        }
        received.assert().containsExactly(1)
        midFailure.message.assert().contains("1s", "reading streams")
        currentTime.assert().isEqualTo(3_000L)
        midStreamCancelled.assert().isEqualTo(1)

        // Cumulative upstream wait across multiple pulls exceeds the 1s budget (600ms + 400ms remaining).
        var slowCancelled = 0
        val slowDrip = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                try {
                    for (stream in seeded) {
                        delay(600.milliseconds)
                        emit(stream)
                    }
                } finally {
                    slowCancelled++
                }
            }
        }
        val dripped = mutableListOf<Int>()
        val dripFailure = assertThrows<StorageUnavailableException> {
            BoundedEventLog(slowDrip, 1.seconds, testScheduler.timeSource).read(ref).collect { stream ->
                dripped += stream.version
            }
        }
        dripped.assert().containsExactly(1)
        dripFailure.message.assert().contains("1s", "reading streams")
        currentTime.assert().isEqualTo(4_000L)
        slowCancelled.assert().isEqualTo(1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BoundedEventLog read preserves upstream failure, cancellations, and early downstream stop`() = runTest {
        val seed = Kernel(backing, codec)
        seed.execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        val first = backing.read(ref).toList().single()

        // Non-cancellation upstream failure preserves its exact exception identity.
        val upstreamBoom = IllegalStateException("cursor broken")
        val failingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                throw upstreamBoom
            }
        }
        val thrown = assertThrows<IllegalStateException> {
            BoundedEventLog(failingLog, 1.seconds, testScheduler.timeSource).read(ref).toList()
        }
        (thrown === upstreamBoom).assert().isTrue()

        // Upstream CancellationException (while the caller is still active) propagates instead of truncating the flow.
        val upstreamCancel = CancellationException("upstream cancelled")
        val cancellingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                throw upstreamCancel
            }
        }
        val cancelled = assertThrows<CancellationException> {
            BoundedEventLog(cancellingLog, 1.seconds, testScheduler.timeSource).read(ref).toList()
        }
        (cancelled === upstreamCancel).assert().isTrue()

        // Caller cancellation propagates as TimeoutCancellationException and cancels upstream.
        val hung = HungLog(backing).apply { hangRead = true }
        assertThrows<TimeoutCancellationException> {
            withTimeout(500.milliseconds) {
                BoundedEventLog(hung, 1.seconds, testScheduler.timeSource).read(ref).toList()
            }
        }
        currentTime.assert().isEqualTo(500L)
        hung.cancelled.assert().isEqualTo(1)

        // Early downstream stop (firstOrNull) and downstream exception both cancel upstream cleanly without prefetch.
        var stoppedCancelled = 0
        var pulled = 0
        val infiniteAfterFirst = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                try {
                    pulled++
                    emit(first)
                    pulled++
                    awaitCancellation()
                } finally {
                    stoppedCancelled++
                }
            }
        }
        val boundedInfinite = BoundedEventLog(infiniteAfterFirst, 1.seconds, testScheduler.timeSource)
        boundedInfinite.read(ref).firstOrNull()?.version.assert().isEqualTo(1)
        pulled.assert().isEqualTo(1)
        stoppedCancelled.assert().isEqualTo(1)

        val downstreamBoom = IllegalStateException("bad evolve")
        val downstreamThrown = assertThrows<IllegalStateException> {
            boundedInfinite.read(ref).collect { throw downstreamBoom }
        }
        (downstreamThrown === downstreamBoom).assert().isTrue()
        pulled.assert().isEqualTo(2)
        stoppedCancelled.assert().isEqualTo(2)
    }

    @Test
    fun `KernelOptions logReadTimeout defaults to five seconds and requires a positive duration`() {
        KernelOptions().logReadTimeout.assert().isEqualTo(5.seconds)
        KernelOptions(logReadTimeout = 3.seconds).toString().assert().contains("logReadTimeout=3s")
        KernelOptions(logReadTimeout = 3.seconds).assert().isEqualTo(KernelOptions(logReadTimeout = 3.seconds))
        KernelOptions(logReadTimeout = 3.seconds).assert().isNotEqualTo(KernelOptions())
        assertThrownBy<IllegalArgumentException> { KernelOptions(logReadTimeout = Duration.ZERO) }
    }

    @Test
    fun `snapshot loads observe SnapshotLoaded duration across hit, miss, timed-out, skipped and failed`() = runTest {
        val store = InMemorySnapshotStore().apply { save(snapshotOf(ref)) }
        val tolerant = kernel(backing, snapshots = store).tolerant(store) { cartModel }
        tolerant.load(ref).assert().isNotNull()
        tolerant.load(ref2).assert().isNull()
        tolerant.loadAll(listOf(ref, ref2)).keys.assert().containsExactly(ref)

        val failing = object : SnapshotStore by InMemorySnapshotStore() {
            var mode = "timeout"

            override suspend fun load(ref: AggregateRef): SnapshotRecord? = when (mode) {
                "timeout" -> awaitCancellation()
                "skip" -> throw SnapshotLoadSkippedException("skipped")
                else -> throw IllegalStateException("down")
            }

            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
                when (mode) {
                    "timeout" -> awaitCancellation()
                    "skip" -> throw SnapshotLoadSkippedException("skipped")
                    else -> throw IllegalStateException("down")
                }
        }
        val faultTolerant =
            kernel(backing, snapshots = failing, snapshotTimeout = 1.seconds).tolerant(failing) { cartModel }
        faultTolerant.load(ref).assert().isNull()
        faultTolerant.loadAll(listOf(ref)).assert().isEmpty()
        failing.mode = "skip"
        faultTolerant.load(ref).assert().isNull()
        faultTolerant.loadAll(listOf(ref)).assert().isEmpty()
        failing.mode = "fail"
        faultTolerant.load(ref).assert().isNull()
        faultTolerant.loadAll(listOf(ref)).assert().isEmpty()

        loadedEvents.map { it.outcome }.assert().containsExactly(
            Outcome.HIT,
            Outcome.MISS,
            Outcome.HIT,
            Outcome.MISS,
            Outcome.TIMED_OUT,
            Outcome.TIMED_OUT,
            Outcome.SKIPPED,
            Outcome.SKIPPED,
            Outcome.FAILED,
            Outcome.FAILED,
        )
        loadedEvents.all { it.durationNanos >= 0L && it.type == cartModel.type }.assert().isTrue()
    }

    @Test
    fun `one-round-trip snapshot tail reads observe SnapshotLoaded across hit, miss, timed-out and failed`() = runTest {
        var mode = "hit"
        val reader = SnapshotTailReader { aggregate, _ ->
            when (mode) {
                "hit" -> SnapshotTail.of(snapshotOf(aggregate), AggregateTail.of(emptyList(), emptyList()))
                "miss" -> SnapshotTail.of(null, AggregateTail.of(emptyList(), emptyList()))
                "timeout" -> awaitCancellation()
                else -> throw IllegalStateException("tail reader down")
            }
        }
        val reads = SnapshotTailReads(backing, { reader }, observer, timeout = 1.seconds)
        val tolerant = TolerantSnapshots(InMemorySnapshotStore(), observer)
        reads.read(ref, tolerant, 0) { false }?.snapshot.assert().isNotNull()
        mode = "miss"
        reads.read(ref, tolerant, 0) { false }?.snapshot.assert().isNull()
        mode = "timeout"
        reads.read(ref, tolerant, 0) { false }.assert().isNull()
        mode = "fail"
        // Falls back to apart (tolerant.load records MISS after the reader's FAILED).
        reads.read(ref, tolerant, 0) { false }.assert().isNull()

        loadedEvents.map { it.outcome }.assert().containsExactly(
            Outcome.HIT,
            Outcome.MISS,
            Outcome.TIMED_OUT,
            Outcome.FAILED,
            Outcome.MISS,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `BoundedEventLog read completes normally without cancelling the upstream reader coroutine`() = runTest {
        val seed = Kernel(backing, codec)
        seed.execute(cartModel, Command("c-1", "r-1", ref, CreateCart("ahoo")))
        seed.execute(cartModel, Command("c-2", "r-2", ref, AddItem("apple", 1)))
        val seeded = backing.read(ref).toList()

        var upstreamCancelledOnEof = 0
        val normalLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                try {
                    seeded.forEach { emit(it) }
                } catch (cancelled: CancellationException) {
                    upstreamCancelledOnEof++
                    throw cancelled
                }
            }
        }
        val read = BoundedEventLog(normalLog, 1.seconds, testScheduler.timeSource).read(ref).toList()
        read.map { it.version }.assert().containsExactly(1, 2)
        upstreamCancelledOnEof.assert().isEqualTo(0)

        // Upstream non-cancellation failure also completes without cancelling the reader coroutine.
        var upstreamCancelledOnError = 0
        val boom = IllegalStateException("broken")
        val failingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                try {
                    throw boom
                } catch (cancelled: CancellationException) {
                    upstreamCancelledOnError++
                    throw cancelled
                }
            }
        }
        val thrown = assertThrows<IllegalStateException> {
            BoundedEventLog(failingLog, 1.seconds, testScheduler.timeSource).read(ref).toList()
        }
        (thrown === boom).assert().isTrue()
        upstreamCancelledOnError.assert().isEqualTo(0)
    }
}
