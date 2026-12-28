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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * #7310: a node's gateway refuses every command until the node is ready to join (`wow.node.starting`, which a caller
 * takes to another node, as a closing node's refusal): its start first decides whether it is on standby, creates its
 * stores' schemas, prepares its topics and registers its subscriptions. From then it admits them, while it joins too,
 * as the node's own handlers send theirs; a start that fails leaves it refusing them. An activation from standby admits
 * them as it joins, as a start does, and one that fails leaves it refusing them (#7413).
 */
class UnstartedNodeTest : ServiceNodeFixtures() {
    @Test
    fun `a node that has not started refuses a command as starting, and admits it once started`(): Unit = runBlocking {
        val node = node("node-1")
        node.state.assert().isEqualTo(ServiceNode.State.NEW)

        node.gateway.execute(deposit(id = "a-1")).let {
            it.status.assert().isEqualTo(CommandResult.Status.FAILED)
            it.error?.code.assert().isEqualTo(FrameworkCodes.NODE_STARTING)
            it.error!!.message.assert().contains("until it is ready to join")
        }
        node.standby.assert().isFalse()

        node.start()
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a command while the start creates the stores' schemas is refused as starting`(): Unit = runBlocking {
        val creating = CompletableDeferred<Unit>()
        val created = CountDownLatch(1)
        val store = SchemaStore {
            creating.complete(Unit)
            created.await(10, TimeUnit.SECONDS)
        }
        val node = node("node-1", backends = placing(store))
        val starting = launch(Dispatchers.Default) { node.start() }
        try {
            creating.await()
            node.state.assert().isEqualTo(ServiceNode.State.STARTING)
            node.gateway.execute(deposit(id = "a-1")).error?.code.assert().isEqualTo(FrameworkCodes.NODE_STARTING)
        } finally {
            created.countDown()
        }
        starting.join()
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a start that fails creating the schemas leaves the node refusing commands, as closing`(): Unit = runBlocking {
        val node = node("node-1", backends = placing(SchemaStore { error("The schema cannot be created.") }))
        assertThrows<IllegalStateException> { node.start() }

        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        // The scope that undid the start ended with it, as the others did (#11539).
        node.activeScopes.assert().isEmpty()
        node.gateway.execute(deposit(id = "a-1")).error?.code.assert().isEqualTo(FrameworkCodes.NODE_CLOSING)
    }

    @Test
    fun `a start that fails as it joins refuses at once, as starting while it undoes and closing after`(): Unit =
        runBlocking {
            val failing: (LeaseStore) -> LeaseStore = { leases ->
                object : LeaseStore by leases {
                    override suspend fun acquire(
                        group: LeaseGroup,
                        partition: Int,
                        owner: String,
                        ttl: Duration,
                    ): Lease? = throw StorageUnavailableException("The lease store is down.")
                }
            }
            val undoing = CompletableDeferred<CommandResult>()
            lateinit var node: ServiceNode
            node = node("node-1", backends = placing(leases = failing), listener = { step ->
                // The hand-off is the undo's first step, the gateway's close a later one.
                if (step == ServiceNode.Step.HANDED_OFF) {
                    val refused = runBlocking { withTimeout(5.seconds) { node.gateway.execute(deposit(id = "a-1")) } }
                    undoing.complete(refused)
                }
            })
            assertThrows<StorageUnavailableException> { node.start() }

            undoing.await().error?.code.assert().isEqualTo(FrameworkCodes.NODE_STARTING)
            node.gateway.execute(deposit(id = "a-2")).error?.code.assert().isEqualTo(FrameworkCodes.NODE_CLOSING)
        }

    @Test
    fun `a command through the in-process client while the node joins is admitted`(): Unit = runBlocking {
        val acquiring = CompletableDeferred<Unit>()
        val acquire = CompletableDeferred<Unit>()
        val held: (LeaseStore) -> LeaseStore = { leases ->
            object : LeaseStore by leases {
                override suspend fun acquire(
                    group: LeaseGroup,
                    partition: Int,
                    owner: String,
                    ttl: Duration,
                ): Lease? {
                    acquiring.complete(Unit)
                    acquire.await()
                    return leases.acquire(group, partition, owner, ttl)
                }
            }
        }
        val node = node("node-1", backends = placing(leases = held))
        val starting = launch(Dispatchers.Default) { node.start() }
        try {
            acquiring.await()
            node.state.assert().isEqualTo(ServiceNode.State.STARTING)
            // A handler of the node's own, as its partitions start: the command runs where any node runs one of a
            // partition it does not own. It waits for its commit: the snapshot's hop waits for partitions not started.
            val client = InProcessCommandClient(node.gateway).of(Caller(TENANT))
            val request = CommandRequest.of(Deposit(1), "a-1", wait = WaitPlan.COMMITTED)
            val result = withTimeout(10.seconds) { client.wait(request) }
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        } finally {
            acquire.complete(Unit)
        }
        starting.join()
        node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
    }

    @Test
    fun `a node started on standby refuses as on standby until activated`(): Unit = runBlocking {
        val node = node("node-1")
        node.start(standby = true)

        node.gateway.execute(deposit(id = "a-1")).error!!.let {
            it.code.assert().isEqualTo(FrameworkCodes.NODE_STANDBY)
            it.message.assert().contains("on standby until the cut-over")
        }
        node.activate("operator", "cut-over")
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a command through the in-process client while an activation joins is admitted`(): Unit = runBlocking {
        val acquiring = CompletableDeferred<Unit>()
        val acquire = CompletableDeferred<Unit>()
        val node = node("node-1", backends = placing(leases = held(acquiring, acquire)))
        node.start(standby = true)
        val activating = launch(Dispatchers.Default) { node.activate("operator", "cut-over") }
        try {
            acquiring.await()
            // On standby, for its health and its status, until it has joined; its gateway admits already.
            node.standby.assert().isTrue()
            val client = InProcessCommandClient(node.gateway).of(Caller(TENANT))
            val request = CommandRequest.of(Deposit(1), "a-1", wait = WaitPlan.COMMITTED)
            val result = withTimeout(10.seconds) { client.wait(request) }
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        } finally {
            acquire.complete(Unit)
        }
        activating.join()
        node.standby.assert().isFalse()
        node.activation?.activated.assert().isEqualTo(true)
    }

    @Test
    fun `an activation that fails as it joins refuses as on standby while it undoes, and as closing after`(): Unit =
        runBlocking {
            val undoing = CompletableDeferred<CommandResult>()
            lateinit var node: ServiceNode
            node = node("node-1", backends = placing(leases = failing), listener = { step ->
                // The hand-off is the undo's first step, the gateway's close a later one.
                if (step == ServiceNode.Step.HANDED_OFF) {
                    val refused = runBlocking { withTimeout(5.seconds) { node.gateway.execute(deposit(id = "a-1")) } }
                    undoing.complete(refused)
                }
            })
            node.start(standby = true)
            assertThrows<StorageUnavailableException> { node.activate("operator", "cut-over") }

            undoing.await().error?.code.assert().isEqualTo(FrameworkCodes.NODE_STANDBY)
            node.gateway.execute(deposit(id = "a-2")).error?.code.assert().isEqualTo(FrameworkCodes.NODE_CLOSING)
            node.standby.assert().isTrue()
        }

    @Test
    fun `a starting node admits no command before it is a member of its access walks`(): Unit = runBlocking {
        // #9779: a node of another schema claims a walk once no node of this one is left among its members, so a node
        // appends only once its membership is written.
        val entering = CompletableDeferred<Unit>()
        val enter = CompletableDeferred<Unit>()
        val node = node("node-1", backends = placing(leases = walksHeld(entering, enter)))
        val starting = launch(Dispatchers.Default) { node.start() }
        try {
            entering.await()
            withTimeout(10.seconds) { node.gateway.execute(deposit(id = "a-1")) }.error?.code.assert()
                .isEqualTo(FrameworkCodes.NODE_STARTING)
        } finally {
            enter.complete(Unit)
        }
        starting.join()
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `an activating node admits no command before it is a member of its access walks`(): Unit = runBlocking {
        val entering = CompletableDeferred<Unit>()
        val enter = CompletableDeferred<Unit>()
        val node = node("node-1", backends = placing(leases = walksHeld(entering, enter)))
        node.start(standby = true)
        val activating = launch(Dispatchers.Default) { node.activate("operator", "cut-over") }
        try {
            entering.await()
            withTimeout(10.seconds) { node.gateway.execute(deposit(id = "a-1")) }.error?.code.assert()
                .isEqualTo(FrameworkCodes.NODE_STANDBY)
        } finally {
            enter.complete(Unit)
        }
        activating.join()
        node.gateway.execute(deposit(id = "a-1")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    /**
     * Leases whose first heartbeat of a context's access walk membership waits for [enter], [entering] completed first.
     */
    private fun walksHeld(
        entering: CompletableDeferred<Unit>,
        enter: CompletableDeferred<Unit>,
    ): (LeaseStore) -> LeaseStore = { leases ->
        object : LeaseStore by leases {
            override suspend fun heartbeat(
                service: String,
                node: String,
                address: String,
                ttl: Duration,
                groups: Set<String>,
                membership: String,
            ): Member {
                if (membership.endsWith("#model")) {
                    entering.complete(Unit)
                    enter.await()
                }
                return leases.heartbeat(service, node, address, ttl, groups, membership)
            }
        }
    }

    /** Leases whose every acquisition says it has begun on [acquiring] and waits for [acquire]. */
    private fun held(
        acquiring: CompletableDeferred<Unit>,
        acquire: CompletableDeferred<Unit>,
    ): (LeaseStore) -> LeaseStore = { leases ->
        object : LeaseStore by leases {
            override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? {
                acquiring.complete(Unit)
                acquire.await()
                return leases.acquire(group, partition, owner, ttl)
            }
        }
    }

    /** Leases whose every acquisition fails, the store down. */
    private val failing: (LeaseStore) -> LeaseStore = { leases ->
        object : LeaseStore by leases {
            override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
                throw StorageUnavailableException("The lease store is down.")
        }
    }

    /** In-memory backends, their stores placed on [store] when given, their leases [leases] wraps. */
    private fun placing(store: SchemaStore? = null, leases: (LeaseStore) -> LeaseStore = { it }): BackendFactory {
        val memory = InMemoryBackends()
        val opened = ConcurrentHashMap<String, ContextBackends>()
        return BackendFactory { context ->
            opened.computeIfAbsent(context) {
                val backends = memory.backends(context)
                ContextBackends(
                    log = backends.log,
                    checkpoints = store?.checkpoints ?: backends.checkpoints,
                    leases = leases(backends.leases),
                    ledger = backends.ledger,
                    snapshots = backends.snapshots,
                    reservations = backends.reservations,
                    stores = store?.let { PlacedStores(setOf(it)) } ?: PlacedStores.NONE,
                )
            }
        }
    }

    /** A store whose checkpoints' schema [schema] creates, as the node's start asks. */
    private class SchemaStore(private val schema: () -> Unit) : Store(StoreConfig.of("held", "memory")) {
        override val location: Any = Any()
        override val durable: Boolean = false

        override suspend fun probe() = Unit

        override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore(), schema)

        override fun openLeases(): Opened<LeaseStore> = error("unused")

        override fun openLedger(): Opened<FailureLedger> = error("unused")

        override fun openReservations(): Opened<ReservationStore> = error("unused")

        override fun openLog(context: String, partitions: Int): Opened<EventLog> = error("unused")

        override fun openSnapshots(context: String): Opened<SnapshotStore> = error("unused")

        override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = error("unused")
    }
}
