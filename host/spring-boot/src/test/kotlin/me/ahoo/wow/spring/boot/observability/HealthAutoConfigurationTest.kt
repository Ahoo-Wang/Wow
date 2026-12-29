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

package me.ahoo.wow.spring.boot.observability

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.admission.AdaptiveQueryLimit
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.query.store.QueryStores
import me.ahoo.wow.runtime.cluster.ForwardReply
import me.ahoo.wow.runtime.cluster.Refusal
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.store.WritePressure
import me.ahoo.wow.spi.store.WritePressureSample
import me.ahoo.wow.spring.boot.WowPropertiesConfiguration
import org.junit.jupiter.api.Test
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor
import org.springframework.boot.SpringApplication
import org.springframework.boot.actuate.endpoint.annotation.Endpoint
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.health.contributor.CompositeHealthContributor
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.DefaultResourceLoader

/**
 * [HealthAutoConfiguration] and [HealthGroupsEnvironmentPostProcessor] on their own (review R3.5-3): every condition,
 * and the contributors' wiring to the node's health.
 */
class HealthAutoConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(NodeSamplerAutoConfiguration::class.java, HealthAutoConfiguration::class.java)
        )
        .withUserConfiguration(NodeConfiguration::class.java)

    @Test
    fun `the contributors should report the node's health, its readiness and its liveness`() {
        runner.withPropertyValues("wow.node.sample-interval=1s", "wow.health.stores.down-after=2s").run { context ->
            val health = context.getBean(NodeHealth::class.java)
            health.isRunning.assert().isTrue()
            health.options.storeDownAfter.inWholeSeconds.assert().isEqualTo(2L)
            val wow = context.getBean(HealthAutoConfiguration.WOW_CONTRIBUTOR, CompositeHealthContributor::class.java)
            wow.stream().map { it.name }.toList().assert().containsExactly(
                NodeHealth.NODE,
                NodeHealth.OWNERSHIP,
                NodeHealth.STORES,
                NodeHealth.SECONDARY_STORES,
                NodeHealth.TOPICS,
                NodeHealth.SUBSCRIPTIONS,
                NodeHealth.SCHEDULES,
                NodeHealth.MAINTENANCE,
                NodeHealth.LOOPS,
                NodeHealth.EXECUTOR,
                NodeHealth.LIVENESS,
            )
            // The node has not started: not ready, and live.
            (wow.getContributor(NodeHealth.NODE) as HealthIndicator).health()!!.status.assert().isEqualTo(Status.DOWN)
            (wow.getContributor(NodeHealth.EXECUTOR) as HealthIndicator).health()!!.status.assert()
                .isEqualTo(Status.UP)
            val readiness = context.getBean(HealthAutoConfiguration.READINESS_INDICATOR, HealthIndicator::class.java)
            readiness.health()!!.status.assert().isEqualTo(Status.DOWN)
            val liveness = context.getBean(HealthAutoConfiguration.LIVENESS_INDICATOR, HealthIndicator::class.java)
            liveness.health()!!.status.assert().isEqualTo(Status.UP)
        }
    }

    @Test
    fun `a liveness stall timeout not longer than the node's reconcile timeout should refuse the start (#6852)`() {
        // The node's reconcile timeout is the default, one minute.
        runner.withPropertyValues("wow.health.liveness.stall-timeout=60s").run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }
                .filterIsInstance<WowConfigurationException>().first()
            failure.key.assert().isEqualTo("wow.health.liveness.stall-timeout")
            // The message Operate › Upgrades quotes.
            failure.message.assert().isEqualTo(
                "wow.health.liveness.stall-timeout is 1m, not longer than wow.cluster.reconcile-timeout. Set it " +
                    "longer than wow.cluster.reconcile-timeout (1m), so a stuck node leaves the members before its " +
                    "liveness fails.",
            )
        }
        runner.withPropertyValues("wow.health.liveness.stall-timeout=61s").run { context ->
            context.startupFailure.assert().isNull()
        }
    }

    @Test
    fun `the node health's refusals should refuse the start under lazy initialization too, not at the first probe`() {
        val lazy = runner.withInitializer { context ->
            context.addBeanFactoryPostProcessor(LazyInitializationBeanFactoryPostProcessor())
        }
        val refused = listOf(
            arrayOf("wow.health.liveness.stall-timeout=60s") to "wow.health.liveness.stall-timeout",
            arrayOf("wow.node.max-parked=10", "wow.health.subscriptions.parked-degraded-at=11") to
                "wow.health.subscriptions.parked-degraded-at",
        )
        refused.forEach { (properties, key) ->
            lazy.withPropertyValues(*properties).run { context ->
                val failure = generateSequence(context.startupFailure) { it.cause }
                    .filterIsInstance<WowConfigurationException>().firstOrNull()
                failure?.key.assert().describedAs("the start's refusal under lazy initialization").isEqualTo(key)
            }
        }
        lazy.withPropertyValues("wow.health.liveness.stall-timeout=61s").run { context ->
            context.startupFailure.assert().isNull()
        }
    }

    @Test
    fun `an application's own node health should be the one the contributors read`() {
        runner.withBean(
            "ownHealth",
            NodeHealth::class.java,
            { node().let { NodeHealth(it, NodeSampler(it)) } }
        ).run { context ->
            context.getBeansOfType(NodeHealth::class.java).keys.assert().containsExactly("ownHealth")
            context.containsBean(HealthAutoConfiguration.READINESS_INDICATOR).assert().isTrue()
        }
    }

    @Test
    fun `no contributor should be made when the node's health is off or Actuator's health is absent`() {
        runner.withPropertyValues("wow.health.enabled=false").run { context ->
            context.getBeansOfType(NodeHealth::class.java).assert().isEmpty()
            context.containsBean(HealthAutoConfiguration.WOW_CONTRIBUTOR).assert().isFalse()
        }
        runner.withClassLoader(FilteredClassLoader(HealthIndicator::class.java)).run { context ->
            context.getBeansOfType(NodeHealth::class.java).assert().isEmpty()
            context.containsBean(HealthAutoConfiguration.LIVENESS_INDICATOR).assert().isFalse()
        }
    }

    @Test
    fun `the probe groups should get the node's indicators unless the application names their members`() {
        val processor = HealthGroupsEnvironmentPostProcessor()
        val defaults = environment()
        processor.postProcessEnvironment(defaults, SpringApplication())
        HealthGroupsEnvironmentPostProcessor.DEFAULTS.forEach { (key, value) ->
            defaults.getProperty(key).assert().isEqualTo(value)
        }
        // Lowest precedence: after every other source.
        defaults.propertySources.last().name.assert().isEqualTo(HealthGroupsEnvironmentPostProcessor.SOURCE)

        val own = environment("management.endpoint.health.group.readiness.include" to "readinessState,db")
        processor.postProcessEnvironment(own, SpringApplication())
        own.getProperty("management.endpoint.health.group.readiness.include").assert().isEqualTo("readinessState,db")
        own.getProperty("management.endpoint.health.group.liveness.include").assert()
            .isEqualTo("livenessState,wowLiveness")

        val named = environment(
            *HealthGroupsEnvironmentPostProcessor.DEFAULTS.map { it.key to it.value }.toTypedArray()
        )
        processor.postProcessEnvironment(named, SpringApplication())
        named.propertySources.contains(HealthGroupsEnvironmentPostProcessor.SOURCE).assert().isFalse()
    }

    @Test
    fun `the probe groups should be left alone when the node's health or the probes are off, or Actuator is absent`() {
        val processor = HealthGroupsEnvironmentPostProcessor()
        listOf(
            environment(HealthGroupsEnvironmentPostProcessor.ENABLED to "false"),
            environment(HealthGroupsEnvironmentPostProcessor.PROBES to "false"),
        ).forEach { off ->
            processor.postProcessEnvironment(off, SpringApplication())
            off.propertySources.contains(HealthGroupsEnvironmentPostProcessor.SOURCE).assert().isFalse()
        }
        listOf(HealthIndicator::class.java, Endpoint::class.java).forEach { missing ->
            val application = SpringApplication()
            application.setResourceLoader(DefaultResourceLoader(FilteredClassLoader(missing)))
            val absent = environment()
            processor.postProcessEnvironment(absent, application)
            absent.propertySources.contains(HealthGroupsEnvironmentPostProcessor.SOURCE).assert().isFalse()
        }
    }

    @Test
    fun `queriesHealth should report DEGRADED with evaluation failure details when adaptive limit evaluation fails`() {
        val bulkhead = QueryBulkhead("primary", maxConcurrent = 4)
        val limit = AdaptiveQueryLimit(
            bulkhead = bulkhead,
            pressure = WritePressure { throw IllegalStateException("secret pressure store boom") },
        )
        val limits = AdaptiveQueryLimits(listOf(limit))
        limits.evaluate()
        limits.close()

        val stores = QueryStores(bulkheads = mapOf("primary" to bulkhead), limits = listOf(limit))
        val health = HealthAutoConfiguration.queriesHealth(stores)
        health.status.assert().isEqualTo(HealthAutoConfiguration.DEGRADED)
        @Suppress("UNCHECKED_CAST")
        val primary = health.details["primary"] as Map<String, Any?>
        primary["evaluationFailures"].assert().isEqualTo(1L)
        primary["lastEvaluationFailure"].assert().isEqualTo(IllegalStateException::class.java.name)
        health.details.toString().assert().doesNotContain("secret pressure store boom")
    }

    @Suppress("UNCHECKED_CAST")
    private fun Health.store(name: String): Map<String, Any?> = details[name] as Map<String, Any?>

    @Test
    fun `queriesHealth should be UP again once the adaptive limit is evaluated, and keep the count of its failures`() {
        var failing = true
        val bulkhead = QueryBulkhead("primary", maxConcurrent = 4)
        val limit = AdaptiveQueryLimit(
            bulkhead = bulkhead,
            pressure = WritePressure {
                check(!failing) { "secret pressure store boom" }
                WritePressureSample.NONE
            },
        )
        val limits = AdaptiveQueryLimits(listOf(limit))
        val stores = QueryStores(bulkheads = mapOf("primary" to bulkhead), limits = listOf(limit))
        HealthAutoConfiguration.queriesHealth(stores, limits).let { health ->
            health.status.assert().isEqualTo(Status.UP)
            health.store("primary")["evaluationFailures"].assert().isEqualTo(0L)
            health.details.keys.assert().containsExactly("primary")
        }
        limits.evaluate()
        HealthAutoConfiguration.queriesHealth(stores, limits).status.assert()
            .isEqualTo(HealthAutoConfiguration.DEGRADED)

        failing = false
        limits.evaluate()
        limits.close()
        HealthAutoConfiguration.queriesHealth(stores, limits).let { health ->
            health.status.assert().isEqualTo(Status.UP)
            health.store("primary")["evaluationFailures"].assert().isEqualTo(1L)
            health.store("primary").containsKey("lastEvaluationFailure").assert().isFalse()
        }
    }

    @Test
    fun `the queries component should be DEGRADED while a listener has not followed a dataset's last change`() {
        var failing = true
        val datasets = QueryDatasets()
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = check(!failing) { "secret gateway failure" }
            },
        )
        val sales = QueryDataset.of(DatasetName.of("shop", "sales")) {
            tenant("tenant_id")
            field("tenant_id") {}
        }
        // A node that serves datasets and queries no store has the component too.
        runner.withBean(QueryDatasets::class.java, { datasets }).run { context ->
            val wow = context.getBean(HealthAutoConfiguration.WOW_CONTRIBUTOR, CompositeHealthContributor::class.java)
            val queries = wow.getContributor(HealthAutoConfiguration.QUERIES) as HealthIndicator
            queries.health()!!.let { health ->
                health.status.assert().isEqualTo(Status.UP)
                health.details.assert().isEmpty()
            }

            datasets.put(sales)
            queries.health()!!.let { health ->
                health.status.assert().isEqualTo(HealthAutoConfiguration.DEGRADED)
                health.details.assert().isEqualTo(
                    mapOf(
                        "datasetCommitFailures" to 1L,
                        "failedDatasetCommits" to mapOf("shop.sales" to IllegalStateException::class.java.name),
                    ),
                )
            }

            failing = false
            datasets.put(sales)
            queries.health()!!.let { health ->
                health.status.assert().isEqualTo(Status.UP)
                health.details.assert().isEqualTo(mapOf("datasetCommitFailures" to 1L))
            }
        }
    }

    @Test
    fun `the queries component should surface QueryEngine observer failures without leaking messages`() {
        val broken = object : QueryObserver {
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation =
                throw IllegalStateException("secret observer boom")
        }
        val engine = QueryEngine.Builder(Manifest(service = ServiceInfo("health-service")))
            .observers(listOf(broken))
            .build()

        runner.withBean(QueryEngine::class.java, { engine }).run { context ->
            val wow = context.getBean(HealthAutoConfiguration.WOW_CONTRIBUTOR, CompositeHealthContributor::class.java)
            val queries = wow.getContributor(HealthAutoConfiguration.QUERIES) as HealthIndicator
            queries.health()!!.let { health ->
                health.status.assert().isEqualTo(Status.UP)
                health.details.assert().isEmpty()
            }

            // Trigger the failing observer through the engine's ReadFacade.
            runBlocking {
                engine.reads.observed(AggregateType("shop", "order"), StateRead.LATEST, QueryCaller.IN_PROCESS) {
                    Unit
                }
            }
            queries.health()!!.let { health ->
                health.status.assert().isEqualTo(Status.UP)
                health.details.assert().isEqualTo(
                    mapOf(
                        "observerFailures" to 1L,
                        "lastObserverFailure" to IllegalStateException::class.java.name,
                    ),
                )
                health.details.toString().assert().doesNotContain("secret observer boom")
            }
        }
    }

    private fun environment(vararg properties: Pair<String, Any>): StandardEnvironment = StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("app", properties.toMap()))
    }

    @Configuration(proxyBeanMethods = false)
    @Import(WowPropertiesConfiguration::class)
    class NodeConfiguration {
        @Bean(destroyMethod = "")
        fun serviceNode(): ServiceNode = node()
    }

    private companion object {
        /** A node of no context, never started. */
        fun node(): ServiceNode = ServiceNode(
            service = "health-service",
            node = "node-1",
            address = "127.0.0.1:9090",
            models = emptyList(),
            manifest = Manifest(service = ServiceInfo("health-service")),
            backends = { error("No context.") },
            channel = { _, _ -> ForwardReply.refused(Refusal.UNKNOWN_TYPE) },
        )
    }
}
