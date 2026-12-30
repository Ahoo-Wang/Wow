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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [PartitionAppendQueue] skips the units whose caller gave up, by its cancellation, before the underlying log call
 * starts, without consuming a store round trip (#8524).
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

    private fun AppendOutcome.assertCommitted() {
        assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a unit cancelled while waiting for a merger never calls the log, and its live sibling commits`(): Unit =
        runBlocking {
            val inner = InMemoryEventLog(PARTITIONS)
            val log = HeldLog(inner)
            val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1))
            val counts = queue.counts()
            val (blocker, cancelledRef, liveRef) = (0..2).map { refs(1, it).single() }

            coroutineScope {
                val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
                log.entered.await()

                val cancelled = launch(Dispatchers.Default) { queue.append(stream(cancelledRef)) }
                val live = async(Dispatchers.Default) { queue.append(stream(liveRef)) }
                // Both lanes take their units and hand them to the single busy merger.
                eventually { counts.handedStreams == 2 }

                cancelled.cancelAndJoin()
                log.release.complete(Unit)

                held.await().assertCommitted()
                live.await().assertCommitted()
            }

            log.calls.assert().containsExactly(listOf(blocker), listOf(liveRef))
            inner.read(cancelledRef).toList().assert().isEmpty()
            inner.read(liveRef).toList().size.assert().isEqualTo(1)
            queue.close()
        }

    @Test
    fun `when every unit handed to a merger is cancelled, the merger skips the log call altogether`(): Unit =
        runBlocking {
            val log = HeldLog(InMemoryEventLog(PARTITIONS))
            val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1))
            val counts = queue.counts()
            val (blocker, leasedRef, degradedRef) = (0..2).map { refs(1, it).single() }

            coroutineScope {
                val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
                log.entered.await()

                val leased = launch(Dispatchers.Default) { queue.append(stream(leasedRef)) }
                val degraded = launch(Dispatchers.Default + ExecutionLease.NOT_HELD) {
                    queue.append(stream(degradedRef))
                }
                eventually { counts.handedStreams == 2 }

                leased.cancelAndJoin()
                degraded.cancelAndJoin()
                log.release.complete(Unit)
                held.await().assertCommitted()
            }

            queue.close()
            log.calls.assert().containsExactly(listOf(blocker))
            counts.calls.assert().isEqualTo(1L)
            counts.clock.calls.assert().isEqualTo(1L)
        }

    @Test
    fun `a degraded unit cancelled while its batch's leased half runs skips the second log call`(): Unit = runBlocking {
        val inner = InMemoryEventLog(PARTITIONS)
        val leasedEntered = CompletableDeferred<Unit>()
        val leasedRelease = CompletableDeferred<Unit>()
        val log = object : HeldLog(inner, appendsAcrossPartitions = false) {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                if (calls.isNotEmpty()) {
                    leasedEntered.complete(Unit)
                    leasedRelease.await()
                }
                return super.appendAll(streams)
            }
        }
        val queue = PartitionAppendQueue(log)
        val (blocker, leasedRef, degradedRef) = refs(3, 0)

        coroutineScope {
            val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
            log.entered.await()

            val leased = async(Dispatchers.Default) { queue.append(stream(leasedRef)) }
            val degraded = launch(Dispatchers.Default + ExecutionLease.NOT_HELD) { queue.append(stream(degradedRef)) }
            eventually { queue.queued == 2 }

            log.release.complete(Unit)
            leasedEntered.await()
            // The leased half is in flight; its caller gives the degraded half up before its separate call starts.
            degraded.cancelAndJoin()
            leasedRelease.complete(Unit)

            held.await().assertCommitted()
            leased.await().assertCommitted()
        }

        queue.close()
        log.calls.assert().containsExactly(listOf(blocker), listOf(leasedRef))
        inner.read(degradedRef).toList().assert().isEmpty()
    }

    @Test
    fun `when the leased half of a batch is cancelled, only its degraded half calls the log`(): Unit = runBlocking {
        val log = HeldLog(InMemoryEventLog(PARTITIONS))
        val queue = PartitionAppendQueue(log, AppendQueueOptions(mergers = 1))
        val counts = queue.counts()
        val (blocker, leasedRef, degradedRef) = (0..2).map { refs(1, it).single() }

        coroutineScope {
            val held = async(Dispatchers.Default) { queue.append(stream(blocker)) }
            log.entered.await()

            val leased = launch(Dispatchers.Default) { queue.append(stream(leasedRef)) }
            val degraded = async(Dispatchers.Default + ExecutionLease.NOT_HELD) { queue.append(stream(degradedRef)) }
            eventually { counts.handedStreams == 2 }

            leased.cancelAndJoin()
            log.release.complete(Unit)

            held.await().assertCommitted()
            degraded.await().assertCommitted()
        }

        log.calls.assert().containsExactly(listOf(blocker), listOf(degradedRef))
        queue.close()
    }

    @Test
    fun `a log that answers another count of outcomes than appends fails the caller`(): Unit = runBlocking {
        val broken = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = emptyList()
        }
        val queue = PartitionAppendQueue(broken)
        assertThrows<IllegalStateException> {
            queue.append(stream(refs(1, 0).single()))
        }.message.assert().contains("outcomes for 1 appends")
        queue.close()
    }

    /** Records the aggregates of each call, and holds them until [release]. */
    private open class HeldLog(
        private val delegate: EventLog,
        override val appendsAcrossPartitions: Boolean = true,
    ) : EventLog by delegate {
        val calls = CopyOnWriteArrayList<List<AggregateRef>>()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            calls += streams.map { it.stream.ref }
            entered.complete(Unit)
            release.await()
            return delegate.appendAll(streams)
        }
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
