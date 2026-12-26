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

package me.ahoo.wow.http.matrix.corpus

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import java.util.Locale

/**
 * Whether a payload's schema describes the JSON Wow writes of it: a validator's answer ([violations]), and the names
 * the schema does not declare ([undeclared]), of which a validator says nothing where the schema leaves an object open.
 */
internal object DeclaredNames {
    private const val DIALECT = "https://json-schema.org/draft/2020-12/schema"
    private const val REF = "\$ref"
    private const val PROPERTIES = "properties"
    private const val REQUIRED = "required"
    private val COMBINED = listOf("allOf", "anyOf", "oneOf")

    private val REGISTRY: SchemaRegistry =
        SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) { builder ->
            builder.schemaRegistryConfig(SchemaRegistryConfig.builder().locale(Locale.ROOT).build())
        }

    /** What of [node] the schema [ref] of [defs] does not admit. */
    fun violations(node: JsonNode, ref: String, defs: Map<String, Any?>): List<String> {
        val schema = mapOf("\$schema" to DIALECT, REF to ref, "\$defs" to defs)
        return REGISTRY.getSchema(WowJson.mapper.writeValueAsString(schema), InputFormat.JSON)
            .validate(WowJson.mapper.writeValueAsString(node), InputFormat.JSON)
            .map { it.toString() }
    }

    /** The names of [node] and of what it holds, by their paths, that the schema [ref] of [defs] does not declare. */
    fun undeclared(node: JsonNode, ref: String, defs: Map<String, Any?>): List<String> =
        Walk(defs).undeclared(node, listOf(mapOf(REF to ref)), "")

    /** [defs] with no write-only name required: what holds of the JSON that leaves the write-only values out. */
    fun withoutWriteOnlyRequired(defs: Map<String, Any?>): Map<String, Any?> = defs.mapValues { relaxed(it.value) }

    private fun relaxed(node: Any?): Any? = when (node) {
        is Map<*, *> -> {
            val writeOnly = (node[PROPERTIES] as? Map<*, *>).orEmpty()
                .filterValues { (it as? Map<*, *>)?.get(SchemaMarks.WRITE_ONLY) == true }.keys
            node.mapValues { (keyword, value) ->
                if (keyword == REQUIRED && value is List<*>) value.filterNot { it in writeOnly } else relaxed(value)
            }
        }
        is List<*> -> node.map(::relaxed)
        else -> node
    }

    private class Walk(private val defs: Map<String, Any?>) {
        /** The names under [node], at [path], that none of its [schemas] declares: each alternative's names count. */
        fun undeclared(node: JsonNode, schemas: List<Map<*, *>>, path: String): List<String> {
            val parts = schemas.flatMap { partsOf(it, emptySet()) }
            if (node.isArray) {
                val items = parts.mapNotNull { it["items"] as? Map<*, *> }
                return node.values().flatMap { undeclared(it, items, "$path[]") }
            }
            if (!node.isObject) return emptyList()
            val open = parts.mapNotNull { it["additionalProperties"] as? Map<*, *> }
            return node.properties().flatMap { (name, value) ->
                val declared = parts.mapNotNull { (it[PROPERTIES] as? Map<*, *>)?.get(name) as? Map<*, *> }
                when {
                    declared.isNotEmpty() -> undeclared(value, declared, "$path/$name")
                    open.isNotEmpty() -> undeclared(value, open, "$path/$name")
                    else -> listOf("$path/$name")
                }
            }
        }

        /** [schema], what it refers to and what it combines, each a part of the description of one value. */
        private fun partsOf(schema: Map<*, *>, resolving: Set<String>): List<Map<*, *>> {
            val key = (schema[REF] as? String)?.let(Manifest::schemaKey)?.takeIf { it !in resolving }
            val referred = key?.let { defs[it] as? Map<*, *> }?.let { partsOf(it, resolving + key) }.orEmpty()
            val combined = COMBINED.flatMap { (schema[it] as? List<*>).orEmpty() }.filterIsInstance<Map<*, *>>()
            return listOf(schema) + referred + combined.flatMap { partsOf(it, resolving) }
        }
    }
}
