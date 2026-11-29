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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.json.QueryJson
import me.ahoo.wow.query.schema.ManifestFixtures.schemaOf
import me.ahoo.wow.query.schema.ManifestFixtures.stateManifest
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * The words a field's descriptor carries: its `title`, the property's own (`@Summary`), else its type's, beside its
 * `description`, which a console labels a field by.
 */
class FieldDescriptorWordsTest {
    private val sku = Manifest.refSchema("Sku")
    private val nullableSku = mapOf("anyOf" to listOf(mapOf("type" to "null"), sku))

    private val manifest = stateManifest(
        properties = mapOf(
            "code" to mapOf("type" to "string", "title" to "Code", "description" to "Its code."),
            "summarized" to mapOf("type" to "string", "title" to "Only a summary"),
            "described" to mapOf("type" to "string", "description" to "Only a description."),
            "plain" to mapOf("type" to "string"),
            "typed" to sku,
            "main" to sku + ("title" to "Main SKU"),
            "spare" to nullableSku,
            "other" to nullableSku + mapOf("title" to "Other SKU", "description" to "Another one."),
        ),
        extra = mapOf("Sku" to mapOf("type" to "string", "title" to "SKU", "description" to "A stock keeping unit.")),
    )

    private suspend fun fields(): Map<String, FieldDescriptor> =
        schemaOf(ManifestQuerySchemaSource(manifest)).describe(null, null).fields.associateBy { it.path }

    private fun words(field: FieldDescriptor): Pair<String?, String?> = field.title to field.description

    @Test
    fun `a field's title should be its property's own, beside its description`() = runTest {
        val fields = fields()
        words(fields.getValue("state.code")).assert().isEqualTo("Code" to "Its code.")
        words(fields.getValue("state.summarized")).assert().isEqualTo("Only a summary" to null)
        words(fields.getValue("state.described")).assert().isEqualTo(null to "Only a description.")
        words(fields.getValue("state.plain")).assert().isEqualTo(null to null)
    }

    @Test
    fun `a field's title should be its type's where its property declares none`() = runTest {
        val fields = fields()
        words(fields.getValue("state.typed")).assert().isEqualTo("SKU" to "A stock keeping unit.")
        words(fields.getValue("state.spare")).assert().isEqualTo("SKU" to "A stock keeping unit.")
        // The property's own word is ahead of its type's, each word by itself.
        words(fields.getValue("state.main")).assert().isEqualTo("Main SKU" to "A stock keeping unit.")
        words(fields.getValue("state.other")).assert().isEqualTo("Other SKU" to "Another one.")
    }

    @Test
    fun `a descriptor's JSON should hold a field's title ahead of its description, and none where it has none`() = runTest {
        val fields = fields()
        fun json(path: String): JsonNode = QueryJson.mapper.valueToTree(fields.getValue(path))
        val code = json("state.code")
        code.get("title").asString().assert().isEqualTo("Code")
        code.propertyNames().toList().let { names ->
            names.indexOf("title").assert().isEqualTo(names.indexOf("description") - 1)
        }
        json("state.plain").has("title").assert().isFalse()
        json("state.described").has("title").assert().isFalse()
    }

    private suspend fun versionOf(code: Map<String, Any?>): String =
        schemaOf(ManifestQuerySchemaSource(stateManifest(mapOf("code" to code)))).describe(null, null).version

    @Test
    fun `a title should move the descriptor's version, as a description does`() = runTest {
        val described = mapOf("type" to "string", "description" to "Its code.")
        val untitled = versionOf(described)
        val titled = versionOf(described + ("title" to "Code"))
        titled.assert().isNotEqualTo(untitled)
        versionOf(described + ("title" to "Its code")).assert().isNotEqualTo(titled)
        versionOf(described + ("title" to "Code")).assert().isEqualTo(titled)
    }
}
