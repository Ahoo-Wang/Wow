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

package me.ahoo.wow.runtime.binding

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * An operator's skip of what an access walk parked, acted on at once, names the parking it discards (#7422, as #7421
 * for a subscription). The walk may read the aggregate and resolve that parking, then fail on it again and park it
 * anew, between the check of that time, as `locate` reads the entry, and the resolve: the skip then discards a parking
 * nobody looked at. It must answer STALE and leave the aggregate parked.
 */
class MaintenanceSkipStaleTest {
    private val ref = CART.ref(TENANT, "c-1")
    private val walk = SubscriptionId(SHOP, MaintenanceSkips.ACCESS_WALK)
    private val ledger = InMemoryFailureLedger()

    /** Marks the operator's skip's coroutine: the read the gate holds is its own, never a scan's. */
    private class OperatorSkip : AbstractCoroutineContextElement(OperatorSkip) {
        companion object Key : CoroutineContext.Key<OperatorSkip>
    }

    /** Once set, the skip's next read of [ref]'s walk entry is held at [readHeld] until [proceed]: `locate`'s. */
    private val armed = AtomicBoolean(false)
    private val readHeld = CompletableDeferred<Unit>()
    private val proceed = CompletableDeferred<Unit>()

    /** Once set, the next fenced resolve of [ref]'s walk entry runs [beforeResolve] before deleting. */
    @Volatile
    private var beforeResolve: (suspend () -> Unit)? = null

    private val gated = object : FailureLedger by ledger {
        override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
            row(subscription, ref)?.takeIf { it.parked }

        override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
            val found = ledger.row(subscription, ref)
            val ours = subscription == walk && ref == this@MaintenanceSkipStaleTest.ref
            val skips = currentCoroutineContext()[OperatorSkip] != null
            if (ours && skips && armed.compareAndSet(true, false)) {
                readHeld.complete(Unit)
                proceed.await()
            }
            return found
        }

        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
            val isTargetDelete = before != null && after == null && before.subscription == walk
            if (isTargetDelete && before.ref == this@MaintenanceSkipStaleTest.ref) {
                beforeResolve?.let { hook ->
                    beforeResolve = null
                    hook()
                }
            }
            return ledger.replace(before, after)
        }
    }

    /** The in-memory stores of every context, the shop's failure ledger [gated]. */
    private val backends = object : BackendFactory {
        val opened = ConcurrentHashMap<String, ContextBackends>()

        override fun backends(context: String): ContextBackends = opened.computeIfAbsent(context) {
            ContextBackends(
                log = InMemoryEventLog(PARTITIONS),
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = if (context == SHOP) gated else InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                reservations = InMemoryReservationStore(),
            )
        }
    }

    private val node = ServiceNode(
        SHOP_SERVICE,
        "node-1",
        "node-1.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions(),
    )

    @AfterEach
    fun stop(): Unit = runBlocking { node.stop() }

    /** Parks [ref] under the walk at [at], as the walk does when it cannot read it. */
    private suspend fun parked(at: Long): ParkedAggregate {
        val entry = ParkedAggregate.of(walk, ref, Partitioner.partitionOf(ref, PARTITIONS), 1, "skipped", at)
        ParkedAggregates(ledger).park(entry).changed.assert().isTrue()
        return entry
    }

    private suspend fun resolveStanding() {
        ledger.parked(walk, ref)?.let { ParkedAggregates(ledger).resolve(it.token) }
    }

    @Test
    fun `a skip of a parking the walk resolved and parked again since is stale and resolves nothing`(): Unit =
        runBlocking {
            node.start()
            val f1 = parked(at = 1L)

            // The operator's skip of F1, held once `locate` has read the entry.
            armed.set(true)
            val skipping = async(OperatorSkip()) { node.parked.skip(walk, ref, f1.parkingId) }
            withTimeout(10.seconds) { readHeld.await() }

            // Meanwhile the walk reads the aggregate, which resolves F1, then fails on it again and parks it at F2.
            resolveStanding()
            val f2 = parked(at = 2L)

            proceed.complete(Unit)
            skipping.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
            // The parking at F2 stands, for the operator to read and skip.
            ledger.parked(walk, ref)!!.failedAt.assert().isEqualTo(2L)
            node.parked.skip(walk, ref, f2.parkingId).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
            (ledger.parked(walk, ref) != null).assert().isFalse()
        }

    @Test
    fun `a skip of a parking the walk resolved since, nothing parked again, finds nothing to skip`(): Unit =
        runBlocking {
            node.start()
            val f1 = parked(at = 1L)

            armed.set(true)
            val skipping = async(OperatorSkip()) { node.parked.skip(walk, ref, f1.parkingId) }
            withTimeout(10.seconds) { readHeld.await() }
            // Meanwhile the walk reads the aggregate, which resolves F1.
            resolveStanding()

            proceed.complete(Unit)
            skipping.await().assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
            (ledger.parked(walk, ref) != null).assert().isFalse()
        }

    @Test
    fun `a skip whose conditional resolve races a repark leaves the new parking standing (#8949)`(): Unit =
        runBlocking {
            node.start()
            val f1 = parked(at = 1L)
            beforeResolve = {
                resolveStanding()
                parked(at = 2L)
            }

            node.parked.skip(walk, ref, f1.parkingId).assert().isEqualTo(ParkedOps.Outcome.STALE)
            ledger.parked(walk, ref)!!.failedAt.assert().isEqualTo(2L)
        }

    @Test
    fun `a fenced maintenance retry is stale when replaced before running and keeps a new parking arriving during it (#8996)`():
        Unit = runBlocking {
        node.start()
        val f1 = parked(at = 1L)

        // Replaced between locate and MaintenanceSkips.retry: STALE.
        armed.set(true)
        val retrying = async(OperatorSkip()) { node.parked.retry(walk, ref, f1.parkingId) }
        withTimeout(10.seconds) { readHeld.await() }
        resolveStanding()
        val f2 = parked(at = 2L)
        proceed.complete(Unit)
        retrying.await().assert().isEqualTo(ParkedOps.Outcome.STALE)
        ledger.parked(walk, ref)!!.failedAt.assert().isEqualTo(2L)

        // Replaced while work runs, right before resolve: PARKED, leaving F3 standing.
        beforeResolve = {
            resolveStanding()
            parked(at = 3L)
        }
        node.parked.retry(walk, ref, f2.parkingId).assert().isEqualTo(ParkedOps.Outcome.PARKED)
        val f3 = ledger.parked(walk, ref)!!
        f3.failedAt.assert().isEqualTo(3L)

        // Resolved right before resolve, nothing parked after: NOT_PARKED.
        beforeResolve = {
            resolveStanding()
        }
        node.parked.retry(walk, ref, f3.parkingId).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        (ledger.parked(walk, ref) != null).assert().isFalse()
    }

    @Test
    fun `a fenced maintenance retry whose parking resolves between locate and retry answers NOT_PARKED (#8996)`():
        Unit = runBlocking {
        node.start()
        val f1 = parked(at = 1L)

        armed.set(true)
        val retrying = async(OperatorSkip()) { node.parked.retry(walk, ref, f1.parkingId) }
        withTimeout(10.seconds) { readHeld.await() }
        resolveStanding()
        proceed.complete(Unit)

        retrying.await().assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        (ledger.parked(walk, ref) != null).assert().isFalse()
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
