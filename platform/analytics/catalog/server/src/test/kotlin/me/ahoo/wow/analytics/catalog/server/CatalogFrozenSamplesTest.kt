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
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.sink.CatalogAccessAttribute
import me.ahoo.wow.clickhouse.sink.CatalogColumn
import me.ahoo.wow.clickhouse.sink.CatalogEntry
import me.ahoo.wow.clickhouse.sink.CatalogPathType
import me.ahoo.wow.clickhouse.sink.CatalogReference
import me.ahoo.wow.clickhouse.sink.CatalogSensitive
import me.ahoo.wow.clickhouse.sink.ClickHouseCatalog
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * The `wow_catalog` rows of each minor as the catalog reads them (`frozen/<x.Y.0>/wow-catalog-rows.json`,
 * [FrozenSamples]): what the Sink's writer ([ClickHouseCatalog.rowOf]) makes of a table read by a declarative policy, of
 * one read by a delegated policy, and of the tables of an aggregate no policy governs, with the `written_at` and the
 * `writer` ClickHouse adds. Each row of every minor of the major parses without a problem and is trusted, and says what
 * that release wrote; a row of a format this version does not know is refused, whatever else it says.
 */
@OptIn(InternalWowApi::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class CatalogFrozenSamplesTest {
    private val json: JsonMapper = JsonMapper.builder().build()

    /** First: under the update switch it writes the directory the next test reads. */
    @Test
    @Order(1)
    fun `the rows the Sink writes should be the current minor's frozen sample`() {
        val rows = ENTRIES.mapValues { (_, entry) -> written(entry) }
        val rendered = json.writerWithDefaultPrettyPrinter().writeValueAsString(rows) + "\n"
        FrozenSamples.verifyOrUpdate(mapOf(FILE to rendered))
    }

    @Test
    @Order(2)
    fun `each row of every frozen minor should parse without a problem and be trusted as it was written`() {
        val directories = FrozenSamples.directories()
        directories.assert().describedAs("Versioned frozen directories").isNotEmpty()
        directories.forEach { directory ->
            val rows = json.readTree(directory.resolve(FILE).readText())
            val expected = expectedOf(directory.name)
            rows.propertyNames().toSet().assert().describedAs(directory.name).isEqualTo(expected.keys)
            expected.forEach { (name, row) ->
                val parsed = ClickHouseWarehouseCatalog.catalogRowOf(rows.get(name))
                val label = "${directory.name} $name"
                parsed.parseProblems.assert().describedAs(label).isEmpty()
                parsed.fingerprint.assert().describedAs(label).matches("[0-9a-f]{64}")
                parsed.copy(fingerprint = "").assert().describedAs(label).isEqualTo(row)
                verdictOf(parsed).assert().describedAs(label).isEqualTo(CatalogTrust.Verdict.Trusted(parsed))
            }
        }
    }

    @Test
    fun `a row of another format, or of none, should be refused and count as a policy's claim`() {
        // The JSON of each format; null for a row without one.
        listOf("2", "0", "-1", "\"1\"", "1.5", "true", "null", null).forEach { format ->
            // The row says the default rule reads the table: a format that is not known leaves it no word on that.
            val written = written(ENTRIES.getValue("default_state_flat"))
            if (format == null) {
                written.remove("format")
            } else {
                written.set("format", json.readTree(format))
            }
            val label = "format $format"
            val row = ClickHouseWarehouseCatalog.catalogRowOf(written)
            val verdict = verdictOf(row)
            verdict.assert().describedAs(label).isInstanceOf(CatalogTrust.Verdict.Refused::class.java)
            (verdict as CatalogTrust.Verdict.Refused).reasons.single().assert().describedAs(label)
                .contains("format").contains("which this catalog does not support")
            CatalogTrust.governedBy(row.database, row.table, row.tableUuid, listOf(row)).assert()
                .describedAs(label).hasSize(1)
        }
    }

    @Test
    fun `a column a later minor adds within the format should be passed over, and the row trusted all the same`() {
        ENTRIES.forEach { (name, entry) ->
            val today = ClickHouseWarehouseCatalog.catalogRowOf(written(entry))
            val later = ClickHouseWarehouseCatalog.catalogRowOf(
                written(entry).apply {
                    put("a_later_column", "of a later minor")
                    putArray("a_later_list").addObject().put("path", "state.phone")
                },
            )
            later.assert().describedAs(name).isEqualTo(today)
            verdictOf(later).assert().describedAs(name).isEqualTo(CatalogTrust.Verdict.Trusted(today))
        }
    }

    /** [entry]'s row as ClickHouse returns it: with the time and the account it adds when the row is inserted. */
    private fun written(entry: CatalogEntry): ObjectNode =
        (json.readTree(ClickHouseCatalog.rowOf(DATABASE, entry, uuidOf(entry.table))) as ObjectNode).apply {
            put("written_at", WRITTEN_AT)
            put("writer", WRITER)
        }

    /** What the catalog makes of [row] over its own table, which an operator gave one more column. */
    private fun verdictOf(row: CatalogRow): CatalogTrust.Verdict {
        val table = WarehouseTable(
            database = row.database,
            name = row.table,
            uuid = uuidOf(row.table),
            tableEngine = "ReplacingMergeTree",
            columns = row.columns + SourceColumn("operators_own", "String"),
            readMode = TableReadMode.FINAL,
        )
        return CatalogTrust.evaluate(table, listOf(row), TrustedWriters.of(mapOf(WRITER to listOf("shop"))))
    }

    private companion object {
        const val FILE = "wow-catalog-rows.json"
        const val DATABASE = "analytics"
        const val WRITER = "wow_sink"
        const val WRITTEN_AT = "2026-01-01 00:00:00.000"

        /** An auditor, or whoever claims the row's region, as `AccessRuleJson` writes it, and its digest. */
        const val RULE = """{"rules":[{"role":"auditor","type":"has-role"},{"attribute":"region","operator":"equal",""" +
            """"type":"comparison","value":{"name":"region","type":"caller-claim"},"valueType":"string"}],"type":"any-of"}"""
        const val RULE_DIGEST = "7c26420824d890c005588f5da47d96afc775e36ff0bff936bc6fb322f118181a"

        const val EVENTS_TYPE = "Array(Tuple(name LowCardinality(String), revision UInt32, body String, index UInt32))"

        fun uuidOf(table: String): String = when (table) {
            "shop__order__state" -> "00000000-0000-0000-0000-000000000001"
            "shop__cart__state_flat" -> "00000000-0000-0000-0000-000000000002"
            "shop__store__state_events" -> "00000000-0000-0000-0000-000000000003"
            "shop__store__events" -> "00000000-0000-0000-0000-000000000004"
            else -> "00000000-0000-0000-0000-000000000005"
        }

        private fun entry(
            aggregate: String,
            role: String,
            columns: List<CatalogColumn>,
            sensitive: List<CatalogSensitive> = emptyList(),
            declaredPaths: List<String> = emptyList(),
        ): CatalogEntry = CatalogEntry(
            table = "shop__${aggregate}__$role",
            role = role,
            service = "shop-service",
            context = "shop",
            aggregate = aggregate,
            ownership = "tenant",
            tenantColumn = "tenant_id",
            ownerColumn = "",
            spaceColumn = "space_id",
            sensitive = sensitive,
            references = emptyList(),
            eventRevisions = linkedMapOf("${aggregate}_opened" to 2),
            columnsHash = ClickHouseCatalog.columnsHash(columns.map { ClickHouseColumn(it.name, it.type) }),
            access = ClickHouseCatalog.ACCESS_DEFAULT,
            declaredPaths = declaredPaths,
            columns = columns,
        )

        private val ATTRIBUTES = listOf(
            CatalogAccessAttribute("owner", "string"),
            CatalogAccessAttribute("space", "string"),
            CatalogAccessAttribute("region", "string"),
            CatalogAccessAttribute("colors", "string", multiple = true),
            CatalogAccessAttribute("rank", "integer"),
            CatalogAccessAttribute("vip", "boolean"),
        )

        /** What the current writer is given, by the name the sample has it under. */
        val ENTRIES: Map<String, CatalogEntry> = linkedMapOf(
            "declarative_state" to entry(
                aggregate = "order",
                role = "state",
                columns = listOf(
                    CatalogColumn("tenant_id", "String"),
                    CatalogColumn("owner_id", "String"),
                    CatalogColumn("space_id", "String"),
                    CatalogColumn("state", "String"),
                    CatalogColumn("access_region", "Nullable(String)"),
                    CatalogColumn("total", "Decimal(76, 38)"),
                ),
                sensitive = listOf(
                    CatalogSensitive("state.phone", "display", """{"keepPrefix":3,"keepSuffix":4}"""),
                    CatalogSensitive("state.card", "confidential"),
                    CatalogSensitive("state.contact", "display", """{"strategy":"contact"}"""),
                    CatalogSensitive("state.secret", "confidential", """{"redact":true}"""),
                ),
                declaredPaths = listOf("state.buyerId", "state.lines", "state.lines.price", "state.phone"),
            ).copy(
                ownership = "owner",
                ownerColumn = "owner_id",
                references = listOf(CatalogReference("state.buyerId", "crm", "buyer")),
                eventRevisions = linkedMapOf("order_placed" to 1, "order_noted" to 2),
                access = ClickHouseCatalog.ACCESS_POLICY,
                accessAttributes = ATTRIBUTES,
                accessPolicyMode = "declarative",
                accessPolicyDigest = RULE_DIGEST,
                accessPolicyRule = RULE,
                pathTypes = listOf(
                    CatalogPathType("state.phone", CatalogPathType.SCALAR, "string"),
                    CatalogPathType("state.lines", CatalogPathType.ARRAY),
                    CatalogPathType("state.lines.price", CatalogPathType.SCALAR, "number", "decimal", arrayDepth = 1),
                ),
            ),
            "delegated_state_flat" to entry(
                aggregate = "cart",
                role = "state_flat",
                columns = listOf(CatalogColumn("tenant_id", "String"), CatalogColumn("access_owner", "Nullable(String)")),
            ).copy(
                access = ClickHouseCatalog.ACCESS_POLICY,
                accessAttributes = ATTRIBUTES.take(2),
                accessPolicyMode = "delegated",
            ),
            "default_state_events" to entry(
                aggregate = "store",
                role = "state_events",
                columns = listOf(CatalogColumn("tenant_id", "String"), CatalogColumn("events", EVENTS_TYPE)),
                sensitive = listOf(
                    CatalogSensitive("events.body.phone", "display", event = "store_opened", revision = 2),
                    CatalogSensitive("events.body.command", "confidential", event = "wow.schedule.ScheduleSet", revision = 1),
                ),
                declaredPaths = listOf("events.body.command", "events.body.phone"),
            ),
            "default_events" to entry(
                aggregate = "store",
                role = "events",
                columns = listOf(CatalogColumn("tenant_id", "String"), CatalogColumn("event_index", "UInt32")),
                sensitive = listOf(CatalogSensitive("body.phone", "display", event = "store_opened", revision = 2)),
                declaredPaths = listOf("body.phone"),
            ),
            "default_state_flat" to entry(
                aggregate = "store",
                role = "state_flat",
                columns = listOf(CatalogColumn("tenant_id", "String"), CatalogColumn("name", "String")),
            ),
        )

        /**
         * What the rows of [release] say, their fingerprints left out: literals of that release, never computed by
         * today's writer. A later minor gets an entry of its own.
         */
        fun expectedOf(release: String): Map<String, CatalogRow> = when (release) {
            "10.0.0" -> ROWS_10_0_0
            else -> error("No expectations of the frozen wow_catalog rows of $release: add them beside 10.0.0's.")
        }

        private fun row(table: String, role: String, aggregate: String, columnsHash: String, columns: List<SourceColumn>) =
            CatalogRow(
                database = "analytics",
                table = table,
                tableUuid = uuidOf(table),
                role = role,
                service = "shop-service",
                context = "shop",
                aggregate = aggregate,
                ownership = "tenant",
                tenantColumn = "tenant_id",
                ownerColumn = "",
                spaceColumn = "space_id",
                sensitive = emptyList(),
                references = emptyList(),
                eventRevisions = mapOf("${aggregate}_opened" to 2),
                fingerprint = "",
                columnsHash = columnsHash,
                writtenAt = "2026-01-01 00:00:00.000",
                writer = "wow_sink",
                access = "default",
                columns = columns,
                format = 1,
            )

        private val ROWS_10_0_0: Map<String, CatalogRow> = linkedMapOf(
            "declarative_state" to row(
                table = "shop__order__state",
                role = "state",
                aggregate = "order",
                columnsHash = "8fceeda278bac4b517a9424b64e7da341e6e60532a4f3c76c816fef0afdf52de",
                columns = listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("owner_id", "String"),
                    SourceColumn("space_id", "String"),
                    SourceColumn("state", "String"),
                    SourceColumn("access_region", "Nullable(String)"),
                    SourceColumn("total", "Decimal(76, 38)"),
                ),
            ).copy(
                ownership = "owner",
                ownerColumn = "owner_id",
                sensitive = listOf(
                    FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
                    FieldSensitivity("state.card", SensitivityLevel.CONFIDENTIAL),
                    FieldSensitivity("state.contact", SensitivityLevel.DISPLAY, strategy = "contact"),
                    FieldSensitivity("state.secret", SensitivityLevel.CONFIDENTIAL, redact = true),
                ),
                references = listOf(SourceReference("state.buyerId", "crm", "buyer")),
                eventRevisions = mapOf("order_placed" to 1, "order_noted" to 2),
                access = "policy",
                declaredPaths = listOf("state.buyerId", "state.lines", "state.lines.price", "state.phone"),
                accessAttributes = listOf(
                    SourceAccessAttribute("owner", "string"),
                    SourceAccessAttribute("space", "string"),
                    SourceAccessAttribute("region", "string"),
                    SourceAccessAttribute("colors", "string", multiple = true),
                    SourceAccessAttribute("rank", "integer"),
                    SourceAccessAttribute("vip", "boolean"),
                ),
                accessPolicyMode = "declarative",
                accessPolicyDigest = RULE_DIGEST,
                accessPolicyRule = RULE,
                pathTypes = listOf(
                    SourcePathType("state.lines", "array"),
                    SourcePathType("state.lines.price", "scalar", "number", "decimal", arrayDepth = 1),
                    SourcePathType("state.phone", "scalar", "string"),
                ),
            ),
            "delegated_state_flat" to row(
                table = "shop__cart__state_flat",
                role = "state_flat",
                aggregate = "cart",
                columnsHash = "23a4ff75f6641e013a3b1b1887c03003b9a09918e48481c408fdef4f74679e16",
                columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("access_owner", "Nullable(String)")),
            ).copy(
                access = "policy",
                accessAttributes = listOf(SourceAccessAttribute("owner", "string"), SourceAccessAttribute("space", "string")),
                accessPolicyMode = "delegated",
            ),
            "default_state_events" to row(
                table = "shop__store__state_events",
                role = "state_events",
                aggregate = "store",
                columnsHash = "1357924c88d99f172f32bd848febc8c9665ca6657dc1812b100809dce791304b",
                columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("events", EVENTS_TYPE)),
            ).copy(
                sensitive = listOf(
                    FieldSensitivity("events.body.phone", SensitivityLevel.DISPLAY, event = "store_opened", revision = 2),
                    FieldSensitivity(
                        "events.body.command",
                        SensitivityLevel.CONFIDENTIAL,
                        event = "wow.schedule.ScheduleSet",
                        revision = 1,
                    ),
                ),
                declaredPaths = listOf("events.body.command", "events.body.phone"),
            ),
            "default_events" to row(
                table = "shop__store__events",
                role = "events",
                aggregate = "store",
                columnsHash = "8bd5126cb112e3a8c5f6933149e1f046f37ca0addb9d2780ed18d1eed0d20c15",
                columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("event_index", "UInt32")),
            ).copy(
                sensitive = listOf(
                    FieldSensitivity("body.phone", SensitivityLevel.DISPLAY, event = "store_opened", revision = 2),
                ),
                declaredPaths = listOf("body.phone"),
            ),
            "default_state_flat" to row(
                table = "shop__store__state_flat",
                role = "state_flat",
                aggregate = "store",
                columnsHash = "543a0e80c519d6042b58d15fca0139ddd7b65829c39421301c20dab11c65710d",
                columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("name", "String")),
            ),
        )
    }
}
