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

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.api.query.dsl.countQuery
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.api.read.aggregate
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.spring.boot.HostQueryFixtures.eventually
import me.ahoo.wow.spring.boot.store.QueriedSnapshotStore
import me.ahoo.wow.spring.boot.store.memoryHostBackends
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * What the snapshot queries of a node of N+1 read of a commit whose snapshot a node of N wrote in a rolling upgrade
 * that adds a field to an event (#10399): a list, a count and an aggregation read the stored row, not the log, so they
 * tell that the table is rebuilding until N+1 rewrote it, and the log's state from then on, with no commit after it.
 */
class IncompleteSnapshotQueriesTest {
    data class Placed(val amount: Int)
    data class Discounted(val amount: Int, val discount: Int = 0)
    data class Place(val amount: Int, val discount: Int = 0)

    class Order {
        var total: Int = 0
    }

    private val older = aggregate<Order>(ORDER.context, ORDER.name) {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.amount)) }
        evolve<Placed>(PLACED) { total += it.amount }
    }
    private val newer = aggregate<Order>(ORDER.context, ORDER.name) {
        initial { Order() }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Discounted(body.amount, body.discount)) }
        evolve<Discounted>(PLACED) { total += it.amount - it.discount }
    }

    private val queries = InMemoryQueryStorage()
    private val snapshots = QueriedSnapshotStore(InMemorySnapshotStore(), queries)
    private val backends = memoryHostBackends(PARTITIONS) { snapshots }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stopNodes(): Unit = runBlocking { nodes.forEach { it.stop() } }

    @Test
    fun `a list, a count and an aggregation should read the log's state once N+1 rebuilt N's snapshot`(): Unit =
        runBlocking {
            val upgraded = snapshottedByN()
            // N's own state of N+1's commit, 10 for the log's 7: what the queries read until the rebuild.
            orders().list(listQuery { }).toList().map { it.state.total }.assert().containsExactlyInAnyOrder(10, 10)

            upgraded.context(ORDER.context).snapshotMaintenance!!.maintain()

            val orders = orders()
            orders.list(listQuery { sort { "state.total".asc() } }).toList().associate { it.ref.id to it.state.total }
                .assert().isEqualTo(mapOf(KEPT to 10, DISCOUNTED to 7))
            orders.list(listQuery { filter { "state.total" lt 10 } }).toList().map { it.ref.id }
                .assert().containsExactly(DISCOUNTED)
            orders.count(countQuery { filter { "state.total" lt 10 } }).count.assert().isEqualTo(1L)
            orders.aggregate<Map<String, Any>>(aggregationQuery { sum("state.total", "sum") }).toList().single()
                .getValue("sum").toString().toDouble().assert().isEqualTo(17.0)
            upgraded.snapshotStatus.rebuilding(ORDER).assert().isFalse()
        }

    @Test
    fun `queries should tell the table is rebuilding while N's snapshot is stored`(): Unit = runBlocking {
        val upgraded = snapshottedByN()
        upgraded.snapshotStatus.rebuilding(ORDER).assert().isTrue()
        snapshots.rebuilds!!.pending(ORDER, 1, limit = 10).map { it.ref.id }.assert().containsExactly(DISCOUNTED)
    }

    /**
     * A service of N that holds an order both versions read alike; N+1 commits one with a discount and is gone, a node
     * of N writes its snapshot, and a node of N+1 is up, its maintenance run by the test alone.
     */
    private suspend fun snapshottedByN(): ServiceNode {
        val before = node("before", older)
        before.gateway.execute(
            ServerCommandRequest(
                context = ORDER.context,
                aggregate = ORDER.name,
                command = "Place",
                body = CommandBody.Value(Place(10)),
                caller = Caller(TENANT),
                aggregateId = KEPT,
                wait = WaitPlan.SNAPSHOT.within(5.seconds),
            ),
        ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // Its table is caught up with the log it met empty, so what is told of it below is the snapshot's.
        before.context(ORDER.context).snapshotMaintenance!!.maintain()
        before.snapshotStatus.rebuilding(ORDER).assert().isFalse()
        before.stop()
        val log = backends.factory.backends(ORDER.context).log
        val discounted = ORDER.ref(TENANT, DISCOUNTED)
        Kernel(log).execute(newer, Command("c-1", "r-1", discounted, Place(10, 3)))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        val between = node("between", older)
        eventually { runBlocking { snapshots.load(discounted)?.version == 1 } }
        between.stop()
        return node("newer", newer)
    }

    /** The orders' snapshot queries of a caller of the tenant, over the storage the snapshot store feeds. */
    private fun orders(): TenantSnapshotQueries<Order> = InProcessQueryApi(
        QueryEngine.Builder(manifest(newer)).snapshots(queries).build(),
        ReadModels(listOf(ReadModels.Model(ORDER, Order::class.java))),
    ).of(Caller.of(tenantId = TENANT)).snapshots<Order>()

    private suspend fun node(name: String, model: AggregateModel<Order>): ServiceNode {
        val node = ServiceNode(
            "shop-service",
            name,
            "$name.internal:9090",
            listOf(model),
            manifest(model),
            backends.factory,
            channel,
            options = fastNodeOptions().copyWith(
                snapshots = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
            ),
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        return node
    }

    private fun manifest(model: AggregateModel<Order>): Manifest {
        val event = listOf(Placed::class.java, Discounted::class.java)
            .firstNotNullOf { type -> runCatching { model.eventType(type) }.getOrNull() }
        return Manifest(
            service = ServiceInfo("shop-service"),
            contexts = listOf(
                ContextManifest(
                    ORDER.context,
                    aggregates = listOf(
                        AggregateManifest(
                            ORDER.name,
                            state = StateManifest(Manifest.schemaRef(Order::class.java.name)),
                            commands = listOf(
                                CommandManifest(
                                    "Place",
                                    schema = Manifest.schemaRef(Place::class.java.name),
                                    creation = Creation.ALLOWED,
                                ),
                            ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(ORDER.context, ORDER.name, it) },
                            events = listOf(
                                EventManifest("OrderPlaced", schema = Manifest.schemaRef(event.type.name)),
                            ),
                            snapshot = SnapshotManifest(stateRevision = model.stateRevision),
                            queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                Order::class.java.name to mapOf(
                    "type" to "object",
                    "properties" to mapOf("total" to mapOf("type" to "integer")),
                ),
            ),
        )
    }

    private companion object {
        val ORDER = AggregateType("shop", "order")
        const val PLACED = "shop.order.OrderPlaced"
        const val TENANT = "t"
        const val PARTITIONS = 2
        const val KEPT = "o-kept"
        const val DISCOUNTED = "o-discounted"
    }
}
