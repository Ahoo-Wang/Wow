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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ClientConfigProperties
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetBindings
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.query.HostDatasetBindings
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.transport.HostClickHouseSinkTest
import me.ahoo.wow.spring.boot.transport.ProvidedSinks
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.SystemEnvironmentPropertySource

/**
 * Conditional shared ClickHouse [Client] auto-configuration: when `wow-clickhouse` is on the classpath and
 * `wow.clickhouse.endpoint` is set to a non-blank value, the host creates one shared [Client] bean reused by both the
 * ClickHouse Sink and the dataset backend, while yielding to any user-declared [Client] bean.
 */
class ClickHouseClientAutoConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ClickHouseClientAutoConfiguration::class.java))

    @Configuration(proxyBeanMethods = false)
    class OwnClickHouseClient {
        @Bean(destroyMethod = "close")
        fun customClickHouseClient(): Client =
            Client.Builder().addEndpoint("http://127.0.0.1:2").setUsername("custom").build()
    }

    @Test
    fun `a host with wow clickhouse endpoint should share one auto-configured Client across Sink and datasets`() {
        startHost(
            "wow.clickhouse.endpoint" to "http://127.0.0.1:1",
            "wow.clickhouse.sink.enabled" to "true",
            "wow.clickhouse.ddl" to "none",
            sources = listOf(HostTestApp::class.java, HostClickHouseSinkTest.PublishingManifest::class.java),
        ).use { host ->
            host.context.getBeansOfType(Client::class.java).keys.assert().containsExactly("wowClickHouseClient")
            val datasetBindings =
                host.context.getBean(HostDatasetBindings::class.java).bindings as RoutingDatasetBindings
            datasetBindings.provider("clickhouse").assert().isInstanceOf(ClickHouseDatasetBindings::class.java)
            // Reusing the shared Client bean leaves closing to Spring, so the bindings are not an AutoCloseable wrapper.
            datasetBindings.assert().isNotInstanceOf(AutoCloseable::class.java)
            host.context.getBean(ProvidedSinks::class.java).sinks.assert().hasSize(1)
        }
    }

    @Test
    fun `an endpoint alone should share the Client with datasets and start no Sink`() {
        startHost(
            "wow.clickhouse.endpoint" to "http://127.0.0.1:1",
            sources = listOf(HostTestApp::class.java, HostClickHouseSinkTest.PublishingManifest::class.java),
        ).use { host ->
            host.context.getBeansOfType(Client::class.java).keys.assert().containsExactly("wowClickHouseClient")
            host.context.getBean(ProvidedSinks::class.java).sinks.assert().isEmpty()
            val datasetBindings =
                host.context.getBean(HostDatasetBindings::class.java).bindings as RoutingDatasetBindings
            datasetBindings.provider("clickhouse").assert().isInstanceOf(ClickHouseDatasetBindings::class.java)
            datasetBindings.assert().isNotInstanceOf(AutoCloseable::class.java)
        }
    }

    @Test
    fun `sink enabled with datasets disabled should share the Client with the Sink and open no dataset backend`() {
        startHost(
            "wow.clickhouse.endpoint" to "http://127.0.0.1:1",
            "wow.clickhouse.sink.enabled" to "true",
            "wow.clickhouse.dataset.enabled" to "false",
            "wow.clickhouse.ddl" to "none",
            sources = listOf(HostTestApp::class.java, HostClickHouseSinkTest.PublishingManifest::class.java),
        ).use { host ->
            host.context.getBeansOfType(Client::class.java).keys.assert().containsExactly("wowClickHouseClient")
            host.context.getBean(ProvidedSinks::class.java).sinks.assert().hasSize(1)
            host.context.getBean(HostDatasetBindings::class.java).bindings.assert().isNull()
        }
    }

    @Test
    fun `a user-declared Client bean should win over the auto-configured shared Client`() {
        runner.withUserConfiguration(OwnClickHouseClient::class.java)
            .withPropertyValues("wow.clickhouse.endpoint=http://127.0.0.1:1")
            .run { context ->
                context.getBeansOfType(Client::class.java).keys.assert().containsExactly("customClickHouseClient")
            }
    }

    @Test
    fun `missing, blank, or classpath-absent ClickHouse should create no Client bean`() {
        runner.run { context ->
            context.getBeansOfType(Client::class.java).assert().isEmpty()
        }
        runner.withPropertyValues("wow.clickhouse.endpoint=").run { context ->
            context.getBeansOfType(Client::class.java).assert().isEmpty()
        }
        runner.withPropertyValues("wow.clickhouse.endpoint=   ").run { context ->
            context.getBeansOfType(Client::class.java).assert().isEmpty()
        }
        runner.withClassLoader(FilteredClassLoader(CLICKHOUSE_CLIENTS, CLICKHOUSE_CLIENT))
            .withPropertyValues("wow.clickhouse.endpoint=http://127.0.0.1:1")
            .run { context ->
                context.getBeansOfType(Client::class.java).assert().isEmpty()
            }
    }

    @Test
    fun `environment variables should bind endpoint, credentials, timeouts and connection lifetimes onto the shared Client`() {
        runner.withInitializer { applicationContext ->
            applicationContext.environment.propertySources.addFirst(
                SystemEnvironmentPropertySource(
                    "systemEnvironment",
                    mapOf(
                        "WOW_CLICKHOUSE_ENDPOINT" to "http://127.0.0.1:1",
                        "WOW_CLICKHOUSE_USERNAME" to "analytics",
                        "WOW_CLICKHOUSE_PASSWORD" to "secret",
                        "WOW_CLICKHOUSE_OPERATIONTIMEOUT" to "5s",
                        "WOW_CLICKHOUSE_KEEPALIVETIMEOUT" to "2s",
                        "WOW_CLICKHOUSE_CONNECTIONTTL" to "45s",
                    ),
                ),
            )
        }.run { context ->
            val client = context.getBean("wowClickHouseClient", Client::class.java)
            client.configuration[ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key].assert().isEqualTo("5000")
            client.configuration[ClientConfigProperties.CONNECTION_TIMEOUT.key].assert().isEqualTo("5000")
            client.configuration[ClientConfigProperties.HTTP_KEEP_ALIVE_TIMEOUT.key].assert().isEqualTo("2000")
            client.configuration[ClientConfigProperties.CONNECTION_TTL.key].assert().isEqualTo("45000")
        }
    }

    @Test
    fun `an invalid endpoint, timeout or connection lifetime should refuse startup naming the ClickHouse key`() {
        runner.withPropertyValues("wow.clickhouse.endpoint=not-a-url").run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }
                .filterIsInstance<WowConfigurationException>().first()
            failure.key.assert().isEqualTo("wow.clickhouse")
            failure.message.assert().contains("wow.clickhouse.endpoint").doesNotContain("not-a-url")
        }
        runner.withPropertyValues(
            "wow.clickhouse.endpoint=http://127.0.0.1:1",
            "wow.clickhouse.operation-timeout=0s",
        ).run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }
                .filterIsInstance<WowConfigurationException>().first()
            failure.key.assert().isEqualTo("wow.clickhouse.operation-timeout")
        }
        runner.withPropertyValues(
            "wow.clickhouse.endpoint=http://127.0.0.1:1",
            "wow.clickhouse.keep-alive-timeout=0s",
        ).run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }
                .filterIsInstance<WowConfigurationException>().first()
            failure.key.assert().isEqualTo("wow.clickhouse.keep-alive-timeout")
        }
        runner.withPropertyValues(
            "wow.clickhouse.endpoint=http://127.0.0.1:1",
            "wow.clickhouse.connection-ttl=-5s",
        ).run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }
                .filterIsInstance<WowConfigurationException>().first()
            failure.key.assert().isEqualTo("wow.clickhouse.connection-ttl")
        }
    }
}
