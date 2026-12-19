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

package me.ahoo.wow.runtime.health

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.SnapshotLoadSkippedException
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.snapshot.ReadConsistency
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** Several loads through a placed store's gate ([SkippingSnapshots.loadAll], #8687): gated and recorded as one load. */
class SkippingSnapshotsLoadAllTest {
    private val refs = listOf("a", "b").map { AggregateType("shop", "counter").ref("t", it) }

    @Test
    fun `failed calls should count as failed loads, and once skipped no call reaches the store`(): Unit = runBlocking {
        val calls = AtomicInteger()
        val failing = object : SnapshotStore by InMemorySnapshotStore() {
            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
                calls.incrementAndGet()
                throw IllegalStateException("store down")
            }
        }
        val activity = StoreActivity(StoreActivity.STORE, "mongo")
        val gate = SkippingSnapshots(failing, activity)
        repeat(StoreActivity.LOADS_TO_SKIP) { runCatching { gate.loadAll(refs) } }
        activity.loadsSkipped.assert().isTrue()
        runCatching { gate.loadAll(refs) }.exceptionOrNull().assert()
            .isInstanceOf(SnapshotLoadSkippedException::class.java)
        calls.get().assert().isEqualTo(StoreActivity.LOADS_TO_SKIP)
    }

    @Test
    fun `a call that answers should be the store's answer and end the failures`(): Unit = runBlocking {
        val store = InMemorySnapshotStore()
        val snapshot = SnapshotRecord(refs[0], 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(snapshot)
        val activity = StoreActivity(StoreActivity.STORE, "mongo")
        activity.loadFailed()
        SkippingSnapshots(store, activity).loadAll(refs).assert().isEqualTo(mapOf(refs[0] to snapshot))
        repeat(StoreActivity.LOADS_TO_SKIP - 1) { activity.loadFailed() }
        activity.loadsSkipped.assert().isFalse()
    }

    @Test
    fun `consistency overloads should be gated and forward ReadConsistency to the store`(): Unit = runBlocking {
        val seen = ArrayList<ReadConsistency>()
        val store = InMemorySnapshotStore()
        val snapshot = SnapshotRecord(refs[0], 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(snapshot)
        val recording = object : SnapshotStore by store {
            override suspend fun load(ref: AggregateRef, consistency: ReadConsistency): SnapshotRecord? {
                seen += consistency
                return store.load(ref)
            }

            override suspend fun loadAll(
                refs: Collection<AggregateRef>,
                consistency: ReadConsistency,
            ): Map<AggregateRef, SnapshotRecord> {
                seen += consistency
                return store.loadAll(refs)
            }
        }
        val activity = StoreActivity(StoreActivity.STORE, "urda")
        val gate = SkippingSnapshots(recording, activity)
        gate.load(refs[0], ReadConsistency.BOUNDED_STALE).assert().isEqualTo(snapshot)
        gate.loadAll(refs, ReadConsistency.BOUNDED_STALE).assert().isEqualTo(mapOf(refs[0] to snapshot))
        seen.assert().containsExactly(ReadConsistency.BOUNDED_STALE, ReadConsistency.BOUNDED_STALE)
        repeat(StoreActivity.LOADS_TO_SKIP) { activity.loadFailed() }
        runCatching { gate.load(refs[0], ReadConsistency.BOUNDED_STALE) }.exceptionOrNull().assert()
            .isInstanceOf(SnapshotLoadSkippedException::class.java)
        runCatching { gate.loadAll(refs, ReadConsistency.BOUNDED_STALE) }.exceptionOrNull().assert()
            .isInstanceOf(SnapshotLoadSkippedException::class.java)
        seen.assert().hasSize(2)
    }
}
