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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.sink.SinkConfig
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.time.Duration.Companion.days

/**
 * The ClickHouse Sink refuses an option out of its range, naming the option's key (#7032), and reads an aggregate type's
 * history TTL as every provider duration (#7318).
 */
class ClickHouseSinkOptionRefusalTest {
    @ParameterizedTest
    @CsvSource(
        "sink.batch-size,0",
        "sink.max-batch-bytes,0",
        "sink.max-batch-bytes,-1",
        "sink.deduplication-window,0",
        "sink.insert-interval,-1s",
    )
    fun `a sink option out of range should be refused naming its key`(option: String, value: String) {
        val config = SinkConfig.of(
            "clickhouse",
            "clickhouse",
            mapOf("endpoint" to "http://127.0.0.1:1", option to value),
        )
        val failure = assertThrows<WowConfigurationException> { ClickHouseSinkProvider.options(config) }
        failure.key.assert().endsWith(option)
    }

    @ParameterizedTest
    @CsvSource("7d,7", "7D,7", "P7D,7", "168h,7")
    fun `a history TTL should read as every provider duration, its unit in either case`(value: String, days: Int) {
        val config = SinkConfig.of(
            "clickhouse",
            "clickhouse",
            mapOf("endpoint" to "http://127.0.0.1:1", "aggregates.shop.order.history.ttl" to value),
        )
        ClickHouseSinkProvider.options(config).aggregates.getValue(AggregateType("shop", "order")).historyTtl
            .assert().isEqualTo(days.days)
    }

    /** Kotlin's own forms, which the sink's parser of its own read before (`1h 30m`, `1.5h`, `Infinity`), among them. */
    @ParameterizedTest
    @ValueSource(strings = ["7w", "1h 30m", "1.5h", "Infinity"])
    fun `a history TTL that is no provider duration should be refused naming its key`(value: String) {
        val config = SinkConfig.of(
            "clickhouse",
            "clickhouse",
            mapOf("endpoint" to "http://127.0.0.1:1", "aggregates.shop.order.history.ttl" to value),
        )
        val failure = assertThrows<WowConfigurationException> { ClickHouseSinkProvider.options(config) }
        failure.key.assert().endsWith("aggregates.shop.order.history.ttl")
        failure.value.assert().isNull()
        failure.message.assert().contains("Duration", "the value is not shown").doesNotContain(value)
    }

    @ParameterizedTest
    @CsvSource("0", "-1")
    fun `a sink generation below 1 should be refused naming its key`(value: String) {
        val config = SinkConfig.of(
            "clickhouse",
            "clickhouse",
            mapOf("endpoint" to "http://127.0.0.1:1", "sink.generation" to value),
        )
        val failure = assertThrows<WowConfigurationException> { ClickHouseSinkProvider.processorOf(config) }
        failure.key.assert().endsWith("sink.generation")
    }
}
