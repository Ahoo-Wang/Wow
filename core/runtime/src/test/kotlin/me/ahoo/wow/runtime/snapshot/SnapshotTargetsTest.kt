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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill.BACKFILL
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The snapshot targets of a context (decision D172): placements, primaries, subscriptions and the `snapshot` hop. */
class SnapshotTargetsTest {
    private val order = AggregateType("shop", "order")
    private val cart = AggregateType("shop", "cart")
    private val a = InMemorySnapshotStore()
    private val b = InMemorySnapshotStore()

    private fun snapshot(type: AggregateType, id: String, version: Int = 1) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "f",
        state = "{}",
        firstEventTime = 0,
        lastEventTime = 0,
    )

    @Test
    fun `one store is every type's only target, written by the snapshot subscription`() {
        val targets = SnapshotTargets.single(a)
        targets.default.assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
        targets.placementOf(order).assert().isEqualTo(SnapshotPlacement(SnapshotTargets.DEFAULT_STORE))
        targets.primary.assert().isSameAs(a)
        targets.primaryOf(order).assert().isSameAs(a)
        targets.subscriptionOf(SnapshotTargets.DEFAULT_STORE).assert().isEqualTo(SystemSubscriptions.SNAPSHOT)
        targets.primarySubscriptionOf(order).assert().isEqualTo(SystemSubscriptions.SNAPSHOT)
        targets.querySubscriptionOf(order).assert().isEqualTo(SystemSubscriptions.SNAPSHOT)
        targets.storesOf(listOf(order, cart)).assert()
            .isEqualTo(mapOf(SnapshotTargets.DEFAULT_STORE to setOf(order, cart)))
        targets.storesOf(emptyList()).assert().isEmpty()
    }

    @Test
    fun `each type is kept on its own store and copied to the one its queries read, each store by its subscription`():
        Unit = runBlocking {
        // `a`, the default store, is cart's own and order's copy: one subscription writes both.
        val targets =
            SnapshotTargets("a", mapOf("a" to a, "b" to b), mapOf(order to SnapshotPlacement("b", copy = "a")))
        targets.primaryOf(order).assert().isSameAs(b)
        targets.primaryOf(cart).assert().isSameAs(a)
        targets.subscriptionOf("b").assert().isEqualTo("wow.snapshot:b")
        targets.primarySubscriptionOf(order).assert().isEqualTo("wow.snapshot:b")
        targets.primarySubscriptionOf(cart).assert().isEqualTo("wow.snapshot")
        targets.querySubscriptionOf(order).assert().isEqualTo("wow.snapshot")
        targets.querySubscriptionOf(cart).assert().isEqualTo("wow.snapshot")
        targets.storesOf(listOf(order, cart)).assert().isEqualTo(mapOf("a" to setOf(order, cart), "b" to setOf(order)))
        targets.primary.save(snapshot(order, "o")).written.assert().isTrue()
        b.load(order.ref("tenant", "o")).assert().isNotNull()
        a.load(order.ref("tenant", "o")).assert().isNull()
        val moved = SnapshotTargets("a", mapOf("a" to a, "b" to b), fallback = SnapshotPlacement("b"))
        moved.primaryOf(cart).assert().isSameAs(b)
        moved.storesOf(listOf(cart)).assert().isEqualTo(mapOf("b" to setOf(cart)))
    }

    @Test
    fun `a placement and the targets name stores that exist`() {
        assertThrows<IllegalArgumentException> { SnapshotPlacement(" ") }
        assertThrows<IllegalArgumentException> { SnapshotPlacement("a", copy = "a") }
        assertThrows<IllegalArgumentException> { SnapshotPlacement("a", copy = " ") }
        assertThrows<IllegalArgumentException> { SnapshotPlacement("a", generation = 0) }
        assertThrows<IllegalArgumentException> { SnapshotPlacement("a", copy = "b", copyGeneration = 0) }
        assertThrows<IllegalArgumentException> { SnapshotTargets("x", mapOf("a" to a)) }
        assertThrows<IllegalArgumentException> {
            SnapshotTargets("a", mapOf("a" to a), mapOf(order to SnapshotPlacement("a", copy = "z")))
        }
        SnapshotPlacement("a", copy = "b").let {
            it.targets.assert().containsExactly("a", "b")
            it.query.assert().isEqualTo("b")
        }
        SnapshotPlacement("a").query.assert().isEqualTo("a")
    }

    @Test
    fun `the router hands every operation to the store of the type`(): Unit = runBlocking {
        val router = SnapshotStoreRouter(a, mapOf(order to b))
        SnapshotStoreRouter.of(a, mapOf(order to a)).assert().isSameAs(a)
        val saved = snapshot(order, "o", 2)
        router.save(saved).written.assert().isTrue()
        router.load(saved.ref).assert().isEqualTo(saved)
        router.rebuilds.rewrite(saved.copyWith(state = """{"x":1}"""), saved.tag).assert().isTrue()
        router.rebuilds.markStale(saved.ref).assert().isTrue()
        router.rebuilds.pending(order, 1, limit = 10).map { it.ref }.assert().containsExactly(saved.ref)
        router.rebuilds.prepare(order)
        val initial = SnapshotTable.of(2, rebuilding = false, backfilled = false, fill = BACKFILL)
        router.rebuilds.replace(order, null, initial).assert().isTrue()
        router.rebuilds.table(order).assert().isEqualTo(b.table(order))
        val filled = initial.filled()
        router.rebuilds.replace(order, initial, filled).assert().isTrue()
        val renewed = filled.renewed(3)
        router.rebuilds.replace(order, filled, renewed).assert().isTrue()
        val filledAgain = renewed.filled()
        router.rebuilds.replace(order, renewed, filledAgain).assert().isTrue()
        router.rebuilds.table(order).assert().isEqualTo(filledAgain)
        a.table(order).assert().isNull()
        router.save(snapshot(cart, "c")).written.assert().isTrue()
        a.load(cart.ref("tenant", "c")).assert().isNotNull()
    }

    @Test
    fun `the snapshot hop is the subscription of the type's own store, never its copy's`(): Unit = runBlocking {
        val handled = mutableListOf<String>()
        val runtime = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.PROJECT.takeIf { subscription == "projector" }

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean {
                handled += subscription
                return true
            }
        }
        val targets =
            SnapshotTargets("a", mapOf("a" to a, "b" to b), mapOf(order to SnapshotPlacement("b", copy = "a")))
        val hops = SnapshotHops(runtime, "shop", targets, setOf(order))
        hops.kindOf("shop", SystemSubscriptions.SNAPSHOT).assert().isEqualTo(FunctionKind.SYSTEM)
        hops.kindOf("other", SystemSubscriptions.SNAPSHOT).assert().isNull()
        hops.kindOf("shop", "projector").assert().isEqualTo(FunctionKind.PROJECT)
        SnapshotHops(runtime, "shop", targets, emptySet()).kindOf("shop", SystemSubscriptions.SNAPSHOT)
            .assert().isNull()
        hops.covers(SystemSubscriptions.SNAPSHOT, order).assert().isTrue()
        hops.covers(SystemSubscriptions.SNAPSHOT, cart).assert().isFalse()
        hops.covers(SystemSubscriptions.SNAPSHOT, AggregateType("other", "x")).assert().isFalse()
        hops.covers("projector", cart).assert().isTrue()
        hops.hasHandled(SystemSubscriptions.SNAPSHOT, stream(order)).assert().isTrue()
        hops.hasHandled(SystemSubscriptions.SNAPSHOT, stream(cart)).assert().isTrue()
        hops.hasHandled("projector", stream(order)).assert().isTrue()
        // The store order's queries read is its copy, `a`, written by `wow.snapshot`; cart's queries read its own.
        hops.hasHandled(SystemSubscriptions.QUERYABLE, stream(order)).assert().isTrue()
        hops.hasHandled(SystemSubscriptions.QUERYABLE, stream(cart)).assert().isTrue()
        hops.kindOf("shop", SystemSubscriptions.QUERYABLE).assert().isEqualTo(FunctionKind.SYSTEM)
        hops.covers(SystemSubscriptions.QUERYABLE, order).assert().isTrue()
        handled.assert().containsExactly(
            "wow.snapshot:b",
            SystemSubscriptions.SNAPSHOT,
            "projector",
            SystemSubscriptions.SNAPSHOT,
            SystemSubscriptions.QUERYABLE,
        )
    }

    private fun stream(type: AggregateType) = EventStreamRecord(
        ref = type.ref("tenant", "x"),
        version = 1,
        commandId = "c",
        requestId = "r",
        commandType = "$type.Do",
        commitTime = 0,
        events = listOf(EventRecord("$type.Done", 1, "{}")),
        scope = Scope.NONE,
    )

    private class FakeStore(name: String, override val location: Any) : Store(StoreConfig(name, "fake")) {
        override val durable: Boolean = false
        override suspend fun probe() = Unit
        override fun openCheckpoints() = Opened.of(InMemoryCheckpointStore())
        override fun openLeases() = Opened.of(InMemoryLeaseStore())
        override fun openLedger() = Opened.of(InMemoryFailureLedger())
        override fun openReservations() = Opened.of(InMemoryReservationStore())
        override fun openLog(context: String, partitions: Int) = Opened.of(InMemoryEventLog(partitions))
        override fun openSnapshots(context: String) = Opened.of(InMemorySnapshotStore())
        override fun openTimers(context: String, partitions: Int) = Opened.of(InMemoryTimerStore())
    }

    @Test
    fun `StoreLayout open marks snapshot targets apart only when log and primary snapshot Store locations differ`() {
        val dbA = Any()
        val dbB = Any()
        val logA = FakeStore("log-a", dbA)
        val snapSameLoc = FakeStore("snap-same", dbA)
        val snapApart = FakeStore("snap-apart", dbB)
        val logB = FakeStore("log-b", dbB)
        val stores = mapOf(
            "log-a" to logA,
            "snap-same" to snapSameLoc,
            "snap-apart" to snapApart,
            "log-b" to logB,
        )

        // Same location (even under different store names): NOT apart.
        val sameTargets = StoreLayout("log-a", "snap-same").open("shop", stores, 1).snapshots!!
        sameTargets.isApart(order).assert().isFalse()
        sameTargets.isApart(cart).assert().isFalse()

        // Different locations by default, with per-type override back onto same location.
        val splitTargets = StoreLayout(
            log = "log-a",
            snapshot = "snap-apart",
            logs = mapOf(cart to "log-b"),
        ).open("shop", stores, 1).snapshots!!
        // order: log-a (dbA) vs snap-apart (dbB) -> apart.
        splitTargets.isApart(order).assert().isTrue()
        // cart: log-b (dbB) vs snap-apart (dbB) -> same location, NOT apart.
        splitTargets.isApart(cart).assert().isFalse()
        // withLoads preserves apart classification.
        val gated = splitTargets.withLoads { _, s -> s }
        gated.isApart(order).assert().isTrue()
        gated.isApart(cart).assert().isFalse()
    }

    /** What an access-only rebuild asks of each table: a copy's database is not told, so the log is asked there too. */
    @Test
    fun `a type's own store is apart as the type is, and its copy always`() {
        val memory = InMemorySnapshotStore()
        val targets = SnapshotTargets(
            "own",
            mapOf("own" to memory, "copy" to memory),
            mapOf(order to SnapshotPlacement("own", "copy")),
            apart = { it == cart },
        )
        targets.isApart("own", order).assert().isFalse()
        targets.isApart("copy", order).assert().isTrue()
        targets.isApart("own", cart).assert().isTrue()
    }
}
