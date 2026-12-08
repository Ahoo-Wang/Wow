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
package me.ahoo.wow.simulation

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/** What the block store does beyond the kit's cases: its seals, and the rule that keeps a node's block above others'. */
class BlockStoreTest {
    private var now = 0L
    private val store = BlockStore(BlockStore.Rules.CORRECT) { now }

    private fun stream(id: String, version: Int) = EventStreamRecord(
        ref = SimModel.TYPE.ref(SimRun.TENANT, id),
        version = version,
        commandId = "c-$id-$version",
        requestId = "r-$id-$version",
        commandType = "sim.tank.Fill",
        commitTime = Sim.EPOCH,
        events = listOf(EventRecord("sim.tank.Filled", 1, """{"amount":1}""")),
        scope = Scope(),
    )

    @Test
    fun `a sequence open past the grace is sealed, and its late write is taken again from a block above`() {
        val open = store.take(1, 0)
        now = 2_000
        store.take(2, 0).let { store.commit(0, it, stream("a", 1), null) }
        store.sealStalled(0, before = 1_000).assert().containsExactly(open)
        store.sealStalled(0, before = 1_000).assert().isEmpty()
        store.commit(0, open, stream("b", 1), null).assert().isNull()
        store.take(1, 0).assert().isGreaterThan(BlockStore.BLOCK * 2)
        store.frontier(0).assert().isEqualTo(store.head(0))
    }

    @Test
    fun `a write held through the seal lands above, as a block log's append takes it again`() {
        val log = BlockLog(store, 1, 1, between = {
            now = 2_000
            store.sealStalled(0, before = 1_000)
        })
        val outcome = runBlocking { log.append(stream("a", 1), null) } as AppendOutcome.Committed
        outcome.position.sequence.assert().isGreaterThan(BlockStore.BLOCK)
    }

    @Test
    fun `a node whose block lies below a sealed node's commits leaves it for a block above`() {
        val low = store.take(1, 0)
        store.commit(0, low, stream("a", 1), null)
        val high = store.take(2, 0)
        store.commit(0, high, stream("b", 1), null)
        store.take(2, 0)
        now = 2_000
        store.sealStalled(0, before = 1_000)
        // The sealed node's block is gone; its commit at [high] still bars the low block.
        store.take(1, 0).assert().isGreaterThan(high)
    }

    @Test
    fun `a tail whose cursor is past the lowest open sequence waits for it`() {
        val open = store.take(1, 0)
        store.take(2, 0).let { store.commit(0, it, stream("a", 1), null) }
        store.deliverable(0, cursor = open + 1).assert().isEmpty()
        store.deliverable(0, cursor = 0).assert().isEmpty()
        store.commit(0, open, stream("b", 1), null)
        store.deliverable(0, cursor = 0).map { it.position.sequence }.assert().hasSize(2)
    }
}
