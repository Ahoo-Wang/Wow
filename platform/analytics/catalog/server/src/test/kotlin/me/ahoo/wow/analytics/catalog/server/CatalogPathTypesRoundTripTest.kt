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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.clickhouse.sink.CatalogColumn
import me.ahoo.wow.clickhouse.sink.CatalogEntry
import me.ahoo.wow.clickhouse.sink.CatalogPathType
import me.ahoo.wow.clickhouse.sink.CatalogPathTypes
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Writer-to-parser-to-DDL contract test for `wow_catalog.path_types`: ensures a real [ClickHouseCatalog.rowOf] row
 * carrying [CatalogPathTypes.of] output round-trips losslessly through [ClickHouseCatalogRowParser] and compiles to
 * the expected ClickHouse extraction expressions in [DatasetCompiler].
 */
@OptIn(InternalWowApi::class)
class CatalogPathTypesRoundTripTest {
    private val json: JsonMapper = JsonMapper.builder().build()

    @Test
    fun `ClickHouseCatalog rowOf with CatalogPathTypes round-trips through parser and DatasetCompiler DDL`() {
        val written = CatalogPathTypes.of(schemaDefs(), "#/\$defs/InvoiceState")
        written.assert().isNotEmpty()

        val parsed = ClickHouseCatalogRowParser.parse(writtenRowOf(written), json).pathTypes
        parsed.assert().containsExactlyElementsOf(
            written.map {
                SourcePathType(
                    path = it.path,
                    kind = it.kind,
                    valueType = it.valueType,
                    format = it.format,
                    arrayDepth = it.arrayDepth,
                )
            },
        )

        val compiled = DatasetCompiler.compile(
            definition = datasetDefinition(),
            sources = mapOf("src-inv" to sourceStateOf(parsed)),
            context = "billing",
            name = "invoice_lines",
            version = 1,
            database = "wow_datasets",
        ) as DatasetCompilation.Compiled
        compiled.artifact.ddl.assert()
            .contains("LEFT ARRAY JOIN JSONExtractArrayRaw(`inv`.`state`, 'items') AS `it`")
            .contains("JSONExtract(`it`, 'sku', 'Nullable(String)') AS `sku`")
            .contains("JSONExtract(`it`, 'qty', 'Nullable(Int64)') AS `qty`")
            .contains("toDecimal256OrNull(JSONExtractString(`it`, 'amount'), 38) AS `amount`")
            .contains("toInt256OrNull(JSONExtractString(`it`, 'bigCount')) AS `big_count`")
            .contains("JSONExtract(`it`, 'rate', 'Nullable(Float64)') AS `rate`")
            .contains("JSONExtract(`it`, 'taxable', 'Nullable(Bool)') AS `taxable`")
            .contains("JSONLength(`inv`.`state`, 'tags') AS `tag_count`")
    }

    private fun writtenRowOf(pathTypes: List<CatalogPathType>): JsonNode {
        val entry = CatalogEntry(
            table = "billing__invoice__state",
            role = "state",
            service = "billing-service",
            context = "billing",
            aggregate = "invoice",
            ownership = "tenant",
            tenantColumn = "tenant_id",
            ownerColumn = "",
            spaceColumn = "",
            sensitive = emptyList(),
            references = emptyList(),
            eventRevisions = emptyMap(),
            columnsHash = "h-1",
            access = ClickHouseCatalog.ACCESS_DEFAULT,
            declaredPaths = DECLARED_PATHS,
            columns = listOf(
                CatalogColumn("tenant_id", "String"),
                CatalogColumn("aggregate_id", "String"),
                CatalogColumn("state", "String"),
            ),
            pathTypes = pathTypes,
        )
        val rowJson = ClickHouseCatalog.rowOf("analytics", entry, "00000000-0000-0000-0000-000000000001")
        // ClickHouse populates `written_at` (DEFAULT) and `writer` (MATERIALIZED) server-side on insert.
        return (json.readTree(rowJson) as ObjectNode).apply {
            put("written_at", "2026-01-01 00:00:00.000")
            put("writer", "sink")
        }
    }

    private fun schemaDefs(): Map<String, Any?> = mapOf(
        "InvoiceItem" to mapOf(
            "type" to "object",
            "properties" to linkedMapOf(
                "sku" to mapOf("type" to "string"),
                "qty" to mapOf("type" to "integer", "format" to "int32"),
                "amount" to mapOf("type" to "number", "format" to "decimal"),
                "bigCount" to mapOf("type" to "integer", "format" to "bigint"),
                "rate" to mapOf("type" to "number"),
                "taxable" to mapOf("type" to "boolean"),
            ),
        ),
        "InvoiceState" to mapOf(
            "type" to "object",
            "properties" to linkedMapOf(
                "code" to mapOf("type" to "string"),
                "tags" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                "items" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/InvoiceItem")),
                "mixed" to mapOf(
                    "anyOf" to listOf(
                        mapOf("type" to "string"),
                        mapOf("type" to "object", "properties" to mapOf("a" to mapOf("type" to "string"))),
                    ),
                ),
            ),
        ),
    )

    private fun sourceStateOf(pathTypes: List<SourcePathType>): SourceState = SourceState().apply {
        val cols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("state", "String"),
        )
        onSourcing(
            WowEnrichmentAdopted(
                connection = "warehouse",
                engine = "clickhouse",
                database = "analytics",
                table = "billing__invoice__state",
                tableUuid = "00000000-0000-0000-0000-000000000001",
                tableEngine = "ReplacingMergeTree",
                columns = cols,
                enrichment = WowEnrichment(
                    service = "billing-service",
                    context = "billing",
                    aggregate = "invoice",
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-1",
                    writer = "sink",
                    writtenAt = "2026-01-01 00:00:00.000",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                declaredPaths = DECLARED_PATHS,
                describedColumns = cols,
                pathTypes = pathTypes,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun datasetDefinition(): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource(alias = "inv", sourceId = "src-inv")),
        subject = "inv",
        unnests = listOf(DatasetUnnest(alias = "it", from = "inv.state.items")),
        columns = listOf(
            DatasetColumn(name = "inv_id", from = "inv.aggregate_id"),
            DatasetColumn(name = "sku", from = "it.sku"),
            DatasetColumn(name = "qty", from = "it.qty"),
            DatasetColumn(name = "amount", from = "it.amount"),
            DatasetColumn(name = "big_count", from = "it.bigCount"),
            DatasetColumn(name = "rate", from = "it.rate"),
            DatasetColumn(name = "taxable", from = "it.taxable"),
            DatasetColumn(name = "tag_count", expression = "length(inv.state.tags)"),
        ),
        identity = null,
    )

    private companion object {
        val DECLARED_PATHS = listOf(
            "state.code",
            "state.tags",
            "state.items",
            "state.items.sku",
            "state.items.qty",
            "state.items.amount",
            "state.items.bigCount",
            "state.items.rate",
            "state.items.taxable",
        )
    }
}
