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
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.ScheduleJobs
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
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.store.StorePlacements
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
import me.ahoo.wow.spi.timer.TimerStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unmodelled aggregate types recorded in log stores (#10331): reported at start and on activation, kept in node health
 * details without changing status, never refusing startup.
 */
class UnmodelledLogTypesTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private class Database {
        val logs = ConcurrentHashMap<String, InMemoryEventLog>()
        val leases = InMemoryLeaseStore()

        fun log(context: String): InMemoryEventLog = logs.computeIfAbsent(context) { InMemoryEventLog(PARTITIONS, it) }
    }

    private open class DatabaseStore(
        name: String,
        val database: Database,
        override val location: Any = Any(),
        override val holdsLogs: Boolean = true,
        private val answers: Boolean = true,
    ) : Store(StoreConfig.of(name, "database")) {
        override val durable: Boolean = true

        override suspend fun probe() = Unit

        override fun <F : Any> facet(type: Class<F>): F? =
            if (answers && type == HeldLogs::class.java) {
                type.cast(
                    object : HeldLogs {
                        override suspend fun placeOf(type: AggregateType): Any? =
                            database.logs[type.context]?.takeIf {
                                it.accessWalks.aggregates(
                                    type,
                                    null,
                                    1
                                ).refs.isNotEmpty()
                            }

                        override suspend fun types(): Set<AggregateType> = this@DatabaseStore.recordedTypes()

                        override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
                            database.logs[type.context]?.outside(type, tenant)
                    },
                )
            } else {
                null
            }

        protected open suspend fun recordedTypes(): Set<AggregateType> =
            database.logs.values.flatMapTo(LinkedHashSet()) { it.recordedTypes() }

        override fun openLog(context: String, partitions: Int): Opened<EventLog> = Opened.of(database.log(context))

        override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

        override fun openLeases(): Opened<LeaseStore> = Opened.of(database.leases)

        override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

        override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

        override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(InMemorySnapshotStore())

        override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())
    }

    private fun node(
        vararg stores: Store,
        log: String? = null,
        contexts: List<String> = listOf(BANK),
        leftOutContexts: Set<String> = emptySet(),
        observer: Observer = Observer.NONE,
        startChecks: StartChecks = StartChecks(),
    ): ServiceNode {
        val named = stores.associateBy { it.name }
        val models = contexts.map { accountModel(it) }
        val layout = StoreLayout.of(StorePlacements(log = log), named, models.map { it.type })
        return ServiceNode(
            NODE_SERVICE,
            "node-${nodes.size}",
            "node-${nodes.size}.internal:9090",
            models,
            accountsManifest(*contexts.toTypedArray()),
            { context -> layout.open(context, named, PARTITIONS) },
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
            observer = observer,
            leftOutContexts = leftOutContexts,
            startChecks = startChecks,
        ).also { nodes += it }
    }

    private fun commit(database: Database, type: AggregateType, id: String = "a-1"): Unit = runBlocking {
        val ref = type.ref(TENANT, id)
        val events = listOf(EventRecord("$type.Deposited", 1, """{"amount":7}"""))
        val stream = EventStreamRecord(ref, 1, "c-$id", "r-$id", "$type.Deposit", 1L, events, Scope.NONE)
        database.log(type.context).append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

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

    private fun healthOf(node: ServiceNode): NodeHealth = NodeHealth(node, NodeSampler(node))

    @Test
    fun `a renamed aggregate is warned at start and shown in node health without changing its status`(): Unit =
        runBlocking {
            val main = DatabaseStore("main", Database())
            commit(main.database, AggregateType(BANK, "savings"))
            val node = node(main)
            val health = healthOf(node)

            LoggedEvents.of<ServiceNode>().use { logged ->
                node.start()
                val warning = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                    .single { "bank.savings" in it }
                warning.assert().contains("store main", "@Name", "@BoundedContext(name)", "removed on purpose")
            }

            node.unmodelledLogTypes.assert().containsExactly(AggregateType(BANK, "savings"))
            val nodeHealth = health.health().component(NodeHealth.NODE)!!
            nodeHealth.status.assert().isEqualTo(HealthStatus.UP)
            nodeHealth.details[NodeHealth.UNMODELLED_LOG_TYPES].assert().isEqualTo(listOf("bank.savings"))
            health.readiness().component(NodeHealth.NODE)!!.details[NodeHealth.UNMODELLED_LOG_TYPES]
                .assert().isEqualTo(listOf("bank.savings"))
        }

    @Test
    fun `a renamed context reports its aggregates and built-ins in sorted order`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        commit(main.database, AggregateType("vault", "account"))
        commit(main.database, AggregateType("vault", ScheduleJobs.AGGREGATE))
        val node = node(main)
        val health = healthOf(node)

        LoggedEvents.of<ServiceNode>().use { logged ->
            node.start()
            val warning = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .single { "vault.account" in it }
            warning.assert().contains("vault.account (store main)", "vault.schedule (store main)")
        }

        health.health().component(NodeHealth.NODE)!!.details[NodeHealth.UNMODELLED_LOG_TYPES]
            .assert().isEqualTo(listOf("vault.account", "vault.schedule"))
    }

    @Test
    fun `rolling back to an earlier model over a log with a newer aggregate starts, reports it, and parks nothing`():
        Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        commit(main.database, AggregateType(BANK, "account"), id = "a-1")
        commit(main.database, AggregateType(BANK, "loan"), id = "l-1")
        val node = node(main)
        val health = healthOf(node)

        LoggedEvents.of<ServiceNode>().use { logged ->
            node.start()
            logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .single { "bank.loan" in it }.assert().doesNotContain("bank.account")
        }

        node.deposit("a-1").version.assert().isEqualTo(2)
        node.parked.list().entries.assert().isEmpty()
        health.health().component(NodeHealth.NODE)!!.status.assert().isEqualTo(HealthStatus.UP)
        health.health().component(NodeHealth.NODE)!!.details[NodeHealth.UNMODELLED_LOG_TYPES]
            .assert().isEqualTo(listOf("bank.loan"))
    }

    @Test
    fun `built-in aggregates and left-out service contexts are not reported, leaving the health key absent`(): Unit =
        runBlocking {
            val main = DatabaseStore("main", Database())
            commit(main.database, AggregateType(BANK, "account"))
            commit(main.database, AggregateType(BANK, ScheduleJobs.AGGREGATE))
            commit(main.database, AggregateType(BANK, "snapshot"))
            commit(main.database, AggregateType(SHOP, "cart"))
            val node = node(main, leftOutContexts = setOf(SHOP))
            val health = healthOf(node)

            LoggedEvents.of<ServiceNode>().use { logged ->
                node.start()
                logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                    .none { "does not know" in it }.assert().isTrue()
            }

            node.unmodelledLogTypes.assert().isEmpty()
            health.health().component(NodeHealth.NODE)!!.details.containsKey(NodeHealth.UNMODELLED_LOG_TYPES)
                .assert().isFalse()
        }

    @Test
    fun `a store whose per-aggregate placement was removed is still checked, and standby refreshes on activate`(): Unit =
        runBlocking {
            val main = DatabaseStore("main", Database())
            val archive = DatabaseStore("archive", Database())
            commit(archive.database, AggregateType(BANK, "legacy"))
            val node = node(main, archive, log = "main")
            val health = healthOf(node)

            node.start(standby = true)
            health.health().component(NodeHealth.NODE)!!.details[NodeHealth.UNMODELLED_LOG_TYPES]
                .assert().isEqualTo(listOf("bank.legacy"))

            commit(main.database, AggregateType("old", "item"))
            node.activate("alice")
            health.health().component(NodeHealth.NODE)!!.details[NodeHealth.UNMODELLED_LOG_TYPES]
                .assert().isEqualTo(listOf("bank.legacy", "old.item"))
        }

    @Test
    fun `a store that fails on activation keeps the unmodelled types it reported at start`(): Unit = runBlocking {
        val failRead = AtomicBoolean(false)
        val main = object : DatabaseStore("main", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> {
                if (failRead.get()) error("transient store outage")
                return super.recordedTypes()
            }
        }
        commit(main.database, AggregateType(BANK, "savings"))
        val node = node(main)
        val health = healthOf(node)

        node.start(standby = true)
        node.unmodelledLogTypes.assert().containsExactly(AggregateType(BANK, "savings"))

        failRead.set(true)
        node.activate("alice")
        node.unmodelledLogTypes.assert().containsExactly(AggregateType(BANK, "savings"))
        health.health().component(NodeHealth.NODE)!!.details[NodeHealth.UNMODELLED_LOG_TYPES]
            .assert().isEqualTo(listOf("bank.savings"))
    }

    @Test
    fun `stores without logs are skipped, duplicate locations are read once, and placed stores without placements are checked`():
        Unit = runBlocking {
        val sharedDb = Database()
        val sharedLocation = Any()
        val reads = AtomicInteger()
        val main = object : DatabaseStore("main", sharedDb, location = sharedLocation) {
            override suspend fun recordedTypes(): Set<AggregateType> {
                reads.incrementAndGet()
                return super.recordedTypes()
            }
        }
        val alias = object : DatabaseStore("alias", sharedDb, location = sharedLocation) {
            override suspend fun recordedTypes(): Set<AggregateType> {
                reads.incrementAndGet()
                return super.recordedTypes()
            }
        }
        val search = object : DatabaseStore("search", Database(), holdsLogs = false) {
            override fun <F : Any> facet(type: Class<F>): F? =
                throw AssertionError("Non-log store must not be asked for $type.")
        }
        commit(sharedDb, AggregateType(BANK, "savings"))

        val withPlacements = node(main, alias, search, log = "main")
        LoggedEvents.of<ServiceNode>().use { logged ->
            withPlacements.start()
            val warning = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .single { "bank.savings" in it }
            warning.assert().contains("bank.savings (store main)").doesNotContain("store alias")
        }
        reads.get().assert().isEqualTo(1)

        // Placed stores without LogPlacements (e.g. custom ContextBackends) are still checked, skipping non-log stores.
        val placedOnlyDb = Database()
        commit(placedOnlyDb, AggregateType(BANK, "legacy"))
        val placedLog = DatabaseStore("placed-log", placedOnlyDb)
        val placedSearch = object : DatabaseStore("placed-search", Database(), holdsLogs = false) {
            override fun <F : Any> facet(type: Class<F>): F? =
                throw AssertionError("Non-log store must not be asked for $type.")
        }
        val placedNode = ServiceNode(
            NODE_SERVICE,
            "node-placed",
            "node-placed.internal:9090",
            listOf(accountModel(BANK)),
            accountsManifest(BANK),
            { context ->
                ContextBackends(
                    log = placedOnlyDb.log(context),
                    checkpoints = InMemoryCheckpointStore(),
                    leases = placedOnlyDb.leases,
                    ledger = InMemoryFailureLedger(),
                    stores = PlacedStores(setOf(placedLog, placedSearch)),
                )
            },
            LoopbackClusterChannel(),
            options = fastNodeOptions(),
        ).also { nodes += it }
        placedNode.start()
        placedNode.unmodelledLogTypes.assert().containsExactly(AggregateType(BANK, "legacy"))
    }

    @Test
    fun `a store without the facet, a denied store, or a failing store never refuses the start`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        val noFacet = DatabaseStore("community", Database(), answers = false)
        val denied = object : DatabaseStore("denied", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> =
                throw HeldLogsDeniedException("Grant SELECT on wow_log_aggregate.", Exception("42501"))
        }
        val failing = object : DatabaseStore("down", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> = error("boom")
        }
        val cancelling = object : DatabaseStore("cancelling", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> = throw CancellationException("store timeout")
        }
        val node = node(main, noFacet, denied, failing, cancelling, log = "main")

        LoggedEvents.of<ServiceNode>().use { logged ->
            node.start()
            val infos = logged.events.filter { it.level == Level.INFO }.map { it.formattedMessage }
            infos.any { "store community keeps no record" in it }.assert().isTrue()
            val warnings = logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.any { "store denied" in it && "Grant SELECT on wow_log_aggregate." in it }.assert().isTrue()
            warnings.any { "store down" in it && "did not answer" in it }.assert().isTrue()
            warnings.any { "store cancelling" in it && "did not answer" in it }.assert().isTrue()
        }
        node.state.assert().isEqualTo(ServiceNode.State.RUNNING)
    }

    @Test
    fun `a caller cancellation while checking recorded types propagates`(): Unit = runBlocking {
        lateinit var started: ServiceNode
        LoggedEvents.of<ServiceNode>().use { logged ->
            val job = async {
                val callerJob = checkNotNull(kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job])
                val cancelledStore = object : DatabaseStore("main", Database()) {
                    override suspend fun recordedTypes(): Set<AggregateType> {
                        callerJob.cancel()
                        throw CancellationException("caller cancelled")
                    }
                }
                started = node(cancelledStore)
                started.start()
            }
            assertThrows<CancellationException> { job.await() }
            logged.events.filter { it.level == Level.WARN }.map { it.formattedMessage }
                .none { "did not answer" in it }.assert().isTrue()
        }
        started.state.assert().isEqualTo(ServiceNode.State.STOPPED)
    }

    @Test
    fun `store check failures should record UNMODELLED_LOG_TYPES in StartChecks and Observer and clear on recovery`():
        Unit = runBlocking {
        val secret = "secret-pg-password-9876"
        var failDown = true
        val main = DatabaseStore("main", Database())
        val denied = object : DatabaseStore("denied", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> =
                throw HeldLogsDeniedException("denied $secret", Exception("42501"))
        }
        val failing = object : DatabaseStore("down", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> {
                if (failDown) throw IllegalStateException("boom $secret")
                return emptySet()
            }
        }
        val cancelling = object : DatabaseStore("cancelling", Database()) {
            override suspend fun recordedTypes(): Set<AggregateType> = throw CancellationException("timeout $secret")
        }
        val observed = CopyOnWriteArrayList<ObservedEvent>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                observed += event
            }
        }
        val checks = StartChecks()
        val node = node(main, denied, failing, cancelling, log = "main", observer = observer, startChecks = checks)
        val health = healthOf(node)

        node.start(standby = true)

        val step = NodeStepFailed.Step.UNMODELLED_LOG_TYPES
        val expected = mapOf(
            "${step.value}/cancelling" to CancellationException::class.java.name,
            "${step.value}/denied" to HeldLogsDeniedException::class.java.name,
            "${step.value}/down" to IllegalStateException::class.java.name,
        )
        checks.failures.assert().isEqualTo(expected)
        node.failedChecks.assert().isEqualTo(expected)
        val nodeHealth = health.health().component(NodeHealth.NODE)!!
        nodeHealth.status.assert().isEqualTo(HealthStatus.UP)
        nodeHealth.details[NodeHealth.FAILED_CHECKS].assert().isEqualTo(expected)
        val events = observed.filterIsInstance<NodeStepFailed>()
        events.assert().containsExactlyInAnyOrder(
            NodeStepFailed(step, "denied", HeldLogsDeniedException::class.java.name),
            NodeStepFailed(step, "down", IllegalStateException::class.java.name),
            NodeStepFailed(step, "cancelling", CancellationException::class.java.name),
        )
        events.forEach { it.toString().assert().doesNotContain(secret) }

        failDown = false
        node.activate("alice")
        checks.failures.containsKey("${step.value}/down").assert().isFalse()
    }

    private companion object {
        const val PARTITIONS = 4
        const val TENANT = "t"
        const val BANK = "bank"
        const val SHOP = "shop"
    }
}
