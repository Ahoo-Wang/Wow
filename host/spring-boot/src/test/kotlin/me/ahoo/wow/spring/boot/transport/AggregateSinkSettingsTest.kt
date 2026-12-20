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

package me.ahoo.wow.spring.boot.transport

import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkProvider
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.sink.SinkConfig
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.sink.StreamSinks
import me.ahoo.wow.spring.boot.node.AggregateProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

/** Which per-aggregate Sink settings the host checks at start, by what each Sink declares (#9806). */
class AggregateSinkSettingsTest {
    /** A Sink of [type] with [options] and [aggregateOptions], which opens nothing. */
    private fun sink(
        type: String,
        options: List<ProviderOption<*>> = emptyList(),
        aggregateOptions: List<ProviderOption<*>> = emptyList(),
    ) = object : SinkProvider {
        override val type: String = type
        override val options: List<ProviderOption<*>> = options
        override val aggregateOptions: List<ProviderOption<*>> = aggregateOptions

        override fun available(config: SinkConfig): Boolean = false

        override fun open(config: SinkConfig): StreamSinks = error("not opened")
    }

    private val aggregatesMap = ProviderOption.map("aggregates", "each aggregate type's settings").perInstance()

    private fun aggregates(vararg sinks: Pair<String, Map<String, String>>) = mapOf(
        "example.account" to AggregateProperties().apply {
            sinks.forEach { (type, settings) -> this.sinks[type] = settings.toMutableMap() }
        },
    )

    @Test
    fun `a Sink that reads them undeclared through its aggregates map keeps them unchecked, the next type checked`() {
        val providers = mapOf(
            "legacy" to sink("legacy", options = listOf(aggregatesMap)),
            "clickhouse" to ClickHouseSinkProvider(),
        )
        assertDoesNotThrow {
            SinkAutoConfiguration.checkAggregateSinks(
                providers,
                aggregates("legacy" to mapOf("anything" to "x"), "clickhouse" to mapOf("history.enabled" to "true")),
            )
        }
        // The next type of the same aggregate is still checked.
        assertThrows<WowConfigurationException> {
            SinkAutoConfiguration.checkAggregateSinks(
                providers,
                aggregates("legacy" to mapOf("anything" to "x"), "clickhouse" to mapOf("histroy.enabled" to "true")),
            )
        }.key.assert().isEqualTo("wow.aggregates.[example.account].sinks.clickhouse.histroy.enabled")
    }

    @Test
    fun `a Sink that reads none, or declares them without the map that delivers them, refuses them`() {
        assertThrows<WowConfigurationException> {
            SinkAutoConfiguration.checkAggregateSinks(
                mapOf("store" to sink("store")),
                aggregates("store" to mapOf("anything" to "x")),
            )
        }.message.assert().contains("The Sink store reads no setting anything", "no setting of an aggregate type")
        // A type-scope map is not one the host gives a Sink its per-aggregate settings through.
        val typeScoped = ProviderOption.map("aggregates", "not per instance")
        assertThrows<WowConfigurationException> {
            SinkAutoConfiguration.checkAggregateSinks(
                mapOf("typed" to sink("typed", options = listOf(typeScoped))),
                aggregates("typed" to mapOf("anything" to "x")),
            )
        }
        assertThrows<WowConfigurationException> {
            SinkAutoConfiguration.checkAggregateSinks(
                mapOf("lost" to sink("lost", aggregateOptions = listOf(ProviderOption.boolean("on", "on")))),
                aggregates("lost" to mapOf("on" to "true")),
            )
        }.message.assert().contains("no option the host gives them to")
    }
}
