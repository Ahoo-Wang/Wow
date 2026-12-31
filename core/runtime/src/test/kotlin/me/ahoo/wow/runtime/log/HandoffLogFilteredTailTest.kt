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

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.TailSignal
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Red-before-fix unit tests for [HandoffLog] implementing [FilteredTailLog] (#11619):
 * - catch-up behind head delegates to the backing store's [FilteredTailLog.tail] instead of unfiltered tail
 * - live in-memory hand-over delivers matching [LogEntry] and emits [TailSignal.Advanced] for non-matching aggregates
 *   with zero store reads
 */
class HandoffLogFilteredTailTest {
    private val orderType = AggregateType("shop", "order")
    private val cartType = AggregateType("shop", "cart")

    @Test
    fun `HandoffLog uses backing FilteredTailLog during catch-up and filters live hand-overs in memory`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            // Historical backlog before tail opens: cart@1, order@2, cart@3.
            memory.append(stream(cartType, "c-1", 1))
            memory.append(stream(orderType, "o-2", 1))
            memory.append(stream(cartType, "c-3", 1))

            val filteredCalls = CopyOnWriteArrayList<Pair<Long?, Set<String>>>()
            val unfilteredCalls = AtomicInteger()
            val backing = object : EventLog by memory, FilteredTailLog {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> {
                    unfilteredCalls.incrementAndGet()
                    return memory.tail(partition, after)
                }

                override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> {
                    filteredCalls += after to aggregates
                    return flow {
                        memory.tail(partition, after).collect { entry ->
                            if (entry.stream.ref.type.name in aggregates) {
                                emit(entry)
                            } else {
                                emit(TailSignal.Advanced.of(entry.position))
                            }
                        }
                    }
                }
            }
            val readBack = CopyOnWriteArrayList<LogEntry>()
            val handoff = HandoffLog(backing, "shop", readBack = { readBack += it })

            val seen = Channel<TailSignal>(Channel.UNLIMITED)
            val job = launch {
                (handoff as FilteredTailLog).tail(0, null, setOf("order")).collect { seen.send(it) }
            }
            try {
                // Catch-up signals for seq 1 (Advanced), seq 2 (LogEntry order), seq 3 (Advanced).
                val caughtUp = withTimeout(5.seconds) { List(3) { seen.receive() } }
                caughtUp[0].assert().isEqualTo(TailSignal.Advanced.of(LogPosition(0, 1L)))
                (caughtUp[1] as LogEntry).stream.ref.id.assert().isEqualTo("o-2")
                caughtUp[2].assert().isEqualTo(TailSignal.Advanced.of(LogPosition(0, 3L)))

                filteredCalls.assert().containsExactly(null to setOf("order"))
                unfilteredCalls.get().assert().isEqualTo(0)
                handoff.storeReads.assert().isEqualTo(1L)
                readBack.map { it.stream.ref.id }.assert().containsExactly("o-2")

                // Live appends after catch-up are served purely from memory with zero extra store reads.
                handoff.append(stream(cartType, "c-4", 1))
                handoff.append(stream(orderType, "o-5", 1))
                val live = withTimeout(5.seconds) { List(2) { seen.receive() } }
                live[0].assert().isEqualTo(TailSignal.Advanced.of(LogPosition(0, 4L)))
                (live[1] as LogEntry).stream.ref.id.assert().isEqualTo("o-5")
                handoff.storeReads.assert().isEqualTo(1L)
            } finally {
                job.cancelAndJoin()
            }
        }

    private fun stream(type: AggregateType, id: String, version: Int): EventStreamRecord = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = version,
        commandId = "cmd-$id-$version",
        requestId = "req-$id-$version",
        commandType = "$type.Act",
        commitTime = 1_700_000_000_000L,
        events = listOf(EventRecord("$type.Acted", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id-$version",
    )
}
