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

package me.ahoo.wow.spi.transport

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** What a [PartitionedSource] that implements only what it must answers for several partitions at once. */
class PartitionedSourceDefaultsTest {
    /** The partitions asked for, one call each, in order. */
    private val asked = ArrayList<Int>()

    /** A source of three partitions, each holding as many messages as its number. */
    private val source = object : PartitionedSource {
        override suspend fun partitions(topic: String): List<Int> = listOf(0, 1, 2)

        override suspend fun offsets(topic: String, partition: Int): PartitionOffsets {
            asked += partition
            if (partition !in partitions(topic)) {
                throw TransportUnavailableException("$topic has no partition $partition.")
            }
            return PartitionOffsets.of(0, partition.toLong())
        }

        override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
            emptyFlow()
    }

    @Test
    fun `the offsets of several partitions are each one's own, read one after the other`(): Unit = runBlocking {
        source.offsets(TOPIC, listOf(2, 0, 1)).assert()
            .isEqualTo((0..2).associateWith { PartitionOffsets.of(0, it.toLong()) })
        asked.assert().containsExactly(2, 0, 1)
    }

    @Test
    fun `the offsets of no partitions are none, and ask nothing`(): Unit = runBlocking {
        source.offsets(TOPIC, emptyList()).assert().isEmpty()
        asked.assert().isEmpty()
    }

    @Test
    fun `the offsets of several partitions fail when one of them cannot be read`() {
        assertThrows<TransportUnavailableException> { runBlocking { source.offsets(TOPIC, listOf(0, 99)) } }
            .message.assert().contains("no partition 99")
    }

    @Test
    fun `bounded offsets tell what was read beside per-partition failures, none by default`() {
        val read = mapOf(0 to PartitionOffsets.of(1, 4))
        val failure = TransportUnavailableException("Partition 1 has no leader.")
        val clean = BoundedOffsets(read)
        clean.failures.assert().isEmpty()
        clean.failure.assert().isNull()
        val partial = BoundedOffsets(read, mapOf(1 to failure))
        partial.offsets.assert().isEqualTo(read)
        partial.failures.assert().isEqualTo(mapOf(1 to failure))
        partial.failure.assert().isSameAs(failure)
    }

    private companion object {
        const val TOPIC = "wow.sales.order.state"
    }
}
