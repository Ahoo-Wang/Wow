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
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.config.configNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.BeanCreationException
import org.springframework.boot.diagnostics.FailureAnalyzer
import org.springframework.core.io.UrlResource
import org.springframework.core.io.support.PropertiesLoaderUtils
import org.springframework.core.io.support.SpringFactoriesLoader

class WowConfigurationFailureAnalyzerTest {
    private val failure = WowConfigurationException(
        "wow.routing",
        "partitioned",
        "wow.routing=partitioned routes across nodes, which the memory backend cannot serve.",
        "Back Wow with PostgreSQL or MongoDB, or route locally.",
    )

    @Test
    fun `a configuration failure should name the key, its value and the fix`() {
        failure.message.assert().isEqualTo("${failure.reason} ${failure.fix}")
        val analysis = WowConfigurationFailureAnalyzer().analyze(BeanCreationException("wowNode", "failed", failure))!!
        analysis.description.assert().contains(failure.reason, "Property: wow.routing", "Value: partitioned")
        analysis.action.assert().isEqualTo(failure.fix)
        analysis.cause.assert().isSameAs(failure)
    }

    @Test
    fun `a key that is not set should have no value line`() {
        val unset = WowConfigurationException("wow.kafka.bootstrap-servers", null, "It is not set.", "Set it.")
        WowConfigurationFailureAnalyzer().analyze(unset)!!.description.assert().doesNotContain("Value:")
    }

    @Test
    fun `Spring Boot should find the analyzer`() {
        // Each jar's spring.factories on its own: merged, one jar's list would replace another's.
        val analyzers = javaClass.classLoader.getResources(SpringFactoriesLoader.FACTORIES_RESOURCE_LOCATION).toList()
            .mapNotNull { PropertiesLoaderUtils.loadProperties(UrlResource(it)).getProperty(ANALYZER_KEY) }
        analyzers.joinToString(",").assert().contains(WowConfigurationFailureAnalyzer::class.java.name)
    }

    @Test
    fun `a check that fails should throw the configuration failure`() {
        assertThrows<WowConfigurationException> { configCheck(false, "wow.x", 1, "Fix it.") { "Wrong." } }
            .key.assert().isEqualTo("wow.x")
        configNotNull("set", "wow.x", "Fix it.") { "Wrong." }.assert().isEqualTo("set")
        assertThrows<WowConfigurationException> { configNotNull<String>(null, "wow.x", "Fix it.", "bad") { "Wrong." } }
            .value.assert().isEqualTo("bad")
    }

    /**
     * A provider option value that fails to parse has arbitrary shape and may hold a credential pasted under any key:
     * neither the failure analysis nor the cause Spring Boot logs at DEBUG may show it (#8723).
     */
    @ParameterizedTest(name = "{1}")
    @MethodSource("providerOptions")
    fun `a provider option parse failure should show no raw value in the analysis or cause`(
        option: ProviderOption<*>,
        where: String,
    ) {
        val secret = "s3cr3t-pass"
        val raw = "mongodb://admin:$secret@db:27017"
        val refused = assertThrows<WowConfigurationException> { option.parse(raw, where) }
        val analysis = WowConfigurationFailureAnalyzer().analyze(BeanCreationException("wowNode", "failed", refused))!!
        analysis.description.assert()
            .contains("Property: $where", option.type.simpleName, "the value is not shown")
            .doesNotContain("Value:", secret, raw)
        analysis.action.assert()
            .contains(option.description)
            .doesNotContain(secret, raw)
        if (option.values.isNotEmpty()) {
            analysis.description.assert().contains("not one of ${option.values.joinToString()}")
        }
        messagesOf(analysis.cause).forEach { it.assert().doesNotContain(secret, raw) }
    }

    private fun messagesOf(failure: Throwable?): List<String> = generateSequence(failure) { it.cause }.take(16)
        .flatMap { sequenceOf(it) + it.suppressed.asSequence() }.map { it.message.orEmpty() }.toList()

    private enum class Mode { AUTO, NONE }

    private companion object {
        val ANALYZER_KEY: String = FailureAnalyzer::class.java.name

        @JvmStatic
        fun providerOptions(): List<Arguments> = listOf(
            Arguments.of(
                ProviderOption.duration("connection-timeout", "how long a connection may take."),
                "wow.stores.primary.connection-timeout",
            ),
            Arguments.of(
                ProviderOption.int("batch.size", "how many records a batch holds."),
                "wow.stores.primary.batch.size",
            ),
            Arguments.of(
                ProviderOption.boolean("command-intake.enabled", "whether command intake runs."),
                "wow.kafka.command-intake.enabled",
            ),
            Arguments.of(
                ProviderOption.enumeration("mode", "which mode the store runs in.", Mode::class.java),
                "wow.stores.primary.mode",
            ),
            Arguments.of(
                ProviderOption.map("settings", "server settings every query runs under."),
                "wow.acme.settings",
            ),
        )
    }
}
