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
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.store.StoreProviders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import java.time.Duration

/**
 * Two entries of a map that are one name to Spring (#7515), as Spring compares names: the check refuses the keys that
 * write the second, and the variable it advises instead is one Spring reads.
 */
class ConfigurationKeysEntriesTest {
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

    /** The variable the refusal of [environment] advises writing instead. */
    private fun advised(environment: MockEnvironment): String {
        val message = assertThrows<WowConfigurationException> { keys.check(environment) }.message.orEmpty()
        return Regex("""write the variable (WOW_[A-Z0-9_]+)""").find(message)?.groupValues?.get(1)
            ?: error("No variable advised: $message")
    }

    @Test
    fun `the variable a second entry's refusal advises is read, every dash of the key an underscore`() {
        val files = mapOf(
            "wow.peers.eshop-ordering.url" to "http://localhost:9090",
            "wow.callers.ordering-service.commands[0]" to "shop.order.Submit",
        )
        // A setting whose name holds a dash, and one under an index.
        val variables = mapOf(
            "WOW_PEERS_ESHOPORDERING_PUBLICURL" to "http://public",
            "WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0" to "shop.cart.Add",
        )
        keys.refused(environment(variables, files)).assert().containsExactlyInAnyOrderElementsOf(variables.keys)
        val advice = variables.entries.associate { (variable, value) ->
            advised(environment(mapOf(variable to value), files)) to value
        }
        val written = environment(advice, files)
        keys.refused(written).assert().describedAs("$advice").isEmpty()
        val properties = bound(written)
        properties.peers.mapValues { it.value.publicUrl.toString() }.assert()
            .isEqualTo(mapOf("eshop-ordering" to "http://public"))
        properties.callers.mapValues { it.value.commands }.assert()
            .isEqualTo(mapOf("ordering-service" to listOf("shop.cart.Add")))
    }

    @Test
    fun `the note on entries gives a variable Spring reads for its key, over the entry the configuration defines`() {
        val example = Regex("""\((WOW_[A-Z0-9_]+) for ([a-z0-9.-]+)\)""").find(ConfigurationKeys.ENTRIES)
            ?: error("No example in: ${ConfigurationKeys.ENTRIES}")
        val (variable, key) = example.destructured
        val entry = key.split('.').take(3).joinToString(".")
        val environment = environment(mapOf(variable to "http://p"), mapOf("$entry.url" to "http://l"))
        Binder.get(environment).bind(key, String::class.java).get().assert().isEqualTo("http://p")
        keys.refused(environment).assert().isEmpty()
    }

    @Test
    fun `a variable in neither of Spring's forms is read by nothing, and refused`() {
        // Some dashes left out and some written as underscores: max-poll-interval, and an entry's beside a setting's.
        val mixed = environment(
            mapOf("WOW_LOG_MAX_POLLINTERVAL" to "5s", "WOW_PEERS_ESHOP_ORDERING_PUBLICURL" to "http://p"),
            mapOf("wow.peers.eshop-ordering.url" to "http://l"),
        )
        bound(mixed).let { properties ->
            properties.log.maxPollInterval.assert().isEqualTo(WowProperties().log.maxPollInterval)
            properties.peers.getValue("eshop-ordering").publicUrl.assert().isNull()
        }
        keys.unknown(mixed).assert()
            .containsExactlyInAnyOrder("WOW_LOG_MAX_POLLINTERVAL", "WOW_PEERS_ESHOP_ORDERING_PUBLICURL")
    }

    @Test
    fun `beside the chart's settings a variable adds a setting they leave out, and changes none they hold`() {
        // The chart renders its settings as SPRING_APPLICATION_JSON, which Spring Boot puts above the variables.
        val environment = environment(
            mapOf("WOW_PEERS_ESHOP_ORDERING_TIMEOUT" to "5s", "WOW_PEERS_ESHOP_ORDERING_URL" to "http://variable"),
        ).apply {
            propertySources.addFirst(
                MapPropertySource("spring.application.json", mapOf("wow.peers.eshop-ordering.url" to "http://tree")),
            )
        }
        val peer = bound(environment).peers.getValue("eshop-ordering")
        peer.timeout.assert().isEqualTo(Duration.ofSeconds(5))
        peer.url.toString().assert().isEqualTo("http://tree")
        keys.refused(environment).assert().isEmpty()
    }

    @Test
    fun `two entries are one when Spring's names of them are equal, and only then`() {
        // An underscore is no letter or digit to Spring: main_store and main-store are one name, two stores; a third
        // store beside them is no second entry.
        val underscore = environment(
            files = mapOf(
                "wow.stores.main_store.type" to "memory",
                "wow.stores.main-store.type" to "memory",
                "wow.stores.docs.type" to "memory",
            ),
        )
        bound(underscore).stores.keys.assert().containsExactlyInAnyOrder("main_store", "main-store", "docs")
        keys.refused(underscore).assert().containsExactly("wow.stores.main_store.type")
        assertThrows<WowConfigurationException> { keys.check(underscore) }.message.assert()
            .contains("write the entry as wow.stores.main-store")
        // A bracketed name keeps its dashes: [a-b] and [ab] are two names.
        val brackets = environment(
            files = mapOf("wow.stores.[a-b].type" to "memory", "wow.stores.[ab].type" to "memory")
        )
        keys.refused(brackets).assert().isEmpty()
    }

    @Test
    fun `a misspelt variable under a second entry is unknown, the rest of the entry's read wrongly`() {
        val environment = environment(
            mapOf("WOW_STORES_MAINSTORE_TYPE" to "memory", "WOW_STORES_MAINSTORE_COLOUR" to "red"),
            mapOf("wow.stores.main-store.type" to "postgres"),
        )
        assertThrows<WowConfigurationException> { keys.check(environment) }.message.assert().contains(
            "Unknown Wow configuration keys: WOW_STORES_MAINSTORE_COLOUR.",
            "Wow configuration keys read wrongly: WOW_STORES_MAINSTORE_TYPE (",
        )
    }

    @Test
    fun `two entries one name to Spring with as many dashes are both refused, and neither is advised`() {
        val environment = environment(
            files = mapOf("wow.peers.Ordering.url" to "http://a", "wow.peers.ordering.url" to "http://b"),
        )
        bound(environment).peers.keys.assert().containsExactlyInAnyOrder("Ordering", "ordering")
        keys.refused(environment).assert().containsExactlyInAnyOrder("wow.peers.Ordering.url", "wow.peers.ordering.url")
        assertThrows<WowConfigurationException> { keys.check(environment) }.message.assert()
            .contains("wow.peers.Ordering", "wow.peers.ordering")
            .doesNotContain("write the entry as")
    }

    @Test
    fun `a store named with a dot binds, and its declared option is known beside a dashed store (#9184)`() {
        val storeOptions = StoreProviders.load(javaClass.classLoader).stores.values.flatMap { it.options }
        val checked = ConfigurationKeys.of(javaClass.classLoader, storeOptions = storeOptions)
        val dotted = mapOf(
            "wow.stores.[main.store].type" to "acme",
            "wow.stores.[main.store].region" to "eu-1",
        )
        val dashed = mapOf(
            "wow.stores.main-store.type" to "acme",
            "wow.stores.main-store.region" to "us-1",
        )
        bound(environment(files = dotted + dashed)).stores.keys.assert()
            .containsExactlyInAnyOrder("main.store", "main-store")
        checked.unknown(environment(files = dashed)).assert().isEmpty()
        checked.check(environment(files = dashed))
        checked.unknown(environment(files = dotted)).assert().isEmpty()
        checked.check(environment(files = dotted))
    }
}
