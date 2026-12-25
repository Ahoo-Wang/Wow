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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A node whose log is long and whose new projection starts at an instant (#10654): the search for that instant reads
 * the partition from its first entry, beside the partition's other work. The node starts, takes commands and runs its
 * other subscriptions meanwhile, the searching one never reads as caught up, and a node stopped in the middle saved
 * nothing of it.
 */
class InstantStartActivationTest {
    private val memory = InMemoryEventLog(PARTITIONS)

    /** Once complete, the log's tail gives its entries at once. */
    private val fast = CompletableDeferred<Unit>()

    /** Its tail takes a while over each entry, as a store does over a long log. */
    private val log = object : EventLog by memory {
        override fun tail(partition: Int, after: Long?): Flow<LogEntry> =
            memory.tail(partition, after).onEach { withTimeoutOrNull(PER_ENTRY) { fast.await() } }
    }
    private val checkpoints = InMemoryCheckpointStore()
    private val leases = InMemoryLeaseStore()
    private val ledger = InMemoryFailureLedger()
    private val snapshots = SnapshotTargets.single(InMemorySnapshotStore())
    private val reservations = InMemoryReservationStore()
    private val backends = BackendFactory {
        ContextBackends(log, checkpoints, leases, ledger, snapshots, reservations = reservations)
    }

    /** What each projection handled, as `id@version`. */
    private val live = CopyOnWriteArrayList<String>()
    private val audited = CopyOnWriteArrayList<String>()

    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    private fun node(name: String): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastNodeOptions().let {
            it.copyWith(
                subscription = it.subscription.copyWith(
                    starts = mapOf(
                        SubscriptionId(SHOP, LIVE) to SubscriptionStart.End,
                        SubscriptionId(SHOP, AUDIT) to SubscriptionStart.At(Instant.ofEpochMilli(FROM * 1_000L)),
                    ),
                ),
            )
        },
        subscriptions = SubscriptionBindings(
            mapOf(
                SHOP to listOf(
                    ProcessorBinding.project("CartView", "onEvent", CartState::class.java) { event, _ ->
                        live += "${event.ref.id}@${event.version}"
                    },
                    ProcessorBinding.project("CartAudit", "onEvent", CartState::class.java) { event, _ ->
                        audited += "${event.ref.id}@${event.version}"
                    },
                ),
            ),
        ),
    ).also { nodes += it }

    @AfterEach
    fun stop(): Unit = runBlocking {
        fast.complete(Unit)
        nodes.forEach { it.stop() }
    }

    /** Appends [HISTORY] carts, the n-th (from 1) written at n seconds. */
    private suspend fun history() = (1..HISTORY).forEach { n ->
        val stream = EventStreamRecord(
            CART.ref(TENANT, "c-$n"),
            1,
            "h-$n",
            "h-$n",
            "shop.cart.AddItems",
            n * 1_000L,
            listOf(EventRecord("shop.cart.ItemsAdded", 1, """{"items":["i"]}""")),
            Scope.NONE,
        )
        memory.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private suspend fun ServiceNode.add(cart: String) = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "cart",
            command = "AddItems",
            body = CommandBody.of("""{"items":["i"]}"""),
            caller = Caller(TENANT),
            aggregateId = cart,
            wait = WaitPlan.COMMITTED,
        ),
    ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

    private suspend fun saved(subscription: String): Long? =
        checkpoints.list(nodes.last().context(SHOP).subscriptions.group, subscription).singleOrNull()?.position

    /** The entries a sample shows [subscription] has yet to handle, and the share of them it has. */
    private suspend fun ServiceNode.remaining(subscription: String): Pair<Long, Double> {
        val runtime = context(SHOP).subscriptions
        val sample = NodeSampler(this).sample()
        val position = runtime.positions().single { it.subscription == subscription }
        val left = checkNotNull(sample.remaining(runtime.shown(), position))
        return left.end - left.start to if (left.end == 0L) 1.0 else left.start.toDouble() / left.end
    }

    @Test
    fun `a node starts, takes commands and runs its other subscriptions while one searches for the instant it starts at`():
        Unit = runBlocking {
        history()
        val node = node("node-1")

        withTimeout(BOUND) {
            node.start()
            node.add("new")
            eventually { "new@1" in live }
        }

        live.assert().containsExactly("new@1")
        // Still searching: it handled nothing, saved nothing, and does not read as caught up.
        audited.assert().isEmpty()
        saved(LIVE).assert().isNotNull()
        saved(AUDIT).assert().isNull()
        val (backlog, progress) = node.remaining(AUDIT)
        backlog.assert().isGreaterThan(0L)
        progress.assert().isLessThan(1.0)

        fast.complete(Unit)
        val expected = (FROM..HISTORY).map { "c-$it@1" } + "new@1"
        eventually { audited.size == expected.size }
        audited.assert().containsExactlyInAnyOrder(*expected.toTypedArray())
        eventually { node.remaining(AUDIT) == 0L to 1.0 }
        eventually { saved(AUDIT) == HISTORY + 1L }
    }

    @Test
    fun `a node stopped in the middle of the search saved nothing, and the next handles no entry before the instant`():
        Unit = runBlocking {
        history()
        val first = node("node-1")
        withTimeout(BOUND) {
            first.start()
            first.add("new")
            eventually { "new@1" in live }
            first.stop()
        }
        saved(AUDIT).assert().isNull()
        audited.assert().isEmpty()

        fast.complete(Unit)
        node("node-2").start()

        val expected = (FROM..HISTORY).map { "c-$it@1" } + "new@1"
        eventually { audited.size >= expected.size }
        audited.assert().containsExactlyInAnyOrder(*expected.toTypedArray())
    }

    private companion object {
        const val PARTITIONS = 1
        const val LIVE = "CartView.onEvent"
        const val AUDIT = "CartAudit.onEvent"
        const val HISTORY = 400

        /** The second the audit starts at: its first entry is the history's [FROM]th. */
        const val FROM = 391

        /** The search reads [FROM] entries, 9.8 s in all: past [BOUND], which is generous for a loaded machine. */
        val PER_ENTRY = 25.milliseconds
        val BOUND = 5.seconds
    }
}
