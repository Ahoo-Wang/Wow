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

package me.ahoo.wow.spring.boot.node

import com.mongodb.client.MongoClient
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.MissingDependencyException
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.ClusterOptions
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.Routing
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.store.BackendSelection
import me.ahoo.wow.runtime.subscription.BackpressureOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.wait.UnknownContexts
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.AggregateIdGeneratorSource
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.BankModels
import me.ahoo.wow.spring.boot.DecidedCommands
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.store.MemoryStoreProvider
import me.ahoo.wow.spring.boot.store.StoreProviders
import me.ahoo.wow.spring.boot.store.memoryHostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import java.net.InetAddress
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class BackendSelectionTest {
    /** The backend [configured] selects when a PostgreSQL ([postgres]) or MongoDB ([mongo]) bean is there. */
    private fun select(configured: String, postgres: Boolean, mongo: Boolean, memoryOptIn: String? = null): String {
        val resources = object : StoreResources {
            override fun has(type: Class<*>): Boolean =
                postgres && type == DataSource::class.java || mongo && type == MongoClient::class.java

            override fun <T : Any> resource(type: Class<T>, name: String?, key: String): T = error("not opened")
        }
        return BackendSelection.select(configured, providers.stores, resources, memoryOptIn)
    }

    /** Memory's, and PostgreSQL's and MongoDB's from the classpath. */
    private val providers = StoreProviders.load(javaClass.classLoader)

    @Test
    fun `auto should pick the backend whose bean the application has`() {
        select("auto", postgres = true, mongo = false).assert().isEqualTo("postgres")
        select("auto", postgres = false, mongo = true).assert().isEqualTo("mongo")
        select("auto", postgres = false, mongo = false, memoryOptIn = "profile dev").assert().isEqualTo("memory")
    }

    @Test
    fun `auto without a durable backend should fail unless a development node opts in to memory`() {
        // Review R3.5-1: auto fell back to memory with a warning, and lost every command on a restart.
        val none = assertThrows<WowConfigurationException> { select("auto", postgres = false, mongo = false) }
        none.key.assert().isEqualTo(BackendSelection.BACKEND)
        none.reason.assert().isEqualTo(BackendSelection.NO_DURABLE_BACKEND)
        none.fix.assert().isEqualTo(BackendSelection.NO_DURABLE_BACKEND_FIX)
        select("memory", postgres = false, mongo = false).assert().isEqualTo("memory")
        // Memory never claims to back a node by itself: only a named backend or a development opt-in takes it.
        MemoryStoreProvider().available(StoreConfig.of("default", "memory")).assert().isFalse()
    }

    @Test
    fun `a development profile, and nothing else, should opt in to memory`() {
        val dev = setOf("dev", "test")
        BackendSelection.memoryOptIn(listOf("prod", "test"), dev).assert().isEqualTo("profile test")
        BackendSelection.memoryOptIn(listOf("dev", "test"), dev).assert().isEqualTo("profile dev, test")
        BackendSelection.memoryOptIn(listOf("prod"), dev).assert().isNull()
        BackendSelection.memoryOptIn(emptyList(), dev).assert().isNull()
    }

    @Test
    fun `auto should refuse two backends`() {
        assertThrows<IllegalStateException> { select("auto", postgres = true, mongo = true) }
            .message.assert().contains("postgres", "mongo")
    }

    @Test
    fun `a configured backend should be taken when it is available`() {
        select("postgres", postgres = true, mongo = true).assert().isEqualTo("postgres")
        select("MONGO", postgres = true, mongo = true).assert().isEqualTo("mongo")
        select("memory", postgres = true, mongo = true).assert().isEqualTo("memory")
    }

    @Test
    fun `a configured backend should fail when it is not available`() {
        val unavailable = assertThrows<WowConfigurationException> { select("postgres", postgres = false, mongo = true) }
        unavailable.key.assert().isEqualTo(BackendSelection.BACKEND)
        unavailable.value.assert().isEqualTo("postgres")
        unavailable.reason.assert().isEqualTo(
            "The backend postgres needs wow-postgres on the classpath and a DataSource bean."
        )
        assertThrows<IllegalStateException> { select("mongo", postgres = true, mongo = false) }
            .message.assert().contains("a MongoClient bean")
        assertThrows<IllegalStateException> { select("nope", postgres = true, mongo = false) }
            .message.assert().contains("No store provider offers the store type nope")
        assertThrows<IllegalStateException> {
            BackendSelection.select(
                "postgres",
                mapOf("memory" to MemoryStoreProvider()),
                StoreResources.NONE
            )
        }.message.assert().startsWith("The store type postgres needs wow-postgres on the classpath.")
    }

    @Test
    fun `the router should follow the backend`() {
        val properties = WowProperties()
        CommandRoutings.routing(properties, local = true).assert().isEqualTo(Routing.LOCAL)
        CommandRoutings.routing(properties, local = false).assert().isEqualTo(Routing.PARTITIONED)
        properties.routing = WowProperties.CommandRouting.LOCAL
        CommandRoutings.routing(properties, local = false).assert().isEqualTo(Routing.LOCAL)
        CommandRoutings.routing(properties, local = true).assert().isEqualTo(Routing.LOCAL)
        properties.routing = WowProperties.CommandRouting.TOPIC
        CommandRoutings.routing(properties, local = false).assert().isEqualTo(Routing.PARTITIONED)
        properties.routing = WowProperties.CommandRouting.PARTITIONED
        assertThrows<IllegalStateException> { CommandRoutings.routing(properties, local = true) }
        // An aggregate type's partitioned or local is the node's, so it must be the node's.
        properties.aggregates["bank.account"] = AggregateProperties().apply { routing = WowProperties.CommandRouting.LOCAL }
        assertThrows<WowConfigurationException> { CommandRoutings.routing(properties, local = false) }
            .key.assert().isEqualTo("wow.aggregates.[bank.account].routing")
        properties.aggregates["bank.account"]!!.routing = WowProperties.CommandRouting.PARTITIONED
        CommandRoutings.routing(properties, local = false).assert().isEqualTo(Routing.PARTITIONED)
    }

    @Test
    fun `the memory backends should open each context once`() {
        val backends = memoryHostBackends(4)
        val bank = backends.factory.backends("bank")
        backends.factory.backends("bank").assert().isSameAs(bank)
        val ledger = backends.factory.backends("ledger")
        ledger.log.assert().isNotSameAs(bank.log)
        ledger.leases.assert().isSameAs(bank.leases)
        bank.log.partitions.assert().isEqualTo(4)
        backends.contexts.keys.assert().containsExactlyInAnyOrder("bank", "ledger")
        backends.createSchemas()
    }

    @Test
    fun `the application's backend factory should be opened once per context`() {
        var opened = 0
        val memory = memoryHostBackends(2)
        val backends = HostBackends.of { context ->
            opened++
            memory.factory.backends(context)
        }
        backends.factory.backends("bank")
        backends.factory.backends("bank")
        opened.assert().isEqualTo(1)
        backends.type.assert().isNull()
        backends.local.assert().isFalse()
    }

    @Test
    fun `the processors on the class path should be registered beside the application's subscriptions`() {
        val models = BankModels().models(Dependencies.of(DecidedCommands()))
        val providers = ModelProvider.load()
        val discovered = NodeService.bindings(providers, Dependencies.NONE, Manifest(), emptyList())
        discovered.assert().isInstanceOf(SubscriptionBindings::class.java)
        discovered.stateReaders(BANK, models).assert().isEmpty()
        val application = object : SubscriptionFactory {
            override fun subscriptions(context: ContextNode) = emptyList<Subscription>()

            override fun stateReaders(context: String, models: List<AggregateModel<*>>) =
                mapOf("app" to models.map { it.type }.toSet())
        }
        val both = NodeService.bindings(
            providers,
            Dependencies.NONE,
            Manifest(),
            listOf(application, application)
        )
        both.assert().isNotInstanceOf(SubscriptionBindings::class.java)
        both.stateReaders(BANK, models).assert().isEqualTo(mapOf("app" to setOf(AggregateType(BANK, "account"))))
    }
}

class BeanFactoryDependenciesTest {
    private val beanFactory = DefaultListableBeanFactory()
    private val dependencies = BeanFactoryDependencies(beanFactory)

    @Test
    fun `a dependency should be the only bean of its type`() {
        beanFactory.registerSingleton("clock", java.time.Clock.systemUTC())
        dependencies.get(java.time.Clock::class.java).assert().isSameAs(java.time.Clock.systemUTC())
        dependencies.find(StringBuilder::class.java, null).assert().isNull()
        assertThrows<MissingDependencyException> { dependencies.get(StringBuilder::class.java) }
    }

    @Test
    fun `a named dependency should be the bean of that name and type`() {
        beanFactory.registerSingleton("first", StringBuilder("1"))
        beanFactory.registerSingleton("second", StringBuilder("2"))
        dependencies.get(StringBuilder::class.java, "second").toString().assert().isEqualTo("2")
        dependencies.find(StringBuilder::class.java, "third").assert().isNull()
        dependencies.find(Integer::class.java, "first").assert().isNull()
    }

    @Test
    fun `several beans of a type should need a name unless one is primary`() {
        beanFactory.registerSingleton("first", StringBuilder("1"))
        beanFactory.registerSingleton("second", StringBuilder("2"))
        assertThrows<IllegalStateException> { dependencies.find(StringBuilder::class.java, null) }
        beanFactory.registerBeanDefinition(
            "primary",
            RootBeanDefinition(StringBuilder::class.java) { StringBuilder("p") }.apply { isPrimary = true },
        )
        dependencies.get(StringBuilder::class.java).toString().assert().isEqualTo("p")
    }
}

class WowPropertiesTest {
    private fun bind(vararg properties: Pair<String, String>): WowProperties =
        Binder(MapConfigurationPropertySource(properties.toMap())).bind("wow", WowProperties::class.java)
            .orElse(null) ?: WowProperties()

    @Test
    fun `the defaults should be the runtime's`() {
        val properties = WowProperties()
        properties.backend.assert().isEqualTo("auto")
        properties.internal.port.assert().isEqualTo(9090)
        // Unset: an existing log's own count, a new one's WowProperties.DEFAULT_PARTITIONS.
        properties.log.partitions.assert().isNull()
        WowProperties.DEFAULT_PARTITIONS.assert().isEqualTo(64)
        properties.cluster.options().assert().isEqualTo(ClusterOptions())
        properties.subscription.options().assert().isEqualTo(SubscriptionOptions())
        properties.tenant.default.assert().isEqualTo("(0)")
        properties.wait.defaultTimeout.assert().isEqualTo(Duration.ofSeconds(10))
        properties.wait.maxTimeout.assert().isEqualTo(Duration.ofSeconds(60))
        properties.wait.maxHops.assert().isEqualTo(16)
        properties.wait.unknownContexts.assert().isEqualTo(UnknownContexts.ALLOW)
        // The public port serves no Manifest unless told to; the internal port serves it to the cluster's services.
        properties.http.manifest.enabled.assert().isFalse()
        properties.http.openapi.enabled.assert().isTrue()
    }

    @Test
    fun `the wow namespace should bind`() {
        val properties = bind(
            "wow.service" to "svc",
            "wow.node.id" to "n1",
            "wow.node.address" to "10.0.0.1:9191",
            "wow.internal.port" to "9191",
            "wow.backend" to "mongo",
            "wow.log.partitions" to "16",
            "wow.routing" to "local",
            "wow.cluster.lease-ttl" to "20s",
            "wow.cluster.drain-timeout" to "500ms",
            "wow.subscription.read-retry.error-after-attempts" to "3",
            "wow.subscription.read-retry.max-backoff" to "1s",
            "wow.subscription.systemic.failing-aggregates" to "0",
            "wow.subscription.systemic.window" to "30s",
            "wow.subscription.systemic.initial-backoff" to "2s",
            "wow.subscription.systemic.max-backoff" to "1m",
            "wow.subscription.systemic.max-inferred-pause" to "5m",
            "wow.http.errors.[shop.cart.full].status" to "409",
            "wow.http.request-facts[0]" to "X-App",
            "wow.aggregates.[shop.cart].tenant" to "t0",
        )
        properties.service.assert().isEqualTo("svc")
        properties.node.id.assert().isEqualTo("n1")
        properties.node.address.assert().isEqualTo("10.0.0.1:9191")
        properties.internal.port.assert().isEqualTo(9191)
        properties.backend.assert().isEqualTo("mongo")
        properties.log.partitions.assert().isEqualTo(16)
        properties.routing.assert().isEqualTo(WowProperties.CommandRouting.LOCAL)
        properties.subscription.readRetry.policy().maxAttempts.assert().isEqualTo(3)
        properties.cluster.options().leaseTtl.assert().isEqualTo(20.seconds)
        properties.cluster.options().drainTimeout.assert().isEqualTo(500.milliseconds)
        properties.subscription.options().readRetry.maxAttempts.assert().isEqualTo(3)
        properties.subscription.options().readRetry.maxBackoff.assert().isEqualTo(1.seconds)
        properties.subscription.options().systemic.assert().isEqualTo(
            SystemicFailureOptions(
                failingAggregates = 0,
                window = 30.seconds,
                initialBackoff = 2.seconds,
                maxBackoff = 60.seconds,
                maxInferredPause = 300.seconds,
            ),
        )
        bind().subscription.options().systemic.assert().isEqualTo(SystemicFailureOptions())
        properties.http.errors.getValue("shop.cart.full").status.assert().isEqualTo(409)
        properties.http.requestFacts.assert().containsExactly("X-App")
        properties.aggregates.getValue("shop.cart").tenant.assert().isEqualTo("t0")
    }

    @Test
    fun `the backpressure of the subscriptions should bind (D263)`() {
        val properties = bind(
            "wow.subscription.backpressure.max-attempts" to "5",
            "wow.subscription.backpressure.initial-backoff" to "50ms",
            "wow.subscription.backpressure.max-backoff" to "2s",
            "wow.subscription.backpressure.jitter" to "0.2",
            "wow.subscription.backpressure.min-concurrency" to "2",
        )
        properties.subscription.options().backpressure.assert().isEqualTo(
            BackpressureOptions(
                maxAttempts = 5,
                initialBackoff = 50.milliseconds,
                maxBackoff = 2.seconds,
                jitter = 0.2,
                minConcurrency = 2,
            ),
        )
        bind().subscription.options().backpressure.assert().isEqualTo(BackpressureOptions())
    }

    @Test
    fun `a subscription's start should bind by its context and name (D154)`() {
        val properties = bind(
            "wow.subscriptions.[shop.CartSaga.onOrderCreated].start" to "beginning",
            "wow.subscriptions.[shop.Audit.onEvent].start" to "2026-10-01T00:00:00Z",
            "wow.subscriptions.[shop.Mail.send].start" to "end",
            "wow.subscriptions.[shop.View.onEvent].start" to "",
        )
        properties.subscriptions.keys.assert()
            .containsExactlyInAnyOrder(
                "shop.CartSaga.onOrderCreated",
                "shop.Audit.onEvent",
                "shop.Mail.send",
                "shop.View.onEvent",
            )
        properties.subscription.options(properties.subscriptions).starts.assert().isEqualTo(
            mapOf(
                SubscriptionId("shop", "CartSaga.onOrderCreated") to SubscriptionStart.Beginning,
                SubscriptionId("shop", "Audit.onEvent") to SubscriptionStart.At(Instant.parse("2026-10-01T00:00:00Z")),
                SubscriptionId("shop", "Mail.send") to SubscriptionStart.End,
            ),
        )
        properties.subscription.options().starts.assert().isEmpty()
        val invalid = bind("wow.subscriptions.[shop.Mail.send].start" to "soon")
        val badStart = assertThrows<WowConfigurationException> { invalid.subscription.options(invalid.subscriptions) }
        badStart.key.assert().isEqualTo("wow.subscriptions.[shop.Mail.send].start")
        badStart.message.assert().contains("soon")
        // Through serviceNodeOptions the outer wow.subscription wrapper must keep the entry's start key (#9001).
        val nodeBadStart = assertThrows<WowConfigurationException> {
            invalid.serviceNodeOptions(Routing.PARTITIONED, emptySet(), transport = false)
        }
        nodeBadStart.key.assert().isEqualTo("wow.subscriptions.[shop.Mail.send].start")
        nodeBadStart.message.assert().contains("soon")
        // A name is unique within its context alone: a key without one names no subscription.
        val bare = bind("wow.subscriptions.[Mail].start" to "end")
        val unnamed = assertThrows<WowConfigurationException> { bare.subscription.options(bare.subscriptions) }
        unnamed.key.assert().isEqualTo("wow.subscriptions.[Mail]")
        unnamed.value.assert().isEqualTo("Mail")
        unnamed.fix.assert().contains("<context>.<name>")
    }

    @Test
    fun `a subscription's retry budget should bind by its context and name, over the global one (P3)`() {
        val properties = bind(
            "wow.subscription.retry.max-attempts" to "4",
            "wow.subscription.retry.timeout" to "30s",
            "wow.subscriptions.[shop.Mail.send].retry.max-attempts" to "2",
            "wow.subscriptions.[shop.Mail.send].retry.timeout" to "500ms",
            "wow.subscriptions.[shop.Audit.onEvent].retry.initial-backoff" to "1s",
            "wow.subscriptions.[shop.Audit.onEvent].retry.max-backoff" to "1m",
            "wow.subscriptions.[shop.Audit.onEvent].retry.multiplier" to "3.0",
            "wow.subscriptions.[shop.View.onEvent].start" to "end",
        )
        val options = properties.subscription.options(properties.subscriptions)
        options.retry.maxAttempts.assert().isEqualTo(4)
        options.retry.timeout.assert().isEqualTo(30.seconds)
        options.retries.assert().isEqualTo(
            mapOf(
                SubscriptionId("shop", "Mail.send") to HandlerRetry(maxAttempts = 2, timeout = 500.milliseconds),
                SubscriptionId("shop", "Audit.onEvent") to HandlerRetry(initialBackoff = 1.seconds, maxBackoff = 1.minutes, multiplier = 3.0),
            ),
        )
        WowProperties().subscription.retry.timeout.assert().isEqualTo(Duration.ofMinutes(5))
        RetryProperties.of(options.retry).timeout.assert().isEqualTo(Duration.ofSeconds(30))
    }

    @Test
    fun `a subscription's parked retries should take its own settings over the global ones, and the global ones where it is silent`() {
        val properties = bind(
            "wow.subscription.parked.max-retries" to "5",
            "wow.subscription.parked.initial-backoff" to "200ms",
            "wow.subscription.parked.claim-ttl" to "100ms",
            "wow.subscriptions.[shop.Mail.send].parked.max-retries" to "1",
            "wow.subscriptions.[shop.Audit.onEvent].parked.claim-ttl" to "2s",
            "wow.subscriptions.[shop.View.onEvent].start" to "end",
        )
        val parked = properties.subscription.options(properties.subscriptions).parked
        parked.spec.maxRetries.assert().isEqualTo(5)
        // Its own max-retries; the global backoff and claim TTL, which it does not set.
        val mail = parked.specs.getValue(SubscriptionId("shop", "Mail.send"))
        mail.maxRetries.assert().isEqualTo(1)
        mail.initialBackoff.assert().isEqualTo(200.milliseconds)
        mail.claimTtl.assert().isEqualTo(100.milliseconds)
        val audit = parked.specs.getValue(SubscriptionId("shop", "Audit.onEvent"))
        audit.maxRetries.assert().isEqualTo(5)
        audit.initialBackoff.assert().isEqualTo(200.milliseconds)
        audit.claimTtl.assert().isEqualTo(2.seconds)
        // A subscription that sets nothing of its parked retries has no spec of its own: the global one is its.
        parked.specs.keys.assert().containsExactlyInAnyOrder(
            SubscriptionId("shop", "Mail.send"),
            SubscriptionId("shop", "Audit.onEvent"),
        )
    }

    @Test
    fun `the in-memory topics should keep at least one message, refusing a retention below that with its key`() {
        bind("wow.memory.topic-retention" to "1").memory.topicRetention.assert().isEqualTo(1)
        // Refused where it is read, naming its key, rather than as a failure of binding.
        val refused = assertThrows<WowConfigurationException> {
            bind("wow.memory.topic-retention" to "0").memory.topicRetention
        }
        refused.key.assert().isEqualTo("wow.memory.topic-retention")
        refused.value.assert().isEqualTo(0)
    }

    @Test
    fun `a partition count that divides no slots should be refused with its key, as one the log keeps`() {
        bind().log.partitions.assert().isNull()
        val refused = assertThrows<WowConfigurationException> { bind("wow.log.partitions" to "3").log.partitions }
        refused.key.assert().isEqualTo("wow.log.partitions")
        refused.value.assert().isEqualTo(3)
        refused.message.assert().contains("fixed once the log is created").doesNotContain("split")
    }

    @Test
    fun `a fixed tenant should be of an aggregate type the node serves (D116)`() {
        val models = BankModels().models(Dependencies.of(DecidedCommands()))
        val account = AggregateType(BANK, "account")
        NodeAdmission.tenants(WowProperties(), models).fixedTenant(account).assert().isNull()
        val fixed = bind("wow.aggregates.[bank.account].tenant" to "t0")
        NodeAdmission.tenants(fixed, models).fixedTenant(account).assert().isEqualTo("t0")
        val unknown = bind("wow.aggregates.[shop.cart].tenant" to "t0")
        // The host's wording, which migrate-data's tenants shares (TenantPolicy.configured).
        assertThrows<IllegalStateException> { NodeAdmission.tenants(unknown, models) }
            .message.assert().isEqualTo(
                "wow.aggregates.[shop.cart].tenant names no aggregate type this node serves. Name one of the " +
                    "aggregate types this node serves: ${models.map { "${it.type.context}.${it.type.name}" }.toSet()}.",
            )
        val blank = WowProperties().apply { aggregates["bank.account"] = AggregateProperties().apply { tenant = " " } }
        assertThrows<IllegalStateException> { NodeAdmission.tenants(blank, models) }
            .message.assert().isEqualTo("wow.aggregates.[bank.account].tenant is blank. Name the tenant.")
    }

    @Test
    fun `an aggregate type's id generator should be the one its id-generator names (D171)`() {
        val models = BankModels().models(Dependencies.of(DecidedCommands()))
        val account = AggregateType(BANK, "account")
        val default = AggregateIdGenerator { "default" }
        val named = AggregateIdGenerator { "named" }
        val lookup = { name: String -> named.takeIf { name == "accounts" } }
        NodeAdmission.aggregateIdGenerators(WowProperties(), models, default, lookup).assert().isSameAs(default)
        val configured = bind("wow.aggregates.[bank.account].id-generator" to "accounts")
        NodeAdmission.aggregateIdGenerators(configured, models, default, lookup).next(account)
            .assert().isEqualTo("named")
        val tenantOnly = bind("wow.aggregates.[bank.account].tenant" to "t0")
        NodeAdmission.aggregateIdGenerators(tenantOnly, models, default, lookup).assert().isSameAs(default)
        val unknownName = bind("wow.aggregates.[bank.account].id-generator" to "missing")
        assertThrows<IllegalStateException> {
            NodeAdmission.aggregateIdGenerators(unknownName, models, default, lookup)
        }.message.assert().contains("names missing")
        val unknownType = bind("wow.aggregates.[shop.cart].id-generator" to "accounts")
        assertThrows<IllegalStateException> {
            NodeAdmission.aggregateIdGenerators(unknownType, models, default, lookup)
        }.message.assert().contains("shop.cart")
        val blank = bind("wow.aggregates.[bank.account].id-generator" to " ")
        assertThrows<IllegalStateException> {
            NodeAdmission.aggregateIdGenerators(blank, models, default, lookup)
        }.message.assert().contains("blank")
    }

    @Test
    fun `a generator's name should find its bean first, then a source's generator (D171)`() {
        val bean = AggregateIdGenerator { "bean" }
        val sourced = AggregateIdGenerator { "sourced" }
        val beans = DefaultListableBeanFactory().apply {
            registerSingleton("accounts", bean)
            registerSingleton("notAGenerator", "text")
        }
        val sources = listOf(
            AggregateIdGeneratorSource { null },
            AggregateIdGeneratorSource { name -> sourced.takeIf { name == "cosid-accounts" } },
        )
        val lookup = NodeAdmission.idGeneratorLookup(beans, sources)
        lookup("accounts").assert().isSameAs(bean)
        lookup("cosid-accounts").assert().isSameAs(sourced)
        lookup("notAGenerator").assert().isNull()
        NodeAdmission.idGeneratorLookup(beans, emptyList())("cosid-accounts").assert().isNull()
    }

    @Test
    fun `the node identity should default to the service name and this host`() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(MapPropertySource("test", mapOf("spring.application.name" to "app")))
        val properties = WowProperties().apply { internal.port = 9300 }
        val identity = NodeIdentity.of(properties, environment)
        identity.service.assert().isEqualTo("app")
        identity.node.assert().isNotBlank()
        // Without wow.node.address, the node advertises this host's address: a pod's IP (decision D319).
        identity.address.assert().isEqualTo("${InetAddress.getLocalHost().hostAddress}:9300")
        identity.bindHost.assert().isEqualTo(InetAddress.getLocalHost().hostAddress)
        NodeIdentity.of(properties, environment).node.assert().isNotEqualTo(identity.node)
        properties.internal.host = "127.0.0.1"
        NodeIdentity.of(properties, environment).address.assert().isEqualTo("127.0.0.1:9300")
    }

    @Test
    fun `the internal port should bind the node's member host unless wow internal host says otherwise`() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(MapPropertySource("test", mapOf("spring.application.name" to "app")))
        // Decision D195: by default, the host the node advertises, never every interface.
        val properties = WowProperties()
        val identity = NodeIdentity.of(properties, environment)
        identity.bindHost.assert().isEqualTo(identity.host).isNotEqualTo("0.0.0.0")
        properties.node.address = "10.0.0.1:9191"
        NodeIdentity.of(properties, environment).bindHost.assert().isEqualTo("10.0.0.1")
        properties.node.address = "[fd00::1]:9191"
        NodeIdentity.of(properties, environment).bindHost.assert().isEqualTo("fd00::1")
        properties.node.address = "node-1.shop:9191"
        NodeIdentity.of(properties, environment).bindHost.assert().isEqualTo("node-1.shop")
        // A blank wow.internal.host is not set.
        properties.internal.host = " "
        NodeIdentity.of(properties, environment).bindHost.assert().isEqualTo("node-1.shop")
        properties.node.address = " "
        NodeIdentity.of(properties, environment).let { it.bindHost.assert().isEqualTo(it.host) }
        properties.internal.host = "0.0.0.0"
        NodeIdentity.of(properties, environment).bindHost.assert().isEqualTo("0.0.0.0")
        properties.internal.host = "127.0.0.1"
        NodeIdentity.of(properties, environment).bindHost.assert().isEqualTo("127.0.0.1")
    }

    @Test
    fun `a node on a port the system chooses should learn its address once bound`() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(MapPropertySource("test", mapOf("spring.application.name" to "app")))
        val properties = WowProperties().apply {
            internal.port = 0
            internal.host = "127.0.0.1"
        }
        val identity = NodeIdentity.of(properties, environment)
        identity.address.assert().isNull()
        identity.host.assert().isEqualTo("127.0.0.1")
        identity.addressAt(41234).assert().isEqualTo("127.0.0.1:41234")
        properties.node.address = "10.0.0.1:9191"
        NodeIdentity.of(properties, environment).addressAt(41234).assert().isEqualTo("10.0.0.1:9191")
    }

    @Test
    fun `a forward timeout should stay unset unless the key is set`() {
        fun forward(vararg set: Pair<String, String>) =
            bind(*set).serviceNodeOptions(Routing.PARTITIONED, emptySet(), false).cluster.forwardTimeout
        forward().assert().isNull()
        forward("wow.wait.default-timeout" to "25s").assert().isNull()
        forward(
            "wow.wait.default-timeout" to "25s",
            "wow.cluster.forward-timeout" to "3s",
        ).assert().isEqualTo(3.seconds)
    }
}

class ShutdownTimeoutEnvironmentPostProcessorTest {
    private fun environment(vararg properties: Pair<String, Any>): StandardEnvironment = StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("test", properties.toMap()))
    }

    private fun timeout(environment: StandardEnvironment): Duration? {
        ShutdownTimeoutEnvironmentPostProcessor().postProcessEnvironment(environment, SpringApplication())
        return ShutdownTimeoutEnvironmentPostProcessor.configured(environment)
    }

    @Test
    fun `the shutdown phase should be the node's stop bound, whichever of its terms is raised`() {
        mapOf(
            emptyArray<Pair<String, Any>>() to 90L,
            arrayOf<Pair<String, Any>>("wow.wait.max-timeout" to "120s") to 150L,
            arrayOf<Pair<String, Any>>("wow.cluster.drain-timeout" to "20s") to 120L,
            arrayOf<Pair<String, Any>>("wow.subscription.stop-timeout" to "40s") to 120L,
        ).forEach { (set, seconds) ->
            val phase = timeout(environment(*set))
            phase.assert().isEqualTo(Duration.ofSeconds(seconds))
            // Never below the bound of the options the host gives the node.
            val node = WowProperties.of(environment(*set)).serviceNodeOptions(Routing.PARTITIONED, emptySet(), false)
            phase.assert().isGreaterThanOrEqualTo(node.stopBound.toJavaDuration())
        }
    }

    @Test
    fun `a setting the node's options refuse should leave the phase unset, for the node's assembly to refuse`() {
        listOf(
            "wow.wait.max-timeout" to "0s",
            "wow.wait.max-timeout" to "500us",
            "wow.wait.default-timeout" to "500us",
            "wow.cluster.drain-timeout" to "5m",
            "wow.subscription.stop-timeout" to "-1s",
        ).forEach { timeout(environment(it)).assert().isNull() }
    }

    @Test
    fun `a shutdown timeout the application sets should be kept`() {
        timeout(environment("spring.lifecycle.timeout-per-shutdown-phase" to "5s"))
            .assert().isEqualTo(Duration.ofSeconds(5))
    }
}
