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

package me.ahoo.wow.runtime.matrix

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LIFECYCLE_BODIES
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.eventually
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Version N's event. */
data class PlacedN(val amount: Int)

/** Version N+1's: an optional field with a default, at the same revision ("needs nothing"). */
data class PlacedN1(val amount: Int, val discount: Int = 0)

data class LookedAt(val total: Int)

data class PlaceOrder(val amount: Int, val discount: Int = 0)

/** Decides on the state it sees, and commits what it saw. */
data class LookAt(val by: String)

/** The same state in both versions. */
class OrderTotal {
    var total: Int = 0
}

/**
 * A rolling upgrade that adds an optional field to an event (principle 10): a node of version N takes over a partition
 * of version N+1 and writes the snapshot of a commit whose field it does not know. The nodes of N+1 decide on what the
 * log says, not on that snapshot.
 */
class OlderSnapshotOfNewerCommitTest {
    private val backends = object : BackendFactory {
        val opened = ConcurrentHashMap<String, ContextBackends>()

        override fun backends(context: String): ContextBackends = opened.computeIfAbsent(context) {
            ContextBackends(
                log = InMemoryEventLog(2),
                checkpoints = InMemoryCheckpointStore(),
                leases = InMemoryLeaseStore(),
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                reservations = InMemoryReservationStore(),
            )
        }
    }
    private val channel = LoopbackClusterChannel()
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    /** N+1 commits, N snapshots, N+1 loads. */
    @Test
    fun `N+1 decides on its own commit after N snapshotted it`() = scenario(revisionOfN1 = 1, through = Version.N)

    /** Control 1: the same steps, only the node between is of N+1. */
    @Test
    fun `control - N+1 decides on its own commit after N+1 snapshotted it`() =
        scenario(revisionOfN1 = 1, through = Version.N1)

    /** Control 2: the same steps, only stateRevision is raised in N+1. */
    @Test
    fun `control - a raised stateRevision refuses the snapshot of N`() = scenario(revisionOfN1 = 2, through = Version.N)

    /** Control 3: the same steps, no node in between. */
    @Test
    fun `control - N+1 decides on its own commit with no snapshot`() = scenario(revisionOfN1 = 1, through = null)

    /**
     * No command comes after N's snapshot, so nothing but the rebuild corrects the stored state: the one a list, a count
     * and an aggregation read, and the cache of a state view loads.
     */
    @Test
    fun `N+1 rewrites the snapshot N wrote of its commit, with no commit after it`(): Unit = runBlocking {
        try {
            val ref = ORDER.ref(TENANT, "o-1")
            servedByNBefore()
            Kernel(log()).execute(model(Version.N1, 1), Command("c-1", "r-1", ref, PlaceOrder(10, 3)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            val between = node("between", Version.N, 1, MAINTAINED_BY_HAND)
            eventually { snapshots().load(ref)?.version == 1 }
            // The older node's own rounds leave it to the newer one.
            between.maintain()
            between.stop()
            snapshots().load(ref)!!.state.assert().isEqualTo("""{"total":10}""")

            node("newer", Version.N1, 1, MAINTAINED_BY_HAND).maintain()

            snapshots().load(ref)!!.state.assert().isEqualTo("""{"total":7}""")
            val rebuilds = snapshots().rebuilds!!
            rebuilds.pending(ORDER, 1, limit = 10).assert().isEmpty()
            rebuilds.table(ORDER)!!.rebuilding.assert().isFalse()
        } finally {
            nodes.forEach { it.stop() }
        }
    }

    private suspend fun ServiceNode.maintain() = context(ORDER.context).snapshotMaintenance!!.maintain()

    private fun scenario(revisionOfN1: Int, through: Version?) = runBlocking {
        try {
            val ref = ORDER.ref(TENANT, "o-1")
            servedByNBefore()
            // A node of N+1 commits and is gone before its snapshot is written.
            Kernel(log()).execute(model(Version.N1, revisionOfN1), Command("c-1", "r-1", ref, PlaceOrder(10, 3)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            if (through != null) {
                val between = node("between", through, if (through == Version.N) 1 else revisionOfN1)
                eventually { snapshots().load(ref)?.version == 1 }
                between.stop()
            }
            val newer = node("newer", Version.N1, revisionOfN1)
            execute(newer, ref, LookAt("later"), WaitPlan.SNAPSHOT.within(5.seconds))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            looked(ref).assert().isEqualTo(7)
            snapshots().load(ref)!!.state.assert().isEqualTo("""{"total":7}""")
        } finally {
            nodes.forEach { it.stop() }
        }
        Unit
    }

    /**
     * The service as it ran before the upgrade: a node of N made the store and committed. The log's one-time access walk
     * is recorded completed by the node that creates the store; a log first written by a bare kernel would have the
     * next node walk it, which rewrites its snapshots and is no part of a rolling upgrade.
     */
    private suspend fun servedByNBefore() {
        val before = node("before", Version.N, 1)
        execute(before, ORDER.ref(TENANT, "o-0"), PlaceOrder(1), WaitPlan.SNAPSHOT.within(5.seconds))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        before.stop()
    }

    private fun log() = backends.backends(ORDER.context).log

    private fun snapshots() = backends.backends(ORDER.context).snapshots!!.primary

    /** The total the last decision saw, as the log holds it. */
    private suspend fun looked(ref: AggregateRef): Int =
        Regex("\"total\":(\\d+)").find(log().read(ref).toList().last().events.single().body)!!.groupValues[1].toInt()

    private suspend fun execute(
        node: ServiceNode,
        ref: AggregateRef,
        body: Any,
        wait: WaitPlan = WaitPlan.COMMITTED.within(5.seconds),
    ): CommandResult = node.gateway.execute(
        ServerCommandRequest(
            context = ORDER.context,
            aggregate = ORDER.name,
            command = body.javaClass.simpleName,
            body = CommandBody.Value(body),
            caller = Caller(TENANT),
            aggregateId = ref.id,
            wait = wait,
        ),
    )

    private suspend fun node(
        name: String,
        version: Version,
        revision: Int,
        options: ServiceNodeOptions = fastNodeOptions(),
    ): ServiceNode {
        val model = model(version, revision)
        val node = ServiceNode(
            "shop-service",
            name,
            "$name.internal:9090",
            listOf(model),
            manifest(model),
            backends,
            channel,
            options = options,
        )
        nodes += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        return node
    }

    private fun model(version: Version, revision: Int): AggregateModel<OrderTotal> =
        aggregate<OrderTotal>(ORDER.context, ORDER.name) {
            stateRevision(revision)
            initial { OrderTotal() }
            if (version == Version.N) {
                decide<PlaceOrder>(Creation.ALLOWED) { _, body -> Decision.events(PlacedN(body.amount)) }
                evolve<PlacedN>(PLACED) { total += it.amount }
            } else {
                decide<PlaceOrder>(Creation.ALLOWED) { _, body ->
                    Decision.events(PlacedN1(body.amount, body.discount))
                }
                evolve<PlacedN1>(PLACED) { total += it.amount - it.discount }
            }
            decide<LookAt>(Creation.ALLOWED) { state, _ -> Decision.events(LookedAt(state.total)) }
            evolve<LookedAt> { }
        }

    private fun manifest(model: AggregateModel<OrderTotal>): Manifest {
        val prefix = "${ORDER.context}.${ORDER.name}"
        val commands = model.commandTypes.filter { it.name.startsWith("$prefix.") }
        val events = listOf(PlacedN::class.java, PlacedN1::class.java, LookedAt::class.java)
            .mapNotNull { type -> runCatching { model.eventType(type) }.getOrNull() }

        fun simple(name: String) = name.substringAfterLast('.')
        return Manifest(
            service = ServiceInfo("shop-service"),
            contexts = listOf(
                ContextManifest(
                    ORDER.context,
                    aggregates = listOf(
                        AggregateManifest(
                            ORDER.name,
                            state = StateManifest(schema = Manifest.schemaRef(prefix)),
                            commands = commands.map {
                                CommandManifest(
                                    simple(it.name),
                                    schema = Manifest.schemaRef(it.name),
                                    creation = Creation.ALLOWED,
                                )
                            } + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(ORDER.context, ORDER.name, it) },
                            events = events.map {
                                EventManifest(
                                    simple(it.name),
                                    revision = it.revision,
                                    schema = Manifest.schemaRef(it.name),
                                )
                            },
                            snapshot = SnapshotManifest(stateRevision = model.stateRevision),
                        ),
                    ),
                ),
            ),
            defs = buildMap {
                put(prefix, mapOf("type" to "object", CLASS_KEYWORD to model.stateType.name))
                commands.forEach { put(it.name, mapOf("type" to "object", CLASS_KEYWORD to it.type.name)) }
                events.forEach { put(it.name, mapOf("type" to "object", CLASS_KEYWORD to it.type.name)) }
                putAll(LIFECYCLE_BODIES)
            },
        )
    }

    private companion object {
        val ORDER = AggregateType("shop", "order")
        const val PLACED = "shop.order.OrderPlaced"
        const val TENANT = "t"

        /** The snapshot maintenance runs only when the test drives it: its own rounds are an hour apart. */
        val MAINTAINED_BY_HAND: ServiceNodeOptions = fastNodeOptions().copyWith(
            snapshots = SnapshotOptions(maintenanceInterval = 1.hours, leaseTtl = 2.hours, memberTtl = 2.hours),
        )
    }
}
