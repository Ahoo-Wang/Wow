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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.store.AggregatePlacement
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.store.StorePlacements
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.HeldLogsDeniedException
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A type whose tenant is fixed once it has commits in others (#10424): the node's start asks the type's log store for
 * one of them, and is refused while there is any, before the node creates, joins or admits anything, unless the
 * configuration lets the type have them.
 */
class FixedTenantsTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    /** A store named [name] over its own logs in memory, which says what they hold when it [answers]. */
    private open class LogStore(
        name: String,
        private val answers: Boolean = true,
    ) : Store(StoreConfig.of(name, "database")) {
        private val logs = ConcurrentHashMap<String, InMemoryEventLog>()

        /** The types it was asked for a commit outside a tenant of, and the contexts whose log's schema it created. */
        val asked = CopyOnWriteArrayList<AggregateType>()
        val created = CopyOnWriteArrayList<String>()

        override val location: Any = Any()
        override val holdsLogs: Boolean = true
        override val durable: Boolean = true

        fun log(context: String): InMemoryEventLog = logs.computeIfAbsent(context) { InMemoryEventLog(PARTITIONS, it) }

        override suspend fun probe() = Unit

        private val heldLogs = object : HeldLogs {
            override suspend fun placeOf(type: AggregateType): Any? =
                logs[type.context]?.takeIf { type in it.recordedTypes() }

            override suspend fun types(): Set<AggregateType> =
                logs.values.flatMapTo(LinkedHashSet()) { it.recordedTypes() }

            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? {
                asked += type
                return this@LogStore.outside(type, tenant)
            }
        }

        protected open suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
            logs[type.context]?.outside(type, tenant)

        override fun <F : Any> facet(type: Class<F>): F? =
            if (answers && type == HeldLogs::class.java) type.cast(heldLogs) else null

        override fun openLog(context: String, partitions: Int): Opened<EventLog> =
            Opened.of(log(context)) { created += context }

        override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

        override fun openLeases(): Opened<LeaseStore> = Opened.of(InMemoryLeaseStore())

        override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

        override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

        override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(InMemorySnapshotStore())

        override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())
    }

    /**
     * A node of the accounts of [contexts] over [stores], their logs on the first of them but for the [own] stores, each
     * type of [fixed] fixed to its tenant and those of [otherTenants] let have commits outside it.
     */
    private fun node(
        vararg stores: Store,
        fixed: Map<AggregateType, String> = mapOf(ACCOUNT to SHARED),
        otherTenants: Set<AggregateType> = emptySet(),
        own: Map<AggregateType, String> = emptyMap(),
        contexts: List<String> = listOf(BANK),
        observer: Observer = Observer.NONE,
        startChecks: StartChecks = StartChecks(),
    ): ServiceNode {
        val named = stores.associateBy { it.name }
        val models = contexts.map { accountModel(it) }
        val placements = StorePlacements(
            log = stores.first().name,
            aggregates = own.entries.associate { (type, store) -> "$type" to AggregatePlacement(log = store) },
        )
        val layout = StoreLayout.of(placements, named, models.map { it.type })
        return ServiceNode(
            NODE_SERVICE,
            "node-${nodes.size}",
            "node-${nodes.size}.internal:9090",
            models,
            accountsManifest(*contexts.toTypedArray()),
            { context -> layout.open(context, named, PARTITIONS) },
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            admission = AdmissionPlugins(tenants = TenantPolicy.fixed(fixed), otherTenants = otherTenants),
            observer = observer,
            startChecks = startChecks,
        ).also { nodes += it }
    }

    /** Deposits to the account [id] of the bank for a caller of the tenant A. */
    private suspend fun ServiceNode.deposit(id: String): CommandResult = gateway.execute(
        ServerCommandRequest(
            context = BANK,
            aggregate = "account",
            command = "Deposit",
            body = CommandBody.of("""{"amount":7}"""),
            caller = Caller(TENANT),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        ),
    )

    /** Commits version 1 of [ref] to [store], as a node of an earlier configuration did. */
    private fun commit(store: LogStore, ref: AggregateRef): Unit = runBlocking {
        val events = listOf(EventRecord("${ref.type}.Deposited", 1, """{"amount":7}"""))
        val stream =
            EventStreamRecord(ref, 1, "c-${ref.id}", "r-${ref.id}", "${ref.type}.Deposit", 1L, events, Scope.NONE)
        store.log(ref.type.context).append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private fun refused(start: suspend () -> Unit): WowConfigurationException =
        assertThrows<WowConfigurationException> { runBlocking { start() } }

    /** What [node] warns of its types' hidden commits as it starts. */
    private suspend fun warningsOf(node: ServiceNode): List<String> = LoggedEvents.of<ServiceNode>().use { logged ->
        node.start()
        logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }.filter { "is fixed to" in it }
    }

    @Test
    fun `a tenant fixed over commits in another is refused before the node creates, joins or admits anything`() {
        val main = LogStore("main")
        commit(main, ACCOUNT.ref(TENANT, "a-1"))
        val node = node(main)

        val refusal = refused { node.start() }

        refusal.key.assert().isEqualTo("wow.aggregates.[bank.account].tenant")
        refusal.value.assert().isEqualTo(SHARED)
        refusal.reason.assert().contains("bank.account", "fixed to shared", "the store main", "a-1 of the tenant A")
        refusal.fix.assert().contains("take the key out", "wow.aggregates.[bank.account].allow-other-tenants=true")
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        node.gateway.gate.started.assert().isFalse()
        node.context(BANK).ownership.owned.assert().isEmpty()
        main.created.assert().isEmpty()
    }

    @Test
    fun `every type that hides commits is named in one refusal, and one that hides none is not`() {
        val main = LogStore("main")
        commit(main, ACCOUNT.ref(TENANT, "a-1"))
        commit(main, SHOP_ACCOUNT.ref("B", "s-1"))
        commit(main, DEPOT_ACCOUNT.ref(SHARED, "d-1"))

        val refusal = refused {
            node(
                main,
                fixed = mapOf(ACCOUNT to SHARED, SHOP_ACCOUNT to "central", DEPOT_ACCOUNT to SHARED),
                contexts = listOf(BANK, SHOP, DEPOT),
            ).start()
        }

        refusal.reason.assert()
            .contains("The tenant of bank.account is fixed to shared", "a-1 of the tenant A")
            .contains("The tenant of shop.account is fixed to central", "s-1 of the tenant B")
            .doesNotContain("depot.account")
        refusal.fix.assert().contains(
            "wow.aggregates.[bank.account].allow-other-tenants=true",
            "wow.aggregates.[shop.account].allow-other-tenants=true",
        )
    }

    @Test
    fun `a tenant fixed to the one a type's commits are in starts, and only the fixed types are asked for`(): Unit =
        runBlocking {
            val main = LogStore("main")
            commit(main, ACCOUNT.ref(TENANT, "a-1"))
            commit(main, SHOP_ACCOUNT.ref("B", "s-1"))
            val node = node(main, fixed = mapOf(ACCOUNT to TENANT), contexts = listOf(BANK, SHOP))

            warningsOf(node).assert().isEmpty()

            node.deposit("a-1").version.assert().isEqualTo(2)
            main.asked.assert().containsExactly(ACCOUNT)
        }

    @Test
    fun `a node that fixes no tenant asks nothing`(): Unit = runBlocking {
        val main = LogStore("main")
        commit(main, ACCOUNT.ref(TENANT, "a-1"))
        node(main, fixed = emptyMap()).start()
        main.asked.assert().isEmpty()
    }

    @Test
    fun `a type with a log store of its own is asked for there alone`() {
        val main = LogStore("main")
        val archive = LogStore("archive")
        commit(archive, ACCOUNT.ref(TENANT, "a-1"))
        commit(main, SHOP_ACCOUNT.ref(SHARED, "s-1"))

        val refusal = refused {
            node(
                main,
                archive,
                fixed = mapOf(ACCOUNT to SHARED, SHOP_ACCOUNT to SHARED),
                own = mapOf(ACCOUNT to "archive"),
                contexts = listOf(BANK, SHOP),
            ).start()
        }

        refusal.reason.assert().contains("bank.account", "the store archive").doesNotContain("shop.account")
        archive.asked.assert().containsExactly(ACCOUNT)
        main.asked.assert().containsExactly(SHOP_ACCOUNT)
    }

    @Test
    fun `a type let have commits in other tenants starts, and is warned of at every start`(): Unit = runBlocking {
        val main = LogStore("main")
        commit(main, ACCOUNT.ref(TENANT, "a-1"))
        repeat(2) { start ->
            val node = node(main, otherTenants = setOf(ACCOUNT))
            warningsOf(node).single().assert().contains(
                "bank.account",
                "fixed to shared",
                "the store main",
                "a-1 of the tenant A",
                "wow.aggregates.[bank.account].allow-other-tenants=true",
            )
            // What the refusal guards against: the same id begins a history of its own in the fixed tenant.
            node.deposit("a-1").version.assert().isEqualTo(start + 1)
            node.stop()
        }
    }

    @Test
    fun `a type let have commits in other tenants lets no other type have them`() {
        val main = LogStore("main")
        commit(main, ACCOUNT.ref(TENANT, "a-1"))
        commit(main, SHOP_ACCOUNT.ref(TENANT, "s-1"))

        val refusal = refused {
            node(
                main,
                fixed = mapOf(ACCOUNT to SHARED, SHOP_ACCOUNT to SHARED),
                otherTenants = setOf(ACCOUNT),
                contexts = listOf(BANK, SHOP),
            ).start()
        }

        refusal.key.assert().isEqualTo("wow.aggregates.[shop.account].tenant")
        refusal.reason.assert().doesNotContain("bank.account")
    }

    @Test
    fun `a store that cannot say what it holds is told of, and starts`(): Unit = runBlocking {
        val community = LogStore("community", answers = false)
        commit(community, ACCOUNT.ref(TENANT, "a-1"))
        val node = node(
            community,
            fixed = mapOf(ACCOUNT to SHARED, SHOP_ACCOUNT to SHARED),
            contexts = listOf(BANK, SHOP),
        )

        LoggedEvents.of<ServiceNode>().use { logged ->
            node.start()
            val unasked = logged.events.single { "cannot say which tenants" in it.formattedMessage }
            unasked.level.assert().isEqualTo(Level.INFO)
            unasked.formattedMessage.assert().contains("The store community", "bank.account", "shop.account")
        }

        node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
    }

    @Test
    fun `a store that does not answer refuses the start`() {
        val down = object : LogStore("main") {
            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
                error("no route to 10.0.0.1")
        }
        val failure = assertThrows<IllegalStateException> {
            runBlocking { node(down).start() }
        }
        failure.message.assert()
            .contains("The store main cannot say", "bank.account", "tenant shared", "Start again once it answers.")
            .doesNotContain("10.0.0.1")
        failure.cause!!.message.assert().contains("no route")
        down.created.assert().isEmpty()
    }

    @Test
    fun `a type let have commits in other tenants starts with a warning when the store does not answer`(): Unit =
        runBlocking {
            val down = object : LogStore("main") {
                override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
                    error("no route to 10.0.0.1")
            }
            val node = node(down, otherTenants = setOf(ACCOUNT))
            LoggedEvents.of<ServiceNode>().use { logged ->
                node.start()
                val warning = logged.events.single {
                    it.level == Level.WARN && "allow-other-tenants=true" in it.formattedMessage
                }
                warning.formattedMessage.assert()
                    .contains("The store main", "bank.account", "tenant shared", "allow-other-tenants=true")
                    .doesNotContain("10.0.0.1", "Start again once it answers.")
            }
            node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
        }

    @Test
    fun `a store whose log lacks a required index refuses the start without calling it transient`() {
        val refusal = StorageRefusedException("The log collection wow_log__bank__account has no index request_key.")
        val missing = object : LogStore("main") {
            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? = throw refusal
        }
        val failure = assertThrows<IllegalStateException> { runBlocking { node(missing).start() } }
        failure.message.assert()
            .contains("The store main cannot say", "bank.account", "tenant shared", "request_key")
            .doesNotContain("Start again once it answers.")
        failure.cause.assert().isSameAs(refusal)
    }

    @Test
    fun `a context with no store placements is told of when it fixes a tenant, and starts`(): Unit = runBlocking {
        val node = ServiceNode(
            NODE_SERVICE,
            "node-${nodes.size}",
            "node-${nodes.size}.internal:9090",
            listOf(accountModel(BANK)),
            accountsManifest(BANK),
            {
                ContextBackends(
                    InMemoryEventLog(PARTITIONS, it),
                    InMemoryCheckpointStore(),
                    InMemoryLeaseStore(),
                    InMemoryFailureLedger(),
                )
            },
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            admission = AdmissionPlugins(tenants = TenantPolicy.fixed(mapOf(ACCOUNT to SHARED))),
        ).also { nodes += it }

        LoggedEvents.of<ServiceNode>().use { logged ->
            node.start()
            val skipped = logged.events.single { "has no store placements" in it.formattedMessage }
            skipped.level.assert().isEqualTo(Level.INFO)
            skipped.formattedMessage.assert().contains("The context bank", "bank.account")
        }
        node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
    }

    @Test
    fun `a store whose account may not tell refuses the start with the grant it lacks`() {
        val refusal = HeldLogsDeniedException("Grant the store's account SELECT on it.", Exception("42501"))
        val denied = object : LogStore("main") {
            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? = throw refusal
        }
        val failure = assertThrows<IllegalStateException> { runBlocking { node(denied).start() } }
        failure.message.assert().contains("The store main cannot say", "bank.account", "tenant shared")
            .endsWith("Grant the store's account SELECT on it.")
        failure.cause.assert().isSameAs(refusal)
    }

    @Test
    fun `a cancelled start stays a cancellation`(): Unit = runBlocking {
        val cancelling = object : LogStore("main") {
            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
                throw CancellationException("given up")
        }
        val node = node(cancelling)
        assertThrows<CancellationException> { runBlocking { node.start() } }
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
    }

    @Test
    fun `a node on standby is refused at its start, and asks again as it is activated`(): Unit = runBlocking {
        val main = LogStore("main")
        val node = node(main).also { it.start(standby = true) }
        // The nodes it stands by for still commit in their callers' tenants.
        commit(main, ACCOUNT.ref(TENANT, "a-1"))
        refused { node.activate("alice") }.key.assert().isEqualTo("wow.aggregates.[bank.account].tenant")
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)

        refused { node(main).start(standby = true) }.reason.assert().contains("bank.account")
    }

    @Test
    fun `a probe failure with allow-other-tenants should record FIXED_TENANTS in StartChecks and clear on activation`():
        Unit = runBlocking {
        val secret = "secret-db-host-10.9.8.7"
        var down = true
        val store = object : LogStore("main") {
            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? {
                if (down) throw StorageUnavailableException("cannot reach $secret")
                return null
            }
        }
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val checks = StartChecks()
        val node = node(store, otherTenants = setOf(ACCOUNT), observer = recording(observed), startChecks = checks)
        val sampler = NodeSampler(node)
        val health = NodeHealth(node, sampler)
        try {
            node.start(standby = true)

            val expectedKey = "${NodeStepFailed.Step.FIXED_TENANTS.value}/$ACCOUNT"
            val expectedError = StorageUnavailableException::class.java.name
            checks.failures.assert().isEqualTo(mapOf(expectedKey to expectedError))
            node.failedChecks.assert().isEqualTo(mapOf(expectedKey to expectedError))
            val nodeHealth = health.health().component(NodeHealth.NODE)!!
            nodeHealth.status.assert().isEqualTo(HealthStatus.UP)
            nodeHealth.details[NodeHealth.FAILED_CHECKS].assert().isEqualTo(mapOf(expectedKey to expectedError))
            val event = observed.filterIsInstance<NodeStepFailed>().single()
            event.assert().isEqualTo(NodeStepFailed(NodeStepFailed.Step.FIXED_TENANTS, "$ACCOUNT", expectedError))
            event.toString().assert().doesNotContain(secret)

            down = false
            node.activate("alice")
            checks.failures.assert().isEmpty()
            node.failedChecks.assert().isEmpty()
        } finally {
            health.close()
            sampler.close()
        }
    }

    @Test
    fun `a probe the store cancels of its own should start a type let have other tenants, its check recorded`(): Unit =
        runBlocking {
            val secret = "secret-db-host-10.9.8.6"
            val cancelling = object : LogStore("main") {
                override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
                    throw CancellationException("timed out at $secret")
            }
            val observed = CopyOnWriteArrayList<ObservedEvent>()
            val checks = StartChecks()
            val node = node(
                cancelling,
                otherTenants = setOf(ACCOUNT),
                observer = recording(observed),
                startChecks = checks,
            )

            LoggedEvents.of<ServiceNode>().use { logged ->
                node.start()
                val warning = logged.events.single {
                    it.level == Level.WARN && "allow-other-tenants=true" in it.formattedMessage
                }
                warning.formattedMessage.assert()
                    .contains("The store main did not answer", "bank.account", "tenant shared")
                    .doesNotContain(secret)
            }

            node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
            val step = NodeStepFailed.Step.FIXED_TENANTS
            val error = CancellationException::class.java.name
            checks.failures.assert().isEqualTo(mapOf("${step.value}/$ACCOUNT" to error))
            val event = observed.filterIsInstance<NodeStepFailed>().single()
            event.assert().isEqualTo(NodeStepFailed(step, "$ACCOUNT", error))
            event.toString().assert().doesNotContain(secret)
        }

    @Test
    fun `a start its caller cancels mid-probe should stay a cancellation and record no check`(): Unit = runBlocking {
        val probing = CompletableDeferred<Unit>()
        val hanging = object : LogStore("main") {
            override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? {
                probing.complete(Unit)
                awaitCancellation()
            }
        }
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val checks = StartChecks()
        val node = node(
            hanging,
            otherTenants = setOf(ACCOUNT),
            observer = recording(observed),
            startChecks = checks,
        )

        val starting = async { node.start() }
        probing.await()
        starting.cancel()

        assertThrows<CancellationException> { starting.await() }
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        checks.failures.assert().isEmpty()
        observed.filterIsInstance<NodeStepFailed>().assert().isEmpty()
    }

    private fun recording(events: MutableList<ObservedEvent>) = object : Observer {
        override fun observed(event: ObservedEvent) {
            events += event
        }
    }

    private companion object {
        const val PARTITIONS = 4
        const val TENANT = "A"
        const val SHARED = "shared"
        const val BANK = "bank"
        const val SHOP = "shop"
        const val DEPOT = "depot"
        val ACCOUNT = AggregateType(BANK, "account")
        val SHOP_ACCOUNT = AggregateType(SHOP, "account")
        val DEPOT_ACCOUNT = AggregateType(DEPOT, "account")
    }
}
