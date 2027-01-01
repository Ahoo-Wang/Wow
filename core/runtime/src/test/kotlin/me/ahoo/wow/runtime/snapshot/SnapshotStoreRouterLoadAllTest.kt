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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Several snapshots at once across stores ([SnapshotStoreRouter]): the port's defaults over the router's own `save` and
 * `load`, each snapshot in its type's store. A rebuild is each store's own, which the router refuses.
 */
class SnapshotStoreRouterLoadAllTest {
    private val order = AggregateType("shop", "order")
    private val a = AggregateType("shop", "counter").ref("t", "a")
    private val b = AggregateType("shop", "counter").ref("t", "b")
    private val o = order.ref("t", "o")

    private class Recording(private val held: SnapshotStore = InMemorySnapshotStore()) : SnapshotStore by held {
        val loaded = ArrayList<AggregateRef>()

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = held.load(ref).also { loaded += ref }
    }

    private val own = Recording()
    private val other = Recording()
    private val router = SnapshotStoreRouter(own, mapOf(order to other))

    private fun snapshot(ref: AggregateRef) = SnapshotRecord(
        ref,
        1,
        "f",
        "{}",
        firstEventTime = 0,
        lastEventTime = 0,
        appendId = "append-1",
    )

    @Test
    fun `each distinct ref should be loaded from its type's store, the answers merged`(): Unit = runBlocking {
        own.save(snapshot(a))
        other.save(snapshot(o))
        router.loadAll(listOf(a, o, b, a)).assert().isEqualTo(mapOf(a to snapshot(a), o to snapshot(o)))
        own.loaded.assert().containsExactly(a, b)
        other.loaded.assert().containsExactly(o)
    }

    @Test
    fun `each snapshot should be saved to its type's store, the outcomes in the order given`(): Unit = runBlocking {
        other.save(snapshot(o))
        router.saveAll(listOf(snapshot(a), snapshot(o), snapshot(b))).map { it.written }
            .assert().containsExactly(true, false, true)
        own.load(a).assert().isEqualTo(snapshot(a))
        own.load(b).assert().isEqualTo(snapshot(b))
        own.load(o).assert().isNull()
        other.load(a).assert().isNull()
    }

    @Test
    fun `rebuilds should be refused, each store running its own`() {
        assertThrows<UnsupportedOperationException> { router.rebuilds }
            .message.assert().contains("each type's own SnapshotStore")
    }
}
