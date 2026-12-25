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

package me.ahoo.wow.postgres.query

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetConfig
import me.ahoo.wow.query.dataset.QueryDatasetProvider
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.store.StoreResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.ServiceLoader
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

class PostgresDatasetProviderTest {
    private val dataSource: DataSource = mockk(relaxed = true)
    private val resources: StoreResources = StoreResources.of(mapOf("dataSource" to dataSource))

    @Test
    fun `ServiceLoader discovers PostgresDatasetProvider with type postgres`() {
        val loaded = ServiceLoader.load(QueryDatasetProvider::class.java).filter { it.type == "postgres" }
        loaded.assert().hasSize(1)
        loaded.single().assert().isInstanceOf(PostgresDatasetProvider::class.java)
    }

    @Test
    fun `provider is opt-in and available only when dataset enabled and a DataSource is present`() {
        val provider = PostgresDatasetProvider()
        provider.available(QueryDatasetConfig.of("postgres", emptyMap(), resources)).assert().isFalse()
        provider.available(
            QueryDatasetConfig.of("postgres", mapOf("dataset.enabled" to "true"), StoreResources.NONE),
        ).assert().isFalse()
        provider.available(
            QueryDatasetConfig.of("postgres", mapOf("dataset.enabled" to "true"), resources),
        ).assert().isTrue()
        provider.available(
            QueryDatasetConfig.of("postgres", mapOf("dataset.enabled" to "false"), resources),
        ).assert().isFalse()
    }

    @Test
    fun `provider opens PostgresDatasetBindings with parsed options and validates invalid option values`() {
        val provider = PostgresDatasetProvider()
        val opened = provider.open(
            QueryDatasetConfig.of(
                "postgres",
                mapOf(
                    "dataset.enabled" to "true",
                    "dataset.schema" to "analytics",
                    "dataset.metadata-ttl" to "30s",
                    "dataset.max-offset-window" to "5000",
                    "dataset.fetch-size" to "128",
                    "operation-timeout" to "5s",
                ),
                resources,
            ),
        )
        opened.assert().isInstanceOf(PostgresDatasetBindings::class.java)
        (opened as PostgresDatasetBindings).operationTimeout.assert().isEqualTo(5.seconds)
        assertThrows<WowConfigurationException> {
            provider.open(
                QueryDatasetConfig.of(
                    "postgres",
                    mapOf("dataset.enabled" to "true", "operation-timeout" to "0s"),
                    resources,
                ),
            )
        }

        val unbounded = provider.optionsOf(
            QueryDatasetConfig.of("postgres", mapOf("dataset.max-offset-window" to "0"), resources),
        )
        unbounded.maxOffsetWindow.assert().isNull()
        unbounded.schema.assert().isEqualTo("public")
        unbounded.metadataTtl.assert().isEqualTo(Duration.ofMinutes(1))

        assertThrows<WowConfigurationException> {
            provider.optionsOf(QueryDatasetConfig.of("postgres", mapOf("dataset.max-offset-window" to "-1"), resources))
        }
        assertThrows<WowConfigurationException> {
            provider.optionsOf(QueryDatasetConfig.of("postgres", mapOf("dataset.fetch-size" to "0"), resources))
        }
        provider.optionsOf(QueryDatasetConfig.of("postgres", mapOf("dataset.schema" to "   "), resources))
            .schema.assert().isEqualTo("public")
        assertThrows<WowConfigurationException> {
            provider.optionsOf(QueryDatasetConfig.of("postgres", mapOf("dataset.metadata-ttl" to "-1s"), resources))
        }
    }

    @Test
    fun `PostgresDatasetStorage parses schema and table and rejects malformed bindings`() {
        fun dataset(json: String) = QueryDataset.of(AggregateType("shop", "orders")) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.readTree(json) as tools.jackson.databind.node.ObjectNode)
            field("id") { types(QueryValueType.STRING) }
            field("tenant_id") { types(QueryValueType.STRING) }
        }

        PostgresDatasetStorage.of(dataset("""{"table":"orders"}"""), "public")
            .assert().isEqualTo(PostgresDatasetStorage("public", "orders"))
        PostgresDatasetStorage.of(dataset("""{"table":"analytics.orders"}"""), "public")
            .assert().isEqualTo(PostgresDatasetStorage("analytics", "orders"))

        assertThrows<IllegalArgumentException> {
            PostgresDatasetStorage.of(dataset("""{}"""), "public")
        }
        assertThrows<IllegalArgumentException> {
            PostgresDatasetStorage.of(dataset("""{"table":"a.b.c"}"""), "public")
        }
        assertThrows<IllegalArgumentException> {
            PostgresDatasetStorage.of(dataset("""{"table":"orders","deduplicate":"FINAL"}"""), "public")
        }
        assertThrows<IllegalArgumentException> {
            PostgresDatasetStorage.of(dataset("""{"table":".orders"}"""), "public")
        }
    }

    @Test
    fun `PostgresDatasetOptions validates constructor arguments and value equality`() {
        val defaults = PostgresDatasetOptions()
        defaults.assert().isEqualTo(PostgresDatasetOptions())
        defaults.hashCode().assert().isEqualTo(PostgresDatasetOptions().hashCode())
        defaults.toString().assert().contains("public")
        assertThrows<IllegalArgumentException> { PostgresDatasetOptions(schema = " ") }
        assertThrows<IllegalArgumentException> { PostgresDatasetOptions(metadataTtl = Duration.ofSeconds(-1)) }
        assertThrows<IllegalArgumentException> { PostgresDatasetOptions(maxOffsetWindow = 0) }
        assertThrows<IllegalArgumentException> { PostgresDatasetOptions(fetchSize = 0) }
    }
}
