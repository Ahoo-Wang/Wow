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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.SpringApplication
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.support.SpringApplicationJsonEnvironmentPostProcessor
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ByteArrayResource

/**
 * A key under a map's entry that a source gives an empty value (#7656): Spring binds the entry's defaults and reads no
 * key under it from any source, so the check refuses the key, and says that the empty value is why, where it is set,
 * and what to write instead of telling to fix a spelling.
 */
class ConfigurationKeysEmptyEntryTest {
    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    /**
     * An environment of [variables], as the operating system gives them, over the application's [yaml] file; [json]
     * as `SPRING_APPLICATION_JSON` gives it, and a [second] file that comes before the application's.
     */
    private fun environment(
        yaml: String,
        variables: Map<String, Any> = emptyMap(),
        json: String? = null,
        second: String? = null,
    ) = StandardEnvironment().apply {
        propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        second?.let { load("application-second.yaml", it).forEach(propertySources::addLast) }
        load("application.yaml", yaml).forEach(propertySources::addLast)
        if (json != null) {
            propertySources.addFirst(MapPropertySource("json", mapOf("spring.application.json" to json)))
            SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(this, SpringApplication())
        }
    }

    private fun load(name: String, yaml: String) =
        YamlPropertySourceLoader().load(name, ByteArrayResource(yaml.toByteArray()))

    private fun refusal(environment: StandardEnvironment): String =
        assertThrows<WowConfigurationException> { keys.check(environment) }.message.orEmpty()

    @Test
    fun `a variable under an entry a file gives an empty value is refused for the empty value, not its spelling`() {
        listOf("basket: {}", "basket:").forEach { entry ->
            val environment = environment(
                "wow:\n  callers:\n    $entry\n",
                mapOf("WOW_CALLERS_BASKET_COMMANDS_0" to "Checkout"),
            )
            WowProperties.of(environment).callers.getValue("basket").commands.assert().describedAs(entry).isEmpty()
            keys.refused(environment).assert().describedAs(entry).containsExactly("WOW_CALLERS_BASKET_COMMANDS_0")
            refusal(environment).assert().describedAs(entry)
                .contains(
                    "WOW_CALLERS_BASKET_COMMANDS_0 (wow.callers.basket is given an empty value in application.yaml)",
                    "Remove the empty value",
                )
                .doesNotContain("spelling", ConfigurationKeys.VARIABLES, ConfigurationKeys.ENTRIES)
        }
    }

    @Test
    fun `a key of another source under an entry in brackets given an empty value is refused the same way`() {
        val entries = listOf("\"[ordering-service]\": {}", "\"[ordering-service]\":")
        val cause = "(wow.callers[ordering-service] is given an empty value in application.yaml)"
        entries.forEach { entry ->
            val file = "wow:\n  callers:\n    $entry\n"
            // SPRING_APPLICATION_JSON comes before the file, and gives the list.
            val json = environment(
                file,
                json = """{"wow":{"callers":{"[ordering-service]":{"commands":["Checkout"]}}}}""",
            )
            WowProperties.of(json).callers.getValue("ordering-service").commands.assert().describedAs(entry).isEmpty()
            refusal(json).assert().describedAs(entry)
                .contains("wow.callers.[ordering-service].commands[0] $cause")
                .doesNotContain("spelling")
            // A second file that comes before the application's gives the list.
            val second = environment(
                file,
                second = "wow:\n  callers:\n    \"[ordering-service]\":\n      commands: [Checkout]\n",
            )
            refusal(second).assert().describedAs(entry)
                .contains("wow.callers[ordering-service].commands[0] $cause")
                .doesNotContain("spelling")
        }
    }

    @Test
    fun `a misspelt key beside a key under an empty entry is told to fix its spelling, and the other the empty value`() {
        val environment = environment(
            "wow:\n  callers:\n    basket: {}\n",
            mapOf("WOW_CALLERS_BASKET_COMMANDS_0" to "Checkout", "WOW_CLUSTER_FORWARDTIMOUT" to "7s"),
        )
        refusal(environment).assert().contains(
            "Unknown Wow configuration keys: WOW_CLUSTER_FORWARDTIMOUT.",
            "WOW_CALLERS_BASKET_COMMANDS_0 (wow.callers.basket is given an empty value in application.yaml)",
            "Fix the spelling of the unknown keys",
            "Remove the empty value",
            ConfigurationKeys.VARIABLES,
        )
    }

    /** A value of Wow's own that the binder converts from one text, as a key's type may be. */
    class Zone(val value: String)

    @Test
    fun `a key under a value the binder converts from its text is unknown, no entry emptied above it`() {
        val zone = ConfigurationPropertyName.of("wow.acme.zone")
        val variable = mapOf("WOW_ACME_ZONE_REGION" to "north")
        // A value of Wow's own, set.
        val value = ConfigurationKeys(mapOf(zone to Bindable.of(Zone::class.java)))
        assertThrows<WowConfigurationException> { value.check(environment("wow:\n  acme:\n    zone: eu\n", variable)) }
            .message.assert().contains("Unknown Wow configuration keys: WOW_ACME_ZONE_REGION.")
            .doesNotContain("empty value")
        // A text, given an empty value: the binder reads it as an empty text.
        val text = ConfigurationKeys(mapOf(zone to Bindable.of(String::class.java)))
        assertThrows<WowConfigurationException> { text.check(environment("wow:\n  acme:\n    zone: ''\n", variable)) }
            .message.assert().contains("Unknown Wow configuration keys: WOW_ACME_ZONE_REGION.")
            .doesNotContain("empty value")
    }

    @Test
    fun `once the empty value is removed, the other source's list is read`() {
        val environment = environment(
            "wow:\n  callers: {}\n",
            mapOf("WOW_CALLERS_BASKET_COMMANDS_0" to "Checkout"),
        )
        WowProperties.of(environment).callers.getValue("basket").commands.assert().containsExactly("Checkout")
        keys.refused(environment).assert().isEmpty()
    }
}
