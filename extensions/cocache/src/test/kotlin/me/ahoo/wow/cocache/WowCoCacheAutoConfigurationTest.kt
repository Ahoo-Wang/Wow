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

package me.ahoo.wow.cocache

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.spring.boot.CoCacheAutoConfiguration
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewCache
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.read.StateMasks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.ResolvableType
import org.springframework.core.env.CompositePropertySource
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import java.time.Duration

/** The extension on CoCache's starter, its memory backend, with the contract of `shop` on the class path. */
class WowCoCacheAutoConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
        .withConfiguration(
            AutoConfigurations.of(CoCacheAutoConfiguration::class.java, WowCoCacheAutoConfiguration::class.java),
        )
        .withBean(QueryApi::class.java, { mockk<QueryApi>() })

    private val cacheOfOrders = ResolvableType.forClassWithGenerics(StateViewCache::class.java, OrderView::class.java)

    @Test
    fun `a service should inject the cache of each view its contracts name, with nothing declared`() {
        runner.withPropertyValues("cocache.backend=memory", "cocache.caches.[wow.shop.order].ttl=5s").run { context ->
            context.startupFailure.assert().isNull()
            val cache = context.getBeanProvider<StateViewCache<OrderView>>(cacheOfOrders).getObject()
            cache.name.assert().isEqualTo("wow.shop.order")
            cache.assert().isSameAs(context.getBean(StateViewCaches::class.java).of<OrderView>())
            context.containsBean(StateViewCacheRegistrar.beanNameOf("shop.order")).assert().isTrue()
            // Created at startup, so CoCache's starter knows the cache its settings name.
            val runtime = context.getBean(CacheRuntime::class.java)
            runtime.cacheNames.assert().contains("wow.shop.order")
            runtime.admin("wow.shop.order")!!.layered.assert().isTrue()
            runtime.policy("wow.shop.order")!!.ttl.assert().isEqualTo(Duration.ofSeconds(5))
            context.getBeansOfType(PublishedSinks::class.java).assert().isEmpty()
        }
    }

    @Test
    fun `a service on contract jars that list no view, as an api module without Kotlin builds, should start`() {
        // The api module of such a contract generates no view, so its contract jar holds the contract alone.
        runner.withClassLoader(ContractClassLoader(javaClass.classLoader)).withPropertyValues("cocache.backend=memory")
            .run { context ->
                context.startupFailure.assert().isNull()
                context.getBeanNamesForType(StateViewCache::class.java).assert().isEmpty()
            }
    }

    @Test
    fun `the caches should be created at startup, so the cache's own settings name them, even with lazy beans`() {
        runner.withInitializer { it.addBeanFactoryPostProcessor(LazyInitializationBeanFactoryPostProcessor()) }
            .withPropertyValues("cocache.backend=memory", "cocache.caches.[wow.shop.order].ttl=5s")
            .run { context ->
                context.startupFailure.assert().isNull()
                context.getBean(CacheRuntime::class.java).policy("wow.shop.order")!!.ttl.assert()
                    .isEqualTo(Duration.ofSeconds(5))
            }
    }

    @Test
    fun `the caches should refresh ahead only when the cache's own settings say so`() {
        runner.withPropertyValues("cocache.backend=memory", "cocache.defaults.cache.refresh-window=1m").run { context ->
            context.getBean(CacheRuntime::class.java).policy("wow.shop.order")!!.refreshWindow.assert().isNull()
        }
        runner.withPropertyValues("cocache.backend=memory", "cocache.caches.[wow.shop.order].refresh-window=3s")
            .run { context ->
                context.getBean(CacheRuntime::class.java).policy("wow.shop.order")!!.refreshWindow.assert()
                    .isEqualTo(Duration.ofSeconds(3))
            }
    }

    @ParameterizedTest
    @EnumSource
    fun `a miss should prefer the node's NodeQueryApi whenever present, falling back to an application QueryApi`(
        readers: Readers,
    ) {
        val node = mockk<NodeQueryApi>()
        every { node.of(any()) } throws IllegalStateException("read by the node")
        val client = mockk<QueryApi>()
        every { client.of(any()) } throws IllegalStateException("read by the client")
        val contracts = ApplicationContextRunner()
            .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
            .withConfiguration(
                AutoConfigurations.of(CoCacheAutoConfiguration::class.java, WowCoCacheAutoConfiguration::class.java),
            )
            .withPropertyValues("cocache.backend=memory")
        // The application's client is registered first, so a pick of the first bean takes it.
        val withClient = contracts.withBean(
            "peerQueryApi",
            QueryApi::class.java,
            { client },
            { it.isPrimary = readers.primary },
        )
        val runner = when (readers) {
            Readers.ONE_CLIENT -> withClient
            Readers.PRIMARY_CLIENT, Readers.CLIENT_AND_NODE ->
                withClient.withBean("wowQueryApi", NodeQueryApi::class.java, { node })
            Readers.TWO_CLIENTS -> withClient.withBean("otherQueryApi", QueryApi::class.java, { client })
            Readers.TWO_PRIMARY ->
                withClient.withBean("otherQueryApi", QueryApi::class.java, { client }, { it.isPrimary = true })
                    .withBean("wowQueryApi", NodeQueryApi::class.java, { node })
            Readers.NONE -> contracts
        }
        runner.run { context ->
            context.startupFailure.assert().isNull()
            val caches = context.getBean(StateViewCaches::class.java)
            readerOf(caches, "o-1").assert().contains(readers.reads)
        }
    }

    /** What read the miss of [id]: the failure the reader threw, or the failure to pick one. */
    private fun readerOf(caches: StateViewCaches, id: String): String {
        val failure = runCatching { runBlocking { caches.of<OrderView>().get(StateKey("t", id)) } }.exceptionOrNull()
        return generateSequence(failure) { it.cause }
            .joinToString(" / ") { "${it.javaClass.simpleName}: ${it.message}" }
    }

    /** The query APIs of the application, and what reads a miss among them (#8036). */
    enum class Readers(val primary: Boolean, val reads: String) {
        /** Its own client alone (no NodeQueryApi): falls back to the application's QueryApi. */
        ONE_CLIENT(false, "read by the client"),

        /** Its own @Primary client beside the node's: prefers the node's NodeQueryApi (#8036). */
        PRIMARY_CLIENT(true, "read by the node"),

        /** Its own client beside the node's, neither primary: prefers the node's NodeQueryApi. */
        CLIENT_AND_NODE(false, "read by the node"),

        /** Two clients of its own, neither primary, no node's: no unique bean. */
        TWO_CLIENTS(false, "NoUniqueBeanDefinitionException"),

        /** Its own client and another, both primary, beside the node's: prefers the node's NodeQueryApi. */
        TWO_PRIMARY(true, "read by the node"),

        /** None: no bean. */
        NONE(false, "NoSuchBeanDefinitionException"),
    }

    @Test
    fun `a service with a runtime of its own, without CoCache's starter, should get the caches on that runtime`() {
        val runtime = runtimeOn(me.ahoo.cocache.core.memory.InMemoryBackend())
        ApplicationContextRunner()
            .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
            .withConfiguration(AutoConfigurations.of(WowCoCacheAutoConfiguration::class.java))
            .withBean(QueryApi::class.java, { mockk<QueryApi>() })
            .withBean(CacheRuntime::class.java, { runtime })
            .run { context ->
                context.startupFailure.assert().isNull()
                context.getBeanProvider<StateViewCache<OrderView>>(cacheOfOrders).getObject().name
                    .assert().isEqualTo("wow.shop.order")
                runtime.cacheNames.assert().contains("wow.shop.order")
            }
        runtime.close()
    }

    @Test
    fun `a service that does not run CoCache should get nothing`() {
        runner.run { context ->
            context.startupFailure.assert().isNull()
            context.getBeansOfType(StateViewCaches::class.java).assert().isEmpty()
            context.containsBean(StateViewCacheRegistrar.beanNameOf("shop.order")).assert().isFalse()
        }
    }

    @Test
    fun `CoCache in the parent context alone should give the child context nothing`() {
        runtimeOn(me.ahoo.cocache.core.memory.InMemoryBackend()).use { runtime ->
            ApplicationContextRunner().withBean(CacheRuntime::class.java, { runtime }).run { parent ->
                ApplicationContextRunner().withParent(parent)
                    .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
                    .withConfiguration(AutoConfigurations.of(WowCoCacheAutoConfiguration::class.java))
                    .withBean(QueryApi::class.java, { mockk<QueryApi>() })
                    .withPropertyValues("wow.cocache.publish=shop.order")
                    .run { child ->
                        child.startupFailure.assert().isNull()
                        child.getBeansOfType(StateViewCaches::class.java).assert().isEmpty()
                        child.getBeansOfType(PublishedSinks::class.java).assert().isEmpty()
                    }
            }
        }
    }

    @Test
    fun `the owner should write the states it publishes through a sink subscription of its own`() {
        runner.withBean(Manifest::class.java, { shopManifest() }).withBean(StateMasks::class.java, { NO_MASKS })
            .withPropertyValues("cocache.backend=memory", "wow.cocache.publish[0]=shop.order")
            .run { context ->
                context.startupFailure.assert().isNull()
                context.getBean(
                    PublishedSinks::class.java
                ).toString().assert().isEqualTo("PublishedSinks(wow.cocache-sink)")
            }
    }

    @Test
    fun `a listed aggregate type the service does not serve should fail the startup, naming the key`() {
        runner.withBean(Manifest::class.java, { Manifest() }).withBean(StateMasks::class.java, { NO_MASKS })
            .withPropertyValues("cocache.backend=memory", "wow.cocache.publish=shop.order")
            .run { context ->
                val failure = generateSequence(
                    context.startupFailure
                ) { it.cause }.filterIsInstance<WowConfigurationException>()
                failure.first().message.assert().contains("wow.cocache.publish")
            }
    }

    @Test
    fun `the sinks should refuse a type with no view, or a name that is no type`() {
        val runtime = runtimeOn(me.ahoo.cocache.core.memory.InMemoryBackend())
        val caches = StateViewCaches(CoCacheFactory(runtime)) { mockk() }
        val views = mapOf(ORDER to OrderView::class.java)
        fun sinksOf(publish: String, views: Map<AggregateType, Class<*>>) =
            runCatching {
                WowCoCacheAutoConfiguration.sinksOf(
                    listOf(publish),
                    HOUR,
                    shopManifest(),
                    views,
                    caches,
                    NO_MASKS,
                    EPOCH_CLOCK,
                )
            }
        val published = sinksOf("shop.order", views).getOrThrow()
        published.toString().assert().isEqualTo("PublishedSinks(wow.cocache-sink)")
        val model = mockk<AggregateModel<Any>> {
            every { type } returns ORDER
        }
        val contextNode = mockk<ContextNode>(relaxed = true) {
            every { context } returns "shop"
            every { models } returns listOf(model)
            every { logGroups } returns listOf(
                mockk {
                    every { types } returns setOf(ORDER)
                    every { log } returns InMemoryEventLog(partitions = 1)
                },
            )
            every { stateReader(any()) } answers {
                val readerName = firstArg<String>()
                mockk<SharedStateReader>(relaxed = true) { every { reader } returns readerName }
            }
        }
        published.factory.subscriptions(contextNode).map { it.name }.assert().containsExactly("wow.cocache-sink.order")
        (sinksOf("shop.order", emptyMap()).exceptionOrNull() as WowConfigurationException).message.assert()
            .contains("no contract on the class path")
        (sinksOf("order", views).exceptionOrNull() as WowConfigurationException).message.assert()
            .contains("qualified name")
        runtime.close()
    }

    @Test
    fun `the published types should be a YAML list or a comma-separated value`() {
        val listed = MockEnvironment().withProperty("wow.cocache.publish[0]", "shop.order")
            .withProperty("wow.cocache.publish[1]", " shop.cart ")
        WowCoCacheAutoConfiguration.publishOf(listed).assert().containsExactly("shop.order", "shop.cart")
        val joined = MockEnvironment().withProperty("wow.cocache.publish", "shop.order,shop.order, ,shop.cart")
        WowCoCacheAutoConfiguration.publishOf(joined).assert().containsExactly("shop.order", "shop.cart")
        WowCoCacheAutoConfiguration.publishOf(MockEnvironment()).assert().isEmpty()
    }

    @Test
    fun `higher-precedence env var should override or disable lower-precedence YAML publish list (#9315)`() {
        val overrideWithCsv = StandardEnvironment().apply {
            propertySources.addLast(
                MapPropertySource(
                    "application.yaml",
                    mapOf("wow.cocache.publish[0]" to "shop.order", "wow.cocache.publish[1]" to "shop.cart"),
                ),
            )
            propertySources.replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    mapOf("WOW_COCACHE_PUBLISH" to "shop.payment"),
                ),
            )
            ConfigurationPropertySources.attach(this)
        }
        val boundCsv = Binder.get(overrideWithCsv)
            .bind(WowCoCacheProperties.PREFIX, WowCoCacheProperties::class.java).get().publish
        boundCsv.assert().containsExactly("shop.payment")
        WowCoCacheAutoConfiguration.publishOf(overrideWithCsv).assert()
            .describedAs("WOW_COCACHE_PUBLISH should override application.yaml list")
            .isEqualTo(boundCsv)

        val overrideEmpty = StandardEnvironment().apply {
            propertySources.addLast(
                MapPropertySource("application.yaml", mapOf("wow.cocache.publish[0]" to "shop.order")),
            )
            propertySources.replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    mapOf("WOW_COCACHE_PUBLISH" to ""),
                ),
            )
            ConfigurationPropertySources.attach(this)
        }
        val boundEmpty = Binder.get(overrideEmpty)
            .bind(WowCoCacheProperties.PREFIX, WowCoCacheProperties::class.java).get().publish
        boundEmpty.assert().isEmpty()
        WowCoCacheAutoConfiguration.publishOf(overrideEmpty).assert()
            .describedAs("WOW_COCACHE_PUBLISH=\"\" should disable application.yaml list")
            .isEqualTo(boundEmpty)
    }

    @Test
    fun `higher-precedence shorter list or indexed env var should replace lower-precedence YAML list (#9315)`() {
        val overrideShorterList = StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource(
                    "application.yaml",
                    mapOf("wow.cocache.publish[0]" to "shop.order", "wow.cocache.publish[1]" to "shop.cart"),
                ),
            )
            propertySources.addFirst(
                MapPropertySource("application-prod.yaml", mapOf("wow.cocache.publish[0]" to "shop.payment")),
            )
            ConfigurationPropertySources.attach(this)
        }
        val boundList = Binder.get(overrideShorterList)
            .bind(WowCoCacheProperties.PREFIX, WowCoCacheProperties::class.java).get().publish
        boundList.assert().containsExactly("shop.payment")
        WowCoCacheAutoConfiguration.publishOf(overrideShorterList).assert()
            .describedAs("application-prod.yaml shorter list should replace application.yaml list")
            .isEqualTo(boundList)

        val overrideIndexedEnv = StandardEnvironment().apply {
            propertySources.addLast(
                MapPropertySource(
                    "application.yaml",
                    mapOf("wow.cocache.publish[0]" to "shop.order", "wow.cocache.publish[1]" to "shop.cart"),
                ),
            )
            propertySources.replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    mapOf("WOW_COCACHE_PUBLISH_0" to "shop.payment"),
                ),
            )
            ConfigurationPropertySources.attach(this)
        }
        val boundIndexedEnv = Binder.get(overrideIndexedEnv)
            .bind(WowCoCacheProperties.PREFIX, WowCoCacheProperties::class.java).get().publish
        boundIndexedEnv.assert().containsExactly("shop.payment")
        WowCoCacheAutoConfiguration.publishOf(overrideIndexedEnv).assert()
            .describedAs("WOW_COCACHE_PUBLISH_0 should override application.yaml list")
            .isEqualTo(boundIndexedEnv)
    }

    @Test
    fun `CompositePropertySource should preserve child source precedence and resolve placeholders (#9315)`() {
        val composite = CompositePropertySource("composite").apply {
            addPropertySource(
                MapPropertySource("override", mapOf("wow.cocache.publish" to "\${target.publish:shop.payment}")),
            )
            addPropertySource(
                MapPropertySource(
                    "base",
                    mapOf("wow.cocache.publish[0]" to "shop.order", "wow.cocache.publish[1]" to "shop.cart"),
                ),
            )
        }
        val withComposite = StandardEnvironment().apply {
            propertySources.addFirst(composite)
            propertySources.addFirst(MapPropertySource("vars", mapOf("target.publish" to "shop.invoice")))
            ConfigurationPropertySources.attach(this)
        }
        WowCoCacheAutoConfiguration.publishOf(withComposite).assert().containsExactly("shop.invoice")
    }

    @Test
    fun `publishOf should read collection, array and non-string property values from a MapPropertySource (#9315)`() {
        val fromCollection = StandardEnvironment().apply {
            val values = listOf("shop.order", null, "\${p:shop.cart}", StringBuilder("shop.pay"))
            propertySources.addFirst(MapPropertySource("app", mapOf("wow.cocache.publish" to values)))
            ConfigurationPropertySources.attach(this)
        }
        WowCoCacheAutoConfiguration.publishOf(fromCollection).assert()
            .containsExactly("shop.order", "shop.cart", "shop.pay")

        // An ArrayList is a List<Object> already, so Binder hands its elements over as they are.
        val fromArrayList = StandardEnvironment().apply {
            val values = arrayListOf("shop.order", null, "\${p:shop.cart}", StringBuilder("shop.pay"))
            propertySources.addFirst(MapPropertySource("app", mapOf("wow.cocache.publish" to values)))
            ConfigurationPropertySources.attach(this)
        }
        WowCoCacheAutoConfiguration.publishOf(fromArrayList).assert()
            .containsExactly("shop.order", "shop.cart", "shop.pay")

        val fromArray = StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource("app", mapOf("wow.cocache.publish" to arrayOf("shop.order", null, "shop.payment"))),
            )
            ConfigurationPropertySources.attach(this)
        }
        WowCoCacheAutoConfiguration.publishOf(fromArray).assert().containsExactly("shop.order", "shop.payment")

        val fromNonStringScalar = StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource("app", mapOf("wow.cocache.publish" to StringBuilder("shop.order, shop.cart"))),
            )
            ConfigurationPropertySources.attach(this)
        }
        WowCoCacheAutoConfiguration.publishOf(fromNonStringScalar).assert().containsExactly("shop.order", "shop.cart")
    }

    @Test
    fun `publishOf should fall back cleanly on a plain non-ConfigurableEnvironment (#9315)`() {
        fun plainEnv(values: Map<String, String>): Environment = mockk<Environment>().also { env ->
            every { env.getProperty(any()) } answers { values[firstArg()] }
        }
        WowCoCacheAutoConfiguration.publishOf(
            plainEnv(mapOf("wow.cocache.publish" to "shop.order, shop.cart", "wow.cocache.publish[0]" to "shop.other")),
        ).assert().containsExactly("shop.order", "shop.cart")
        WowCoCacheAutoConfiguration.publishOf(
            plainEnv(mapOf("wow.cocache.publish" to "", "wow.cocache.publish[0]" to "shop.order")),
        ).assert().isEmpty()
        WowCoCacheAutoConfiguration.publishOf(
            plainEnv(mapOf("wow.cocache.publish[0]" to "shop.order", "wow.cocache.publish[1]" to " shop.cart ")),
        ).assert().containsExactly("shop.order", "shop.cart")
        WowCoCacheAutoConfiguration.publishOf(plainEnv(emptyMap())).assert().isEmpty()
    }

    @Test
    fun `the lifetime of the written states should be a duration as Spring writes one, else an hour`() {
        WowCoCacheAutoConfiguration.ttlOf(MockEnvironment()).assert().isEqualTo(Duration.ofHours(1))
        WowCoCacheAutoConfiguration.ttlOf(MockEnvironment().withProperty("wow.cocache.ttl", "10m"))
            .assert().isEqualTo(Duration.ofMinutes(10))
        WowCoCacheAutoConfiguration.ttlOf(MockEnvironment().withProperty("wow.cocache.ttl", "PT1H"))
            .assert().isEqualTo(Duration.ofHours(1))
        listOf("soon", "0s").forEach { value ->
            assertThrows<WowConfigurationException> {
                WowCoCacheAutoConfiguration.ttlOf(MockEnvironment().withProperty("wow.cocache.ttl", value))
            }.message.assert().contains("wow.cocache.ttl")
        }
    }

    @Test
    fun `an unparseable lifetime should name its setting without echoing the raw value (#8805)`() {
        val secret = "s3cret"
        val unparsed = "http://admin:$secret@[bad/"
        val failure = assertThrows<WowConfigurationException> {
            WowCoCacheAutoConfiguration.ttlOf(MockEnvironment().withProperty("wow.cocache.ttl", unparsed))
        }
        failure.key.assert().isEqualTo("wow.cocache.ttl")
        failure.value.assert().isNull()
        failure.message.assert()
            .contains("wow.cocache.ttl")
            .doesNotContain(secret)
            .doesNotContain("http://admin")
        // A value that converts to a duration but is not positive still reports the parsed duration text.
        val zero = assertThrows<WowConfigurationException> {
            WowCoCacheAutoConfiguration.ttlOf(MockEnvironment().withProperty("wow.cocache.ttl", "0s"))
        }
        zero.key.assert().isEqualTo("wow.cocache.ttl")
        zero.value.assert().isEqualTo("0s")
        zero.message.assert().contains("wow.cocache.ttl").contains("0s")
    }
}
