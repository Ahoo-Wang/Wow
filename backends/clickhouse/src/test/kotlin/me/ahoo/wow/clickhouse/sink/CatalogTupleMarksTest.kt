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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * A tuple's positions (`prefixItems`), as `manifest-tools` describes a sealed type of `include = WRAPPER_ARRAY`
 * (`[type id, value]`; `WrapperIncludesTest`'s `wrapper-array-state.defs.json`, this fixture its shape), are walked as
 * an array's items: a sensitive value at one is a mark of `wow_catalog.sensitive`, so the document column that holds it
 * is opaque to a `lineage: source` dataset and the catalog's declared datasets know it (#7401). The walk read only a
 * map-valued `items`, and recorded nothing of it.
 */
class CatalogTupleMarksTest {
    private val pin = mapOf(
        "type" to "array",
        "prefixItems" to listOf(
            mapOf("type" to "string", "const" to "ArrayShape\$Pin"),
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "code" to mapOf(
                        "type" to "string",
                        "x-wow-sensitive" to mapOf("level" to "confidential"),
                        "x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 0),
                    ),
                ),
            ),
        ),
    )
    private val note = mapOf(
        "type" to "array",
        "prefixItems" to listOf(
            mapOf("type" to "string", "const" to "ArrayShape\$Note"),
            mapOf("type" to "object", "properties" to mapOf("text" to mapOf("type" to "string"))),
        ),
    )
    private val defs = mapOf(
        "ArrayShape" to mapOf("anyOf" to listOf(note, pin)),
        "ArrayShapes" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "main" to mapOf("\$ref" to "#/\$defs/ArrayShape"),
                "shapes" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/ArrayShape")),
            ),
        ),
    )

    @Test
    fun `a sensitive value at a tuple's position should be marked at its path`() {
        val marks = SchemaMarks(defs, "shop").of("#/\$defs/ArrayShapes", "state", event = "", revision = 0)
        marks.mapNotNull { it.sensitive }.assert().containsExactlyInAnyOrder(
            CatalogSensitive("state.main.code", "confidential", """{"keepPrefix":0,"keepSuffix":0}"""),
            CatalogSensitive("state.shapes.code", "confidential", """{"keepPrefix":0,"keepSuffix":0}"""),
        )
    }
}
