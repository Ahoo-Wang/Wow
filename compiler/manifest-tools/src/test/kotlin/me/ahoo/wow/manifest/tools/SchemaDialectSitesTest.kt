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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.QueryAliasPlaces
import me.ahoo.wow.manifest.tools.schema.QueryIndexes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import me.ahoo.wow.manifest.tools.schema.SensitiveLeaves
import me.ahoo.wow.manifest.tools.schema.UnmaskableSensitives
import org.junit.jupiter.api.Test

/**
 * Each schema reader of the Manifest tools that now takes its keywords from the dialect ([me.ahoo.wow.manifest.SchemaDialect])
 * reads what it read: the lists the dialect replaced, as they were written, are held equal to what each reader holds.
 * The literals live here while the dialect is new; a later change to a role changes what a reader decides, and is made
 * here too.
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
                "\$schema", "\$id", "\$defs", "x-wow-index", "x-wow-text", "x-wow-class", "uniqueItems",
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

    @Test
    fun `the walks take the alternatives, the unions and the places at a path in the order they spelled out`() {
        SchemaCompatibility.ALTERNATIVES.assert().containsExactly("anyOf", "oneOf")
        SensitiveLeaves.ALTERNATIVES.assert().containsExactly("anyOf", "oneOf")
        UnmaskableSensitives.ALTERNATIVES.assert().containsExactly("anyOf", "oneOf")
        QueryIndexes.AT_PATH.assert().containsExactly("prefixItems", "allOf", "anyOf", "oneOf")
        QueryAliasPlaces.AT_PATH.assert().containsExactly("prefixItems", "allOf", "anyOf", "oneOf")
    }
}
