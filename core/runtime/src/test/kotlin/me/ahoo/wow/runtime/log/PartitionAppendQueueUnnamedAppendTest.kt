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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stream that names no append ([EventStreamRecord.appendId]) is refused before it is queued: a log refuses a group as
 * a whole, so in one it would fail every caller whose stream was queued beside it.
 */
class PartitionAppendQueueUnnamedAppendTest {
    private val type = AggregateType("bank", "account")

    private fun stream(ref: AggregateRef) = EventStreamRecord(
        ref = ref,
        version = 1,
        commandId = "command-${ref.id}",
        requestId = "request-${ref.id}",
        commandType = "bank.Open",
        commitTime = 1L,
        events = listOf(EventRecord("bank.Opened", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-${ref.id}",
    )

    /** An append whose stream is on its lane once this returns: the lane has room. */
    private fun <T> CoroutineScope.enqueued(append: suspend CoroutineScope.() -> T): Deferred<T> =
        async(Dispatchers.Default, CoroutineStart.UNDISPATCHED, append)

    @Test
    fun `a stream that names no append fails its own caller, and those queued beside it commit`(): Unit = runBlocking {
        val log = GatedLog(InMemoryEventLog(partitions = 1))
        val queue = PartitionAppendQueue(log)
        val blocker = type.ref("tenant", "a")
        val before = type.ref("tenant", "b")
        val unnamed = type.ref("tenant", "c")
        val after = type.ref("tenant", "d")
        val blocked = async(Dispatchers.Default) { queue.append(stream(blocker)) }
        log.entered.await()
        val first = enqueued { queue.append(stream(before)) }
        val refused = listOf("", "   ").map { blank ->
            enqueued { runCatching { queue.append(stream(unnamed).copyWith(appendId = blank)) } }
        }
        val last = enqueued { queue.append(stream(after)) }
        log.release.complete(Unit)

        refused.awaitAll().forEach {
            val failure = checkNotNull(it.exceptionOrNull())
            failure.assert().isInstanceOf(IllegalArgumentException::class.java)
            failure.message.assert().contains("$unnamed@1", "appendId")
        }
        listOf(blocked, first, last).awaitAll()
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        log.batches.assert().containsExactly(listOf(blocker), listOf(before, after))
        log.read(unnamed).toList().assert().isEmpty()
        queue.queued.assert().isZero()
        queue.close()
    }

    /** Holds its first batch until [release], and records the aggregates of each. */
    private class GatedLog(private val delegate: EventLog) : EventLog by delegate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val batches = CopyOnWriteArrayList<List<AggregateRef>>()

        /** Each lane calls the log itself, so a batch is what its lane had queued. */
        override val appendsAcrossPartitions: Boolean get() = false

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
            entered.complete(Unit)
            release.await()
            batches += streams.map { it.stream.ref }
            return delegate.appendAll(streams)
        }
    }
}
