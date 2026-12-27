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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.store.StorePlacements
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.transport.HostClickHouseSinkTest
import me.ahoo.wow.spring.boot.transport.HostKafkaSinkTest
import me.ahoo.wow.spring.boot.transport.InMemoryTopicsAutoConfiguration
import me.ahoo.wow.spring.boot.transport.TransportAutoConfiguration
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Without `wow.log.partitions` a host opens each context's logs with the count its log store persisted (#10713), else
 * the default, and its topics and sinks take the count of the logs; with it, no store is asked.
 */
class HostPartitionAdoptionTest {
    private val account = AggregateType(BANK, "account")

    private fun backendsOf(vararg persisted: Pair<String, Int>, partitions: Int? = null): HostBackends =
        HostBackends.of(mapOf("main" to PersistedStore("main", persisted.toMap())), StoreLayout("main"), partitions)

    private fun HostBackends.asked(store: String = "main"): List<String> =
        (stores.getValue(store) as PersistedStore).asked

    @Test
    fun `a context's log should be opened with the persisted count, asked once, and a new one with the default`() {
        val backends = backendsOf(BANK to PERSISTED)
        backends.partitionsOf(BANK).assert().isEqualTo(PERSISTED)
        backends.factory.backends(BANK).log.partitions.assert().isEqualTo(PERSISTED)
        backends.partitionsOf(BANK).assert().isEqualTo(PERSISTED)

        backends.factory.backends("ledger").log.partitions.assert().isEqualTo(64)
        backends.partitionsOf("ledger").assert().isEqualTo(64)
        backends.asked().assert().containsExactly(BANK, "ledger")
    }

    @Test
    fun `a configured count should be the logs', no store asked for the one it persisted`() {
        val stores = mapOf("main" to PersistedStore("main", mapOf(BANK to PERSISTED)))
        val backends = StoreInstances.backends(stores, StorePlacements(), listOf(account), 64)
        backends.partitionsOf(BANK).assert().isEqualTo(64)
        backends.factory.backends(BANK).log.partitions.assert().isEqualTo(64)
        backends.asked().assert().isEmpty()
    }

    @Test
    fun `the default log store should be asked before the others, whose count is taken when it has none`() {
        fun partitionsWith(main: Map<String, Int>, other: Map<String, Int>): Int {
            val stores = mapOf("other" to PersistedStore("other", other), "main" to PersistedStore("main", main))
            val backends = HostBackends.of(stores, StoreLayout("main", logs = mapOf(account to "other")), null)
            val opened = backends.factory.backends(BANK)
            opened.groups.single().log.partitions.assert().isEqualTo(opened.log.partitions)
            backends.asked("other").size.assert().isEqualTo(if (BANK in main) 0 else 1)
            return opened.log.partitions
        }
        partitionsWith(main = emptyMap(), other = mapOf(BANK to PERSISTED)).assert().isEqualTo(PERSISTED)
        partitionsWith(main = mapOf(BANK to 8), other = mapOf(BANK to PERSISTED)).assert().isEqualTo(8)
        partitionsWith(main = emptyMap(), other = emptyMap()).assert().isEqualTo(64)
    }

    @Test
    fun `a store out of reach should fail the open, and be asked again by the next`() {
        val store = PersistedStore("main", mapOf(BANK to PERSISTED))
        val backends = HostBackends.of(mapOf("main" to store), StoreLayout("main"), null)
        store.unavailable = true
        assertThrows<StorageUnavailableException> { backends.factory.backends(BANK) }
        assertThrows<StorageUnavailableException> { backends.partitionsOf(BANK) }
        store.unavailable = false
        backends.factory.backends(BANK).log.partitions.assert().isEqualTo(PERSISTED)
    }

    @Test
    fun `without a store that says what it persisted the count should be the default, and a custom factory's count should be its log's`() {
        memoryHostBackends(null).factory.backends(BANK).log.partitions.assert().isEqualTo(64)
        // The application's own factory opens each context once and reports its log's count even before ServiceNode opens it.
        var opens = 0
        val delegate = memoryHostBackends(4).factory
        val own = HostBackends.of { context ->
            opens += 1
            delegate.backends(context)
        }
        own.partitionsOf(BANK).assert().isEqualTo(4)
        own.factory.backends(BANK).log.partitions.assert().isEqualTo(4)
        own.partitionsOf(BANK).assert().isEqualTo(4)
        opens.assert().isEqualTo(1)

        // Topics and sinks wired before ServiceNode opens contexts take the custom factory's log partition count.
        var wiredOpens = 0
        val wired = HostBackends.of { context ->
            wiredOpens += 1
            delegate.backends(context)
        }
        inMemory(manifest(BANK), wired).topicPartitions().assert().isEqualTo(4)
        wired.factory.backends(BANK).log.partitions.assert().isEqualTo(4)
        wiredOpens.assert().isEqualTo(1)

        val mismatched = HostBackends.of { context ->
            memoryHostBackends(if (context == BANK) 4 else 8).factory.backends(context)
        }
        kafka(manifest(BANK, "shop"), mismatched).run { context ->
            val messages = generateSequence(context.startupFailure) { it.cause }.map { it.message.orEmpty() }
            messages.joinToString().assert().contains("different partition counts", "$BANK=4", "shop=8")
        }
    }

    private fun manifest(vararg contexts: String, published: Boolean = true) = Manifest(
        service = ServiceInfo("bank-service"),
        contexts = contexts.map { context ->
            val streams = listOf(PublishedManifest("order", PublishedManifest.defaultTopic(context, "order")))
            ContextManifest(context, published = if (published) streams else emptyList())
        },
    )

    /** A node's topics in its JVM over [backends], with the contexts of [manifest]. */
    private fun inMemory(manifest: Manifest, backends: HostBackends?): ApplicationContextRunner =
        runner(InMemoryTopicsAutoConfiguration::class.java, manifest, backends)
            .withPropertyValues("spring.profiles.active=dev")

    /** A node's Kafka transport over [backends], with the contexts of [manifest]. */
    private fun kafka(manifest: Manifest, backends: HostBackends?): ApplicationContextRunner =
        runner(TransportAutoConfiguration::class.java, manifest, backends)
            .withPropertyValues("wow.kafka.bootstrap-servers=127.0.0.1:1")

    private fun runner(configuration: Class<*>, manifest: Manifest, backends: HostBackends?): ApplicationContextRunner {
        val runner = ApplicationContextRunner().withConfiguration(AutoConfigurations.of(configuration))
            .withBean(Manifest::class.java, { manifest })
            .withBean(StateMasks::class.java, { PayloadMasks.NONE })
        return if (backends == null) runner else runner.withBean(HostBackends::class.java, { backends })
    }

    private fun ApplicationContextRunner.topicPartitions(): Int {
        var size = 0
        run { context ->
            context.startupFailure.assert().isNull()
            size = runBlocking { context.getBean(InMemoryTopics::class.java).partitions("any").size }
        }
        return size
    }

    @Test
    fun `the topics in the JVM should have the logs' count when the contexts agree, else the default`() {
        val both = manifest(BANK, "shop", published = false)
        val agreeing = backendsOf(BANK to PERSISTED, "shop" to PERSISTED)
        inMemory(both, agreeing).topicPartitions().assert().isEqualTo(PERSISTED)
        inMemory(both, backendsOf(BANK to PERSISTED)).topicPartitions().assert().isEqualTo(64)
        inMemory(manifest(), backendsOf(BANK to PERSISTED)).topicPartitions().assert().isEqualTo(64)
        inMemory(both, backends = null).topicPartitions().assert().isEqualTo(64)

        val asked = backendsOf(BANK to PERSISTED)
        inMemory(both, asked).withPropertyValues("wow.log.partitions=4").topicPartitions().assert().isEqualTo(4)
        asked.asked().assert().isEmpty()
    }

    @Test
    fun `publishing contexts whose logs have different counts should fail the start, naming each and its count`() {
        val both = manifest(BANK, "shop")
        listOf(::inMemory, ::kafka).forEach { node ->
            node(both, backendsOf(BANK to PERSISTED, "shop" to 32)).run { context ->
                val messages = generateSequence(context.startupFailure) { it.cause }.map { it.message.orEmpty() }
                messages.joinToString().assert()
                    .contains("different partition counts", "$BANK=$PERSISTED", "shop=32", "wow.log.partitions")
            }
            // Counts that agree start, and so does a configured one, with no store asked.
            node(both, backendsOf(BANK to PERSISTED, "shop" to PERSISTED)).run { context ->
                context.startupFailure.assert().isNull()
                context.getBean(PublishedSinks::class.java).assert().isNotNull()
            }
            val asked = backendsOf(BANK to PERSISTED, "shop" to 32)
            node(both, asked).withPropertyValues("wow.log.partitions=16").run { context ->
                context.startupFailure.assert().isNull()
            }
            asked.asked().assert().isEmpty()
            // One that publishes nothing has no say, nor has a node without backends of the host's.
            val silent = manifest(BANK, "shop", published = false)
            node(silent, backendsOf(BANK to PERSISTED, "shop" to 32)).run { context ->
                context.startupFailure.assert().isNull()
            }
            node(both, null).run { context -> context.startupFailure.assert().isNull() }
        }
    }

    @Test
    fun `a host that sets no count should serve by the persisted one and publish by it to the topics in its JVM`(): Unit =
        runBlocking {
            persistedHost(HostClickHouseSinkTest.PublishingManifest::class.java).use { host ->
                host.node.context(BANK).log.partitions.assert().isEqualTo(PERSISTED)
                host.post("/bank/account/open-account", """{"owner":"kim"}""").status.assert().isEqualTo(200)
                val topics = host.context.getBean(InMemoryTopics::class.java)
                topics.partitions("wow.$BANK.commands").assert().hasSize(PERSISTED)
                val stream = PublishedManifest.defaultTopic(BANK, "account")
                val published = withTimeout(10.seconds) {
                    topics.partitions(stream).map { topics.read(stream, it, ReadPosition.First()) }.merge()
                        .filterIsInstance<SourceMessage>().first()
                }
                published.headers[EnvelopeHeaders.PARTITIONS].assert().isEqualTo("$PERSISTED")
            }
        }

    @Test
    fun `a host that sets no count should publish by the persisted one to its transport's topics`(): Unit = runBlocking {
        persistedHost(
            HostKafkaSinkTest.KafkaBeans::class.java,
            "wow.kafka.bootstrap-servers" to "127.0.0.1:1",
            "wow.kafka.ddl" to "none",
            "wow.ops.publish.enabled" to "false",
        ).use { host ->
            host.post("/bank/account/open-account", """{"owner":"kim"}""").status.assert().isEqualTo(200)
            val sent = host.context.getBean(HostKafkaSinkTest.KafkaBeans::class.java).sent
            withTimeout(10.seconds) { while (sent.isEmpty()) delay(5) }
            val message = sent.first().second
            message.headers[EnvelopeHeaders.PARTITIONS].assert().isEqualTo("$PERSISTED")
            message.partition.assert().isLessThan(PERSISTED)
        }
    }

    @Test
    fun `a host that sets a count should open its logs with it, whatever its store persisted`() {
        persistedHost(null, "wow.log.partitions" to 64).use { host ->
            host.node.context(BANK).log.partitions.assert().isEqualTo(64)
            val store = host.context.getBean(HostBackends::class.java).stores.values.single() as PersistedStore
            store.asked.assert().isEmpty()
        }
    }

    /** A host over a store that persisted [BANK]'s log with [PERSISTED] partitions, with the beans of [source]. */
    private fun persistedHost(source: Class<*>?, vararg properties: Pair<String, Any>): Host = startHost(
        "wow.backend" to PersistedStores.TYPE,
        *properties,
        sources = listOfNotNull(HostTestApp::class.java, PersistedStores::class.java, source),
    )

    /** The provider of the stores that persisted [BANK]'s log. */
    @Configuration(proxyBeanMethods = false)
    class PersistedStores {
        @Bean
        fun persistedStoreProvider(): StoreProvider = object : StoreProvider {
            override val type: String = TYPE

            override fun available(config: StoreConfig): Boolean = true

            override fun open(config: StoreConfig): Store = PersistedStore(config, mapOf(BANK to PERSISTED))
        }

        companion object {
            const val TYPE = "persisted"
        }
    }

    private companion object {
        /** A count another than the default's. */
        const val PERSISTED = 16
    }
}

/** A store in memory that says, as a durable one does, the count it [persisted] each context's log with. */
internal class PersistedStore(config: StoreConfig, private val persisted: Map<String, Int>) : Store(config) {
    constructor(name: String, persisted: Map<String, Int>) : this(StoreConfig(name, "persisted"), persisted)

    /** The contexts whose count it was asked, in turn. */
    val asked = CopyOnWriteArrayList<String>()

    @Volatile
    var unavailable: Boolean = false

    private val heldLogs = object : HeldLogs {
        override suspend fun placeOf(type: AggregateType): Any? = null

        override suspend fun types(): Set<AggregateType> = emptySet()

        override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? = null

        override fun partitionsOf(context: String): Int? {
            asked += context
            if (unavailable) throw StorageUnavailableException("The store $name does not answer.")
            return persisted[context]
        }
    }

    override val location: Any get() = this

    override val durable: Boolean get() = false

    override suspend fun probe() = Unit

    override fun <F : Any> facet(type: Class<F>): F? =
        if (type == HeldLogs::class.java) type.cast(heldLogs) else null

    override fun openCheckpoints(): Opened<CheckpointStore> = Opened.of(InMemoryCheckpointStore())

    override fun openLeases(): Opened<LeaseStore> = Opened.of(InMemoryLeaseStore())

    override fun openLedger(): Opened<FailureLedger> = Opened.of(InMemoryFailureLedger())

    override fun openReservations(): Opened<ReservationStore> = Opened.of(InMemoryReservationStore())

    override fun openLog(context: String, partitions: Int): Opened<EventLog> =
        Opened.of(InMemoryEventLog(partitions, context))

    override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(InMemorySnapshotStore())

    override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(InMemoryTimerStore())
}
