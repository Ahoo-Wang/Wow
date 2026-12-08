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

package me.ahoo.wow.migrate

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * What a run of the snapshot writing or the comparison records of the V10 log, and what the next run reads after it
 * (#8429): the frontiers, below which nothing lands later, not the heads, below which an append in flight may still
 * land on MongoDB.
 */
class LogChangesTest {
    private val type = AggregateType("shop", "cart")

    private fun stream(id: String) = EventStreamRecord(
        type.ref("tenant", id),
        1,
        "c-$id",
        "r-$id",
        "shop.cart.Act",
        1_000L,
        listOf(EventRecord("shop.cart.Added", 1, "{}")),
        Scope.NONE,
    )

    @Test
    fun `a run records the frontiers, and the next reads what lies after them, below the heads too`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            listOf("a", "b", "c").forEach { memory.append(stream(it)) }
            var frontier = 1L
            // Another node's open block below the head (MongoDB): "b" and "c" lie above a sequence still in flight.
            val log = object : EventLog by memory {
                override suspend fun frontier(partition: Int): Long = frontier
            }
            // A walk's or a comparison's start, recorded without reading the log.
            val recorded = log.frontiers()
            recorded.assert().isEqualTo(mapOf(0 to 1L))
            // The next run reads up to the heads, through the tail, every instance past what the first recorded.
            log.heads().assert().isEqualTo(mapOf(0 to 3L))
            log.changedSince(type, recorded, log.heads()).map { it.id }.assert().containsExactly("b", "c")
            // A partition whose frontier is still 0 is left out, as an empty one.
            frontier = 0L
            log.frontiers().assert().isEmpty()
        }
}
