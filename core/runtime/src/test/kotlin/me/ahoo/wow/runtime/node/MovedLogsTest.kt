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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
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
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.store.AggregatePlacement
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.store.StorePlacements
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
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

/**
 * A type's log store changed after its first commit (#10783): the node's start asks every other store that may hold
 * logs for a stream of each type it serves, and is refused while one holds any, before the node creates, joins or
 * admits anything itself (a Spring Boot host has prepared its stores' schemas before it starts its node). Compared are
 * the databases, not the names.
 */
class MovedLogsTest {
    private val nodes = CopyOnWriteArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    /** What the logs of a database hold, whichever stores are on it. */
    private class Database {
        val logs = ConcurrentHashMap<String, InMemoryEventLog>()
        val leases = InMemoryLeaseStore()

        fun log(context: String): InMemoryEventLog = logs.computeIfAbsent(context) { InMemoryEventLog(PARTITIONS, it) }
    }

    /** A store named [name] on [database], reached through a [location] of its own unless it is given another's. */
    private open class DatabaseStore(
        name: String,
        val database: Database,
        override val location: Any = Any(),
        override val holdsLogs: Boolean = true,
        private val answers: Boolean = true,
    ) : Store(StoreConfig.of(name, "database")) {
        /** The types it was asked for a stream of, and the schemas it created. */
        val asked = CopyOnWriteArrayList<AggregateType>()
        val created = CopyOnWriteArrayList<String>()

        override val durable: Boolean = true

        override suspend fun probe() = Unit

        override fun <F : Any> facet(type: Class<F>): F? =
            if (answers && type == HeldLogs::class.java) {
                type.cast(
                    object : HeldLogs {
                        override suspend fun placeOf(type: AggregateType): Any? = this@DatabaseStore.placeOf(type)
                        override suspend fun types(): Set<AggregateType> =
                            database.logs.values.flatMapTo(LinkedHashSet()) { it.recordedTypes() }

                        override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? =
                            database.logs[type.context]?.outside(type, tenant)
                    },
                )
            } else {
                null
            }

        /** In the place of a log in memory: the log. */
        protected open suspend fun placeOf(type: AggregateType): Any? {
            asked += type
            return database.logs[type.context]?.takeIf { it.accessWalks.aggregates(type, null, 1).refs.isNotEmpty() }
        }

        override fun openLog(context: String, partitions: Int): Opened<EventLog> =
            Opened.of(database.log(context)) { created += context }

        override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

        override fun openLeases(): Opened<LeaseStore> = Opened.of(database.leases)

        override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

        override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

        override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(InMemorySnapshotStore())

        override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())
    }

    /** A node of [contexts] over [stores], the logs on [log] but for the [own] stores of the contexts' accounts. */
    private fun node(
        vararg stores: Store,
        log: String? = null,
        own: Map<String, String> = emptyMap(),
        contexts: List<String> = listOf(BANK),
    ): ServiceNode {
        val named = stores.associateBy { it.name }
        val models = contexts.map { accountModel(it) }
        val placements = StorePlacements(
            log = log,
            aggregates = own.entries.associate { (context, store) -> "$context.account" to AggregatePlacement(log = store) },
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
        ).also { nodes += it }
    }

    private suspend fun ServiceNode.deposit(id: String, context: String = BANK): CommandResult = gateway.execute(
        ServerCommandRequest(
            context = context,
            aggregate = "account",
            command = "Deposit",
            body = CommandBody.of("""{"amount":7}"""),
            caller = Caller(TENANT),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        ),
    )

    /** Commits version 1 of the account [id] of [context] to [database], as a node of an earlier configuration did. */
    private fun commit(database: Database, id: String = "a-1", context: String = BANK): Unit = runBlocking {
        val ref = AggregateType(context, "account").ref(TENANT, id)
        val events = listOf(EventRecord("$context.account.Deposited", 1, """{"amount":7}"""))
        val stream =
            EventStreamRecord(ref, 1, "c-$id", "r-$id", "$context.account.Deposit", 1L, events, Scope.NONE)
        database.log(context).append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    private fun refused(start: suspend () -> Unit): WowConfigurationException =
        assertThrows<WowConfigurationException> { runBlocking { start() } }

    @Test
    fun `a type's own log store moved away from its commits is refused before the node creates, joins or admits anything`() {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        commit(main.database)
        val node = node(main, archive, log = "main", own = mapOf(BANK to "archive"))

        val refusal = refused { node.start() }

        refusal.key.assert().isEqualTo("wow.aggregates.[bank.account].log.store")
        refusal.value.assert().isEqualTo("archive")
        refusal.reason.assert().contains("bank.account", "store archive", "store main", refusal.key)
        refusal.fix.assert().contains("wow.stores")
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
        node.gateway.gate.started.assert().isFalse()
        archive.created.assert().isEmpty()
        main.created.assert().isEmpty()
        runBlocking {
            node.context(BANK).ownership.owned.assert().isEmpty()
            node.deposit("a-1").status.assert().isEqualTo(CommandResult.Status.FAILED)
            archive.database.log(BANK).read(ACCOUNT.ref(TENANT, "a-1")).toList().assert().isEmpty()
        }
    }

    @Test
    fun `the default log store moved away from a type's commits is refused, naming its key`() {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        commit(main.database)

        val refusal = refused { node(main, archive, log = "archive").start() }

        refusal.key.assert().isEqualTo("wow.log.store")
        refusal.value.assert().isEqualTo("archive")
        refusal.reason.assert().contains("bank.account", "store archive", "store main", "wow.log.store")
    }

    @Test
    fun `a type whose own store is not named any more is refused by the default's key`() {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        commit(archive.database)

        val refusal = refused { node(main, archive, log = "main").start() }

        refusal.key.assert().isEqualTo("wow.log.store")
        refusal.reason.assert().contains("bank.account", "store main", "store archive")
        // The type can name the store that holds its commits, whatever moved it.
        refusal.fix.assert().contains("wow.aggregates.[<context>.<aggregate>].log.store")
    }

    @Test
    fun `every type moved is named in one refusal, each with its stores and its key`() {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        val third = DatabaseStore("third", Database())
        commit(main.database)
        commit(main.database, context = SHOP)
        commit(third.database, context = DEPOT)

        val refusal = refused {
            node(
                main,
                archive,
                third,
                log = "archive",
                own = mapOf(BANK to "third"),
                contexts = listOf(BANK, SHOP, DEPOT),
            ).start()
        }

        refusal.reason.assert().contains(
            "The log of bank.account is on the store third (wow.aggregates.[bank.account].log.store), " +
                "but the store main holds its commits",
            "the log of shop.account is on the store archive (wow.log.store), but the store main holds its commits",
            "the log of depot.account is on the store archive (wow.log.store), but the store third holds its commits",
        )
    }

    @Test
    fun `a second history begun beside the first is refused too`() {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        commit(main.database)
        commit(archive.database)

        refused { node(main, archive, log = "archive").start() }.reason.assert().contains("bank.account", "store main")
        refused { node(main, archive, log = "main").start() }.reason.assert().contains("bank.account", "store archive")
    }

    @Test
    fun `a store renamed in the configuration is no move, and is asked nothing`(): Unit = runBlocking {
        val database = Database()
        commit(database)
        val renamed = DatabaseStore("renamed", database)
        val node = node(renamed).also { it.start() }

        node.deposit("a-1").version.assert().isEqualTo(2)
        renamed.asked.assert().isEmpty()
    }

    @Test
    fun `two stores at one location are one place, and are asked nothing`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        commit(main.database)
        val same = DatabaseStore("same", main.database, main.location)
        val node = node(main, same, log = "same").also { it.start() }

        node.deposit("a-1").version.assert().isEqualTo(2)
        main.asked.assert().isEmpty()
        same.asked.assert().isEmpty()
    }

    @Test
    fun `two stores that reach one database each its own way are one place`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        commit(main.database)
        val again = DatabaseStore("again", main.database)
        val node = node(main, again, log = "again").also { it.start() }

        node.deposit("a-1").version.assert().isEqualTo(2)
    }

    @Test
    fun `only a type with commits elsewhere is refused, one without may move`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        commit(main.database)
        val node = node(main, archive, log = "main", own = mapOf(SHOP to "archive"), contexts = listOf(BANK, SHOP))
        node.start()

        node.deposit("a-1").version.assert().isEqualTo(2)
        node.deposit("s-1", SHOP).version.assert().isEqualTo(1)
        archive.database.log(
            SHOP
        ).accessWalks.aggregates(AggregateType(SHOP, "account"), null, 1).refs.assert().hasSize(1)
    }

    @Test
    fun `each other store that may hold logs is asked once for each type, however many names it has`(): Unit =
        runBlocking {
            val main = DatabaseStore("main", Database())
            val archive = DatabaseStore("archive", Database())
            val same = DatabaseStore("same", archive.database, archive.location)
            val search = DatabaseStore("search", Database(), holdsLogs = false)
            val node = node(main, archive, same, search, log = "main").also { it.start() }

            val served = node.context(BANK).logGroups.single().types
            served.assert().contains(ACCOUNT)
            (archive.asked + same.asked).assert().containsExactlyInAnyOrderElementsOf(served)
            main.asked.assert().isEmpty()
            search.asked.assert().isEmpty()
            // Asked, the store opened no log: the start created none there.
            archive.created.assert().isEmpty()
            archive.openedLog(BANK).assert().isNull()
        }

    @Test
    fun `a store that cannot say what it holds is not asked`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        commit(main.database)
        val archive = DatabaseStore("archive", Database())
        val community = DatabaseStore("community", Database(), answers = false)
        node(main, community, log = "main").start()
        refused { node(main, archive, community, log = "community").start() }.reason.assert().contains("store main")
    }

    @Test
    fun `a store that does not answer refuses the start, naming it and what to do without it`(): Unit = runBlocking {
        val down = object : DatabaseStore("archive", Database()) {
            override suspend fun placeOf(type: AggregateType): Any? = error("no route to 10.0.0.1")
        }
        val failure = assertThrows<IllegalStateException> {
            runBlocking { node(DatabaseStore("main", Database()), down, log = "main").start() }
        }
        failure.message.assert().contains("archive", "bank.account", "wow.stores").doesNotContain("10.0.0.1")
        failure.cause!!.message.assert().contains("no route")
    }

    @Test
    fun `a store whose account may not tell refuses the start with the grant it lacks, not with its removal`(): Unit =
        runBlocking {
            val refusal = HeldLogsDeniedException("Grant the store's account SELECT on it.", Exception("42501"))
            val denied = object : DatabaseStore("snapshots", Database()) {
                override suspend fun placeOf(type: AggregateType): Any? = throw refusal
            }
            val failure = assertThrows<IllegalStateException> {
                runBlocking { node(DatabaseStore("main", Database()), denied, log = "main").start() }
            }
            failure.message.assert().contains("The store snapshots cannot say", "bank.account")
                .endsWith("Grant the store's account SELECT on it.")
                .doesNotContain("wow.stores")
            failure.cause.assert().isSameAs(refusal)
        }

    @Test
    fun `a cancelled start stays a cancellation`(): Unit = runBlocking {
        val cancelling = object : DatabaseStore("archive", Database()) {
            override suspend fun placeOf(type: AggregateType): Any? = throw CancellationException("given up")
        }
        val node = node(DatabaseStore("main", Database()), cancelling, log = "main")
        assertThrows<CancellationException> { runBlocking { node.start() } }
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)
    }

    @Test
    fun `a node on standby is refused at its start, and asks again as it is activated`(): Unit = runBlocking {
        val main = DatabaseStore("main", Database())
        val archive = DatabaseStore("archive", Database())
        val node = node(main, archive, log = "archive").also { it.start(standby = true) }
        // The nodes it stands by for still append to the other store.
        commit(main.database)
        refused { node.activate("alice") }.key.assert().isEqualTo("wow.log.store")
        node.state.assert().isEqualTo(ServiceNode.State.STOPPED)

        refused { node(main, archive, log = "archive").start(standby = true) }.reason.assert().contains("bank.account")
    }

    private companion object {
        const val PARTITIONS = 4
        const val TENANT = "t"
        const val BANK = "bank"
        const val SHOP = "shop"
        const val DEPOT = "depot"
        val ACCOUNT = AggregateType(BANK, "account")
    }
}
