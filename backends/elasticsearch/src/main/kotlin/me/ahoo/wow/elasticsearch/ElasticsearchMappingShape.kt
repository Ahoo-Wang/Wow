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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.json.JsonpMapper
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import jakarta.json.JsonArray
import jakarta.json.JsonObject
import jakarta.json.JsonValue
import java.io.StringReader

/**
 * An index's mapping compared with the one a layout declares: every parameter the declaration writes, at the root
 * (`dynamic`, `date_detection`, `numeric_detection`, `dynamic_templates`) and for each property it maps, down every
 * object and nested property, must be the index's too. The stores depend on each: a `keyword` mapped as `text` is
 * matched by its words, a `dynamic: true` body maps what a reader never asked for, a nested object queried as a plain
 * one matches across its elements. What the index maps beyond the declaration (a property a dynamic object added, a
 * parameter Elasticsearch fills in, or an extra `dynamic_templates` entry added by a later minor version within the
 * same format) is not compared, nor is `_meta`, which [ElasticsearchIndices.checkLayout] reads.
 *
 * Both mappings are read through the client's model and written back as JSON before they are compared, so a value
 * Elasticsearch answers in another spelling than the declaration's (`"false"` for `false`, an object property without
 * its `"type": "object"`) compares as the same.
 *
 * **Adjacent-minor mapping rule**: within the same `wow_format`, newer minors may only append new top-level properties
 * and new `dynamic_templates` entries (keeping existing templates in their declared relative order); existing field
 * types, analyzers and `ignore_above` limits must not change.
 */
internal object ElasticsearchMappingShape {
    private val MAPPER: JsonpMapper = JacksonJsonpMapper()

    /** The root parameters that are not compared: `_meta` is the layout's record, read on its own. */
    private val UNCOMPARED = setOf("_meta")

    private const val DYNAMIC_TEMPLATES = "dynamic_templates"

    /** What differs between [actual] and [declared], one line each, by the path of the parameter. */
    fun differences(declared: TypeMapping, actual: TypeMapping): List<String> {
        val expected = json(declared)
        val found = json(actual)
        return expected.keys.filter { it !in UNCOMPARED }.flatMap { key -> differences(key, expected[key], found[key]) }
    }

    private fun differences(path: String, declared: JsonValue?, actual: JsonValue?): List<String> = when {
        path == DYNAMIC_TEMPLATES && declared is JsonArray && actual is JsonArray ->
            dynamicTemplateDifferences(path, declared, actual)

        declared is JsonObject && actual is JsonObject ->
            declared.keys.flatMap { key -> differences("$path.$key", declared[key], actual[key]) }

        actual == null -> listOf("$path is not mapped, where this version maps $declared")
        declared != actual -> listOf("$path is $actual, where this version maps $declared")
        else -> emptyList()
    }

    /**
     * Checks that every declared dynamic template is present in [actual] with its declared parameters and in the same
     * relative order, while tolerating additional templates appended by a later version within the same format.
     */
    private fun dynamicTemplateDifferences(path: String, declared: JsonArray, actual: JsonArray): List<String> {
        val actualByName = LinkedHashMap<String, Pair<Int, JsonValue>>()
        actual.forEachIndexed { index, entry ->
            val obj = entry as? JsonObject ?: return@forEachIndexed
            val name = obj.keys.singleOrNull() ?: return@forEachIndexed
            val body = obj[name] ?: return@forEachIndexed
            actualByName.putIfAbsent(name, index to body)
        }
        val diffs = mutableListOf<String>()
        var lastIndex = -1
        var lastName: String? = null
        for (entry in declared) {
            val obj = entry as? JsonObject
            val name = obj?.keys?.singleOrNull()
            val expectedBody = if (obj != null && name != null) obj[name] else null
            if (name == null || expectedBody == null) {
                if (entry !in actual) {
                    diffs += "$path is not mapped with $entry"
                }
                continue
            }
            val found = actualByName[name]
            if (found == null) {
                diffs += "$path.$name is not mapped, where this version maps $expectedBody"
            } else {
                val (actualIndex, actualBody) = found
                if (actualIndex < lastIndex) {
                    diffs += "$path.$name appears before $lastName, where this version orders it after"
                } else {
                    lastIndex = actualIndex
                    lastName = name
                }
                diffs += differences("$path.$name", expectedBody, actualBody)
            }
        }
        return diffs
    }

    /** [mapping] as JSON, written by the client's model. */
    private fun json(mapping: TypeMapping): JsonObject =
        MAPPER.jsonProvider().createParser(StringReader(JsonpUtils.toJsonString(mapping, MAPPER))).use { parser ->
            parser.next()
            parser.`object`
        }
}
