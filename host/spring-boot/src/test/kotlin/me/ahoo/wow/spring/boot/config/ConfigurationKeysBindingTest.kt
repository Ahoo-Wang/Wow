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

package me.ahoo.wow.spring.boot.config

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.PortProviders
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment

/**
 * The configuration key check against what Spring's binder then reads (#7515): every key and variable here is bound
 * as the host binds it, over the property sources a real environment gives (the variables in a
 * [SystemEnvironmentPropertySource] named `systemEnvironment`, ahead of the application's files), and the check accepts
 * exactly what that binding reads.
 */
class ConfigurationKeysBindingTest {
    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    /** An environment of [variables], as the operating system gives them, over the application's [files]. */
    private fun environment(
        variables: Map<String, String> = emptyMap(),
        files: Map<String, String> = emptyMap(),
    ) = MockEnvironment().apply {
        propertySources.addFirst(
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        propertySources.addLast(MapPropertySource("application.yaml", files))
    }

    /** The host's configuration as Spring binds it from [environment]. */
    private fun bound(environment: MockEnvironment): WowProperties =
        Binder.get(environment).bind(WowProperties.PREFIX, WowProperties::class.java).orElseGet { WowProperties() }

    /** The Kafka transport's settings as the host reads them from [environment]. */
    private fun kafka(environment: MockEnvironment): Map<String, String> {
        val provider = PortProviders.load(javaClass.classLoader).transports.getValue("kafka")
        return PortProviders.bound(environment, "wow.kafka", TopicTransportOptions.of(provider))
    }

    @Test
    fun `a variable alone for an entry whose key holds a dot or a dash binds nothing, and is refused`() {
        val variables = mapOf(
            "WOW_AGGREGATES_SHOP_CART_TENANT" to "acme",
            "WOW_CALLERS_ORDERING_SERVICE_COMMANDS_0" to "shop.cart.Add",
            "WOW_PEERS_ESHOP_ORDERING_URL" to "http://ordering:9090",
        )
        val environment = environment(variables)
        val properties = bound(environment)
        // Spring takes the variable's first element after the map as the entry, which has no such property.
        properties.aggregates.assert().doesNotContainKey("shop.cart")
        properties.callers.assert().doesNotContainKey("ordering-service")
        properties.peers.assert().doesNotContainKey("eshop-ordering")
        keys.unknown(environment).assert().containsExactlyInAnyOrderElementsOf(variables.keys)
    }

    @Test
    fun `a variable never reaches an entry whose key holds a dot, even one the configuration defines, and is refused`() {
        val variables = mapOf(
            "WOW_AGGREGATES_SHOP_CART_TENANT" to "acme",
            "WOW_HTTP_ERRORS_WOW_QUERY_BUSY_STATUS" to "503",
        )
        val environment = environment(
            variables,
            files = mapOf(
                "wow.aggregates.[shop.cart].tenant" to "default",
                "wow.http.errors.[wow.query.busy].status" to "429",
            ),
        )
        val properties = bound(environment)
        properties.aggregates.getValue("shop.cart").tenant.assert().isEqualTo("default")
        properties.http.errors.getValue("wow.query.busy").status.assert().isEqualTo(429)
        keys.unknown(environment).assert().containsExactlyInAnyOrderElementsOf(variables.keys)
    }

    @Test
    fun `a variable that overrides an entry another source defines is read, and known`() {
        val environment = environment(
            variables = mapOf(
                "WOW_CALLERS_ORDERING_SERVICE_COMMANDS_0" to "shop.cart.Add",
                "WOW_PEERS_ESHOP_ORDERING_URL" to "http://ordering:9090",
                "WOW_STORES_MAIN_STORE_TYPE" to "memory",
            ),
            files = mapOf(
                "wow.callers.ordering-service.commands[0]" to "shop.order.Submit",
                "wow.peers.eshop-ordering.url" to "http://localhost:9090",
                "wow.stores.main-store.type" to "postgres",
            ),
        )
        val properties = bound(environment)
        properties.callers.getValue("ordering-service").commands.assert().containsExactly("shop.cart.Add")
        properties.peers.getValue("eshop-ordering").url.toString().assert().isEqualTo("http://ordering:9090")
        properties.stores.getValue("main-store").type.assert().isEqualTo("memory")
        keys.unknown(environment).assert().isEmpty()
    }

    @Test
    fun `an indexed child of a scalar key is read by nothing, and is refused`() {
        val environment = environment(
            variables = mapOf("WOW_SERVICE_NAME" to "shop"),
            files = mapOf("wow.kafka.bootstrap-servers[0]" to "a:9092", "wow.kafka.bootstrap-servers[1]" to "b:9092"),
        )
        kafka(environment).assert().doesNotContainKey("bootstrap-servers")
        bound(environment).service.assert().isNull()
        keys.unknown(environment).assert()
            .containsExactlyInAnyOrder("wow.kafka.bootstrap-servers[0]", "wow.kafka.bootstrap-servers[1]", "WOW_SERVICE_NAME")
    }

    /**
     * What the kubelet gives every pod of the namespace for a Service named `wow-kafka` of one TCP port, 9092, named
     * `broker`, on the cluster IP 10.96.0.12, when the pod leaves `enableServiceLinks` on.
     */
    private val serviceLinks = mapOf(
        "WOW_KAFKA_SERVICE_HOST" to "10.96.0.12",
        "WOW_KAFKA_SERVICE_PORT" to "9092",
        "WOW_KAFKA_SERVICE_PORT_BROKER" to "9092",
        "WOW_KAFKA_PORT" to "tcp://10.96.0.12:9092",
        "WOW_KAFKA_PORT_9092_TCP" to "tcp://10.96.0.12:9092",
        "WOW_KAFKA_PORT_9092_TCP_PROTO" to "tcp",
        "WOW_KAFKA_PORT_9092_TCP_PORT" to "9092",
        "WOW_KAFKA_PORT_9092_TCP_ADDR" to "10.96.0.12",
    )

    @Test
    fun `the variables Kubernetes gives a pod for a Service named wow-something are read by nothing, and left alone`() {
        val environment = environment(serviceLinks)
        kafka(environment).assert().isEmpty()
        keys.unknown(environment).assert().isEmpty()
    }
}
