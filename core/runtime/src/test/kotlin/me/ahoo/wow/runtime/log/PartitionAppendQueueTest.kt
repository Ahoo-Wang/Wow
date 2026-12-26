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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

class PartitionAppendQueueTest {
    private val type = AggregateType("bank", "account")

    /** Aggregate ids that all land in partition 0 of [partitions]. */
    private fun refsOfOnePartition(count: Int, partitions: Int = PARTITIONS): List<AggregateRef> =
        generateSequence(0) { it + 1 }
            .map { type.ref("tenant", "account-$it") }
            .filter { Partitioner.partitionOf(it, partitions) == 0 }
            .take(count)
            .toList()

    private fun stream(ref: AggregateRef, version: Int, requestId: String = "${ref.id}-$version") = EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "command-$requestId",
        requestId = requestId,
        commandType = "bank.Deposit",
        commitTime = 1L,
        events = listOf(EventRecord("bank.Deposited", 1, """{"amount":1}""")),
        scope = Scope.NONE,
    )

    @Test
    fun `appends queued meanwhile are committed together, each caller with its own outcome`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val refs = refsOfOnePartition(5)
        val first = async(Dispatchers.Default) { queue.append(stream(refs[0], 1)) }
        log.entered.await()
        // One at a time, so the queue order is known.
        val rest = refs.drop(1).map { ref ->
            enqueued { queue.append(stream(ref, 1)) }
        }
        log.release.complete(Unit)

        val outcomes = (listOf(first) + rest).awaitAll()

        log.batches.map { batch -> batch.map { it.ref } }.assert().containsExactly(refs.take(1), refs.drop(1))
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val sequences = outcomes.map { (it as AppendOutcome.Committed).position.sequence }
        sequences.assert().containsExactly(1L, 2L, 3L, 4L, 5L)
        queue.close()
    }

    @Test
    fun `a conflict or a duplicate inside a batch fails only its own caller`(): Unit = runBlocking {
        val inner = InMemoryEventLog(PARTITIONS)
        val (fresh, behind, duplicate) = refsOfOnePartition(3)
        inner.append(stream(behind, 1))
        inner.append(stream(duplicate, 1, requestId = "taken"))
        val log = GatedLog(inner)
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val blocker = refsOfOnePartition(4).last()
        val blocked = async(Dispatchers.Default) { queue.append(stream(blocker, 1)) }
        log.entered.await()
        val outcomes = listOf(
            stream(fresh, 1),
            stream(behind, 1, requestId = "another"),
            stream(duplicate, 2, requestId = "taken"),
        ).map { enqueued { queue.append(it) } }
        log.release.complete(Unit)

        blocked.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val (committed, conflict, alreadyCommitted) = outcomes.awaitAll()
        log.batches.last().size.assert().isEqualTo(3)
        committed.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        conflict.assert().isEqualTo(AppendOutcome.Conflict(1))
        (alreadyCommitted as AppendOutcome.AlreadyCommitted).existing.ref.assert().isEqualTo(duplicate)
        queue.close()
    }

    @Test
    fun `appends of one aggregate go in separate batches, in order`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val (blocker, ref) = refsOfOnePartition(2)
        val blocked = async(Dispatchers.Default) { queue.append(stream(blocker, 1)) }
        log.entered.await()
        val v1 = enqueued { queue.append(stream(ref, 1)) }
        val v2 = enqueued { queue.append(stream(ref, 2)) }
        log.release.complete(Unit)

        listOf(blocked, v1, v2).awaitAll().forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.batches.map { batch -> batch.map { it.ref to it.version } }
            .assert().containsExactly(listOf(blocker to 1), listOf(ref to 1), listOf(ref to 2))
        queue.close()
    }

    @Test
    fun `a failing batch fails each of its callers, and the lane goes on`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS), failBatch = 2)
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val refs = refsOfOnePartition(4)
        val blocked = async(Dispatchers.Default) { queue.append(stream(refs[0], 1)) }
        log.entered.await()
        // Both in the lane before the gate opens, so the lane's next batch, the log's failing second call, takes both.
        val failing = refs.subList(1, 3).map { ref -> enqueued { runCatching { queue.append(stream(ref, 1)) } } }
        log.release.complete(Unit)

        blocked.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        failing.awaitAll().forEach {
            it.exceptionOrNull()!!.message.assert().isEqualTo("The batch failed.")
        }
        queue.append(stream(refs[3], 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        queue.close()
    }

    @Test
    fun `a stream the log cannot take is its caller's outcome, not a failed batch`(): Unit = runBlocking {
        // #7622: a group answers a refused type's streams Unwritable; on main the log threw for the whole batch, which
        // failed every caller and logged the batch failed.
        val refusal = IllegalStateException("The collection does not exist.")
        val refusing = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                streams.map { AppendOutcome.Unwritable.of(refusal) }
        }
        val queue = PartitionAppendQueue(refusing, AppendQueueOptions())
        val parent = LoggerFactory.getLogger("me.ahoo.wow.runtime.log") as Logger
        val level = parent.level
        parent.level = Level.DEBUG
        try {
            LoggedEvents(parent).use { logged ->
                val (grouped, alone) = refsOfOnePartition(2)
                queue.appendAll(listOf(Append.of(stream(grouped, 1))))
                    .assert().containsExactly(AppendOutcome.Unwritable.of(refusal))
                queue.append(stream(alone, 1)).assert().isEqualTo(AppendOutcome.Unwritable.of(refusal))
                logged.messages.filter { it.contains("appends failed") }.assert().isEmpty()
            }
        } finally {
            parent.level = level
            queue.close()
        }
    }

    @Test
    fun `a caller cancelled while queued is never appended`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val (blocker, cancelled, kept) = refsOfOnePartition(3)
        val blocked = async(Dispatchers.Default) { queue.append(stream(blocker, 1)) }
        log.entered.await()
        val withdrawn = launch(Dispatchers.Default) { queue.append(stream(cancelled, 1)) }
        queue.queuedSoon(1)
        withdrawn.cancelAndJoin()
        val after = enqueued { queue.append(stream(kept, 1)) }
        log.release.complete(Unit)

        blocked.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        after.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.batches.flatten().map { it.ref }.assert().containsExactly(blocker, kept)
        log.read(cancelled).toList().assert().isEmpty()
        queue.close()
    }

    @Test
    fun `a full lane makes the next caller wait for room instead of queueing without bound`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions(), capacity = 1)
        val refs = refsOfOnePartition(4)
        val (blocker, queued, cancelled) = refs
        val waiting = refs[3]
        val blocked = async(Dispatchers.Default) { queue.append(stream(blocker, 1)) }
        log.entered.await()
        val inLane = async(Dispatchers.Default) { queue.append(stream(queued, 1)) }
        queue.queuedSoon(1)
        // The lane holds one: this caller waits for room, and cancelled meanwhile, it is never appended.
        val withdrawn = launch(Dispatchers.Default) { queue.append(stream(cancelled, 1)) }
        queue.queuedSoon(2)
        withdrawn.cancelAndJoin()
        val behind = async(Dispatchers.Default) { queue.append(stream(waiting, 1)) }
        queue.queuedSoon(2)
        log.release.complete(Unit)

        listOf(blocked, inLane, behind).awaitAll()
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.batches.flatten().map { it.ref }.assert().containsExactlyInAnyOrder(blocker, queued, waiting)
        log.read(cancelled).toList().assert().isEmpty()
        queue.close()
    }

    @Test
    fun `a lane holds at least one append`() {
        assertThrows<IllegalArgumentException> { PartitionAppendQueue(InMemoryEventLog(PARTITIONS), capacity = 0) }
    }

    @Test
    fun `a caller cancelled once its append is in a batch leaves it committed`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val ref = refsOfOnePartition(1).single()
        val caller = launch(Dispatchers.Default) { queue.append(stream(ref, 1)) }
        log.entered.await()
        caller.cancelAndJoin()
        log.release.complete(Unit)
        queue.close()

        log.read(ref).toList().map { it.version }.assert().containsExactly(1)
    }

    @Test
    fun `close commits what is queued and answers that later appends were not sent`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val refs = refsOfOnePartition(2)
        // One batch in the log, the other append queued behind it, before the queue closes: launched together, the
        // second could still be on its way to the queue when it closed, and be refused.
        val first = async(Dispatchers.Default) { queue.append(stream(refs[0], 1)) }
        log.entered.await()
        val second = enqueued { queue.append(stream(refs[1], 1)) }
        val appends = listOf(first, second)
        val closing = launch(Dispatchers.Default) { queue.close() }
        log.release.complete(Unit)
        closing.join()

        appends.awaitAll().forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val late = refsOfOnePartition(3).last()
        val unsent = listOf(queue.append(stream(late, 1))) +
            queue.appendAll(listOf(Append.of(stream(late, 1)), Append.of(stream(late, 2))))
        unsent.size.assert().isEqualTo(3)
        unsent.forEach { outcome ->
            (outcome as AppendOutcome.Unwritable).cause.assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("closed")
        }
        queue.queued.assert().isZero()
    }

    @Test
    fun `appendAll queues each stream on its own partition's lane`(): Unit = runBlocking {
        val log = RecordingLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val streams = (0 until 8).map { stream(type.ref("tenant", "spread-$it"), 1) }

        val outcomes = queue.appendAll(streams.map { Append.of(it) })

        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.batches.forEach { batch ->
            batch.map { Partitioner.partitionOf(it.ref, PARTITIONS) }.toSet().size.assert().isEqualTo(1)
        }
        queue.close()
    }

    @Test
    fun `appendAll answers Unknown for a failing unit when another unit committed`(): Unit = runBlocking {
        // #8109: two aggregates on different partitions; one unit commits while the other unit's batch throws.
        val refsByPartition = (0 until 64).map { type.ref("tenant", "split-$it") }
            .groupBy { Partitioner.partitionOf(it, PARTITIONS) }
        val first = refsByPartition.getValue(0).first()
        val second = refsByPartition.getValue(1).first()
        val failure = IllegalStateException("Partition 1 failed.")
        val inner = InMemoryEventLog(PARTITIONS)
        val failingPartition = object : EventLog by inner {
            override val appendsAcrossPartitions: Boolean = false

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (streams.any { Partitioner.partitionOf(it.stream.ref, PARTITIONS) == 1 }) {
                    throw failure
                }
                return inner.appendAll(streams)
            }
        }
        val queue = PartitionAppendQueue(failingPartition, AppendQueueOptions())
        try {
            // First unit commits, second unit's batch throws: returns [Committed, Unknown] instead of throwing.
            val outcomes = queue.appendAll(listOf(Append.of(stream(first, 1)), Append.of(stream(second, 1))))
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (outcomes[1] as AppendOutcome.Unknown).cause.assert()
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage(failure.message)

            // Order reversed (failing unit first, committing unit second): still returns [Unknown, Committed].
            val reversed = queue.appendAll(listOf(Append.of(stream(second, 1)), Append.of(stream(first, 2))))
            (reversed[0] as AppendOutcome.Unknown).cause.assert()
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage(failure.message)
            reversed[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)

            // When no unit may have committed (first conflicts, second throws), the store failure is thrown.
            assertThrows<IllegalStateException> {
                runBlocking {
                    queue.appendAll(listOf(Append.of(stream(first, 1)), Append.of(stream(second, 1))))
                }
            }.message.assert().isEqualTo(failure.message)
        } finally {
            queue.close()
        }
    }

    @Test
    fun `appendAll handles unknown unit, backend cancellation, caller cancellation, and fatal error`(): Unit =
        runBlocking {
            // #8109 edge paths: Unknown+throw, backend CancellationException, caller cancel while awaiting, fatal rethrow.
            val p0 = refIn(0)
            val p1 = refIn(1)

            var p0Mode = "unknown"
            var p1Failure: Throwable = IllegalStateException("p1 failed")
            val inner = InMemoryEventLog(PARTITIONS)
            val customLog = object : EventLog by inner {
                override val appendsAcrossPartitions: Boolean = false

                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                    if (streams.any { partitionOf(it.stream) == 1 }) throw p1Failure
                    if (p0Mode == "unknown" && streams.any { partitionOf(it.stream) == 0 }) {
                        return streams.map { AppendOutcome.Unknown(IllegalStateException("p0 unknown")) }
                    }
                    return inner.appendAll(streams)
                }
            }
            val queue = PartitionAppendQueue(customLog, AppendQueueOptions())
            try {
                val unknownAndThrow = queue.appendAll(listOf(Append.of(stream(p0, 1)), Append.of(stream(p1, 1))))
                (unknownAndThrow[0] as AppendOutcome.Unknown).cause.message.assert().isEqualTo("p0 unknown")
                (unknownAndThrow[1] as AppendOutcome.Unknown).cause.message.assert().isEqualTo("p1 failed")

                p0Mode = "commit"
                p1Failure = CancellationException("backend cancelled p1")
                val backendCancel = queue.appendAll(listOf(Append.of(stream(p0, 1)), Append.of(stream(p1, 1))))
                backendCancel[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                (backendCancel[1] as AppendOutcome.Unknown).cause.assert()
                    .isInstanceOf(CancellationException::class.java)

                // Fatal error from a unit is rethrown immediately rather than masked as Unknown.
                p1Failure = OutOfMemoryError("synthetic fatal")
                assertThrows<OutOfMemoryError> {
                    runBlocking {
                        queue.appendAll(listOf(Append.of(stream(p0, 2)), Append.of(stream(p1, 1))))
                    }
                }.message.assert().isEqualTo("synthetic fatal")
            } finally {
                queue.close()
            }

            // Caller cancels while awaiting a multi-unit appendAll -> withdraws queued units and throws cancellation.
            val gatedCancel = GatedLog(InMemoryEventLog(PARTITIONS))
            val cancelQueue = PartitionAppendQueue(gatedCancel, AppendQueueOptions())
            val caller = launch(Dispatchers.Default) {
                cancelQueue.appendAll(listOf(Append.of(stream(p0, 1)), Append.of(stream(p1, 1))))
            }
            withTimeout(5.seconds) { gatedCancel.entered.await() }
            caller.cancelAndJoin()
            caller.isCancelled.assert().isTrue()
            gatedCancel.release.complete(Unit)
            cancelQueue.close()
        }

    @Test
    fun `appendAll throws a fatal error below what a unit failed with, any other failure the unit's`(): Unit =
        runBlocking {
            val p0 = refIn(0)
            val p1 = refIn(1)
            var thrown: Throwable = overflown()
            val inner = InMemoryEventLog(PARTITIONS)
            val log = object : EventLog by inner {
                override val appendsAcrossPartitions: Boolean = false

                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                    if (streams.any { partitionOf(it.stream) == 1 }) throw thrown else inner.appendAll(streams)
            }
            val queue = PartitionAppendQueue(log, AppendQueueOptions())
            var version = 0
            suspend fun append(failure: Throwable): List<AppendOutcome> {
                thrown = failure
                version++
                return queue.appendAll(listOf(Append.of(stream(p0, version)), Append.of(stream(p1, 1))))
            }
            try {
                listOf(overflown(), cancelledByFatal()).forEach { failure ->
                    val outcomes = append(failure)
                    outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    (outcomes[1] as AppendOutcome.Unknown).cause.assert().isInstanceOf(failure.javaClass)
                }
                val fatal = OutOfMemoryError("synthetic fatal")
                val cancelled = CancellationException("backend cancelled p1").apply { addSuppressed(fatal) }
                (carrying(fatal) + cancelled).forEach { failure ->
                    runCatching { append(failure) }.exceptionOrNull().assert().describedAs(failure.toString())
                        .isInstanceOf(OutOfMemoryError::class.java).hasMessage("synthetic fatal")
                }
            } finally {
                queue.close()
            }
        }

    @Test
    fun `appendAll answers each unit for itself when the queue closes after an earlier one was taken`(): Unit =
        runBlocking {
            // #8109: queue closes after unit 0 was already taken & committed while unit 1 blocks on a full lane.
            val p0 = refIn(0)
            val p1 = refIn(1)
            val p1Other = refIn(1, from = 1_000)
            val p2 = refIn(2)
            val p1Entered = CompletableDeferred<Unit>()
            val p1Release = CompletableDeferred<Unit>()
            val p0Committed = CompletableDeferred<Unit>()
            val partialInner = InMemoryEventLog(PARTITIONS)
            val partialLog = object : EventLog by partialInner {
                override val appendsAcrossPartitions: Boolean = false

                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                    if (streams.any { partitionOf(it.stream) == 1 }) {
                        p1Entered.complete(Unit)
                        p1Release.await()
                    }
                    val result = partialInner.appendAll(streams)
                    if (streams.any { partitionOf(it.stream) == 0 }) {
                        p0Committed.complete(Unit)
                    }
                    return result
                }
            }
            val partialQueue = PartitionAppendQueue(partialLog, AppendQueueOptions(maxBatch = 1), capacity = 1)
            val p1Blocker = async(Dispatchers.Default) { partialQueue.append(stream(p1Other, 1)) }
            withTimeout(5.seconds) { p1Entered.await() }
            val p1Queued = enqueued { partialQueue.append(stream(p1Other, 2)) }
            val multi = async(Dispatchers.Default) {
                partialQueue.appendAll(
                    listOf(Append.of(stream(p0, 1)), Append.of(stream(p1, 1)), Append.of(stream(p2, 1))),
                )
            }
            withTimeout(5.seconds) { p0Committed.await() }
            // Wait until multi's p1 send is suspended on the full partition-1 lane (p1Queued + p1 = 2 waiting).
            eventually(5.seconds) { partialQueue.queued == 2 }
            // Undispatched so close() closes all lane channels synchronously before p1Release unblocks the lane.
            val closing = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { partialQueue.close() }
            p1Release.complete(Unit)
            val partialOutcomes = withTimeout(5.seconds) { multi.await() }
            partialOutcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // Kotlin Channel.close() lets an already-suspended send() complete once the lane drains, so p1 is either
            // Committed (already in lane.send before close) or was not sent (closed before lane.send); p2 never reaches
            // enqueue() until after close() sets closed = true, so p2 was not sent, whatever became of p0.
            val unsent = partialOutcomes.drop(1).filter { it !is AppendOutcome.Committed }
            unsent.forEach { outcome ->
                (outcome as AppendOutcome.Unwritable).cause.assert().isInstanceOf(IllegalStateException::class.java)
            }
            unsent.last().assert().isSameAs(partialOutcomes[2])
            p1Blocker.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            p1Queued.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
            closing.join()
        }

    @Test
    fun `one aggregate's streams of one call go into one batch, in order, and commit as a prefix`(): Unit =
        runBlocking {
            // A kernel's batch of an aggregate's commands reaches the log in one group commit.
            val log = RecordingLog(InMemoryEventLog(PARTITIONS))
            val queue = PartitionAppendQueue(log, AppendQueueOptions())
            val (hot, other) = refsOfOnePartition(2)
            queue.append(stream(hot, 1), null)
            val outcomes = queue.appendAll(
                listOf(
                    Append.of(stream(hot, 2)),
                    Append.of(stream(other, 1)),
                    Append.of(stream(hot, 3)),
                    Append.of(stream(hot, 4))
                ),
            )
            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            // The other aggregate's unit may commit in a batch of its own; the hot one's streams are in one, in order.
            log.batches.single { batch -> batch.any { it.ref == hot && it.version == 2 } }
                .filter { it.ref == hot }.map { it.version }.assert().containsExactly(2, 3, 4)
            // A conflict at the first stops the rest of the aggregate's.
            val stopped = queue.appendAll(listOf(Append.of(stream(hot, 4, "again")), Append.of(stream(hot, 5))))
            stopped.assert().containsExactly(AppendOutcome.Conflict(4), AppendOutcome.Conflict(4))
            queue.close()
        }

    @Test
    fun `a batch takes at least one append`() {
        assertThrows<IllegalArgumentException> { AppendQueueOptions(maxBatch = 0) }
    }

    @Test
    fun `a batch takes at most maxBatch appends`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions(maxBatch = 2))
        val refs = refsOfOnePartition(6)
        val first = async(Dispatchers.Default) { queue.append(stream(refs[0], 1)) }
        log.entered.await()
        val rest = refs.drop(1).map { ref -> enqueued { queue.append(stream(ref, 1)) } }
        log.release.complete(Unit)

        (listOf(first) + rest).awaitAll()
        log.batches.map { it.size }.assert().containsExactly(1, 2, 2, 1)
        queue.close()
    }

    @Test
    fun `many aggregates appending concurrently all commit, in batches, at a sane rate`(): Unit = runBlocking {
        val log = RecordingLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val positions = CopyOnWriteArrayList<LogPosition>()
        val started = System.nanoTime()
        withTimeout(30.seconds) {
            coroutineScope {
                repeat(AGGREGATES) { index ->
                    launch(Dispatchers.Default) {
                        val ref = type.ref("tenant", "load-$index")
                        for (version in 1..VERSIONS) {
                            positions += (queue.append(stream(ref, version)) as AppendOutcome.Committed).position
                        }
                    }
                }
            }
        }
        val seconds = (System.nanoTime() - started) / NANOS_PER_SECOND
        val total = AGGREGATES * VERSIONS
        println(
            "PartitionAppendQueue in memory: $total appends in ${"%.2f".format(seconds)} s " +
                "(${"%.0f".format(total / seconds)}/s), ${log.batches.size} batches",
        )

        log.batches.sumOf { it.size }.assert().isEqualTo(total)
        (log.batches.size < total).assert().isTrue()
        positions.groupBy { it.partition }.values.forEach { inPartition ->
            inPartition.map { it.sequence }.sorted().assert().isEqualTo((1L..inPartition.size).toList())
        }
        queue.close()
    }

    /**
     * Starts [append] on the test's thread, up to its wait for its outcome, then goes on on [Dispatchers.Default]: when
     * this returns, its append is in its lane, which has room. [queuedSoon] cannot say so: the queue counts an append
     * just before it sends it to its lane, so a count read meanwhile on another thread can include an append still on
     * its way, which the lane's next batch then misses.
     */
    private fun <T> CoroutineScope.enqueued(append: suspend CoroutineScope.() -> T): Deferred<T> =
        async(Dispatchers.Default, CoroutineStart.UNDISPATCHED, append)

    /**
     * Waits until [count] appends are counted queued behind the batch in flight: counted, not yet in their lane
     * ([enqueued]).
     */
    private suspend fun PartitionAppendQueue.queuedSoon(count: Int) {
        withTimeout(5.seconds) {
            while (queued < count) {
                yield()
            }
        }
    }

    /** Records every batch it commits. */
    /** The first aggregate found in [partition]. */
    private fun refIn(partition: Int, from: Int = 0): AggregateRef = generateSequence(from) { it + 1 }
        .map { type.ref("tenant", "account-$it") }
        .first { Partitioner.partitionOf(it, PARTITIONS) == partition }

    private fun partitionOf(stream: EventStreamRecord) = Partitioner.partitionOf(stream.ref, PARTITIONS)

    @Test
    fun `groups several partitions handed meanwhile commit with one call, each caller with its own outcome`(): Unit =
        runBlocking {
            // Decision D275: the store's fixed cost of a call is shared by the partitions' small groups.
            val log = GatedLog(InMemoryEventLog(PARTITIONS), acrossPartitions = true)
            // One committer, so the call in flight holds the others' groups back until they merge. Its workers run on
            // a dispatcher that tells when none of them is running.
            val workers = IdleDispatcher()
            val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1), workers)
            queue.merging.assert().isTrue()
            val first = refIn(0)
            val sameLane = refIn(0, from = 1_000)
            val held = async(Dispatchers.Default) { queue.append(stream(first, 1)) }
            withTimeout(5.seconds) { log.entered.await() }
            // Undispatched, each caller has queued its append when async returns: the depth counts all four.
            val others = (1 until PARTITIONS).map { partition ->
                async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { queue.append(stream(refIn(partition), 1)) }
            }
            val behind = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { queue.append(stream(sameLane, 1)) }
            // The other partitions' groups are handed to the committer; partition 0's next waits for its first. The
            // depth drops when a lane takes a group, before it hands it over; a lane takes and hands without suspending,
            // so once no worker runs either, every taken group is with the committer.
            eventually(5.seconds) { queue.queued == 1 && workers.idle }
            log.release.complete(Unit)
            (listOf(held, behind) + others).forEach {
                it.await().assert().isInstanceOf(
                    AppendOutcome.Committed::class.java
                )
            }
            log.batches.first().map { it.ref }.assert().containsExactly(first)
            log.batches[1].map(::partitionOf).toSet().assert().containsAll((1 until PARTITIONS).toList())
            // One group of a partition in flight at a time: partition 0's two never share a call.
            log.batches.none { batch -> batch.count { partitionOf(it) == 0 } > 1 }.assert().isTrue()
            queue.close()
        }

    @Test
    fun `whichever callers are cancelled, wherever they are, the rest commit and each partition has one call`(): Unit =
        runBlocking {
            // Merging or not, cancellation anywhere in the queue never loses an append nor runs a partition twice.
            repeat(SEEDS) { seed ->
                val random = Random(seed)
                val merging = random.nextBoolean()
                val log = ConcurrencyLog(InMemoryEventLog(PARTITIONS), merging, delayMillis = random.nextLong(0, 2))
                val queue = PartitionAppendQueue(log, AppendQueueOptions(maxBatch = random.nextInt(1, 9)))
                val versions = (0 until CANCEL_AGGREGATES).map { AtomicInteger() }
                val callers = (1..CANCEL_APPENDS).map {
                    val index = random.nextInt(CANCEL_AGGREGATES)
                    val ref = type.ref("tenant", "cancel-$seed-$index")
                    async(Dispatchers.Default) {
                        // Versions of one aggregate may conflict: the log answers, the queue does not care.
                        runCatching { queue.append(stream(ref, versions[index].incrementAndGet())) }
                    }
                }
                callers.filter { random.nextInt(3) == 0 }.forEach { caller ->
                    val after = random.nextLong(0, 3)
                    launch(Dispatchers.Default) {
                        delay(after)
                        caller.cancel()
                    }
                }
                withTimeout(10.seconds) {
                    callers.forEach { it.join() }
                    while (queue.queued > 0) yield()
                }
                callers.filterNot { it.isCancelled }.forEach { caller ->
                    caller.getCompleted().isSuccess.assert().isTrue()
                }
                log.maxPerPartition.get().assert().isEqualTo(1)
                if (merging) log.maxCalls.get().assert().isLessThanOrEqualTo(AppendQueueOptions.DEFAULT_MERGERS)
                withTimeout(10.seconds) { queue.close() }
            }
        }

    @Test
    fun `a merged call that throws fails every caller of its groups, and the lanes go on`(): Unit = runBlocking {
        // A log that throws on any call holding a stream of partition 1: whichever groups merged with it fail too.
        val log = object : RecordingLog(InMemoryEventLog(PARTITIONS), appendsAcrossPartitions = true) {
            var refusing = true

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (refusing && streams.any { partitionOf(it.stream) == 1 }) error("The batch failed.")
                return super.appendAll(streams)
            }
        }
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val outcomes = (0 until PARTITIONS).map { partition ->
            async(Dispatchers.Default) { runCatching { queue.append(stream(refIn(partition), 1)) } }
        }.awaitAll()
        outcomes[1].exceptionOrNull()?.message.assert().isEqualTo("The batch failed.")
        outcomes.forEach { outcome ->
            outcome.exceptionOrNull()?.message?.assert()?.isEqualTo("The batch failed.")
                ?: outcome.getOrThrow().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        log.refusing = false
        queue.append(stream(refIn(1), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        queue.close()
    }

    @Test
    fun `a merged call takes at most mergeMax streams, the rest the next call`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS), acrossPartitions = true)
        val queue = PartitionAppendQueue(log, AppendQueueOptions(maxBatch = 1, mergers = 1, mergeMax = 2))
        val held = async(Dispatchers.Default) { queue.append(stream(refIn(0), 1)) }
        withTimeout(5.seconds) { log.entered.await() }
        val others = (1 until PARTITIONS).map { partition ->
            async(Dispatchers.Default) { queue.append(stream(refIn(partition), 1)) }
        }
        eventually(5.seconds) { queue.queued == 0 }
        log.release.complete(Unit)
        (listOf(held) + others).forEach { it.await().assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.batches.all { it.size <= 2 }.assert().isTrue()
        queue.close()
    }

    @Test
    fun `groups merge exactly when the log takes several partitions a call`(): Unit = runBlocking {
        val across = RecordingLog(InMemoryEventLog(PARTITIONS), appendsAcrossPartitions = true)
        PartitionAppendQueue(across, AppendQueueOptions()).apply { merging.assert().isTrue() }.close()
        PartitionAppendQueue(RecordingLog(InMemoryEventLog(PARTITIONS)), AppendQueueOptions())
            .apply { merging.assert().isFalse() }.close()
    }

    @Test
    fun `merging takes at least one committer and one partition's group a call`() {
        assertThrows<IllegalArgumentException> { AppendQueueOptions(mergers = 0) }
        assertThrows<IllegalArgumentException> { AppendQueueOptions(maxBatch = 64, mergeMax = 32) }
        AppendQueueOptions().mergers.assert().isEqualTo(2)
        AppendQueueOptions().mergeMax.assert().isEqualTo(512)
    }

    private open class RecordingLog(
        private val delegate: EventLog,
        override val appendsAcrossPartitions: Boolean = false,
    ) : EventLog by delegate {
        val batches = CopyOnWriteArrayList<List<EventStreamRecord>>()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            batches += streams.map { it.stream }
            return delegate.appendAll(streams)
        }
    }

    /** Counts the calls in flight at once, in all and per partition. */
    private class ConcurrencyLog(
        private val delegate: EventLog,
        override val appendsAcrossPartitions: Boolean = true,
        private val delayMillis: Long = 1,
    ) : EventLog by delegate {
        private val calls = AtomicInteger()
        private val perPartition = List(delegate.partitions) { AtomicInteger() }
        val maxCalls = AtomicInteger()
        val maxPerPartition = AtomicInteger()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            val partitions = streams.map { Partitioner.partitionOf(it.stream.ref, partitions) }.toSet()
            maxCalls.accumulateAndGet(calls.incrementAndGet(), ::maxOf)
            partitions.forEach { maxPerPartition.accumulateAndGet(perPartition[it].incrementAndGet(), ::maxOf) }
            try {
                delay(delayMillis)
                return delegate.appendAll(streams)
            } finally {
                partitions.forEach { perPartition[it].decrementAndGet() }
                calls.decrementAndGet()
            }
        }
    }

    /**
     * [Dispatchers.Default], counting the tasks dispatched and not finished: [idle] once every coroutine on it is
     * suspended.
     */
    private class IdleDispatcher : CoroutineDispatcher() {
        private val running = AtomicInteger()

        val idle: Boolean get() = running.get() == 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            running.incrementAndGet()
            Dispatchers.Default.dispatch(context) {
                try {
                    block.run()
                } finally {
                    running.decrementAndGet()
                }
            }
        }
    }

    /** Holds its first batch until [release]; batch number [failBatch] (from 1) throws. */
    private class GatedLog(
        delegate: EventLog,
        private val failBatch: Int? = null,
        acrossPartitions: Boolean = false,
    ) : RecordingLog(delegate, acrossPartitions) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            entered.complete(Unit)
            release.await()
            if (batches.size + 1 == failBatch) {
                batches += streams.map { it.stream }
                error("The batch failed.")
            }
            return super.appendAll(streams)
        }
    }

    private companion object {
        const val PARTITIONS = 4
        const val AGGREGATES = 256
        const val VERSIONS = 40
        const val SEEDS = 30
        const val CANCEL_APPENDS = 200
        const val CANCEL_AGGREGATES = 16
        const val NANOS_PER_SECOND = 1e9
    }
}
