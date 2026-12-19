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
import me.ahoo.wow.spi.snapshot.ReadConsistency
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test

/** Several loads across stores ([SnapshotStoreRouter.loadAll], #8687): one call of each store with its own refs. */
class SnapshotStoreRouterLoadAllTest {
    private val counter = AggregateType("shop", "counter")
    private val order = AggregateType("shop", "order")

    private class Recording : SnapshotStore by InMemorySnapshotStore() {
        val calls = ArrayList<List<AggregateRef>>()
        val consistencies = ArrayList<ReadConsistency>()
        private val held = InMemorySnapshotStore()

        suspend fun hold(snapshot: SnapshotRecord) = held.save(snapshot)

        override suspend fun load(ref: AggregateRef, consistency: ReadConsistency): SnapshotRecord? {
            consistencies += consistency
            return held.load(ref)
        }

        override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
            held.loadAll(refs).also { calls += refs.toList() }

        override suspend fun loadAll(
            refs: Collection<AggregateRef>,
            consistency: ReadConsistency,
        ): Map<AggregateRef, SnapshotRecord> {
            consistencies += consistency
            return loadAll(refs)
        }
    }

    private fun snapshot(ref: AggregateRef) = SnapshotRecord(ref, 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)

    @Test
    fun `each store should be called once with its own distinct refs, the answers merged`(): Unit = runBlocking {
        val own = Recording()
        val other = Recording()
        val a = counter.ref("t", "a")
        val b = counter.ref("t", "b")
        val o = order.ref("t", "o")
        own.hold(snapshot(a))
        other.hold(snapshot(o))
        val router = SnapshotStoreRouter(own, mapOf(order to other))
        router.loadAll(listOf(a, o, b, a)).keys.assert().containsExactlyInAnyOrder(a, o)
        own.calls.assert().containsExactly(listOf(a, b))
        other.calls.assert().containsExactly(listOf(o))
    }

    @Test
    fun `consistency overloads should forward ReadConsistency to each target store`(): Unit = runBlocking {
        val own = Recording()
        val other = Recording()
        val a = counter.ref("t", "a")
        val o = order.ref("t", "o")
        own.hold(snapshot(a))
        other.hold(snapshot(o))
        val router = SnapshotStoreRouter(own, mapOf(order to other))
        router.load(o, ReadConsistency.BOUNDED_STALE)?.ref.assert().isEqualTo(o)
        router.loadAll(listOf(a, o), ReadConsistency.BOUNDED_STALE).keys.assert().containsExactlyInAnyOrder(a, o)
        own.consistencies.assert().containsExactly(ReadConsistency.BOUNDED_STALE)
        other.consistencies.assert().containsExactly(ReadConsistency.BOUNDED_STALE, ReadConsistency.BOUNDED_STALE)
    }
}
