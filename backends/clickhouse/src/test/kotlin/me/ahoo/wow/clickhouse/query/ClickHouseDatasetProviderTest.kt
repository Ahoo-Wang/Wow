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

package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.ClickHouseClients
import me.ahoo.wow.query.dataset.QueryDatasetConfig
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

class ClickHouseDatasetProviderTest {
    private val provider = ClickHouseDatasetProvider()

    @Test
    fun `the settings should become the dataset options, each with its default`() {
        val options = provider.optionsOf(
            QueryDatasetConfig.of(
                "clickhouse",
                mapOf(
                    "database" to "analytics",
                    "dataset.metadata-ttl" to "10s",
                    "dataset.max-offset-window" to "500",
                    "dataset.settings.max_memory_usage" to "1000000",
                ),
            ),
        )
        options.database.assert().isEqualTo("analytics")
        options.metadataTtl.assert().isEqualTo(Duration.ofSeconds(10))
        options.maxOffsetWindow.assert().isEqualTo(500)
        options.settings.assert().isEqualTo(mapOf("max_memory_usage" to "1000000"))
        val defaults = provider.optionsOf(QueryDatasetConfig.of("clickhouse"))
        defaults.database.assert().isEqualTo("default")
        defaults.metadataTtl.assert().isEqualTo(Duration.ofMinutes(1))
        defaults.maxOffsetWindow.assert().isEqualTo(ClickHouseDatasetOptions.DEFAULT_MAX_OFFSET_WINDOW)
        provider.optionsOf(QueryDatasetConfig.of("clickhouse", mapOf("dataset.max-offset-window" to "0")))
            .maxOffsetWindow.assert().isNull()
        val invalidWindow = assertThrows<WowConfigurationException> {
            provider.optionsOf(QueryDatasetConfig.of("clickhouse", mapOf("dataset.max-offset-window" to "-1")))
        }
        invalidWindow.key.assert().isEqualTo("wow.clickhouse.dataset.max-offset-window")
        invalidWindow.message.assert().contains("cannot be -1")
        provider.options.map { it.key }.assert().containsExactly(
            "endpoint",
            "username",
            "password",
            "database",
            "operation-timeout",
            "keep-alive-timeout",
            "connection-ttl",
            "dataset.enabled",
            "dataset.metadata-ttl",
            "dataset.max-offset-window",
            "dataset.settings",
        )
    }

    @Test
    fun `the backend should be available with the application's client or an endpoint, unless switched off`() {
        provider.available(QueryDatasetConfig.of("clickhouse")).assert().isFalse()
        provider.available(QueryDatasetConfig.of("clickhouse", mapOf("endpoint" to "http://127.0.0.1:1"))).assert()
            .isTrue()
        val off = mapOf("endpoint" to "http://127.0.0.1:1", "dataset.enabled" to "false")
        provider.available(QueryDatasetConfig.of("clickhouse", off)).assert().isFalse()
        val own = provider.open(QueryDatasetConfig.of("clickhouse", mapOf("endpoint" to "http://127.0.0.1:1")))
        own.assert().isInstanceOf(AutoCloseable::class.java)
        (own as AutoCloseable).close()
    }

    @Test
    fun `open closes owned client on option failure and leaves shared client open`() {
        val ownedClient = mockk<Client>(relaxed = true)
        val invalidConfig = QueryDatasetConfig.of("clickhouse", mapOf("dataset.metadata-ttl" to "not-a-duration"))
        assertThrows<WowConfigurationException> {
            provider.open(invalidConfig) { ClickHouseClients.OwnedClient(ownedClient, owned = true) }
        }
        verify(exactly = 1) { ownedClient.close() }

        val sharedClient = mockk<Client>(relaxed = true)
        assertThrows<WowConfigurationException> {
            provider.open(invalidConfig) { ClickHouseClients.OwnedClient(sharedClient, owned = false) }
        }
        verify(exactly = 0) { sharedClient.close() }
    }
}
