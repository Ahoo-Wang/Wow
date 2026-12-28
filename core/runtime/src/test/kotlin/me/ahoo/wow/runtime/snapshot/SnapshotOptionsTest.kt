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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Validation and throttling semantics of [SnapshotOptions] backfill knobs and [BackfillThrottle]. */
class SnapshotOptionsTest {
    private val type = AggregateType("shop", "order")

    @Test
    fun `backfill throttling defaults should be unthrottled and preserve value semantics and copyWith`() {
        val defaults = SnapshotOptions()
        defaults.backfillMaxConcurrentWrites.assert().isEqualTo(0)
        defaults.backfillWriteRate.assert().isEqualTo(0)
        defaults.backfillWriteShare.assert().isEqualTo(1.0)
        BackfillThrottle.of(defaults).assert().isNull()

        val custom = SnapshotOptions(
            backfillMaxConcurrentWrites = 2,
            backfillWriteRate = 500,
            backfillWriteShare = 0.25,
        )
        custom.assert().isEqualTo(
            SnapshotOptions(
                backfillMaxConcurrentWrites = 2,
                backfillWriteRate = 500,
                backfillWriteShare = 0.25,
            ),
        )
        custom.assert().isNotEqualTo(defaults)
        custom.hashCode().assert().isEqualTo(
            SnapshotOptions(
                backfillMaxConcurrentWrites = 2,
                backfillWriteRate = 500,
                backfillWriteShare = 0.25,
            ).hashCode(),
        )
        custom.toString().assert().contains("backfillMaxConcurrentWrites=2")

        // copyWith preserves all backfill fields when overriding writesInFlight (e.g. BenchTuning).
        val copied = custom.copyWith(writesInFlight = 4)
        copied.writesInFlight.assert().isEqualTo(4)
        copied.backfillMaxConcurrentWrites.assert().isEqualTo(2)
        copied.backfillWriteRate.assert().isEqualTo(500)
        copied.backfillWriteShare.assert().isEqualTo(0.25)

        val preservedInFlight = copied.copyWith(backfillMaxConcurrentWrites = 3)
        preservedInFlight.writesInFlight.assert().isEqualTo(4)
        preservedInFlight.backfillMaxConcurrentWrites.assert().isEqualTo(3)
    }

    @Test
    fun `invalid backfill throttling options including extreme writeShare should be refused`() {
        assertThrows<IllegalArgumentException> {
            SnapshotOptions(backfillMaxConcurrentWrites = -1)
        }.message.assert().contains("never negative")

        assertThrows<IllegalArgumentException> {
            SnapshotOptions(backfillWriteRate = -1)
        }.message.assert().contains("never negative")

        listOf(
            0.0,
            -0.5,
            0.0001,
            1e-300,
            Double.MIN_VALUE,
            1.01,
            Double.NaN,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
        ).forEach { invalid ->
            assertThrows<IllegalArgumentException> {
                SnapshotOptions(backfillWriteShare = invalid)
            }.message.assert().contains("between 0.001 and 1")
        }

        SnapshotOptions(backfillWriteShare = SnapshotOptions.MIN_BACKFILL_WRITE_SHARE)
            .backfillWriteShare.assert().isEqualTo(0.001)
    }

    @Test
    fun `very large maxConcurrentWrites should not pre-allocate slot memory`(): Unit = runBlocking {
        val throttle = BackfillThrottle(
            maxConcurrentWrites = Int.MAX_VALUE,
            writeRate = 0,
            writeShare = 1.0,
            writeBatch = 256,
        )
        throttle.slotLimit.assert().isEqualTo(Int.MAX_VALUE)
        throttle.inFlightLimit.assert().isEqualTo(64 * 256)
        throttle.write { "ok" }.assert().isEqualTo("ok")
    }

    @Test
    fun `maxConcurrentWrites should bound concurrent writes and release permits on failure`(): Unit = runBlocking {
        val throttle = BackfillThrottle(maxConcurrentWrites = 2, writeRate = 0, writeShare = 1.0)
        throttle.slotLimit.assert().isEqualTo(2)

        val inFlight = AtomicInteger()
        val peak = AtomicInteger()
        val twoEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        coroutineScope {
            val jobs = (1..4).map { index ->
                async {
                    throttle.write {
                        val current = inFlight.incrementAndGet()
                        peak.accumulateAndGet(current, ::maxOf)
                        if (current == 2) twoEntered.complete(Unit)
                        if (index <= 2) release.await()
                        inFlight.decrementAndGet()
                        index
                    }
                }
            }
            twoEntered.await()
            yield()
            inFlight.get().assert().isEqualTo(2)
            release.complete(Unit)
            jobs.awaitAll().assert().containsExactly(1, 2, 3, 4)
        }
        peak.get().assert().isEqualTo(2)

        assertThrows<IllegalStateException> {
            throttle.write { throw IllegalStateException("boom") }
        }
        throttle.write { "recovered" }.assert().isEqualTo("recovered")
    }

    @Test
    fun `writeRate should charge actual writes, admit full waves, and not charge no-op admissions`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val sleeps = mutableListOf<Duration>()
            val throttle = BackfillThrottle(
                maxConcurrentWrites = 0,
                writeRate = 100,
                writeShare = 1.0,
                writeBatch = 256,
                time = time,
                sleep = { duration, stop ->
                    if (stop.isCompleted) {
                        false
                    } else {
                        sleeps += duration
                        time += duration
                        true
                    }
                },
            )
            val admission = throttle.admission { true }
            val neverStop = CompletableDeferred<Unit>()

            // No-op entries that do not call throttle.write charge zero rate debt.
            repeat(50) { checkNotNull(admission.tryEnter(type)).close() }
            sleeps.assert().isEmpty()

            // A full batch write of 256 snapshots at 100/s creates 2560ms of rate debt.
            throttle.write(count = 256) { "batch" }
            checkNotNull(admission.enter(type, neverStop)).close()
            sleeps.assert().containsExactly(2560.milliseconds)

            // Once debt clears, an entire wave of up to writeBatch entries is admitted together without sleeping.
            val leases = (1..256).map { checkNotNull(admission.tryEnter(type)) }
            leases.forEach { it.close() }
            sleeps.assert().containsExactly(2560.milliseconds)
        }

    @Test
    fun `writeRate admission should serve waiters in strict FIFO order`(): Unit = runBlocking {
        val time = TestTimeSource()
        val neverStop = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val waiting = AtomicInteger()
        val order = CopyOnWriteArrayList<Int>()
        val fifoThrottle = BackfillThrottle(
            maxConcurrentWrites = 0,
            writeRate = 100,
            writeShare = 1.0,
            writeBatch = 1,
            time = time,
            sleep = { duration, stop ->
                if (waiting.incrementAndGet() == 1) gate.await()
                if (stop.isCompleted) {
                    false
                } else {
                    time += duration
                    true
                }
            },
        )
        val fifoAdmission = fifoThrottle.admission { true }
        // Seed rate debt so all 3 waiters queue behind the pacer in arrival order.
        fifoThrottle.write(count = 10) { "seed" }
        coroutineScope {
            val jobs = (1..3).map { index ->
                val job = launch {
                    val lease = checkNotNull(fifoAdmission.enter(type, neverStop))
                    order += index
                    lease.close()
                }
                yield()
                job
            }
            gate.complete(Unit)
            jobs.forEach { it.join() }
        }
        order.assert().containsExactly(1, 2, 3)
    }

    @Test
    fun `writeRate admission should abort immediately on stop and bypass inactive types`(): Unit = runBlocking {
        val time = TestTimeSource()
        val stopSignal = CompletableDeferred<Unit>()
        val sleepEntered = CompletableDeferred<Unit>()
        val stopThrottle = BackfillThrottle(
            maxConcurrentWrites = 0,
            writeRate = 10,
            writeShare = 1.0,
            writeBatch = 1,
            time = time,
            sleep = { _, stop ->
                sleepEntered.complete(Unit)
                stop.await()
                false
            },
        )
        val stopAdmission = stopThrottle.admission { true }
        stopThrottle.write(count = 10) { "seed" }
        val stoppedResult = async { stopAdmission.enter(type, stopSignal) }
        sleepEntered.await()
        stopSignal.complete(Unit)
        stoppedResult.await().assert().isNull()

        val selective = stopThrottle.admission { false }
        selective.tryEnter(type).assert().isNotNull()
        selective.enter(type, stopSignal).assert().isNotNull()
    }

    @Test
    fun `writeShare should accumulate debt across back-to-back writes and rest on failure and cancellation`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val sleeps = mutableListOf<Duration>()
            val throttle = BackfillThrottle(
                maxConcurrentWrites = 0,
                writeRate = 0,
                writeShare = 0.1,
                writeBatch = 256,
                time = time,
                sleep = { duration, stop ->
                    if (stop.isCompleted) {
                        false
                    } else {
                        sleeps += duration
                        time += duration
                        true
                    }
                },
            )
            throttle.slotLimit.assert().isEqualTo(1)
            val admission = throttle.admission { true }
            val neverStop = CompletableDeferred<Unit>()

            // Three consecutive 50ms writes (150ms work total) at 0.1 share require 1,350ms total rest (10% average).
            repeat(3) { throttle.write(count = 10) { time += 50.milliseconds } }
            checkNotNull(admission.enter(type, neverStop)).close()
            sleeps.assert().containsExactly(1350.milliseconds)

            // Failed write still records rest (10ms at 0.1 share -> 90ms rest).
            assertThrows<IllegalStateException> {
                throttle.write(count = 1) {
                    time += 10.milliseconds
                    throw IllegalStateException("timeout")
                }
            }
            checkNotNull(admission.enter(type, neverStop)).close()
            sleeps.assert().containsExactly(1350.milliseconds, 90.milliseconds)

            // Cancelled write inside the store still records rest (20ms at 0.1 share -> 180ms rest).
            val inWrite = CompletableDeferred<Unit>()
            val cancelledWrite = launch {
                throttle.write(count = 1) {
                    time += 20.milliseconds
                    inWrite.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
            }
            inWrite.await()
            cancelledWrite.cancelAndJoin()
            checkNotNull(admission.enter(type, neverStop)).close()
            sleeps.assert().containsExactly(1350.milliseconds, 90.milliseconds, 180.milliseconds)
        }

    @Test
    fun `writeShare of 0_6 should hold on average when each write outlasts the rest the previous one owes`() {
        // Deadlines 83.3ms, 166.7ms and 250ms: the first one expires inside the second write, which still builds on it.
        assertAverageShare(
            share = 0.6,
            writes = listOf(50.milliseconds, 50.milliseconds, 50.milliseconds),
            admittedMidWrite = listOf(true, true, false),
        )
    }

    @Test
    fun `writeShare of 0_5 should hold on average when a slower write outlasts the rest owed before it`() {
        // Deadlines 100ms, 300ms and 400ms: the first one expires inside the second write, which still builds on it.
        assertAverageShare(
            share = 0.5,
            writes = listOf(50.milliseconds, 100.milliseconds, 50.milliseconds),
            admittedMidWrite = listOf(true, true, false),
        )
    }

    /**
     * Runs [writes] back to back on one slot, asking for admission 10ms before each one ends, then expects the next
     * admission to wait until the time written is [share] of the time passed.
     */
    private fun assertAverageShare(share: Double, writes: List<Duration>, admittedMidWrite: List<Boolean>): Unit =
        runBlocking {
            val time = TestTimeSource()
            val sleeps = mutableListOf<Duration>()
            val throttle = shareThrottle(time, sleeps, share)
            val admission = throttle.admission { true }
            val start = time.markNow()

            val admitted = writes.map { took ->
                throttle.write {
                    time += took - 10.milliseconds
                    val lease = admission.tryEnter(type)
                    lease?.close()
                    time += 10.milliseconds
                    lease != null
                }
            }
            admitted.assert().isEqualTo(admittedMidWrite)

            admission.tryEnter(type).assert().isNull()
            checkNotNull(admission.enter(type, CompletableDeferred())).close()
            val cycle = writes.fold(Duration.ZERO) { sum, took -> sum + took / share }
            val written = writes.fold(Duration.ZERO) { sum, took -> sum + took }
            sleeps.assert().containsExactly(cycle - written)
            start.elapsedNow().assert().isEqualTo(cycle)
        }

    @Test
    fun `writeShare should neither credit idle time nor queue more than the longest rest`(): Unit = runBlocking {
        val time = TestTimeSource()
        val sleeps = mutableListOf<Duration>()
        val throttle = shareThrottle(time, sleeps, share = 0.1)
        val admission = throttle.admission { true }

        throttle.write { time += 50.milliseconds }
        time += 10.seconds
        // The deadline passed before this write began, so the write owes its own rest: no less, and no more.
        throttle.write { time += 50.milliseconds }
        checkNotNull(admission.enter(type, CompletableDeferred())).close()
        sleeps.assert().containsExactly(450.milliseconds)

        repeat(2) { throttle.write { time += 10.minutes } }
        checkNotNull(admission.enter(type, CompletableDeferred())).close()
        sleeps.assert().containsExactly(450.milliseconds, BackfillThrottle.MAX_SHARE_REST)
    }

    @Test
    fun `multi-slot writeShare should rest only for what the slots together wrote above the share`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val sleeps = mutableListOf<Duration>()
            val throttle = shareThrottle(time, sleeps, share = 0.5, slots = 2)
            val admission = throttle.admission { true }

            // One of two slots writing at a time is half their time already, so nothing is owed.
            throttle.write { time += 100.milliseconds }
            checkNotNull(admission.tryEnter(type)).close()
            throttle.write { time += 20.milliseconds }
            checkNotNull(admission.tryEnter(type)).close()

            // Two overlapping writes of 20ms and 100ms take 120ms of two slots' time, so they need a 120ms cycle.
            val finishShort = CompletableDeferred<Unit>()
            val finishLong = CompletableDeferred<Unit>()
            val short = launch(start = CoroutineStart.UNDISPATCHED) { throttle.write { finishShort.await() } }
            val long = launch(start = CoroutineStart.UNDISPATCHED) { throttle.write { finishLong.await() } }
            time += 20.milliseconds
            finishShort.complete(Unit)
            short.join()
            checkNotNull(admission.tryEnter(type)).close()
            time += 80.milliseconds
            finishLong.complete(Unit)
            long.join()
            admission.tryEnter(type).assert().isNull()
            checkNotNull(admission.enter(type, CompletableDeferred())).close()
            sleeps.assert().containsExactly(20.milliseconds)
        }

    @Test
    fun `queued waiter stopped or cancelled before its turn should leave the queue without blocking later waiters`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val firstSleeping = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val throttle = BackfillThrottle(
                maxConcurrentWrites = 1,
                writeRate = 1,
                writeShare = 1.0,
                writeBatch = 1,
                time = time,
                sleep = { duration, _ ->
                    firstSleeping.complete(Unit)
                    releaseFirst.await()
                    time += duration
                    true
                },
            )
            val admission = throttle.admission { true }
            throttle.write(count = 1) {}
            val neverStop = CompletableDeferred<Unit>()

            val first = async(start = CoroutineStart.UNDISPATCHED) { admission.enter(type, neverStop) }
            firstSleeping.await()

            val secondStop = CompletableDeferred<Unit>()
            val second = async(start = CoroutineStart.UNDISPATCHED) { admission.enter(type, secondStop) }
            val third = launch(start = CoroutineStart.UNDISPATCHED) { admission.enter(type, neverStop) }
            val fourth = async(start = CoroutineStart.UNDISPATCHED) { admission.enter(type, neverStop) }
            yield()

            // Stop second and cancel third while first is still sleeping; fourth must still get the turn.
            secondStop.complete(Unit)
            second.await().assert().isNull()
            third.cancelAndJoin()

            releaseFirst.complete(Unit)
            val firstLease = checkNotNull(first.await())
            firstLease.close()
            checkNotNull(fourth.await()).close()
        }

    @Test
    fun `default sleep should wake immediately when stopped before a long rest expires`(): Unit = runBlocking {
        val throttle = checkNotNull(
            BackfillThrottle.of(SnapshotOptions(backfillWriteRate = 1, writeBatch = 1)),
        )
        val admission = throttle.admission { true }
        throttle.write(count = 60) {}

        // Already-completed stop returns null immediately without sleeping.
        val alreadyStopped = CompletableDeferred(Unit)
        admission.enter(type, alreadyStopped).assert().isNull()

        // Stopping during a 60s rate rest wakes promptly.
        val stop = CompletableDeferred<Unit>()
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { admission.enter(type, stop) }
        yield()
        stop.complete(Unit)
        withTimeout(2.seconds) { waiter.await() }.assert().isNull()
    }

    @Test
    fun `ThrottledBackfillStore should bypass throttling for inactive aggregate types on save and rewrite`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val sleeps = mutableListOf<Duration>()
            val throttle = shareThrottle(time, sleeps, share = 0.1, slots = 1)
            val backing = InMemorySnapshotStore()
            val activeType = AggregateType("shop", "order")
            val liveType = AggregateType("shop", "cart")
            val wrapped = ThrottledBackfillStore(
                delegate = backing,
                throttle = throttle,
                capInFlight = false,
                active = { it == activeType },
            )
            val liveRecord = SnapshotRecord(
                ref = liveType.ref("t", "c-1"),
                version = 1,
                schemaFingerprint = "fp",
                state = "{}",
                firstEventTime = 1L,
                lastEventTime = 1L,
            )
            val updatedLiveRecord = SnapshotRecord(
                ref = liveType.ref("t", "c-1"),
                version = 2,
                schemaFingerprint = "fp",
                state = "{}",
                firstEventTime = 1L,
                lastEventTime = 2L,
            )
            val activeRecord = SnapshotRecord(
                ref = activeType.ref("t", "o-1"),
                version = 1,
                schemaFingerprint = "fp",
                state = "{}",
                firstEventTime = 1L,
                lastEventTime = 1L,
            )

            // Inactive type writes bypass the throttle completely (save, saveAll, and rebuilds.rewrite).
            wrapped.writesInFlight.assert().isEqualTo(backing.writesInFlight)
            wrapped.catchUpWritesInFlight.assert().isEqualTo(backing.catchUpWritesInFlight)
            wrapped.saveAll(emptyList()).assert().isEmpty()
            wrapped.save(liveRecord)
            wrapped.saveAll(listOf(liveRecord))
            wrapped.rebuilds.rewrite(updatedLiveRecord, SnapshotTag(1, 0, "fp", null))
            throttle.admission { true }.tryEnter(activeType).assert().isNotNull()

            // Active type save still runs through the throttle.
            wrapped.save(activeRecord)
            backing.load(activeRecord.ref).assert().isNotNull()
        }

    /** A throttle bound by [share] (and [slots]) whose waits are recorded in [sleeps] and pass on [time] at once. */
    private fun shareThrottle(
        time: TestTimeSource,
        sleeps: MutableList<Duration>,
        share: Double,
        slots: Int = 0,
    ) = BackfillThrottle(
        maxConcurrentWrites = slots,
        writeRate = 0,
        writeShare = share,
        writeBatch = 1,
        time = time,
        sleep = { duration, _ ->
            sleeps += duration
            time += duration
            true
        },
    )
}
