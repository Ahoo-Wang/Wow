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

package me.ahoo.wow.spring.boot.store

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.store.EventStoreQueries
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.SnapshotStoreQueries
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.transport.providerSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * A community backend, as one outside Wow would write it (review R3.3-1): the SPI's ports over Wow's in-memory ones,
 * standing in for a database, its snapshots queryable through the in-memory reference query backend, its queries the
 * store's own facet ([AcmeQueries]). It is found on the classpath, as `acme`, by `META-INF/services` (the test
 * resources), or given as a bean of another type.
 */
open class AcmeStoreProvider(override val type: String = "acme") : StoreProvider {
    open override val options: List<ProviderOption<*>> = listOf(REGION)

    override fun available(config: StoreConfig): Boolean = false

    override fun open(config: StoreConfig): Store = AcmeStore(config).also { config.settings.option(REGION) }

    companion object {
        /** Where an `acme` store lives: `wow.acme.region` for every one, or a store's own. */
        val REGION: ProviderOption.Defaulted<String> = ProviderOption.string(
            "region",
            "the region of an acme store.",
            "local"
        )
    }
}

/** An `acme` store: durable for the node, as a database would be, and remembering the settings it was opened with. */
open class AcmeStore(config: StoreConfig) : Store(config) {
    /** What its snapshot queries read: every snapshot its snapshot stores write. */
    val queries = InMemoryQueryStorage()

    override val location: Any get() = this

    override val durable: Boolean get() = true

    override suspend fun probe() = Unit

    /** Its queries ([AcmeQueries]); a subclass gives others. */
    protected open val storeQueries: StoreQueries? by lazy { AcmeQueries(this) }

    override fun <F : Any> facet(type: Class<F>): F? = when (type) {
        StoreQueries::class.java -> storeQueries?.let(type::cast)
        else -> null
    }

    override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

    override fun openLeases(): Opened<LeaseStore> = Opened.of(InMemoryLeaseStore())

    override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

    override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

    override fun openLog(context: String, partitions: Int): Opened<EventLog> = Opened.of(InMemoryEventLog(partitions))

    override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(
        QueriedSnapshotStore(InMemorySnapshotStore(), queries)
    )

    override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())
}

/** The queries of an `acme` store, counting the bindings they give. */
class AcmeQueries(private val store: AcmeStore) : StoreQueries {
    override fun snapshots(options: StoreQueryOptions): SnapshotStoreQueries = object : SnapshotStoreQueries {
        override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> =
            store.queries.binding(key).also { bindings.incrementAndGet() }

        override fun manageIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

        override fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

        override fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan) = emptyList<String>()
    }

    override fun events(options: StoreQueryOptions): EventStoreQueries = object : EventStoreQueries {
        override fun binding(key: AggregateType) =
            store.openedLog(key.context)?.let { InMemoryEventQueryStorage.of(it).binding(key) }
                ?.also { bindings.incrementAndGet() }

        override fun manageIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

        override fun inspectIndexes(type: AggregateType, plan: QueryIndexPlan) = QueryIndexReport.NONE

        override fun dropUnplannedIndexes(type: AggregateType, plan: QueryIndexPlan) = emptyList<String>()
    }

    companion object {
        val bindings = AtomicInteger()
    }
}

/** A provider of `vendor` stores given as beans, as an application would wire a backend of its own. */
@Configuration(proxyBeanMethods = false)
class VendorStores {
    @Bean
    fun vendorStoreProvider(): StoreProvider = AcmeStoreProvider("vendor")
}

/** A community backend plugged into the host through the store provider SPI (review R3.3-1). */
class ThirdPartyStoreTest {
    private val account = AggregateType(BANK, "account")

    @Test
    fun `a store should get its type's settings under its own, and fail on a setting its provider does not declare`() {
        val providers = StoreProviders.load(javaClass.classLoader)
        fun open(vararg options: Pair<String, String>) = StoreInstances.open(
            WowProperties().apply { stores["acme"] = StoreProperties().apply { type = "acme" } },
            providers,
            StoreResources.NONE,
            settings = providerSettings(
                "wow.acme.region" to "us-1",
                "wow.acme.undeclared" to "x",
                "wow.stores.acme.type" to "acme",
                *options.map { (key, value) -> "wow.stores.acme.$key" to value }.toTypedArray(),
            ),
        ).getValue("acme")
        open().config.settings.values.assert().isEqualTo(mapOf("region" to "us-1"))
        open("region" to "eu-1").config.settings.option(AcmeStoreProvider.REGION).assert().isEqualTo("eu-1")
        assertThrows<WowConfigurationException> { open("colour" to "red") }.key.assert()
            .isEqualTo("wow.stores.acme.colour")
    }

    @Test
    fun `a store should get its type's map option key by key under its own, and no per-store setting of its type`() {
        val mapped = object : AcmeStoreProvider("mapped") {
            override val options: List<ProviderOption<*>> = listOf(
                REGION,
                ProviderOption.map("properties", "the client's properties."),
                ProviderOption.string("secret", "a store's own secret.").perInstance(),
                ProviderOption.map("labels", "a store's own labels.").perInstance(),
            )
        }
        val providers = StoreProviders.load(javaClass.classLoader, beans = listOf(mapped))
        val store = StoreInstances.open(
            WowProperties().apply { stores["main"] = StoreProperties().apply { type = "mapped" } },
            providers,
            StoreResources.NONE,
            settings = providerSettings(
                "wow.mapped.region" to "global-region",
                "wow.mapped.properties.shared" to "global-shared",
                "wow.mapped.properties.overridden" to "global-value",
                "wow.mapped.secret" to "everyone's",
                "wow.mapped.labels.team" to "everyone's",
                "wow.stores.main.type" to "mapped",
                "wow.stores.main.properties.overridden" to "own-value",
            ),
        ).getValue("main")
        store.config.settings.values.assert().isEqualTo(
            mapOf(
                "region" to "global-region",
                "properties.shared" to "global-shared",
                "properties.overridden" to "own-value",
            ),
        )
    }

    @Test
    fun `a provider whose availability depends on its wow type options is discovered by wow backend auto and named selection`() {
        val endpoints = ProviderOption.string("endpoints", "the remote endpoints.")
        val optionBacked = object : AcmeStoreProvider("urda") {
            override val options: List<ProviderOption<*>> = listOf(endpoints)

            override fun available(config: StoreConfig): Boolean = config.settings.option(endpoints) != null
        }
        val providers = StoreProviders.load(javaClass.classLoader, beans = listOf(optionBacked))
        val autoStore = StoreInstances.open(
            WowProperties(),
            providers,
            StoreResources.NONE,
            settings = providerSettings("wow.urda.endpoints" to "127.0.0.1:9000"),
        ).getValue("default")
        autoStore.type.assert().isEqualTo("urda")
        autoStore.config.settings.option(endpoints).assert().isEqualTo("127.0.0.1:9000")

        val namedStore = StoreInstances.open(
            WowProperties().apply { backend = "urda" },
            providers,
            StoreResources.NONE,
            settings = providerSettings("wow.urda.endpoints" to "127.0.0.1:9001"),
        ).getValue("default")
        namedStore.type.assert().isEqualTo("urda")
        namedStore.config.settings.option(endpoints).assert().isEqualTo("127.0.0.1:9001")

        // Without the option, neither auto (without dev opt-in) nor named selection considers it available.
        assertThrows<WowConfigurationException> {
            StoreInstances.open(
                WowProperties().apply { backend = "urda" },
                providers,
                StoreResources.NONE,
                settings = providerSettings(),
            )
        }.key.assert().isEqualTo("wow.backend")
    }

    @Test
    fun `a provider declaring an option of a key the host reads itself fails at registration`() {
        val reserving = object : AcmeStoreProvider("reserving") {
            override val options: List<ProviderOption<*>> =
                listOf(REGION, ProviderOption.int("query.limit", "a limit of its own."))
        }
        assertThrows<IllegalStateException> { StoreProviders.load(javaClass.classLoader, beans = listOf(reserving)) }
            .message.assert().contains("[query.limit]").contains("type|ddl|query")
    }

    @Test
    fun `a provider on the classpath backs the stores of its type, placed per aggregate`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.stores.acme.type" to "acme",
            "wow.stores.acme.region" to "eu-1",
            "wow.stores.acme.ddl" to "none",
            "wow.log.store" to "main",
            "wow.aggregates.[bank.account].log.store" to "acme",
            "wow.aggregates.[bank.account].snapshot.store" to "acme",
        )
        host.use {
            val backends = host.context.getBean(HostBackends::class.java)
            val acme = backends.stores.getValue("acme") as AcmeStore
            acme.config.settings.values.assert().containsEntry("region", "eu-1")
            acme.config.ddl.name.assert().isEqualTo("NONE")
            acme.config.service.assert().isEqualTo("bank-service")
            backends.snapshotStoreOf(account).assert().isSameAs(acme)

            val id = host.post("/bank/account/open-account", """{"owner":"acme"}""").body!!["ref"]["id"].asString()
            val ref = account.ref(Caller.DEFAULT_TENANT, id)
            runBlocking {
                acme.openedLog(BANK)!!.read(ref).toList().assert().hasSize(1)
                backends.stores.getValue("main").openedLog(BANK)!!.read(ref).toList().assert().isEmpty()
            }
            eventually { acme.queries.records(account).isNotEmpty() }
            val snapshots = host.post("/bank/account/snapshot/query", """{"kind":"list","filter":{"op":"match-all"}}""")
            snapshots.status.assert().isEqualTo(200)
            snapshots.body!!["list"].values().map { it["state"]["owner"].asString() }.assert().containsExactly("acme")
            val events = host.post(
                "/bank/account/events/query",
                """{"kind":"list","filter":{"op":"id","value":"$id"}}""",
            )
            events.status.assert().isEqualTo(200)
            events.body!!["list"].values().map { it["version"].asInt() }.assert().containsExactly(1)
            // The gateways are bound to the acme query provider's backends.
            AcmeQueries.bindings.get().assert().isPositive()
        }
    }

    @Test
    fun `a provider bean backs the stores of its type`() {
        val host = startHost(
            "wow.stores.main.type" to "memory",
            "wow.stores.v.type" to "vendor",
            "wow.log.store" to "main",
            "wow.aggregates.[bank.account].log.store" to "v",
            sources = listOf(HostTestApp::class.java, VendorStores::class.java),
        )
        host.use {
            val vendor = host.context.getBean(HostBackends::class.java).stores.getValue("v")
            vendor.type.assert().isEqualTo("vendor")
            val id = host.post("/bank/account/open-account", """{"owner":"v"}""").body!!["ref"]["id"].asString()
            runBlocking {
                vendor.openedLog(BANK)!!.read(account.ref(Caller.DEFAULT_TENANT, id)).toList().assert().hasSize(1)
            }
        }
    }

    private fun eventually(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10.seconds.inWholeNanoseconds
        while (!condition()) {
            check(System.nanoTime() < deadline) { "The condition did not hold in time." }
            Thread.sleep(20)
        }
    }
}
