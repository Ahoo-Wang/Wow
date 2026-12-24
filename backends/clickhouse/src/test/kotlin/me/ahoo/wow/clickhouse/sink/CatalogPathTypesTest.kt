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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * Verifies `wow_catalog.path_types`: schema layer resolution, array depths, tuples (`prefixItems`),
 * typed maps (`{key}`), multi-branch unions, recursive cycles, role scoping, and Sink catalog writes.
 */
class CatalogPathTypesTest {
    @Test
    fun `should classify scalars, $ref enums, decimals and scalar arrays accurately`() {
        val types = CatalogPathTypes.of(scalarAndArrayDefs(), "#/\$defs/State").associateBy { it.path }

        types["state.status"].assert().isEqualTo(
            CatalogPathType("state.status", CatalogPathType.SCALAR, "string", null, arrayDepth = 0),
        )
        types["state.nullableEnum"].assert().isEqualTo(
            CatalogPathType("state.nullableEnum", CatalogPathType.SCALAR, "string", null, arrayDepth = 0),
        )
        types["state.amount"].assert().isEqualTo(
            CatalogPathType("state.amount", CatalogPathType.SCALAR, "number", "decimal", arrayDepth = 0),
        )
        types["state.rate"].assert().isEqualTo(
            CatalogPathType("state.rate", CatalogPathType.SCALAR, "number", null, arrayDepth = 0),
        )
        types["state.count"].assert().isEqualTo(
            CatalogPathType("state.count", CatalogPathType.SCALAR, "integer", "int32", arrayDepth = 0),
        )
        types["state.bigId"].assert().isEqualTo(
            CatalogPathType("state.bigId", CatalogPathType.SCALAR, "integer", null, arrayDepth = 0),
        )
        types["state.active"].assert().isEqualTo(
            CatalogPathType("state.active", CatalogPathType.SCALAR, "boolean", null, arrayDepth = 0),
        )
        types["state.tags"].assert().isEqualTo(
            CatalogPathType("state.tags", CatalogPathType.ARRAY, "string", null, arrayDepth = 0),
        )
        types["state.prices"].assert().isEqualTo(
            CatalogPathType("state.prices", CatalogPathType.ARRAY, "number", "decimal", arrayDepth = 0),
        )
    }

    @Test
    fun `should classify nested arrays, tuples, typed maps, open maps and recursive cycles`() {
        val types = CatalogPathTypes.of(nestedStructureDefs(), "#/\$defs/State").associateBy { it.path }

        types["state.batches"].assert().isEqualTo(
            CatalogPathType("state.batches", CatalogPathType.ARRAY, null, null, arrayDepth = 0),
        )
        types["state.batches.id"].assert().isEqualTo(
            CatalogPathType("state.batches.id", CatalogPathType.SCALAR, "string", null, arrayDepth = 1),
        )
        types["state.batches.lines"].assert().isEqualTo(
            CatalogPathType("state.batches.lines", CatalogPathType.ARRAY, null, null, arrayDepth = 1),
        )
        types["state.batches.lines.sku"].assert().isEqualTo(
            CatalogPathType("state.batches.lines.sku", CatalogPathType.SCALAR, "string", null, arrayDepth = 2),
        )
        types["state.batches.lines.lineTotal"].assert().isEqualTo(
            CatalogPathType(
                path = "state.batches.lines.lineTotal",
                kind = CatalogPathType.SCALAR,
                valueType = "number",
                format = "decimal",
                arrayDepth = 2,
            ),
        )
        types["state.tuple"].assert().isEqualTo(
            CatalogPathType("state.tuple", CatalogPathType.ARRAY, null, null, arrayDepth = 0),
        )
        types["state.tuple.code"].assert().isEqualTo(
            CatalogPathType("state.tuple.code", CatalogPathType.SCALAR, "string", null, arrayDepth = 1),
        )
        types["state.typedMap"].assert().isEqualTo(
            CatalogPathType("state.typedMap", CatalogPathType.OBJECT, null, null, arrayDepth = 0),
        )
        types["state.typedMap.{key}"].assert().isEqualTo(
            CatalogPathType("state.typedMap.{key}", CatalogPathType.OBJECT, null, null, arrayDepth = 0),
        )
        types["state.typedMap.{key}.balance"].assert().isEqualTo(
            CatalogPathType(
                path = "state.typedMap.{key}.balance",
                kind = CatalogPathType.SCALAR,
                valueType = "number",
                format = "decimal",
                arrayDepth = 0,
            ),
        )
        types["state.openMap"].assert().isEqualTo(
            CatalogPathType("state.openMap", CatalogPathType.OBJECT, null, null, arrayDepth = 0),
        )
        types.containsKey("state.openMap.{key}").assert().isFalse()
        types["state.node"].assert().isEqualTo(
            CatalogPathType("state.node", CatalogPathType.OBJECT, null, null, arrayDepth = 0),
        )
        types["state.node.name"].assert().isEqualTo(
            CatalogPathType("state.node.name", CatalogPathType.SCALAR, "string", null, arrayDepth = 0),
        )
        types["state.node.child"].assert().isEqualTo(
            CatalogPathType("state.node.child", CatalogPathType.OBJECT, null, null, arrayDepth = 0),
        )
        types.containsKey("state.node.child.name").assert().isFalse()
    }

    @Test
    fun `should merge multi-branch unions conservatively and degrade kind or depth conflicts to unknown`() {
        val types = CatalogPathTypes.of(unionDefs(), "#/\$defs/State").associateBy { it.path }

        types["state.entry"].assert().isEqualTo(
            CatalogPathType("state.entry", CatalogPathType.OBJECT, null, null, arrayDepth = 0),
        )
        types["state.entry.sharedStr"].assert().isEqualTo(
            CatalogPathType("state.entry.sharedStr", CatalogPathType.SCALAR, "string", null, arrayDepth = 0),
        )
        types["state.entry.sharedInt"].assert().isEqualTo(
            CatalogPathType("state.entry.sharedInt", CatalogPathType.SCALAR, "integer", "int64", arrayDepth = 0),
        )
        types["state.entry.mixedScalar"].assert().isEqualTo(
            CatalogPathType("state.entry.mixedScalar", CatalogPathType.SCALAR, null, null, arrayDepth = 0),
        )
        types["state.entry.kindConflict"].assert().isEqualTo(
            CatalogPathType("state.entry.kindConflict", CatalogPathType.UNKNOWN, null, null, arrayDepth = 0),
        )
        types["state.entry.depthConflict"].assert().isEqualTo(
            CatalogPathType("state.entry.depthConflict", CatalogPathType.UNKNOWN, null, null, arrayDepth = 0),
        )
        types["state.entry.depthConflict.leaf"].assert().isEqualTo(
            CatalogPathType("state.entry.depthConflict.leaf", CatalogPathType.UNKNOWN, null, null, arrayDepth = 0),
        )
    }

    @Test
    fun `should populate pathTypes only on state role, include in fingerprint, and omit nullable key`() {
        val entries = ClickHouseSinks(RecordingStatements(), CatalogFixtures.MANIFEST)
            .catalogOf(CatalogFixtures.MEMBER)
            .associateBy { it.role }

        val state = entries.getValue(CatalogEntries.STATE)
        state.pathTypes.assert().isNotEmpty()
        entries.getValue(CatalogEntries.STATE_FLAT).pathTypes.assert().isEmpty()
        entries.getValue(CatalogEntries.EVENTS).pathTypes.assert().isEmpty()
        entries.getValue(CatalogEntries.STATE_EVENTS).pathTypes.assert().isEmpty()

        state.copy(
            pathTypes = state.pathTypes + CatalogPathType("state.extra", CatalogPathType.SCALAR, "string"),
        ).fingerprint.assert().isNotEqualTo(state.fingerprint)

        val row = WowJson.mapper.readTree(ClickHouseCatalog.rowOf("default", state, "uuid"))
        val parsed = WowJson.mapper.readTree(row[ClickHouseCatalog.PATH_TYPES].asString())
        parsed.isArray.assert().isTrue()
        parsed.values().forEach { item -> item.has("nullable").assert().isFalse() }
    }

    @Test
    fun `should write path_types only on state catalog row during sink write`(): Unit = runTest {
        ClickHouseCatalog.COLUMNS.map { it.name }.assert().contains(ClickHouseCatalog.PATH_TYPES)
        ClickHouseCatalog.ADDITIVE_COLUMNS.assert().isEmpty()

        val statements = RecordingStatements()
        val sink = ClickHouseSinks(
            statements,
            CatalogFixtures.MANIFEST,
            ClickHouseSinkOptions(ddl = Ddl.VALIDATE),
        ).sinkOf("crm", "member")
        statements.create(sink.schema)
        statements.tables["default.${ClickHouseCatalog.TABLE}"] = ClickHouseCatalog.COLUMNS
        sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))

        val rowsByRole = statements.catalog.single().second.lines()
            .filter(String::isNotBlank)
            .map { WowJson.mapper.readTree(it) }
            .associateBy { it["role"].asString() }
        rowsByRole.getValue(CatalogEntries.STATE)[ClickHouseCatalog.PATH_TYPES].asString()
            .assert().contains("\"path\":\"state.phone\"")
        rowsByRole.getValue(CatalogEntries.STATE_FLAT)[ClickHouseCatalog.PATH_TYPES].asString()
            .assert().isEmpty()
        rowsByRole.getValue(CatalogEntries.EVENTS)[ClickHouseCatalog.PATH_TYPES].asString()
            .assert().isEmpty()
        rowsByRole.getValue(CatalogEntries.STATE_EVENTS)[ClickHouseCatalog.PATH_TYPES].asString()
            .assert().isEmpty()
    }

    private fun scalarAndArrayDefs(): Map<String, Any?> = mapOf(
        "State" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "status" to mapOf("\$ref" to "#/\$defs/Status"),
                "nullableEnum" to mapOf(
                    "anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/Status")),
                ),
                "amount" to mapOf("type" to listOf("number", "null"), "format" to "decimal"),
                "rate" to mapOf("type" to "number"),
                "count" to mapOf("type" to "integer", "format" to "int32"),
                "bigId" to mapOf("type" to "integer"),
                "active" to mapOf("type" to "boolean"),
                "tags" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                "prices" to mapOf("type" to "array", "items" to mapOf("type" to "number", "format" to "decimal")),
            ),
        ),
        "Status" to mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED")),
    )

    private fun nestedStructureDefs(): Map<String, Any?> = mapOf(
        "State" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "batches" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/Batch")),
                "tuple" to mapOf(
                    "type" to "array",
                    "prefixItems" to listOf(
                        mapOf("type" to "string", "const" to "Tag"),
                        mapOf("type" to "object", "properties" to mapOf("code" to mapOf("type" to "string"))),
                    ),
                ),
                "typedMap" to mapOf(
                    "type" to "object",
                    "additionalProperties" to mapOf("\$ref" to "#/\$defs/Wallet"),
                ),
                "openMap" to mapOf("type" to "object", "additionalProperties" to emptyMap<String, Any>()),
                "node" to mapOf("\$ref" to "#/\$defs/Node"),
            ),
        ),
        "Batch" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "id" to mapOf("type" to "string"),
                "lines" to mapOf(
                    "type" to "array",
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "sku" to mapOf("type" to "string"),
                            "lineTotal" to mapOf("type" to "number", "format" to "decimal"),
                        ),
                    ),
                ),
            ),
        ),
        "Wallet" to mapOf(
            "type" to "object",
            "properties" to mapOf("balance" to mapOf("type" to "number", "format" to "decimal")),
        ),
        "Node" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "name" to mapOf("type" to "string"),
                "child" to mapOf("\$ref" to "#/\$defs/Node"),
            ),
        ),
    )

    private fun unionDefs(): Map<String, Any?> = mapOf(
        "State" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "entry" to mapOf(
                    "oneOf" to listOf(mapOf("\$ref" to "#/\$defs/BranchA"), mapOf("\$ref" to "#/\$defs/BranchB")),
                ),
            ),
        ),
        "BranchA" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "sharedStr" to mapOf("type" to "string"),
                "sharedInt" to mapOf("type" to "integer", "format" to "int32"),
                "mixedScalar" to mapOf("type" to "string"),
                "kindConflict" to mapOf("type" to "string"),
                "depthConflict" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("leaf" to mapOf("type" to "string")),
                ),
            ),
        ),
        "BranchB" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "sharedStr" to mapOf("type" to "string"),
                "sharedInt" to mapOf("type" to "integer", "format" to "int64"),
                "mixedScalar" to mapOf("type" to "integer", "format" to "int32"),
                "kindConflict" to mapOf("type" to "object", "properties" to mapOf("x" to mapOf("type" to "string"))),
                "depthConflict" to mapOf(
                    "type" to "array",
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf("leaf" to mapOf("type" to "string")),
                    ),
                ),
            ),
        ),
    )
}
