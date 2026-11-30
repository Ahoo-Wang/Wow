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
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment

/**
 * What the configuration key check's refusal says (#7515): never a value, where an unreadable value was set, the
 * Service a variable came from, and for each kind of refusal what to do.
 */
class ConfigurationKeysRefusalTest {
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

    private fun refusal(environment: MockEnvironment): String =
        assertThrows<WowConfigurationException> { keys.check(environment) }.message.orEmpty()

    @Test
    fun `an unreadable value's refusal names its type, never the value`() {
        val message = refusal(
            environment(
                mapOf("WOW_MEMORY_TOPICRETENTION" to "s3cret-1"),
                mapOf(
                    "wow.peers.ordering.url" to "http://admin:s3cret-2@[ordering/",
                    "wow.ops.webhook.events" to "s3cret-3",
                ),
            ),
        )
        message.assert().contains(
            "WOW_MEMORY_TOPICRETENTION (",
            "Integer",
            "wow.peers.ordering.url (",
            "URI",
            "wow.ops.webhook.events (",
            "parked, exhausted",
        ).doesNotContain("s3cret")
    }

    @Test
    fun `an unreadable value's refusal names the property source it was set in`() {
        val message =
            refusal(environment(mapOf("WOW_DDL" to "sometimes"), mapOf("wow.peers.ordering.timeout" to "soon")))
        message.assert().containsPattern("""WOW_DDL \([^)]*systemEnvironment""")
            .containsPattern("""wow\.peers\.ordering\.timeout \([^)]*application\.yaml""")
    }

    @Test
    fun `an element that cannot be read blames the source the binder took the list from`() {
        // The variable's elements replace the file's list: the file's value is not read, nor blamed.
        val environment = environment(
            mapOf("WOW_OPS_WEBHOOK_EVENTS_0" to "bogus"),
            mapOf("wow.ops.webhook.events" to "parked"),
        )
        keys.refused(environment).assert().containsExactly("WOW_OPS_WEBHOOK_EVENTS_0")
        refusal(environment).assert().contains("WOW_OPS_WEBHOOK_EVENTS_0 (").doesNotContain("wow.ops.webhook.events (")
    }

    @Test
    fun `a Service's variable the binder reads is refused naming the Service`() {
        val environment = environment(
            mapOf(
                "WOW_INTERNAL_SERVICE_HOST" to "10.96.0.5",
                "WOW_INTERNAL_SERVICE_PORT" to "9090",
                "WOW_INTERNAL_PORT" to "tcp://10.96.0.5:9090",
                "WOW_INTERNAL_PORT_9090_TCP" to "tcp://10.96.0.5:9090",
                "WOW_INTERNAL_PORT_9090_TCP_PROTO" to "tcp",
                "WOW_INTERNAL_PORT_9090_TCP_PORT" to "9090",
                "WOW_INTERNAL_PORT_9090_TCP_ADDR" to "10.96.0.5",
            ),
        )
        refusal(environment).assert().contains("WOW_INTERNAL_PORT (", "the Service wow-internal")
            .doesNotContain("wow-<group>")
    }

    @Test
    fun `the advice of a refusal is for the kinds refused, the notes on variables for unknown ones`() {
        // Values that cannot be read, a variable among them: nothing is misspelt.
        refusal(environment(mapOf("WOW_DDL" to "sometimes"), mapOf("wow.peers.ordering.timeout" to "soon"))).assert()
            .doesNotContain("spelling", ConfigurationKeys.MIGRATION, ConfigurationKeys.VARIABLES)
        // A variable that makes a second entry of a map: read wrongly, not unknown.
        val second = environment(
            mapOf("WOW_STORES_MAINSTORE_TYPE" to "memory"),
            mapOf("wow.stores.main-store.type" to "postgres"),
        )
        refusal(second).assert()
            .contains("write the variable WOW_STORES_MAIN_STORE_TYPE")
            .doesNotContain(
                "spelling",
                ConfigurationKeys.MIGRATION,
                ConfigurationKeys.VARIABLES,
                ConfigurationKeys.ENTRIES
            )
        // An unknown variable under a map, beside them: its notes, and the spelling advice, are given.
        val unknown = environment(mapOf("WOW_PEERS_ESHOP_ORDERING_URL" to "http://o", "WOW_DDL" to "sometimes"))
        refusal(unknown).assert()
            .contains("spelling", ConfigurationKeys.MIGRATION, ConfigurationKeys.VARIABLES, ConfigurationKeys.ENTRIES)
    }
}
