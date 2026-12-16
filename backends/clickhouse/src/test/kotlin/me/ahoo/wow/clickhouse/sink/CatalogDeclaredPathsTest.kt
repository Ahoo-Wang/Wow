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
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * `wow_catalog.declared_paths` records every sub-path the aggregate's state and event schemas declare inside JSON
 * document columns (#7829): closed properties, typed maps (`{key}`), arrays, tuples, compositions, and recursive
 * schemas down to their first cycle edge; open objects (`additionalProperties: true` or unconstrained `{}`) declare no
 * sub-paths below themselves.
 */
class CatalogDeclaredPathsTest {
    @Test
    fun `entries should record declaredPaths per role, include them in fingerprint and JSONEachRow`() {
        val entries = ClickHouseSinks(RecordingStatements(), CatalogFixtures.MANIFEST)
            .catalogOf(CatalogFixtures.MEMBER)
            .associateBy { it.role }

        val state = entries.getValue("state")
        state.declaredPaths.assert().containsExactly(
            "state.address",
            "state.address.street",
            "state.cards",
            "state.cards.{key}",
            "state.notes",
            "state.phone",
            "state.referrerId",
            "state.self",
            "state.storeId",
        )
        entries.getValue("events").declaredPaths.assert().containsExactly(
            "body.command",
            "body.phone",
        )
        entries.getValue("state_events").declaredPaths.assert().containsExactly(
            "events.body.command",
            "events.body.phone",
            "state.address",
            "state.address.street",
            "state.cards",
            "state.cards.{key}",
            "state.notes",
            "state.phone",
            "state.referrerId",
            "state.self",
            "state.storeId",
        )
        entries.getValue("state_flat").declaredPaths.assert().isEmpty()

        // Changing declaredPaths changes the fingerprint and serializes under `declared_paths`.
        state.copy(declaredPaths = state.declaredPaths + "state.extra").fingerprint.assert()
            .isNotEqualTo(state.fingerprint)
        val row = WowJson.mapper.readTree(ClickHouseCatalog.rowOf("default", state, "uuid"))
        row["declared_paths"].values().map { it.asString() }.assert().isEqualTo(state.declaredPaths)
    }

    @Test
    fun `open objects and unconstrained maps should declare no sub-paths while typed maps, arrays, tuples and cycles do`() {
        val walk = SchemaMarks(shapeDefs(), "shop").walkOf("#/\$defs/State", "state", event = "", revision = 0)
        // Sensitive marks on unconstrained maps are still collected so the column rolls up as confidential.
        walk.marks.mapNotNull { it.sensitive }.map { it.path }.assert().containsExactlyInAnyOrder(
            "state.sensitiveAnyMap.{key}",
            "state.typedMap.{key}.card.number",
        )
        // Open objects (`additionalProperties: true` or `{}`) declare no `{key}` sub-paths; #7819 shape only declares
        // `state.typedMap.{key}.card.number`, never `state.typedMap.{key}.number`; recursion stops at the cycle edge.
        walk.declaredPaths.assert().containsExactly(
            "state.anyMap",
            "state.items",
            "state.items.sku",
            "state.node",
            "state.node.child",
            "state.node.name",
            "state.openClass",
            "state.openClass.id",
            "state.sensitiveAnyMap",
            "state.tuple",
            "state.tuple.code",
            "state.typedMap",
            "state.typedMap.{key}",
            "state.typedMap.{key}.card",
            "state.typedMap.{key}.card.number",
        )
    }

    private fun shapeDefs(): Map<String, Any?> = mapOf(
        "State" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "openClass" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("id" to mapOf("type" to "string")),
                    "additionalProperties" to true,
                ),
                "anyMap" to mapOf(
                    "type" to "object",
                    "additionalProperties" to emptyMap<String, Any>(),
                ),
                "sensitiveAnyMap" to mapOf(
                    "type" to "object",
                    "additionalProperties" to mapOf("x-wow-sensitive" to mapOf("level" to "confidential")),
                ),
                "typedMap" to mapOf(
                    "type" to "object",
                    "additionalProperties" to mapOf("\$ref" to "#/\$defs/Wrapper"),
                ),
                "items" to mapOf(
                    "type" to "array",
                    "items" to mapOf("type" to "object", "properties" to mapOf("sku" to mapOf("type" to "string"))),
                ),
                "tuple" to mapOf(
                    "type" to "array",
                    "prefixItems" to listOf(
                        mapOf("type" to "string", "const" to "Tag"),
                        mapOf("type" to "object", "properties" to mapOf("code" to mapOf("type" to "string"))),
                    ),
                ),
                "node" to mapOf("\$ref" to "#/\$defs/Node"),
            ),
        ),
        "Wrapper" to mapOf("type" to "object", "properties" to mapOf("card" to mapOf("\$ref" to "#/\$defs/Card"))),
        "Card" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "number" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential")),
            ),
        ),
        "Node" to mapOf(
            "type" to "object",
            "properties" to mapOf("name" to mapOf("type" to "string"), "child" to mapOf("\$ref" to "#/\$defs/Node")),
        ),
    )

    @Test
    fun `a sink should create wow_catalog whole with declared_paths and add it to a legacy catalog (#9607)`(): Unit =
        runTest {
            val statements = RecordingStatements()
            val sink = ClickHouseSinks(statements, CatalogFixtures.MANIFEST).sinkOf("crm", "member")
            statements.create(sink.schema)
            sink.write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            statements.executed.assert().contains(ClickHouseCatalog.ddl("default"))
            ClickHouseCatalog.ddl("default").assert().contains("`declared_paths` Array(String)")
            // A legacy wow_catalog that lacks an additive column of format 1 is migrated additively.
            statements.executed.clear()
            statements.tables["default.${ClickHouseCatalog.TABLE}"] =
                ClickHouseCatalog.COLUMNS.filter { it.name != ClickHouseCatalog.DECLARED_PATHS }
            ClickHouseSinks(statements, CatalogFixtures.MANIFEST).sinkOf("crm", "member")
                .write(listOf(recordOf(type = CatalogFixtures.MEMBER)))
            statements.executed.filter { it.startsWith("ALTER TABLE `default`.`wow_catalog`") }.assert()
                .containsExactly(
                    "ALTER TABLE `default`.`wow_catalog` ADD COLUMN IF NOT EXISTS `declared_paths` Array(String)",
                )
        }
}
