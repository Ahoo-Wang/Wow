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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.LogGroupsTest.Close
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.CONTEXT
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.INVOICE
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.ORDER
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.PARTITIONS
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.SERVICE
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.TENANT
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.invoiceModel
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.manifest
import me.ahoo.wow.runtime.node.LogGroupsTest.Companion.orderModel
import me.ahoo.wow.runtime.node.LogGroupsTest.Issue
import me.ahoo.wow.runtime.node.LogGroupsTest.MemoryStore
import me.ahoo.wow.runtime.node.LogGroupsTest.Place
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A log group's store renamed, or the context's default store swapped, over the same databases (#11118): a store's name
 * is configuration, not part of where a group keeps its checkpoints, so its subscriptions read on from where they were
 * and neither skip what they had not handled nor handle again what they had.
 */
class RenamedStoreTest {
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()
    private val orders = MemoryStore()
    private val invoices = MemoryStore()
    private val leases = InMemoryLeaseStore()
    private val snapshots = InMemorySnapshotStore()
    private val projected = CopyOnWriteArrayList<String>()
    private val reacted = CopyOnWriteArrayList<String>()

    @AfterEach
    fun stop(): Unit = runBlocking {
        nodes.forEach { it.stop() }
    }

    /** The orders on the default store, named [default]; the invoices on a store of their own, named [invoice]. */
    private fun placed(default: String = ORDERS_STORE, invoice: String = INVOICES_STORE) = BackendFactory {
        backendsOf(
            orders,
            default,
            LogGroupBackends(
                invoice,
                setOf(INVOICE),
                invoices.log,
                invoices.checkpoints,
                invoices.ledger,
                invoices.timers,
                invoices.reservations
            )
        )
    }

    /** The default store swapped: the invoices' store is the default one now, the orders on a store of their own. */
    private fun swapped() = BackendFactory {
        backendsOf(
            invoices,
            INVOICES_STORE,
            LogGroupBackends(
                ORDERS_STORE,
                setOf(ORDER),
                orders.log,
                orders.checkpoints,
                orders.ledger,
                orders.timers,
                orders.reservations
            )
        )
    }

    private fun backendsOf(default: MemoryStore, store: String, group: LogGroupBackends) = ContextBackends(
        log = default.log,
        checkpoints = default.checkpoints,
        leases = leases,
        ledger = default.ledger,
        snapshots = SnapshotTargets.single(snapshots),
        reservations = default.reservations,
        timers = default.timers,
        store = store,
        groups = listOf(group),
    )

    /** A node over [backends], with a projection from the beginning and, with [reactor], a reactor from the end. */
    private fun node(name: String, backends: BackendFactory, reactor: Boolean = true): ServiceNode = ServiceNode(
        SERVICE,
        name,
        "$name.internal:9090",
        listOf(orderModel(), invoiceModel()),
        manifest(),
        backends,
        channel,
        options = fastNodeOptions(),
        subscriptions = SubscriptionFactory { context ->
            listOfNotNull(
                Subscription(PROJECTOR, SubscriptionFilter(context.context)) { projected += keyOf(it) },
                Subscription(REACTOR, SubscriptionFilter(context.context), startFrom = StartFrom.END) {
                    reacted += keyOf(it)
                }.takeIf { reactor },
            )
        },
    ).also {
        nodes += it
        channel.bind(it.address, it.forwardHandler)
    }

    private suspend fun ServiceNode.send(ref: AggregateRef, body: Any) {
        val context = context(CONTEXT)
        val requestId = "${ref.id}-${body.javaClass.simpleName}"
        context.coordinator.execute(
            context.models.first { it.type == ref.type },
            Command(requestId, requestId, ref, body, wait = WaitPlan.COMMITTED),
        ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    /** Handles the invoice's first version with both subscriptions, then commits its second while no reactor runs. */
    private suspend fun leaveUnreacted() {
        val first = node("node-1", placed()).also { it.start() }
        first.send(INVOICE_1, Issue(delayMillis = 60_000))
        eventually { "invoice:i-1@1" in reacted && "invoice:i-1@1" in projected }
        first.stop()
        val writer = node("writer", placed(), reactor = false).also { it.start() }
        writer.send(INVOICE_1, Close())
        eventually { "invoice:i-1@2" in projected }
        writer.stop()
    }

    @Test
    fun `a reactor handles what was left unhandled before its store was renamed`(): Unit = runBlocking {
        leaveUnreacted()
        node("node-2", placed(invoice = RENAMED)).start()
        eventually { "invoice:i-1@2" in reacted }
        reacted.count { it == "invoice:i-1@1" }.assert().isEqualTo(1)
    }

    @Test
    fun `a projection does not handle again what it handled before its store was renamed`(): Unit = runBlocking {
        val first = node("node-1", placed()).also { it.start() }
        first.send(INVOICE_1, Issue(delayMillis = 60_000))
        eventually { "invoice:i-1@1" in projected }
        first.stop()
        val renamed = node("node-2", placed(invoice = RENAMED)).also { it.start() }
        renamed.send(INVOICE_1, Close())
        eventually { "invoice:i-1@2" in projected }
        projected.count { it == "invoice:i-1@1" }.assert().isEqualTo(1)
    }

    @Test
    fun `swapping the default store keeps both groups' positions`(): Unit = runBlocking {
        val first = node("node-1", placed()).also { it.start() }
        first.send(ORDER_1, Place(delayMillis = 60_000))
        first.send(INVOICE_1, Issue(delayMillis = 60_000))
        eventually { projected.containsAll(listOf("order:o-1@1", "invoice:i-1@1")) }
        first.stop()
        val swapped = node("node-2", swapped()).also { it.start() }
        swapped.send(ORDER_1, Close())
        swapped.send(INVOICE_1, Close())
        eventually { projected.containsAll(listOf("order:o-1@2", "invoice:i-1@2")) }
        projected.count { it == "order:o-1@1" }.assert().isEqualTo(1)
        projected.count { it == "invoice:i-1@1" }.assert().isEqualTo(1)
    }

    @Test
    fun `a standby keeps the positions when activated under the new name`(): Unit = runBlocking {
        leaveUnreacted()
        val standby = node("node-2", placed(invoice = RENAMED))
        standby.start(standby = true)
        standby.activate("operator", "cut-over")
        eventually { "invoice:i-1@2" in reacted }
        projected.count { it == "invoice:i-1@1" }.assert().isEqualTo(1)
    }

    @Test
    fun `a rolling rename hands a partition over at its saved position`(): Unit = runBlocking {
        val old = node("node-1", placed()).also { it.start() }
        old.send(INVOICE_1, Issue(delayMillis = 60_000))
        eventually { "invoice:i-1@1" in projected }
        val renamed = node("node-2", placed(invoice = RENAMED)).also { it.start() }
        old.stop()
        eventually { renamed.context(CONTEXT).ownership.owned.size == PARTITIONS }
        renamed.send(INVOICE_1, Close())
        eventually { "invoice:i-1@2" in projected }
        projected.count { it == "invoice:i-1@1" }.assert().isEqualTo(1)
    }

    @Test
    fun `a log group on a store of its own refuses another service's checkpoints of its context there`(): Unit =
        runBlocking {
            invoices.checkpoints.saveAll(
                CheckpointGroup.of(LeaseGroup.of(ANOTHER_SERVICE, CONTEXT)),
                listOf(Checkpoint.of(PROJECTOR, 0, 1)),
            )
            val node = node("node-1", placed())
            assertThrows<IllegalStateException> { node.start() }.message.assert().contains(ANOTHER_SERVICE)
                // The group as the views show it, and the one its rows are kept under.
                .contains("$SERVICE/$CONTEXT#$INVOICES_STORE (stored as $SERVICE/$CONTEXT)")
                .contains("those of group $CONTEXT under another service's name")
        }

    private companion object {
        const val ORDERS_STORE = "orders-store"
        const val INVOICES_STORE = "invoices-store"
        const val RENAMED = "billing-store"
        const val PROJECTOR = "Projector.onEvent"
        const val REACTOR = "Reactor.onEvent"
        const val ANOTHER_SERVICE = "another-service"
        val ORDER_1: AggregateRef = ORDER.ref(TENANT, "o-1")
        val INVOICE_1: AggregateRef = INVOICE.ref(TENANT, "i-1")

        fun keyOf(entry: SubscribedEntry): String =
            "${entry.stream.ref.type.name}:${entry.stream.ref.id}@${entry.stream.version}"
    }
}
