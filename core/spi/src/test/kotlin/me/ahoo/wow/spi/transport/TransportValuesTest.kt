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

class TransportValuesTest {
    @Test
    fun `topic and source messages are values, their bytes compared by content`() {
        val message = TopicMessage.of("k", byteArrayOf(1, 2), 3, mapOf("h" to "v"))
        message.assert().isEqualTo(TopicMessage.of("k", byteArrayOf(1, 2), 3, mapOf("h" to "v")))
            .isNotEqualTo(TopicMessage.of("k", byteArrayOf(1), 3, mapOf("h" to "v")))
            .isNotEqualTo(TopicMessage.of("k", byteArrayOf(1, 2), 4, mapOf("h" to "v")))
        message.hashCode().assert().isEqualTo(TopicMessage.of("k", byteArrayOf(1, 2), 3, mapOf("h" to "v")).hashCode())
        message.toString().assert().isEqualTo("TopicMessage(key=k, partition=3, headers={h=v}, 2 bytes)")
        assertThrows<IllegalArgumentException> { TopicMessage.of("k", byteArrayOf(), partition = -1) }
        val read = SourceMessage.of(7, "k", emptyMap(), byteArrayOf(1))
        read.next.assert().isEqualTo(8L)
        read.assert().isEqualTo(SourceMessage.of(7, "k", emptyMap(), byteArrayOf(1)))
            .isNotEqualTo(SourceMessage.of(8, "k", emptyMap(), byteArrayOf(1)))
        read.hashCode().assert().isEqualTo(SourceMessage.of(7, "k", emptyMap(), byteArrayOf(1)).hashCode())
        assertThrows<IllegalArgumentException> { SourceMessage.of(-1, "k", emptyMap(), byteArrayOf()) }
        assertThrows<IllegalArgumentException> { SourceMessage.of(0, "k", emptyMap(), byteArrayOf(), leaderEpoch = -1) }
        val first = ReadPosition.First.of()
        first.offset.assert().isEqualTo(0L)
        first.assert().isEqualTo(ReadPosition.First.of(0L))
        assertThrows<IllegalArgumentException> { ReadPosition.First.of(-1L) }
        val resume = ReadPosition.Resume.of(4L, 2)
        resume.offset.assert().isEqualTo(4L)
        resume.leaderEpoch.assert().isEqualTo(2)
        resume.assert().isEqualTo(ReadPosition.Resume.of(4L, 2))
        assertThrows<IllegalArgumentException> { ReadPosition.Resume.of(-1L) }
        assertThrows<IllegalArgumentException> { ReadPosition.Resume.of(0L, -1) }
        val advanced = AdvancedTo.of(5L, 1)
        advanced.next.assert().isEqualTo(5L)
        advanced.leaderEpoch.assert().isEqualTo(1)
        advanced.assert().isEqualTo(AdvancedTo.of(5L, 1))
        assertThrows<IllegalArgumentException> { AdvancedTo.of(-1L) }
        assertThrows<IllegalArgumentException> { AdvancedTo.of(1L, -1) }
        val gap = SourceGap.of(2L, 5L)
        gap.from.assert().isEqualTo(2L)
        gap.next.assert().isEqualTo(5L)
        gap.leaderEpoch.assert().isNull()
        gap.assert().isEqualTo(SourceGap.of(2L, 5L))
        assertThrows<IllegalArgumentException> { SourceGap.of(-1L, 1L) }
        assertThrows<IllegalArgumentException> { SourceGap.of(5L, 5L) }
        val offsets = PartitionOffsets.of(1, 4)
        offsets.assert().isEqualTo(PartitionOffsets.of(1, 4)).isNotEqualTo(PartitionOffsets.of(0, 4))
        offsets.hashCode().assert().isEqualTo(PartitionOffsets.of(1, 4).hashCode())
        offsets.toString().assert().isEqualTo("PartitionOffsets(start=1, end=4)")
        assertThrows<IllegalArgumentException> { PartitionOffsets.of(5, 4) }
    }

    @Test
    fun `source gap exceptions and default read positions carry expected metadata`() {
        ReadPosition.First.of().assert().isEqualTo(ReadPosition.First.of(0L))
        ReadPosition.Resume.of(2L).leaderEpoch.assert().isNull()
        SourceGap.of(0L, 4L).leaderEpoch.assert().isNull()
        val truncated = TruncatedPartitionException.of("t", 0, 15L, leaderEpoch = 0, divergedAt = 10L)
        truncated.topic.assert().isEqualTo("t")
        truncated.partition.assert().isEqualTo(0)
        truncated.offset.assert().isEqualTo(15L)
        truncated.leaderEpoch.assert().isEqualTo(0)
        truncated.divergedAt.assert().isEqualTo(10L)
        truncated.message.assert().contains("leader epoch 0").contains("diverging at offset 10")
        val minimalTruncated = TruncatedPartitionException.of("t", 0, 15L)
        minimalTruncated.leaderEpoch.assert().isNull()
        minimalTruncated.divergedAt.assert().isNull()
        minimalTruncated.message.assert().contains("truncated before offset 15")
        val offsetGap = OffsetGapException.of("t", 1, 2L, 5L, 10L)
        offsetGap.message.assert().contains("no longer retains offset 2")
        val pastEnd = OffsetGapException.of("t", 1, 12L, 5L, 10L)
        pastEnd.message.assert().contains("ends at 10")
        val recreated = RecreatedTopicException.of("t", 0, 3L, 0, 2)
        recreated.epoch.assert().isEqualTo(0)
        recreated.previous.assert().isEqualTo(2)
    }

    @Test
    fun `a source tells no incarnation of a topic unless it overrides it`(): Unit = runBlocking {
        val source = object : PartitionedSource {
            override suspend fun partitions(topic: String): List<Int> = listOf(0)

            override suspend fun offsets(topic: String, partition: Int): PartitionOffsets = PartitionOffsets.of(0, 0)

            override fun read(topic: String, partition: Int, from: ReadPosition, until: Long?): Flow<SourceSignal> =
                emptyFlow()
        }
        source.incarnation("wow.sales.order.state").assert().isNull()
    }
}
