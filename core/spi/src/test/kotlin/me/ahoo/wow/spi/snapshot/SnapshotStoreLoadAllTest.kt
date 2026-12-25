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

package me.ahoo.wow.spi.snapshot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import org.junit.jupiter.api.Test

/** A store that says nothing of several loads loads them one by one, each as [SnapshotStore.load] would (#8687). */
class SnapshotStoreLoadAllTest {
    private val type = AggregateType("shop", "counter")

    private class Minimal(private val held: Set<AggregateRef>) : SnapshotStore {
        val asked = ArrayList<AggregateRef>()

        override val rebuilds: SnapshotRebuildStore get() = error("unused")

        override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome = SnapshotSaveOutcome.Written

        override suspend fun load(ref: AggregateRef): SnapshotRecord? = ref.takeIf { it in held }
            ?.let { SnapshotRecord(it, 1, "f", "{}", firstEventTime = 0, lastEventTime = 0) }
            .also { asked += ref }
    }

    @Test
    fun `the default should load each distinct ref once and leave out the ones with no snapshot`(): Unit = runBlocking {
        val a = type.ref("t", "a")
        val b = type.ref("t", "b")
        val absent = type.ref("t", "absent")
        val store = Minimal(setOf(a, b))
        val found = store.loadAll(listOf(a, absent, b, a))
        found.keys.assert().containsExactly(a, b)
        found.getValue(b).ref.assert().isEqualTo(b)
        store.asked.assert().containsExactly(a, absent, b)
        store.loadAll(emptyList()).assert().isEmpty()
    }

    @Test
    fun `consistency overloads should delegate to load and loadAll by default`(): Unit = runBlocking {
        val a = type.ref("t", "a")
        val b = type.ref("t", "b")
        val store = Minimal(setOf(a, b))
        store.load(a, ReadConsistency.LINEARIZABLE)?.ref.assert().isEqualTo(a)
        store.load(b, ReadConsistency.BOUNDED_STALE)?.ref.assert().isEqualTo(b)
        val batch = store.loadAll(listOf(a, b), ReadConsistency.BOUNDED_STALE)
        batch.keys.assert().containsExactly(a, b)
        store.asked.assert().containsExactly(a, b, a, b)
    }
}
