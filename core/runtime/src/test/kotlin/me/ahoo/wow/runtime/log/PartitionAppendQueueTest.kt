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
        val (late, other) = refsOfOnePartition(4).drop(2)
        val unsent = listOf(queue.append(stream(late, 1))) +
            queue.appendAll(listOf(Append.of(stream(late, 1)), Append.of(stream(late, 2)))) +
            queue.appendAll(listOf(Append.of(stream(late, 1)), Append.of(stream(other, 1))))
        unsent.size.assert().isEqualTo(5)
        unsent.forEach { outcome ->
            (outcome as AppendOutcome.Unwritable).cause.assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("closed")
        }
        log.batches.flatten().map { it.ref }.assert().containsExactlyElementsOf(refs)
        queue.queued.assert().isZero()
    }

    @Test
    fun `appendAll hands several aggregates to the log in one call of their own`(): Unit = runBlocking {
        val log = RecordingLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions())
        val refs = (0 until 8).map { type.ref("tenant", "spread-$it") }

        val outcomes = queue.appendAll(refs.map { Append.of(stream(it, 1)) })

        outcomes.size.assert().isEqualTo(refs.size)
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.batches.single().map { it.ref }.assert().containsExactlyElementsOf(refs)
        queue.appendAll(emptyList()).assert().isEmpty()
        log.batches.assert().hasSize(1)
        queue.close()
    }

    @Test
    fun `appendAll answers Unknown after a possible commit as the log does, and throws what the log throws`(): Unit =
        runBlocking {
            // #8109: of one aggregate's streams or several's, the first commits and the answer for the rest is lost.
            val inner = InMemoryEventLog(PARTITIONS)
            val lost = IllegalStateException("The answer was lost.")
            var thrown: Throwable? = null
            val log = object : EventLog by inner {
                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                    thrown?.let { throw it }
                    return inner.appendAll(streams.take(1)) + streams.drop(1).map { AppendOutcome.Unknown(lost) }
                }
            }
            val queue = PartitionAppendQueue(log, AppendQueueOptions())
            val (one, other) = refsOfOnePartition(2)
            try {
                listOf(listOf(stream(one, 1), stream(one, 2)), listOf(stream(one, 2), stream(other, 1))).forEach {
                    val (committed, unknown) = queue.appendAll(it.map { stream -> Append.of(stream) })
                    committed.assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    (unknown as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
                }
                listOf(
                    IllegalStateException("The log failed."),
                    CancellationException("The log's call was cancelled."),
                    OutOfMemoryError("synthetic fatal"),
                ).forEach { failure ->
                    thrown = failure
                    listOf(listOf(stream(one, 3)), listOf(stream(one, 3), stream(other, 1))).forEach {
                        runCatching { queue.appendAll(it.map { stream -> Append.of(stream) }) }.exceptionOrNull()
                            .assert().isInstanceOf(failure.javaClass).hasMessage(failure.message)
                    }
                }
            } finally {
                queue.close()
            }
        }

    @Test
    fun `one aggregate's streams of one call go into one batch, in order, and commit as a prefix`(): Unit =
        runBlocking {
            // A kernel's batch of an aggregate's commands reaches the log in one group commit.
            val log = RecordingLog(InMemoryEventLog(PARTITIONS))
            val queue = PartitionAppendQueue(log, AppendQueueOptions())
            val hot = refsOfOnePartition(1).single()
            queue.append(stream(hot, 1), null)
            val outcomes = queue.appendAll((2..4).map { Append.of(stream(hot, it)) })
            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            log.batches.map { batch -> batch.map { it.version } }
                .assert().containsExactly(listOf(1), listOf(2, 3, 4))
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
    fun `close while groups wait for a committer commits them all`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(PARTITIONS), acrossPartitions = true)
        val queue = PartitionAppendQueue(log, AppendQueueOptions(maxBatch = 1, mergeMax = 2, shareFloor = 0))
        val held = enqueued { queue.append(stream(refIn(0), 1)) }
        withTimeout(5.seconds) { log.entered.await() }
        val waiting = (1 until PARTITIONS).map { partition ->
            enqueued { queue.append(stream(refIn(partition), 1)) }
        }
        val closing = enqueued { queue.close() }
        log.release.complete(Unit)
        withTimeout(5.seconds) { closing.await() }
        (listOf(held) + waiting).awaitAll().forEach {
            it.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        queue.handedStreams.assert().isZero()
    }

    @Test
    fun `single append fast path should handle cancellation and unwritable outcomes`(): Unit = runBlocking {
        val cause = IllegalStateException("table missing")
        val log = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override val appendsAcrossPartitions: Boolean = true
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (streams.any { it.stream.ref.id == "unwritable" }) {
                    return streams.map { AppendOutcome.Unwritable.of(cause) }
                }
                entered.complete(Unit)
                gate.await()
                return streams.map { AppendOutcome.Committed.of(LogPosition(0, 1)) }
            }
        }
        val queue = PartitionAppendQueue(log, AppendQueueOptions(maxBatch = 1, mergers = 1, mergeMax = 4))
        try {
            val refused = queue.append(stream(type.ref("tenant", "unwritable"), 1)) as AppendOutcome.Unwritable
            refused.cause.assert().isSameAs(cause)

            val first = async(Dispatchers.Default) { queue.append(stream(refIn(0), 1)) }
            withTimeout(5.seconds) { log.entered.await() }
            val cancelled = async(Dispatchers.Default) { queue.append(stream(refIn(0, from = 3_000), 1)) }
            eventually(5.seconds) { queue.queued == 1 }
            cancelled.cancel()
            assertThrows<CancellationException> { cancelled.await() }

            log.gate.complete(Unit)
            first.await().assert().isInstanceOf(AppendOutcome.Committed::class.java)
        } finally {
            log.gate.complete(Unit)
            queue.close()
        }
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
