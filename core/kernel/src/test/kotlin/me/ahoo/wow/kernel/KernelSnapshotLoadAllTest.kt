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

package me.ahoo.wow.kernel

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.StoreFellBack.Reason.FAILED
import me.ahoo.wow.spi.observation.ObservedEvent.StoreFellBack.Reason.SKIPPED
import me.ahoo.wow.spi.observation.ObservedEvent.StoreFellBack.Reason.TIMED_OUT
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The cache-miss loads of several snapshots ([TolerantSnapshots.loadAll], #8687): one call under the load's timeout; a
 * call that times out, fails or is skipped is no snapshot for each ref, counted for each as its own load would be.
 */
class KernelSnapshotLoadAllTest {
    private val refs = listOf("a", "b", "a").map { cartModel.type.ref("tenant", it) }
    private val fallbacks = ArrayList<ObservedEvent.StoreFellBack>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is ObservedEvent.StoreFellBack) fallbacks += event
        }
    }

    private fun tolerant(store: SnapshotStore): SnapshotStore =
        Kernel(
            InMemoryEventLog(),
            EventCodec(),
            snapshots = store,
            observer = observer,
            options = KernelOptions(snapshotLoadTimeout = 2.seconds),
        ).tolerant(store) { null }

    private fun throwing(failure: Exception) = object : SnapshotStore by InMemorySnapshotStore() {
        override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> = throw failure
    }

    @Test
    fun `a call with no answer within the timeout should be no snapshots, each ref counted as timed out`() = runTest {
        val hanging = object : SnapshotStore by InMemorySnapshotStore() {
            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
                awaitCancellation()
        }
        tolerant(hanging).loadAll(refs).assert().isEmpty()
        currentTime.assert().isEqualTo(2_000L)
        fallbacks.map { it.reason }.assert().containsExactly(TIMED_OUT, TIMED_OUT)
    }

    @Test
    fun `a call that fails should be no snapshots, each ref counted as failed`() = runTest {
        tolerant(throwing(IllegalStateException("store down"))).loadAll(refs).assert().isEmpty()
        fallbacks.map { it.reason }.assert().containsExactly(FAILED, FAILED)
    }

    @Test
    fun `a call the store's gate skipped should be no snapshots at once, each ref counted as skipped`() = runTest {
        tolerant(throwing(SnapshotLoadSkippedException("the store does not answer lately"))).loadAll(refs)
            .assert().isEmpty()
        currentTime.assert().isZero()
        fallbacks.map { it.reason }.assert().containsExactly(SKIPPED, SKIPPED)
    }

    @Test
    fun `a call that answers should be the store's answer, nothing counted`() = runTest {
        val store = InMemorySnapshotStore()
        val snapshot = SnapshotRecord(refs[0], 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(snapshot)
        tolerant(store).loadAll(refs).assert().isEqualTo(mapOf(refs[0] to snapshot))
        fallbacks.assert().isEmpty()
    }
}
