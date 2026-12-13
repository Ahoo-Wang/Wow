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

package me.ahoo.wow.cosid

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.ConfigurationMetadata
import me.ahoo.wow.spring.boot.config.ConfigurationKeys
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import java.net.URL
import java.util.Collections
import java.util.Enumeration

/**
 * wow-cosid's own keys (design rules K1, K8, decision D302): their metadata, generated from [WowCosIdProperties] and
 * shipped in the module, so a host accepts `wow.cosid.*` with the module on the class path and refuses it, naming the
 * module, without it. `WOW_UPDATE_SNAPSHOTS=1` rewrites the metadata.
 */
class CosIdMetadataTest {
    private val metadata = ConfigurationMetadata(listOf(WowCosIdProperties::class.java to WowCosIdProperties.PREFIX))
    private val environment = MockEnvironment().withProperty(WowCosIdProperties.AGGREGATE_GENERATOR, "snowflake")

    @Test
    fun `the committed metadata should be what the properties class gives`() {
        val (committed, expected) = metadata.committed()
        committed.assert()
            .describedAs("Run with ${ConfigurationMetadata.UPDATE}=1 to rewrite ${ConfigurationMetadata.FILE}.")
            .isEqualTo(expected)
        metadata.undocumented().assert().isEmpty()
        metadata.withIds().assert().isEmpty()
    }

    @Test
    fun `a host should accept the module's keys with the module, and refuse them without it`() {
        ConfigurationKeys.of(javaClass.classLoader).check(environment)
        val refused = assertThrows<WowConfigurationException> {
            ConfigurationKeys.of(WithoutModule(javaClass.classLoader)).check(environment)
        }
        refused.message.assert().contains("wow.cosid.aggregate-generator (needs wow-cosid on the class path)")
    }

    @Test
    fun `the former key of the global generator should be refused as unknown`() {
        // The node's own ids are never CosId's: wow.cosid.global-generator is gone, with no alias (D306).
        val former = MockEnvironment().withProperty("wow.cosid.global-generator", "default")
        assertThrows<WowConfigurationException> { ConfigurationKeys.of(javaClass.classLoader).check(former) }
            .message.assert().contains("wow.cosid.global-generator")
    }

    @Test
    fun `the aggregate generator should be the key, else the properties' default`() {
        WowCosIdAutoConfiguration.aggregateGeneratorOf(environment).assert().isEqualTo("snowflake")
        WowCosIdAutoConfiguration.aggregateGeneratorOf(MockEnvironment()).assert()
            .isEqualTo(WowCosIdProperties().aggregateGenerator)
    }

    @Test
    fun `every relaxed spelling Spring binds should be accepted by the key check and read alike`() {
        val dottedSpellings = listOf(
            "wow.cosid.aggregate-generator",
            "wow.cosid.aggregateGenerator",
            "wow.cosid.aggregate_generator",
            "wow.cosid.aggregategenerator",
            "Wow.CosId.AggregateGenerator",
        )
        for (key in dottedSpellings) {
            val env = StandardEnvironment().apply {
                propertySources.addFirst(MapPropertySource("application.yaml", mapOf(key to "custom")))
            }
            ConfigurationKeys.of(javaClass.classLoader).check(env)
            val bound = Binder.get(env).bindOrCreate(WowCosIdProperties.PREFIX, WowCosIdProperties::class.java)
            bound.aggregateGenerator.assert().describedAs(key).isEqualTo("custom")
            WowCosIdAutoConfiguration.aggregateGeneratorOf(env).assert().describedAs(key).isEqualTo("custom")
        }

        val envVarSpellings = listOf(
            "WOW_COSID_AGGREGATEGENERATOR",
            "WOW_COSID_AGGREGATE_GENERATOR",
            "wow_cosid_aggregategenerator",
        )
        for (variable in envVarSpellings) {
            val env = StandardEnvironment().apply {
                propertySources.addFirst(SystemEnvironmentPropertySource("systemEnvironment", mapOf(variable to "env")))
            }
            ConfigurationKeys.of(javaClass.classLoader).check(env)
            val bound = Binder.get(env).bindOrCreate(WowCosIdProperties.PREFIX, WowCosIdProperties::class.java)
            bound.aggregateGenerator.assert().describedAs(variable).isEqualTo("env")
            WowCosIdAutoConfiguration.aggregateGeneratorOf(env).assert().describedAs(variable).isEqualTo("env")
        }

        // Higher-precedence camelCase source overrides lower-precedence kebab-case source, with placeholders resolved.
        val precedence = StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource("application.yaml", mapOf("wow.cosid.aggregate-generator" to "lower")),
            )
            propertySources.addFirst(
                MapPropertySource(
                    "application-prod.yaml",
                    mapOf("wow.cosid.aggregateGenerator" to "\${CUSTOM_GEN}", "CUSTOM_GEN" to "higher"),
                ),
            )
        }
        WowCosIdAutoConfiguration.aggregateGeneratorOf(precedence).assert().isEqualTo("higher")

        // Higher-precedence blank value falls back to the default instead of reading a lower-precedence source.
        val blankOverride = StandardEnvironment().apply {
            propertySources.addFirst(
                MapPropertySource("application.yaml", mapOf("wow.cosid.aggregate-generator" to "lower")),
            )
            propertySources.addFirst(
                MapPropertySource("override", mapOf("wow.cosid.aggregateGenerator" to "   ")),
            )
        }
        WowCosIdAutoConfiguration.aggregateGeneratorOf(blankOverride).assert()
            .isEqualTo(WowCosIdProperties().aggregateGenerator)
    }

    /** A class loader without wow-cosid's configuration metadata, as a host without the module has none. */
    private class WithoutModule(parent: ClassLoader) : ClassLoader(parent) {
        override fun getResources(name: String): Enumeration<URL> =
            Collections.enumeration(super.getResources(name).toList().filterNot { "/cosid/" in it.path })
    }
}
