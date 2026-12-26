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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.PropertyIndex
import me.ahoo.wow.manifest.tools.schema.QueryAliasPlaces
import me.ahoo.wow.manifest.tools.schema.QueryIndexes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SensitiveLeaves
import me.ahoo.wow.manifest.tools.schema.UnmaskableSensitives
import org.junit.jupiter.api.Test

/**
 * Each schema reader of the Manifest tools reads every keyword of the dialect ([me.ahoo.wow.manifest.SchemaDialect])
 * that belongs to its role: the constant sets kept equal to what each reader spelled out, and the typed [me.ahoo.wow.manifest.Schema]
 * walks ([UnmaskableSensitives], [SensitiveLeaves], [QueryAliasPlaces], [QueryIndexes]) verified behaviorally against
 * every keyword of [SensitiveSchemas.WALKED].
 */
class SchemaDialectSitesTest {
    @Test
    fun `the readers' bounds, annotations and constraints are the sets they spelled out`() {
        SchemaShapes.LOWER_BOUNDS.assert()
            .containsExactlyInAnyOrder("minLength", "minItems", "minProperties", "minimum", "exclusiveMinimum")
        SchemaShapes.UPPER_BOUNDS.assert()
            .containsExactlyInAnyOrder("maxLength", "maxItems", "maxProperties", "maximum", "exclusiveMaximum")
        SchemaShapes.ANNOTATIONS.assert().containsExactlyInAnyOrder(
            "\$comment",
            "title",
            "description",
            "x-wow-enum-descriptions",
            "default",
            "examples",
            "deprecated",
            "readOnly",
            "writeOnly",
        )
        SchemaCompatibility.CONSTRAINTS.assert()
            .containsExactlyInAnyOrderElementsOf(
                SchemaShapes.LOWER_BOUNDS + SchemaShapes.UPPER_BOUNDS + setOf("pattern", "multipleOf")
            )
    }

    @Test
    fun `the compatibility check ignores and reads as query semantics the keywords it spelled out`() {
        SchemaCompatibility.IGNORED.assert().containsExactlyInAnyOrderElementsOf(
            SchemaShapes.ANNOTATIONS + setOf(
                "\$schema", "\$id", "\$defs", "x-wow-index", "x-wow-text", "x-wow-class",
                "x-wow-given-up", "x-wow-json-alias", "x-wow-json-reader",
            ),
        )
        SchemaCompatibility.QUERY_SEMANTICS.assert().containsExactlyInAnyOrder(
            "x-wow-sensitive",
            "x-wow-mask",
            "x-wow-temporal",
            "x-wow-decimal",
            "x-wow-money",
            "x-wow-duration",
            "x-wow-reference",
        )
    }

    private class IndexHost(@field:QueryIndex val field: String = "")

    @Test
    fun `the schema walks reach a value below every keyword of SensitiveSchemas WALKED`() {
        val stateRef = Manifest.schemaRef("a.State")
        val context = ContextManifest(
            name = "shop",
            aggregates = listOf(AggregateManifest(name = "item", state = StateManifest(stateRef))),
        )
        fun cases(leaf: Map<String, Any?>, refKey: String): Map<String, Map<String, Any?>> = mapOf(
            "\$ref" to mapOf("\$ref" to Manifest.schemaRef(refKey)),
            "properties" to mapOf("type" to "object", "properties" to mapOf("pin" to leaf)),
            "items" to mapOf("type" to "array", "items" to leaf),
            "additionalProperties" to mapOf("type" to "object", "additionalProperties" to leaf),
            "allOf" to mapOf("allOf" to listOf(leaf)),
            "anyOf" to mapOf("anyOf" to listOf(leaf, mapOf("type" to "null"))),
            "oneOf" to mapOf("oneOf" to listOf(leaf, mapOf("type" to "null"))),
            "prefixItems" to mapOf("type" to "array", "prefixItems" to listOf(leaf)),
        )

        val sensitivePin = mapOf("type" to "integer", SensitiveSchemas.SENSITIVE to mapOf("level" to "confidential"))
        val sensitiveCases = cases(sensitivePin, "a.Pin")
        sensitiveCases.keys.assert().isEqualTo(SensitiveSchemas.WALKED)
        sensitiveCases.forEach { (keyword, schema) ->
            val defs = mapOf("a.State" to schema, "a.Pin" to sensitivePin)
            UnmaskableSensitives.unmasked(listOf(context), defs).joinToString().assert()
                .describedAs("UnmaskableSensitives.$keyword")
                .contains("is sensitive but holds integer values")
            val leaves = SensitiveLeaves(defs).of(stateRef)
            leaves.assert().describedAs("SensitiveLeaves.of.$keyword").isNotEmpty()
            leaves.none { '<' in it }.assert().describedAs("SensitiveLeaves.of.$keyword walked").isTrue()
        }

        val writeOnlyHolder = mapOf(
            "type" to "object",
            "properties" to mapOf("secret" to mapOf("type" to "string", "writeOnly" to true)),
        )
        val writeOnlyCases = cases(writeOnlyHolder, "a.Secret")
        writeOnlyCases.keys.assert().isEqualTo(SensitiveSchemas.WALKED)
        writeOnlyCases.forEach { (keyword, schema) ->
            val defs = mapOf("a.State" to schema, "a.Secret" to writeOnlyHolder)
            SensitiveLeaves(defs).writeOnly(stateRef).values.assert()
                .describedAs("SensitiveLeaves.writeOnly.$keyword")
                .contains(true)
        }

        val badAlias = mapOf("type" to "string", "x-wow-alias" to listOf("bad alias"))
        val aliasCases = cases(badAlias, "a.Alias")
        aliasCases.keys.assert().isEqualTo(SensitiveSchemas.WALKED)
        aliasCases.forEach { (keyword, schema) ->
            val defs = mapOf("a.State" to schema, "a.Alias" to badAlias)
            QueryAliasPlaces.problems(listOf(context), defs).joinToString().assert()
                .describedAs("QueryAliasPlaces.$keyword")
                .contains("the alias [bad alias]")
        }

        val codeHolder = mapOf("type" to "object", "properties" to mapOf("code" to mapOf("type" to "string")))
        val indexCases = cases(codeHolder, "a.Code") - "additionalProperties"
        indexCases.keys.assert().isEqualTo(SensitiveSchemas.WALKED - "additionalProperties")
        val annotation = IndexHost::class.java.getDeclaredField("field").getAnnotation(QueryIndex::class.java)
        indexCases.forEach { (keyword, schema) ->
            val defs = mapOf("a.State" to schema, "a.Code" to codeHolder)
            val path = if (keyword == "properties") "state.pin.code" else "state.code"
            val indexes = QueryIndexes.of(
                aggregate = "item",
                state = IndexHost::class.java,
                propertyIndexes = listOf(PropertyIndex(path, annotation)),
                defs = defs,
                access = emptyList(),
                stateKey = "a.State",
            )
            indexes.assert().describedAs("QueryIndexes.$keyword").hasSize(1)
        }
    }

    @Test
    fun `SchemaCompatibility takes the alternatives in the order it spelled out`() {
        SchemaCompatibility.ALTERNATIVES.assert().containsExactly("anyOf", "oneOf")
    }
}
