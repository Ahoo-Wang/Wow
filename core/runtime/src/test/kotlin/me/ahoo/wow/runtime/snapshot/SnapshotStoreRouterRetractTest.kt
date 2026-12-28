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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/** Routing of [SnapshotStoreRouter.rebuilds] `retract` and `committedAfter` to each type's store (L95). */
class SnapshotStoreRouterRetractTest {
    private val counter = AggregateType("shop", "counter")
    private val order = AggregateType("shop", "order")

    private fun snapshot(type: AggregateType, id: String, version: Int, lastEventTime: Long) = SnapshotRecord(
        ref = type.ref("t", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = lastEventTime,
        epoch = 1,
    )

    @Test
    fun `retract and committedAfter route to each aggregate type's own store`(): Unit = runBlocking {
        val defaultStore = InMemorySnapshotStore()
        val orderStore = InMemorySnapshotStore()
        val router = SnapshotStoreRouter(defaultStore, mapOf(order to orderStore))

        val cAhead = snapshot(counter, "c1", version = 5, lastEventTime = 6_000L)
        val oAhead = snapshot(order, "o1", version = 7, lastEventTime = 7_000L)
        router.save(cAhead)
        router.save(oAhead)

        router.rebuilds.committedAfter(counter, 5_000L, limit = 10).assert().containsExactly(cAhead.ref)
        router.rebuilds.committedAfter(order, 5_000L, limit = 10).assert().containsExactly(oAhead.ref)
        orderStore.rebuilds.committedAfter(counter, 5_000L, limit = 10).assert().isEmpty()
        defaultStore.rebuilds.committedAfter(order, 5_000L, limit = 10).assert().isEmpty()

        router.rebuilds.markStale(cAhead.ref).assert().isTrue()
        router.rebuilds.markStale(oAhead.ref).assert().isTrue()
        val cTag = checkNotNull(router.load(cAhead.ref)).tag
        val oTag = checkNotNull(router.load(oAhead.ref)).tag

        val cLower = snapshot(counter, "c1", version = 3, lastEventTime = 3_000L)
        router.rebuilds.retract(cAhead.ref, cTag, cLower).assert().isTrue()
        defaultStore.load(cAhead.ref).assert().isEqualTo(cLower.copyWith(staleVersion = 3))

        router.rebuilds.retract(oAhead.ref, oTag, null).assert().isTrue()
        orderStore.load(oAhead.ref).assert().isNull()
    }
}
