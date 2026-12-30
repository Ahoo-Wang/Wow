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
 * The cache-miss loads of several snapshots ([TolerantSnapshots.loadAll], #8687): the port's default over
 * [TolerantSnapshots.load], so each distinct ref is loaded under the load's own timeout, and one that times out, fails
 * or is skipped is no snapshot, counted as a load of that ref alone is. The store's own `loadAll` is never called, which
 * would go past all of them.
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

    /** A store whose single loads answer as [answer] does, and whose own `loadAll` no tolerant load may reach. */
    private fun loading(
        backing: SnapshotStore = InMemorySnapshotStore(),
        answer: suspend (AggregateRef) -> SnapshotRecord?,
    ) = object : SnapshotStore by backing {
        override suspend fun load(ref: AggregateRef): SnapshotRecord? = answer(ref)

        override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
            throw AssertionError("The store's loadAll goes past the tolerant load.")
    }

    @Test
    fun `loads with no answer within the timeout should be no snapshots, each distinct ref timed out on its own`() =
        runTest {
            tolerant(loading { awaitCancellation() }).loadAll(refs).assert().isEmpty()
            currentTime.assert().isEqualTo(4_000L)
            fallbacks.map { it.reason }.assert().containsExactly(TIMED_OUT, TIMED_OUT)
        }

    @Test
    fun `loads that fail should be no snapshots, each distinct ref counted as failed`() = runTest {
        tolerant(loading { throw IllegalStateException("store down") }).loadAll(refs).assert().isEmpty()
        fallbacks.map { it.reason }.assert().containsExactly(FAILED, FAILED)
    }

    @Test
    fun `loads the store's gate skipped should be no snapshots at once, each distinct ref counted as skipped`() =
        runTest {
            tolerant(loading { throw SnapshotLoadSkippedException("the store does not answer lately") }).loadAll(refs)
                .assert().isEmpty()
            currentTime.assert().isZero()
            fallbacks.map { it.reason }.assert().containsExactly(SKIPPED, SKIPPED)
        }

    @Test
    fun `loads that answer should be the store's answers, nothing counted, one that fails left out alone`() = runTest {
        val store = InMemorySnapshotStore()
        val snapshot = SnapshotRecord(refs[0], 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        store.save(snapshot)
        tolerant(loading(store, store::load)).loadAll(refs).assert().isEqualTo(mapOf(refs[0] to snapshot))
        fallbacks.assert().isEmpty()

        val partly = loading(store) { ref -> if (ref == refs[1]) error("store down") else store.load(ref) }
        tolerant(partly).loadAll(refs).assert().isEqualTo(mapOf(refs[0] to snapshot))
        fallbacks.map { it.reason }.assert().containsExactly(FAILED)
    }

    @Test
    fun `saves and rebuilds should be the store's own`() = runTest {
        val store = InMemorySnapshotStore()
        val tolerant = tolerant(store)
        val snapshot = SnapshotRecord(refs[0], 1, "f", "{}", firstEventTime = 0, lastEventTime = 0)
        tolerant.save(snapshot)
        store.load(refs[0]).assert().isEqualTo(snapshot)
        (tolerant.rebuilds === store.rebuilds).assert().isTrue()
    }
}
