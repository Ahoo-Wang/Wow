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

package me.ahoo.wow.query.schema

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/**
 * The build and the reader decide what a read can mask by one predicate ([SensitiveSchemas]), so they cannot drift:
 * every definition of the generator's own output (the fixtures of `manifest/`, [ManifestFixturesTest]) that the
 * predicate admits, the reader reads; and each shape it refuses, the reader refuses with the same reason.
 */
class SensitiveSchemasReaderTest {
    private fun read(defs: Map<String, Any?>, schema: Map<*, *>) =
        ManifestSchemaReader(defs, "shop", ManifestFixtures.STRATEGIES).declaration(schema, QueryField("state"))

    /** Every schema node of [node], its `$ref`s not followed. */
    private fun nodes(node: Any?): List<Map<*, *>> = when (node) {
        is Map<*, *> -> listOf(node) + node.values.flatMap(::nodes)
        is List<*> -> node.flatMap(::nodes)
        else -> emptyList()
    }

    /** The `$defs` of a fixture: itself, or, for a fixture of several states, each state's own. */
    @Suppress("UNCHECKED_CAST")
    private fun defsOf(text: String): List<Map<String, Any?>> {
        val fixture = WowJson.mapper.readValue(text, Map::class.java) as Map<String, Any?>
        val nested = fixture.values.all { value -> (value as? Map<*, *>)?.keys?.none { it in SCHEMA_WORDS } == true }
        return if (nested) fixture.values.map { it as Map<String, Any?> } else listOf(fixture)
    }

    private fun admits(node: Map<*, *>, defs: Map<String, Any?>): Boolean {
        val alternatives = ALTERNATIVES.map { (node[it] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>() }
        return (SensitiveSchemas.SENSITIVE !in node || SensitiveSchemas.unmaskable(node, defs) == null) &&
            alternatives.all { it.size < 2 || SensitiveSchemas.conflict(it, defs) == null }
    }

    @Test
    fun `every generated definition the predicate admits should be read`() {
        var sensitive = 0
        var read = 0
        FIXTURES.listDirectoryEntries("*.defs.json").flatMap { defsOf(it.readText()) }.forEach { defs ->
            defs.values.forEach { schema ->
                val tree = nodes(schema)
                sensitive += tree.count { SensitiveSchemas.SENSITIVE in it }
                if (tree.all { admits(it, defs) }) {
                    read(defs, schema as Map<*, *>)
                    read++
                }
            }
        }
        sensitive.assert().isGreaterThan(30)
        read.assert().isGreaterThan(20)
    }

    @Test
    fun `each shape the predicate refuses should be refused by the reader with the same reason`() {
        fun rule(level: String) = mapOf(
            SensitiveSchemas.SENSITIVE to mapOf("level" to level),
            SensitiveSchemas.MASK to mapOf("keepPrefix" to 0, "keepSuffix" to 0),
        )
        val string = mapOf("type" to "string")
        fun holding(level: String) = mapOf("type" to "object", "properties" to mapOf("code" to string + rule(level)))
        val alternatives = listOf(holding("confidential"), holding("display"))
        val shapes = mapOf(
            "a sensitive integer" to (mapOf("type" to "integer") + rule("confidential")) to null,
            "a list of maps" to (
                mapOf("type" to "array", "items" to mapOf("type" to "object", "additionalProperties" to string)) +
                    rule("confidential")
                ) to null,
            "two rules for one path" to mapOf("anyOf" to alternatives) to alternatives,
        )
        shapes.forEach { (shape, branches) ->
            val (name, schema) = shape
            val reason = if (branches == null) {
                SensitiveSchemas.unmaskable(schema, emptyMap())
            } else {
                SensitiveSchemas.conflict(branches, emptyMap())
            }
            reason.assert().describedAs(name).isNotNull()
            assertThrows<QuerySchemaConflictException> { read(emptyMap(), schema) }.message.assert().describedAs(name)
                .contains(checkNotNull(reason))
        }
    }

    @Test
    fun `a sensitive value below a keyword no walk reads should be refused, naming the keyword`() {
        val number = mapOf("type" to "string", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
        val card = mapOf("type" to "object", "properties" to mapOf("number" to number))
        val defs = mapOf("a.Card" to card)
        val declared = mapOf(
            // Through a reference, as a declared schema holds a generated class.
            "patternProperties" to mapOf(
                "type" to "object",
                "patternProperties" to mapOf("^.+$" to mapOf("\$ref" to "#/\$defs/a.Card")),
            ),
            "then" to mapOf("type" to "object", "if" to mapOf("required" to listOf("kind")), "then" to card),
            "contains" to mapOf("type" to "array", "contains" to card),
            "items" to mapOf("type" to "array", "items" to listOf(card)),
        )
        declared.forEach { (keyword, schema) ->
            assertThrows<QuerySchemaConflictException> { read(defs, schema) }.message.assert().describedAs(keyword)
                .contains("Masked query schema holds a @Sensitive value below $keyword at [state], which no read walks")
        }
        // Such a keyword that holds nothing sensitive is read as before: its values are the schema's.
        read(defs, mapOf("type" to "array", "contains" to mapOf("type" to "string"))).assert().isNotNull()
    }

    private companion object {
        val FIXTURES: Path = Path.of("src", "test", "resources", "manifest")
        val ALTERNATIVES = listOf("anyOf", "oneOf")
        val SCHEMA_WORDS = setOf("type", "properties", "\$ref", "anyOf", "oneOf", "allOf", "items", "x-wow-class")
    }
}
