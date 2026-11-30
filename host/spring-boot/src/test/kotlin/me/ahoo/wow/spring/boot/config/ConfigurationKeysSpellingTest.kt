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
import org.springframework.boot.support.SpringApplicationJsonEnvironmentPostProcessor
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.env.SimpleCommandLinePropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import java.time.Duration
import java.util.Properties

/**
 * Which keys the configuration key check looks at (#7637): every key Spring reads under `wow`, however its root is
 * written, and every variable Spring reads under one of Wow's groups, in any case; a key Spring reads outside `wow`, or
 * a variable outside Wow's groups, is left alone in any spelling. A name written with dots among the variables is a
 * key.
 */
class ConfigurationKeysSpellingTest {
    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    private companion object {
        /** The heading of a value at `wow` itself. */
        const val ROOT = "A value at wow itself, which nothing reads:"

        /** What clears it. */
        const val REMOVE_ROOT = "Remove the value at wow: Wow's settings are the keys under it"
    }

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
    fun `a key whose root is written otherwise is read, and a misspelt one refused`() {
        listOf("Wow", "WOW", "wOw", "w-o-w").forEach { root ->
            val read = environment(files = mapOf("$root.cluster.forward-timeout" to "7s"))
            WowProperties.of(read).cluster.forwardTimeout.assert().describedAs(root).isEqualTo(Duration.ofSeconds(7))
            keys.refused(read).assert().describedAs(root).isEmpty()
            val misspelt = environment(files = mapOf("$root.cluster.forward-timout" to "7s"))
            keys.unknown(misspelt).assert().describedAs(root).containsExactly("$root.cluster.forward-timout")
        }
    }

    @Test
    fun `a variable written in lower or mixed case is read, and a misspelt one refused`() {
        listOf("wow_cluster_forwardtimeout", "Wow_Cluster_ForwardTimeout").forEach { variable ->
            val read = environment(mapOf(variable to "7s"))
            WowProperties.of(read).cluster.forwardTimeout.assert().describedAs(variable)
                .isEqualTo(Duration.ofSeconds(7))
            keys.refused(read).assert().describedAs(variable).isEmpty()
        }
        val misspelt = listOf("wow_cluster_forwardtimout", "Wow_Cluster_ForwardTimout", "wow.cluster.forward-timout")
        misspelt.forEach { variable ->
            keys.unknown(environment(mapOf(variable to "7s"))).assert().describedAs(variable).containsExactly(variable)
        }
    }

    @Test
    fun `a root in brackets, and a dotted name of the environment in capitals, are read and checked`() {
        val read = environment(files = mapOf("[wow].cluster.forward-timeout" to "7s"))
        WowProperties.of(read).cluster.forwardTimeout.assert().isEqualTo(Duration.ofSeconds(7))
        keys.refused(read).assert().isEmpty()
        keys.unknown(environment(files = mapOf("[wow].cluster.forward-timout" to "7s"))).assert()
            .containsExactly("[wow].cluster.forward-timout")
        keys.unknown(environment(mapOf("WOW.cluster.forward-timout" to "7s"))).assert()
            .containsExactly("WOW.cluster.forward-timout")
    }

    @Test
    fun `the root's spellings are checked in a system property, SPRING_APPLICATION_JSON and the command line`() {
        val misspelt = "Wow.cluster.forward-timout"
        val properties = environment().apply {
            propertySources.addFirst(
                PropertiesPropertySource(
                    StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
                    Properties().apply { setProperty(misspelt, "7s") },
                ),
            )
        }
        keys.unknown(properties).assert().containsExactly(misspelt)
        val json = environment().apply {
            val tree = """{"Wow":{"cluster":{"forward-timout":"7s"}}}"""
            propertySources.addFirst(MapPropertySource("json", mapOf("spring.application.json" to tree)))
            SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(this, SpringApplication())
        }
        keys.unknown(json).assert().containsExactly(misspelt)
        val commandLine = environment().apply {
            propertySources.addFirst(SimpleCommandLinePropertySource("--$misspelt=7s"))
        }
        keys.unknown(commandLine).assert().containsExactly(misspelt)
    }

    @Test
    fun `a value at wow itself, written as a key in any source, is refused naming its source`() {
        // Alone, and beside a variable the bean reads under it: nothing reads the value at wow itself (#7663).
        keys.refused(environment(files = mapOf("wow" to "x"))).assert().containsExactly("wow")
        val beside = environment(mapOf("WOW_CLUSTER_FORWARDTIMEOUT" to "7s"), mapOf("Wow" to "x"))
        keys.refused(beside).assert().containsExactly("Wow")
        refusal(beside).assert().contains("$ROOT Wow (from application.yaml).")
        // Beside a key under wow in another source: the value is refused as itself, and the key is read.
        val besideKey = environment(files = mapOf("wow" to "x")).apply {
            val second = mapOf<String, Any>("wow.cluster.forward-timeout" to "7s")
            propertySources.addFirst(MapPropertySource("application-second.yaml", second))
        }
        keys.refused(besideKey).assert().containsExactly("wow")
        refusal(besideKey).assert().contains("$ROOT wow (from application.yaml).", REMOVE_ROOT)
            .doesNotContain("Give each value that cannot be read", "a value where settings go")
        // A properties file's root in brackets, a system property, the command line and SPRING_APPLICATION_JSON.
        val bracketed = environment().apply {
            propertySources.addLast(
                PropertiesPropertySource("application.properties", Properties().apply { setProperty("[wow]", "x") }),
            )
        }
        refusal(bracketed).assert().contains("$ROOT [wow] (from application.properties).")
        val property = environment().apply {
            propertySources.addFirst(
                PropertiesPropertySource(
                    StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
                    Properties().apply { setProperty("wow", "x") },
                ),
            )
        }
        refusal(property).assert().contains("$ROOT wow (from systemProperties).")
        val commandLine = environment().apply { propertySources.addFirst(SimpleCommandLinePropertySource("--wow=x")) }
        refusal(commandLine).assert().contains("$ROOT wow (from commandLineArgs).")
        val json = environment().apply {
            propertySources.addFirst(MapPropertySource("json", mapOf("spring.application.json" to """{"wow":"x"}""")))
            SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(this, SpringApplication())
        }
        refusal(json).assert().contains("$ROOT wow (from spring.application.json).")
        // An empty value there hides nothing, and the variable WOW may be another tool's: both left alone.
        keys.refused(environment(files = mapOf("wow" to ""))).assert().isEmpty()
        keys.refused(environment(mapOf("WOW" to "x", "wow" to "x"))).assert().isEmpty()
    }

    @Test
    fun `a key outside wow, or a variable outside Wow's groups, is left alone in any spelling`() {
        val environment = environment(
            mapOf(
                "wow_pg_password" to "secret",
                "Wow_Bench_Mongo_Cache_Gb" to "4",
                "wowza_anything" to "x",
                "WOWZA_ANYTHING" to "x",
            ),
            mapOf(
                "wowza.region" to "eu",
                "Wowza.region" to "eu",
                "wow-extra.region" to "eu",
                "wow_cluster.forward-timout" to "7s",
            ),
        )
        keys.refused(environment).assert().isEmpty()
        keys.check(environment)
    }

    @Test
    fun `a name written with dots among the variables is a key, checked whatever its group, and told as a key`() {
        // Written with underscores, in any case, a variable outside Wow's groups is left alone.
        val variables = environment(mapOf("WOW_BENCH_PG_PRELOAD" to "x", "wow_bench_pg_preload" to "x"))
        keys.refused(variables).assert().isEmpty()
        // Written with dots, it is a property key put in the environment: refused when nothing reads it.
        val dotted = environment(mapOf("wow.bench.pg-preload" to "x"))
        keys.unknown(dotted).assert().containsExactly("wow.bench.pg-preload")
        refusal(dotted).assert().doesNotContain(ConfigurationKeys.VARIABLES, ConfigurationKeys.ENTRIES)
        // A dotted key that writes a dashed entry without its dash is told the entry, not a variable.
        val second = environment(
            mapOf("wow.stores.mainstore.type" to "memory"),
            mapOf("wow.stores.main-store.type" to "postgres"),
        )
        keys.refused(second).assert().containsExactly("wow.stores.mainstore.type")
        refusal(second).assert().contains("write the entry as wow.stores.main-store")
    }

    @Test
    fun `a variable's notes follow the source it is set in, not its spelling`() {
        // The application's own variable under a Wow group, in lower case: told to rename it.
        refusal(environment(mapOf("wow_kafka_password" to "secret"))).assert()
            .contains("wow_kafka_password", ConfigurationKeys.VARIABLES)
        // A variable under a map, in lower case: told how a variable writes an entry.
        refusal(environment(mapOf("wow_peers_eshop_ordering_url" to "http://ordering"))).assert()
            .contains("wow_peers_eshop_ordering_url", ConfigurationKeys.VARIABLES, ConfigurationKeys.ENTRIES)
        // A file's key whose root is capitalised is no variable.
        refusal(environment(files = mapOf("Wow.kafka.pasword" to "secret"))).assert()
            .contains("Wow.kafka.pasword")
            .doesNotContain(ConfigurationKeys.VARIABLES)
        // A lower-case variable that writes a dashed entry without its dash: told the variable that reaches it.
        val second = environment(
            mapOf("wow_stores_mainstore_type" to "memory"),
            mapOf("wow.stores.main-store.type" to "postgres"),
        )
        keys.refused(second).assert().containsExactly("wow_stores_mainstore_type")
        refusal(second).assert().contains("write the variable WOW_STORES_MAIN_STORE_TYPE")
    }
}
