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

package me.ahoo.wow.runtime.log

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * [PartitionAppendQueue] skips queued units whose [AppendDeadline] has passed or whose caller cancelled before the
 * underlying log call starts, without consuming a store round trip (#8524).
 */
class PartitionAppendQueueDeadlineTest {
    private val type = AggregateType("bank", "account")

    private fun refs(count: Int, partition: Int): List<AggregateRef> = generateSequence(0) { it + 1 }
        .map { type.ref("tenant", "acct-$partition-$it") }
        .filter { Partitioner.partitionOf(it, PARTITIONS) == partition }
        .take(count)
        .toList()

    private fun stream(ref: AggregateRef, version: Int = 1) = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "command-${ref.id}-$version",
        requestId = "${ref.id}-$version",
        commandType = "bank.Deposit",
        commitTime = 1L,
        events = listOf(EventRecord("bank.Deposited", 1, """{"amount":1}""")),
        scope = Scope.NONE,
    )

    private fun clockOf(now: AtomicLong): Clock = object : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = Instant.ofEpochMilli(now.get())
    }

    @Test
    fun `an append whose deadline already passed at enqueue short-circuits without calling the log`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val past = time.markNow()
            time += 1.seconds
            val deadline = AppendDeadline.of(past)
            deadline.hasPassed().assert().isTrue()
            deadline.toString().assert().isEqualTo("AppendDeadline(passed=true)")

            val inner = InMemoryEventLog(PARTITIONS)
            val log = RecordingLog(inner, appendsAcrossPartitions = false).also { it.release.complete(Unit) }
            val queue = PartitionAppendQueue(log)
            val counts = queue.counts()
            val (first, second) = refs(2, 0)

            val thrown = assertThrows<AppendDeadlineExceededException> {
                withContext(deadline) { queue.append(stream(first)) }
            }
            thrown.ref.assert().isEqualTo(first)
            thrown.message.assert().contains(first.toString())

            // Default system clock overload: past epoch 0 is expired, far future is not.
            AppendDeadline.at(0L).hasPassed().assert().isTrue()
            AppendDeadline.at(Long.MAX_VALUE).hasPassed().assert().isFalse()

            val outcomes = withContext(deadline) {
                queue.appendAll(listOf(Append.of(stream(first)), Append.of(stream(second))))
            }
            outcomes.size.assert().isEqualTo(2)
            outcomes.forEach { outcome ->
                (outcome as AppendOutcome.Unwritable).cause.assert()
                    .isInstanceOf(AppendDeadlineExceededException::class.java)
            }

            log.calls.assert().isEmpty()
            counts.calls.assert().isZero()
            queue.queued.assert().isZero()
            inner.read(first).toList().assert().isEmpty()
            queue.close()

            // A closed queue still reports closed even when the deadline already passed.
            assertThrows<IllegalStateException> {
                withContext(deadline) { queue.append(stream(first)) }
            }.message.assert().contains("closed")
        }

    @Test
    fun `a unit whose deadline passes while waiting in its lane is skipped while live siblings commit`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val inner = InMemoryEventLog(PARTITIONS)
            val log = RecordingLog(inner, appendsAcrossPartitions = false)
            val queue = PartitionAppendQueue(log)
            val (blocker, expiredRef, liveRef) = refs(3, 0)

            coroutineScope {
                val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
                log.entered.await()

                val shortDeadline = AppendDeadline.of(time.markNow() + 1.seconds)
                val longDeadline = AppendDeadline.of(time.markNow() + 10.seconds)
                shortDeadline.hasPassed().assert().isFalse()
                shortDeadline.toString().assert().isEqualTo("AppendDeadline(passed=false)")

                val expired = async(Dispatchers.Default + shortDeadline) {
                    runCatching { queue.append(stream(expiredRef)) }
                }
                val live = async(Dispatchers.Default + longDeadline) { queue.append(stream(liveRef)) }
                eventually { queue.queued == 2 }

                time += 2.seconds
                log.release.complete(Unit)

                held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
                expired.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
                live.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }

            log.calls.assert().containsExactly(listOf(blocker), listOf(liveRef))
            inner.read(expiredRef).toList().assert().isEmpty()
            inner.read(liveRef).toList().size.assert().isEqualTo(1)
            queue.close()
        }

    @Test
    fun `when every unit waiting in a lane expires before dequeue, no second log call is made`(): Unit = runBlocking {
        val now = AtomicLong(1_000L)
        val clock = clockOf(now)
        val inner = InMemoryEventLog(PARTITIONS)
        val log = RecordingLog(inner, appendsAcrossPartitions = false)
        val queue = PartitionAppendQueue(log)
        val counts = queue.counts()
        val (blocker, firstExpired, secondExpired) = refs(3, 0)

        coroutineScope {
            val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
            log.entered.await()

            val deadline = AppendDeadline.at(1_500L, clock)
            val a = async(Dispatchers.Default + deadline) { runCatching { queue.append(stream(firstExpired)) } }
            val b = async(Dispatchers.Default + deadline) { runCatching { queue.append(stream(secondExpired)) } }
            eventually { queue.queued == 2 }

            now.set(1_500L)
            log.release.complete(Unit)

            held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            a.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
            b.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
        }

        eventually { counts.clock.calls == 1L }
        log.calls.assert().containsExactly(listOf(blocker))
        counts.calls.assert().isEqualTo(1L)
        queue.close()
    }

    @Test
    fun `a handed unit that expires or is cancelled while waiting for a merger never calls the log`(): Unit =
        runBlocking {
            val time = TestTimeSource()
            val inner = InMemoryEventLog(PARTITIONS)
            val log = RecordingLog(inner, appendsAcrossPartitions = true)
            val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1))
            val counts = queue.counts()
            val blocker = refs(1, 0).single()
            val expiredRef = refs(1, 1).single()
            val cancelledRef = refs(1, 2).single()
            val liveRef = refs(1, 3).single()

            coroutineScope {
                val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
                log.entered.await()

                val shortDeadline = AppendDeadline.of(time.markNow() + 1.seconds)
                val expired = async(Dispatchers.Default + shortDeadline) {
                    runCatching { queue.append(stream(expiredRef)) }
                }
                val cancelled = launch(Dispatchers.Default) { queue.append(stream(cancelledRef)) }
                val live = async(Dispatchers.Default) { queue.append(stream(liveRef)) }
                // All three lanes take their units and hand them to the single busy merger.
                eventually { counts.handedStreams == 3 }

                time += 2.seconds
                cancelled.cancelAndJoin()
                log.release.complete(Unit)

                held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
                expired.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
                live.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }

            log.calls.assert().containsExactly(listOf(blocker), listOf(liveRef))
            inner.read(expiredRef).toList().assert().isEmpty()
            inner.read(cancelledRef).toList().assert().isEmpty()
            inner.read(liveRef).toList().size.assert().isEqualTo(1)
            queue.close()
        }

    @Test
    fun `when every unit handed to a merger expires, the merger skips the log call altogether`(): Unit = runBlocking {
        val time = TestTimeSource()
        val inner = InMemoryEventLog(PARTITIONS)
        val log = RecordingLog(inner, appendsAcrossPartitions = true)
        val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1))
        val counts = queue.counts()
        val blocker = refs(1, 0).single()
        val expiredRef = refs(1, 1).single()

        coroutineScope {
            val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
            log.entered.await()

            val expired = async(Dispatchers.Default + AppendDeadline.of(time.markNow() + 1.seconds)) {
                runCatching { queue.append(stream(expiredRef)) }
            }
            eventually { counts.handedStreams == 1 }

            time += 2.seconds
            log.release.complete(Unit)

            held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            expired.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
        }

        eventually { counts.clock.calls == 1L }
        log.calls.assert().containsExactly(listOf(blocker))
        counts.calls.assert().isEqualTo(1L)
        queue.close()
    }

    @Test
    fun `a degraded unit expiring while its batch's leased half runs skips the second log call`(): Unit = runBlocking {
        val time = TestTimeSource()
        val inner = InMemoryEventLog(PARTITIONS)
        val leasedEntered = CompletableDeferred<Unit>()
        val leasedRelease = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<List<AggregateRef>>()
        val log = object : EventLog by inner {
            override val appendsAcrossPartitions: Boolean = false
            val firstEntered = CompletableDeferred<Unit>()
            val firstRelease = CompletableDeferred<Unit>()

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                val refs = streams.map { it.stream.ref }
                calls += refs
                when (calls.size) {
                    1 -> {
                        firstEntered.complete(Unit)
                        firstRelease.await()
                    }
                    2 -> {
                        leasedEntered.complete(Unit)
                        leasedRelease.await()
                    }
                }
                return inner.appendAll(streams)
            }
        }
        val queue = PartitionAppendQueue(log)
        val (blocker, leasedRef, degradedRef) = refs(3, 0)

        coroutineScope {
            val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
            log.firstEntered.await()

            val leased = async(Dispatchers.Default) { queue.append(stream(leasedRef)) }
            val degraded = async(
                Dispatchers.Default + ExecutionLease.NOT_HELD + AppendDeadline.of(time.markNow() + 1.seconds),
            ) {
                runCatching { queue.append(stream(degradedRef)) }
            }
            eventually { queue.queued == 2 }

            log.firstRelease.complete(Unit)
            leasedEntered.await()
            // The leased half is in flight; expire the degraded half before its separate call starts.
            time += 2.seconds
            leasedRelease.complete(Unit)

            held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            leased.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            degraded.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
        }

        calls.assert().containsExactly(listOf(blocker), listOf(leasedRef))
        inner.read(degradedRef).toList().assert().isEmpty()
        queue.close()
    }

    @Test
    fun `when leased half expires and degraded half stays live, only degraded half calls the log, and wrong outcome count fails callers`():
        Unit = runBlocking {
        val time = TestTimeSource()
        val inner = InMemoryEventLog(PARTITIONS)
        val log = RecordingLog(inner, appendsAcrossPartitions = true)
        val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1))
        val counts = queue.counts()
        val blocker = refs(1, 0).single()
        val leasedRef = refs(1, 1).single()
        val degradedRef = refs(1, 2).single()

        coroutineScope {
            val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
            log.entered.await()

            val leased = async(Dispatchers.Default + AppendDeadline.of(time.markNow() + 1.seconds)) {
                runCatching { queue.append(stream(leasedRef)) }
            }
            val degraded = async(Dispatchers.Default + ExecutionLease.NOT_HELD) {
                queue.append(stream(degradedRef))
            }
            eventually { counts.handedStreams == 2 }
            time += 2.seconds
            log.release.complete(Unit)

            held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            leased.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
            degraded.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        log.calls.assert().containsExactly(listOf(blocker), listOf(degradedRef))

        // Degraded-only batch whose unit expires in handed skips the log completely.
        val log2 = RecordingLog(InMemoryEventLog(PARTITIONS), appendsAcrossPartitions = true)
        val queue2 = PartitionAppendQueue(log2, AppendQueueOptions(mergers = 1))
        val counts2 = queue2.counts()
        coroutineScope {
            val held = async(Dispatchers.Default) { queue2.append(stream(blocker)) }
            log2.entered.await()
            val degradedOnly = async(
                Dispatchers.Default + ExecutionLease.NOT_HELD + AppendDeadline.of(time.markNow() + 1.seconds),
            ) {
                runCatching { queue2.append(stream(degradedRef)) }
            }
            eventually { counts2.handedStreams == 1 }
            time += 2.seconds
            log2.release.complete(Unit)
            held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            degradedOnly.await().exceptionOrNull().assert()
                .isInstanceOf(AppendDeadlineExceededException::class.java)
        }
        log2.calls.assert().containsExactly(listOf(blocker))
        queue2.close()

        // A log returning a mismatched outcome count fails the caller.
        val brokenLog = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = emptyList()
        }
        val brokenQueue = PartitionAppendQueue(brokenLog)
        assertThrows<IllegalStateException> {
            brokenQueue.append(stream(blocker))
        }.message.assert().contains("outcomes for 1 appends")
        brokenQueue.close()
        queue.close()
    }

    @Test
    fun `a unit whose deadline passes after its log call started still completes`(): Unit = runBlocking {
        val time = TestTimeSource()
        val inner = InMemoryEventLog(PARTITIONS)
        val log = RecordingLog(inner, appendsAcrossPartitions = false)
        val queue = PartitionAppendQueue(log)
        val ref = refs(1, 0).single()

        coroutineScope {
            val started = async(Dispatchers.Default + AppendDeadline.of(time.markNow() + 1.seconds)) {
                queue.append(stream(ref))
            }
            log.entered.await()
            time += 5.seconds
            log.release.complete(Unit)
            started.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

        log.calls.assert().containsExactly(listOf(ref))
        queue.close()
    }

    @Test
    fun `an expired append through the kernel compensates its pending reservation and writes nothing`(): Unit =
        runBlocking {
            data class Register(val name: String)
            data class Registered(val name: String)
            class User(val id: String) {
                var name: String? = null
            }

            val userModel = aggregate<User>("test", "user") {
                initial { User(it.id) }
                decideSuspending<Register>(Creation.ALLOWED) { _, body ->
                    when {
                        reserve(NAMES, body.name) -> Decision.events(Registered(body.name))
                        else -> Decision.reject("taken", body.name)
                    }
                }
                evolve<Registered> { name = it.name }
            }

            val time = TestTimeSource()
            val inner = InMemoryEventLog(partitions = 1)
            val log = RecordingLog(inner, appendsAcrossPartitions = false)
            val queue = PartitionAppendQueue(log)
            val reservations = InMemoryReservationStore()
            val kernel = Kernel(queue, reservations = reservations)
            val userRef = userModel.type.ref("t", "u-1")
            val blocker = type.ref("t", "blocker")

            coroutineScope {
                val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
                log.entered.await()

                val command = async(Dispatchers.Default + AppendDeadline.of(time.markNow() + 1.seconds)) {
                    runCatching {
                        kernel.execute(userModel, Command("c-1", "r-1", userRef, Register("alice")))
                    }
                }
                eventually { queue.queued == 1 }

                time += 2.seconds
                log.release.complete(Unit)

                held.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
                command.await().exceptionOrNull().assert().isInstanceOf(AppendDeadlineExceededException::class.java)
            }

            log.calls.assert().containsExactly(listOf(blocker))
            inner.read(userRef).toList().assert().isEmpty()
            // The kernel compensated the pending reservation because the queue answered Unwritable.
            ReservationScope(
                userModel.type,
                "t",
                NAMES
            ).let { reservations.find(it, it.digestOf("alice")) }.assert().isNull()
            queue.close()
        }

    private class RecordingLog(
        private val delegate: EventLog,
        override val appendsAcrossPartitions: Boolean,
    ) : EventLog by delegate {
        val calls = CopyOnWriteArrayList<List<AggregateRef>>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            appendAll(listOf(Append.of(stream, transport))).single()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            calls += streams.map { it.stream.ref }
            entered.complete(Unit)
            release.await()
            return delegate.appendAll(streams)
        }
    }

    private companion object {
        const val PARTITIONS = 4
        const val NAMES = "user.name"
    }
}
