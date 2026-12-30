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

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture

/** Verifies malformed `wow_catalog` rows are refused per-row instead of aborting table sync. */
class ClickHouseCatalogRowParserTest {
    private val mapper = JsonMapper.builder().build()

    private val table = WarehouseTable(
        database = "db",
        name = "shop__order__state",
        uuid = "00000000-0000-0000-0000-000000000001",
        tableEngine = "ReplacingMergeTree",
        columns = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("state", "String"),
        ),
        readMode = TableReadMode.FINAL,
    )

    private val writers = TrustedWriters.of(mapOf("wow_sink" to listOf("shop")))

    private fun rowJson(
        writer: String = "wow_sink",
        fingerprint: String = "fp-1",
        writtenAt: String = "2026-12-01 10:00:00.000",
        access: String = "default",
        sensitive: String = "[]",
        columns: String = """[{"name":"tenant_id","type":"String"},{"name":"state","type":"String"}]""",
        declaredPaths: String = """["state.phone"]""",
        references: String = "[]",
        eventRevisions: String = "{}",
        accessAttributes: String = "[]",
        pathTypes: String = "\"\"",
    ): String = """{
        "format":1,"database":"db","table":"shop__order__state","table_uuid":"00000000-0000-0000-0000-000000000001",
        "role":"state","service":"shop","context":"shop","aggregate":"order","ownership":"TENANT",
        "tenant_column":"tenant_id","owner_column":"","space_column":"","sensitive":$sensitive,
        "references":$references,"event_revisions":$eventRevisions,"fingerprint":"$fingerprint",
        "columns_hash":"h1","columns":$columns,"written_at":"$writtenAt","writer":"$writer",
        "access":"$access","declared_paths":$declaredPaths,"access_attributes":$accessAttributes,
        "access_policy_mode":"","access_policy_digest":"","access_policy_rule":"","path_types":$pathTypes
    }"""

    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        return CompletableFuture.completedFuture(response)
    }

    @Test
    fun `malformed sensitivity and mask JSON refuses the row without throwing or leaking secrets`() {
        val cases = listOf(
            // Non-array or non-object sensitive column / entry
            """{"path":"state.secret"}""" to "state.secret",
            """"not-an-array-secret"""" to "not-an-array-secret",
            "123" to "123",
            "null" to "null",
            """["not-an-object-secret"]""" to "not-an-object-secret",
            """[{"path":"","level":"display","mask":"","event":"","revision":0}]""" to "display",
            """[{"path":123,"level":"display","mask":"","event":"","revision":0}]""" to "display",
            """[{"path":"state.secret","level":"","mask":"","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":123,"mask":"","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"","event":123,"revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"","event":"","revision":-1}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"","event":"","revision":"bad-rev-secret"}]""" to "bad-rev-secret",
            """[{"path":"state.secret","level":"display","mask":"","event":"","revision":1.5}]""" to "state.secret",
            // Malformed mask syntax, trailing tokens, wrong node types, invalid mask fields
            """[{"path":"state.secret","level":"display","mask":123,"event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{bad-mask-secret","event":"","revision":0}]""" to "bad-mask-secret",
            """[{"path":"state.secret","level":"display","mask":"{} trailing-secret","event":"","revision":0}]""" to "trailing-secret",
            """[{"path":"state.secret","level":"display","mask":"[1,2]","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"\"scalar-secret\"","event":"","revision":0}]""" to "scalar-secret",
            """[{"path":"state.secret","level":"display","mask":"null","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"keepPrefix\":-1}","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"keepPrefix\":\"abc-secret\"}","event":"","revision":0}]""" to "abc-secret",
            """[{"path":"state.secret","level":"display","mask":"{\"keepPrefix\":1.5}","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"keepSuffix\":99999999999999}","event":"","revision":0}]""" to "99999999999999",
            """[{"path":"state.secret","level":"display","mask":"{\"strategy\":123}","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"strategy\":\"\"}","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"redact\":false}","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"redact\":true,\"keepPrefix\":2}","event":"","revision":0}]""" to "state.secret",
            """[{"path":"state.secret","level":"display","mask":"{\"strategy\":\"s\",\"keepSuffix\":2}","event":"","revision":0}]""" to "state.secret",
        )
        cases.forEach { (badSensitive, secret) ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(sensitive = badSensitive)))
            val verdict = CatalogTrust.evaluate(table, listOf(row), writers) as CatalogTrust.Verdict.Refused
            verdict.reasons.single().assert().describedAs(badSensitive)
                .contains("db", "shop__order__state", "wow_sink", "sensitive")
                .doesNotContain(secret)
        }
    }

    @Test
    fun `malformed columns and declared_paths JSON refuses the row without throwing or leaking secrets`() {
        val badColumns = listOf(
            """{"name":"secret_col","type":"String"}""" to "secret_col",
            """"bad-cols-secret"""" to "bad-cols-secret",
            "123" to "123",
            "null" to "null",
            """["secret_col"]""" to "secret_col",
            """[{"name":"","type":"String"}]""" to "String",
            """[{"name":123,"type":"String"}]""" to "String",
            """[{"name":"secret_col","type":""}]""" to "secret_col",
            """[{"name":"secret_col","type":123}]""" to "secret_col",
        )
        badColumns.forEach { (cols, secret) ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(columns = cols)))
            row.columns.assert().describedAs(cols).isEmpty()
            val verdict = CatalogTrust.evaluate(table, listOf(row), writers) as CatalogTrust.Verdict.Refused
            verdict.reasons.single().assert().describedAs(cols)
                .contains("db", "shop__order__state", "wow_sink", "columns")
                .doesNotContain(secret)
        }

        val badDeclaredPaths = listOf(
            """{"a":"state.secret"}""" to "state.secret",
            """"state.secret"""" to "state.secret",
            "123" to "123",
            "null" to "null",
            """[123]""" to "123",
            """[{"path":"state.secret"}]""" to "state.secret",
            """[""]""" to "state.secret",
        )
        badDeclaredPaths.forEach { (paths, secret) ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(declaredPaths = paths)))
            row.declaredPaths.assert().describedAs(paths).isEmpty()
            val verdict = CatalogTrust.evaluate(table, listOf(row), writers) as CatalogTrust.Verdict.Refused
            verdict.reasons.single().assert().describedAs(paths)
                .contains("db", "shop__order__state", "wow_sink", "declared_paths")
                .doesNotContain(secret)
        }

        // Absent declared_paths refuses the row instead of throwing IllegalArgumentException.
        val missingDeclaredPaths = (mapper.readTree(rowJson()) as ObjectNode).apply { remove("declared_paths") }
        val missingRow = ClickHouseWarehouseCatalog.catalogRowOf(missingDeclaredPaths)
        missingRow.declaredPaths.assert().isEmpty()
        val missingVerdict = CatalogTrust.evaluate(table, listOf(missingRow), writers) as CatalogTrust.Verdict.Refused
        missingVerdict.reasons.single().assert().contains("declared_paths")
    }

    private fun catalogClientFor(body: String): Client {
        val client = mockk<Client>()
        every { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            when {
                "SELECT engine FROM system.tables" in sql -> responseOf("""{"engine":"ReplacingMergeTree"}""" + "\n")
                "FROM system.columns" in sql -> responseOf(
                    """{"name":"writer","default_kind":"MATERIALIZED","default_expression":"currentUser()"}""" + "\n",
                )
                "FROM (SELECT" in sql -> responseOf(body)
                else -> error("Unexpected SQL: $sql")
            }
        }
        return client
    }

    @Test
    fun `catalogRows returns mixed valid and malformed rows so CatalogTrust adopts valid rows, preserves refused sensitivity, and honors governedBy`(): Unit =
        runBlocking {
            val validRow = rowJson(
                fingerprint = "fp-valid",
                writtenAt = "2026-12-01 10:00:01.000",
                access = "default",
                sensitive = """[{"path":"state.phone","level":"display","mask":"{\"keepPrefix\":3,\"keepSuffix\":4}","event":"","revision":0}]""",
            )
            val rogueMalformedMaskPolicy = rowJson(
                writer = "rogue",
                fingerprint = "fp-rogue",
                writtenAt = "2026-12-01 10:00:02.000",
                access = "policy",
                sensitive = """[{"path":"state.phone","level":"display","mask":"{corrupt-rogue-mask","event":"","revision":0}]""",
            )
            val trustedMalformedMaskTightening = rowJson(
                writer = "wow_sink",
                fingerprint = "fp-bad-mask",
                writtenAt = "2026-12-01 10:00:03.000",
                access = "default",
                sensitive = """[
                    {"path":"state.ssn","level":"confidential","mask":"","event":"","revision":0},
                    {"path":"state.email","level":"display","mask":"{corrupt-trusted-mask","event":"","revision":0}
                ]""",
            )
            val body = listOf(validRow, rogueMalformedMaskPolicy, trustedMalformedMaskTightening)
                .joinToString("\n") { it.replace("\n", " ") } + "\n"

            val catalog = ClickHouseWarehouseCatalog(catalogClientFor(body), "ch", listOf("db"))
            val rows = catalog.catalogRows("db", "shop__order__state", table.uuid)
            rows.size.assert().isEqualTo(3)

            val verdict = CatalogTrust.evaluate(table, rows, writers) as CatalogTrust.Verdict.Trusted
            verdict.row.fingerprint.assert().isEqualTo("fp-valid")
            verdict.row.sensitive.assert().containsExactly(
                FieldSensitivity("state.phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
            )
            val refused = verdict.refusedTrusted.single()
            refused.row.fingerprint.assert().isEqualTo("fp-bad-mask")
            refused.reason.assert().contains("sensitive", "mask").doesNotContain("corrupt-trusted-mask")
            // Refused trusted row preserves valid sensitivity and fails closed (full mask) on the malformed mask entry.
            refused.row.sensitive.assert().containsExactly(
                FieldSensitivity("state.ssn", SensitivityLevel.CONFIDENTIAL),
                FieldSensitivity("state.email", SensitivityLevel.DISPLAY),
            )

            // Untrusted malformed row still enforces its governedBy policy claim.
            CatalogTrust.governedBy(table.database, table.name, table.uuid, rows).single().assert()
                .contains("rogue", "access policy")
        }

    @Test
    fun `valid masks, references, event_revisions, and access_attributes parse cleanly`() {
        val valid = rowJson(
            sensitive = """[
                {"path":"state.blank","level":"display","mask":"   ","event":null,"revision":null},
                {"path":"state.emptyObj","level":"display","mask":"{}"},
                {"path":"state.keep","level":"display","mask":"{\"keepPrefix\":2,\"keepSuffix\":3,\"extra\":true}","event":"Paid","revision":"2"},
                {"path":"state.strategy","level":"confidential","mask":"{\"strategy\":\"com.example.Mask\"}","event":"","revision":1},
                {"path":"state.redact","level":"confidential","mask":"{\"redact\":true}"}
            ]""",
            references = """[{"path":"state.customerId","context":"crm","aggregate":"customer"},{"path":"state.itemId","context":null,"aggregate":"item"}]""",
            eventRevisions = """[["OrderCreated",1],["OrderPaid","2"]]""",
            accessAttributes = """[{"name":"region","type":"String","multiple":true},{"name":"team","type":"String","multiple":null}]""",
        )
        val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(valid))
        row.parseProblems.assert().isEmpty()
        val objRevisions = rowJson(eventRevisions = """{"OrderCreated":1,"OrderPaid":"2"}""")
        ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(objRevisions))
            .eventRevisions.assert().isEqualTo(mapOf("OrderCreated" to 1, "OrderPaid" to 2))
        ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(eventRevisions = "[]")))
            .apply {
                eventRevisions.assert().isEmpty()
                parseProblems.assert().isEmpty()
            }
        row.sensitive.assert().containsExactly(
            FieldSensitivity("state.blank", SensitivityLevel.DISPLAY),
            FieldSensitivity("state.emptyObj", SensitivityLevel.DISPLAY),
            FieldSensitivity(
                "state.keep",
                SensitivityLevel.DISPLAY,
                keepPrefix = 2,
                keepSuffix = 3,
                event = "Paid",
                revision = 2,
            ),
            FieldSensitivity(
                "state.strategy",
                SensitivityLevel.CONFIDENTIAL,
                strategy = "com.example.Mask",
                revision = 1,
            ),
            FieldSensitivity("state.redact", SensitivityLevel.CONFIDENTIAL, redact = true),
        )
        row.references.map { it.aggregate }.assert().containsExactly("customer", "item")
        row.eventRevisions.assert().isEqualTo(mapOf("OrderCreated" to 1, "OrderPaid" to 2))
        row.accessAttributes.map { it.name to it.multiple }.assert().containsExactly("region" to true, "team" to false)
    }

    @Test
    fun `a mask that names redact keeps it, whatever else is wrong with the mask`() {
        listOf(
            """{\"redact\":false}""",
            """{\"redact\":\"yes\"}""",
            """{\"redact\":true,\"keepPrefix\":3}""",
            """{\"redact\":true,\"strategy\":\"contact\"}""",
        ).forEach { mask ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(
                mapper.readTree(rowJson(sensitive = """[{"path":"state.pin","level":"display","mask":"$mask"}]""")),
            )
            row.parseProblems.assert().describedAs(mask).isNotEmpty()
            row.sensitive.assert().describedAs(mask)
                .containsExactly(FieldSensitivity("state.pin", SensitivityLevel.DISPLAY, redact = true))
        }
        // One that says nothing of it does not: null is left out.
        ClickHouseWarehouseCatalog.catalogRowOf(
            mapper.readTree(
                rowJson(sensitive = """[{"path":"state.pin","level":"display","mask":"{\"redact\":null}"}]"""),
            ),
        ).sensitive.assert().containsExactly(FieldSensitivity("state.pin", SensitivityLevel.DISPLAY))
    }

    @Test
    fun `malformed references, event_revisions, and access_attributes record parseProblems`() {
        listOf(
            "123",
            """["bad"]""",
            """[{"path":"","context":"shop","aggregate":"order"}]""",
            """[{"path":"state.id","context":123,"aggregate":"order"}]""",
            """[{"path":"state.id","context":"shop","aggregate":""}]""",
        ).forEach { bad ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(references = bad)))
            row.references.assert().describedAs(bad).isEmpty()
            row.parseProblems.single().assert().describedAs(bad).contains("references")
        }

        listOf(
            "123",
            "\"bad\"",
            """["bad"]""",
            """[["onlyOne"]]""",
            """[["SecretEvent",1,2]]""",
            """[[123,1]]""",
            """[["SecretEvent",-1]]""",
            """[["SecretEvent","abc"]]""",
            """{"SecretEvent":-1}""",
            """{"SecretEvent":"abc"}""",
            """{"SecretEvent":1.5}""",
            """{"SecretEvent":99999999999999}""",
        ).forEach { bad ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(eventRevisions = bad)))
            row.eventRevisions.assert().describedAs(bad).isEmpty()
            row.parseProblems.single().assert()
                .describedAs(bad)
                .contains("event_revisions")
                .doesNotContain("SecretEvent")
        }

        listOf(
            "{}",
            """["bad"]""",
            """[{"name":"","type":"String","multiple":false}]""",
            """[{"name":"region","type":"","multiple":false}]""",
            """[{"name":"region","type":"String","multiple":"yes"}]""",
        ).forEach { bad ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(rowJson(accessAttributes = bad)))
            row.accessAttributes.assert().describedAs(bad).isEmpty()
            row.parseProblems.single().assert().describedAs(bad).contains("access_attributes")
        }
    }

    @Test
    fun `non-object root, non-string scalars, and multi-column failures record all parseProblems`() {
        listOf("[]", "123", "\"secret\"", "null").forEach { raw ->
            val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(raw))
            row.parseProblems.single().assert().contains("wow_catalog", "JSON object").doesNotContain("secret")
        }

        val badScalars = (mapper.readTree(rowJson()) as ObjectNode).apply {
            put("database", 1)
            put("table", 2)
            put("writer", 3)
            put("access", 4)
            putNull("owner_column")
        }
        val scalarRow = ClickHouseWarehouseCatalog.catalogRowOf(badScalars)
        scalarRow.ownerColumn.assert().isEmpty()
        scalarRow.parseProblems.assert().hasSize(4)
        scalarRow.parseProblems.joinToString().assert().contains("database", "table", "writer", "access")

        val multiBad = rowJson(
            sensitive = """[{"path":"state.phone","level":"display","mask":"{bad"}]""",
            columns = """"not-array"""",
            declaredPaths = "123",
            pathTypes = """"{bad"""",
        )
        val multiRow = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(multiBad))
        multiRow.parseProblems.assert().hasSize(4)
        multiRow.parseProblems.joinToString().assert().contains("sensitive", "columns", "declared_paths", "path_types")
    }

    @Test
    fun `a row of a format this version does not read is refused and protects its table, whatever it says`() {
        fun row(format: ObjectNode.() -> Unit) =
            ClickHouseWarehouseCatalog.catalogRowOf((mapper.readTree(rowJson()) as ObjectNode).apply(format))
        val known = row { }
        known.format.assert().isEqualTo(CatalogTrust.SUPPORTED_FORMAT)
        known.parseProblems.assert().isEmpty()
        val newer = row { put("format", 2) }
        newer.format.assert().isEqualTo(2)
        newer.parseProblems.single().assert().contains("[format]", "unsupported format 2", "wow_sink")
        val missing = row { remove("format") }
        missing.parseProblems.single().assert().contains("[format]", "is missing", "wow_sink")
        val unreadable = listOf(
            missing,
            row { putNull("format") },
            row { put("format", "secret-format") },
            row { put("format", 1.5) },
            row { put("format", -7) },
        )
        unreadable.forEach {
            it.format.assert().isEqualTo(CatalogTrust.UNREADABLE_FORMAT)
            it.parseProblems.single().assert().contains("[format]").doesNotContain("secret-format")
        }
        (unreadable + newer).forEach {
            it.access.assert().isEqualTo("default")
            CatalogTrust.evaluate(table, listOf(it), writers).assert()
                .isInstanceOf(CatalogTrust.Verdict.Refused::class.java)
            CatalogTrust.governedBy(table.database, table.name, table.uuid, listOf(it)).single().assert()
                .contains("format", "access policy")
        }
    }

    @Test
    fun `catalogRows decodes event_revisions tuple arrays with keys exceeding Jackson's 50k property-name limit`(): Unit =
        runBlocking {
            val hugeEventName = "e".repeat(50_001)
            val validRow = rowJson(
                fingerprint = "fp-valid",
                writtenAt = "2026-12-01 10:00:01.000",
                access = "default",
                eventRevisions = """[["OrderCreated",1]]""",
            )
            val rogueHugeKeyRow = rowJson(
                writer = "rogue",
                fingerprint = "fp-huge",
                writtenAt = "2026-12-01 10:00:02.000",
                access = "policy",
                eventRevisions = """[["$hugeEventName",1]]""",
            )
            val body = listOf(validRow, rogueHugeKeyRow).joinToString("\n") { it.replace("\n", " ") } + "\n"
            val catalog = ClickHouseWarehouseCatalog(catalogClientFor(body), "ch", listOf("db"))

            val rows = catalog.catalogRows("db", "shop__order__state", table.uuid)
            rows.size.assert().isEqualTo(2)
            rows.first { it.fingerprint == "fp-huge" }.eventRevisions.assert().isEqualTo(mapOf(hugeEventName to 1))
            val verdict = CatalogTrust.evaluate(table, rows, writers) as CatalogTrust.Verdict.Trusted
            verdict.row.fingerprint.assert().isEqualTo("fp-valid")
            CatalogTrust.governedBy(table.database, table.name, table.uuid, rows).single().assert()
                .contains("rogue", "access policy")
        }
}
