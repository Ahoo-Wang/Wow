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

package me.ahoo.wow.mongo.log

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * [DoneBlocks]: a block read through is taken out only after the grace, so its node's reservation goes first, and only
 * once a read went through it from before its first sequence.
 */
class DoneBlocksTest {
    private val time = TestTimeSource()
    private val blocks = DoneBlocks(GRACE, time)

    private fun block(node: String, from: Long) = MongoSequencer.OpenBlock(node, from, from + SIZE - 1, listOf("order"))

    /** [DoneBlocks.due], each block read through from before its first sequence. */
    private fun due(partition: Int, listed: List<MongoSequencer.OpenBlock>, through: Long) =
        blocks.due(partition, listed, through) { true }

    @Test
    fun `a block the read has not gone through should never be due`() {
        val open = block("a", 1)
        due(0, listOf(open), SIZE - 1).assert().isEmpty()
        time += GRACE * 2
        due(0, listOf(open), SIZE - 1).assert().isEmpty()
    }

    @Test
    fun `a stopped node's block read through should be due once the grace passed, and once`() {
        val stopped = block("a", 1)
        due(0, listOf(stopped), SIZE).assert().isEmpty()
        time += GRACE - 1.milliseconds
        due(0, listOf(stopped), SIZE).assert().isEmpty()
        time += 1.milliseconds
        due(0, listOf(stopped), SIZE).assert().containsExactly(stopped)
        // Taken out: a read that still finds it listed (its pull lost) starts a new grace.
        due(0, listOf(stopped), SIZE).assert().isEmpty()
    }

    @Test
    fun `a block its node took out within the grace should be forgotten, never due`() {
        val live = block("a", 1)
        due(0, listOf(live), SIZE).assert().isEmpty()
        time += GRACE / 2
        // Its node's next reservation took it out: the next read lists it no more.
        due(0, emptyList(), SIZE * 2).assert().isEmpty()
        time += GRACE
        // Were it listed again, its grace would start over: nothing of the first sighting is kept.
        due(0, listOf(live), SIZE * 2).assert().isEmpty()
    }

    @Test
    fun `the blocks of nodes that stopped one after another should all be due after the grace`() {
        val stopped = (0 until STOPS).map { block("n$it", it * SIZE + 1) }
        stopped.indices.forEach { seen ->
            due(0, stopped.take(seen + 1), (seen + 1) * SIZE)
        }
        time += GRACE
        due(0, stopped, STOPS * SIZE).assert().containsExactlyElementsOf(stopped)
    }

    @Test
    fun `a tail behind another should not restart the other's grace`() {
        val done = block("a", 1)
        // The tail ahead read through the block; the tail behind, at a lower position, did not.
        due(0, listOf(done), SIZE).assert().isEmpty()
        time += GRACE / 2
        due(0, listOf(done), SIZE / 2).assert().isEmpty()
        time += GRACE / 2
        due(0, listOf(done), SIZE / 2).assert().isEmpty()
        // The first sighting stands: the tail ahead finds it due when its grace from then passed.
        due(0, listOf(done), SIZE).assert().containsExactly(done)
    }

    @Test
    fun `each partition's blocks should be kept apart`() {
        val zero = block("a", 1)
        val one = block("a", 1)
        due(0, listOf(zero), SIZE)
        time += GRACE
        due(1, listOf(one), SIZE).assert().isEmpty()
        due(0, listOf(zero), SIZE).assert().containsExactly(zero)
    }

    @Test
    fun `a block not read through from before its first sequence should wait another grace, then be asked again`() {
        val stopped = block("a", 1)
        val asked = ArrayList<MongoSequencer.OpenBlock>()
        var readThrough = false
        val read = {
            blocks.due(0, listOf(stopped), SIZE) { block ->
                asked += block
                readThrough
            }
        }
        read().assert().isEmpty()
        asked.assert().describedAs("not asked within the grace").isEmpty()
        time += GRACE
        read().assert().isEmpty()
        asked.assert().containsExactly(stopped)
        time += GRACE - 1.milliseconds
        read().assert().isEmpty()
        asked.assert().describedAs("not asked again within the next grace").hasSize(1)
        readThrough = true
        time += 1.milliseconds
        read().assert().containsExactly(stopped)
        asked.assert().hasSize(2)
    }

    private companion object {
        val GRACE = 30.seconds
        const val SIZE = 256L
        const val STOPS = 3
    }
}
