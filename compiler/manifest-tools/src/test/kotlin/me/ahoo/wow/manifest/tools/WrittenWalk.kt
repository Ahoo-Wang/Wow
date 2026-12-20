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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.schema.QueryKeywords
import tools.jackson.databind.JsonNode

/**
 * What is written against what [manifest]'s schemas say, at each path: each key written is declared, each kind
 * written is described, and each sensitive value written, the text [sensitive], is marked by an enclosing property
 * and is in no key a schema does not declare; [problems] each. The rows of [ReferenceShapesTest], [ValueShapesTest] and
 * [HolderShapesTest] read their payloads with it.
 */
@Suppress("UNCHECKED_CAST")
internal class WrittenWalk(private val manifest: Manifest, private val sensitive: String) {
    val problems = mutableListOf<String>()

    /** [written] against [schema] at [path], [marked] where an enclosing property carries the mark. */
    fun walk(written: JsonNode, schema: Map<String, Any?>, path: String, marked: Boolean) {
        val mark = marked || QueryKeywords.SENSITIVE_KEYWORD in schema
        if (walkComposite(written, schema, path, mark)) return
        val types = (schema["type"] as? List<*>)?.toSet() ?: setOfNotNull(schema["type"])
        val free = types.isEmpty() && "properties" !in schema && "items" !in schema && "allOf" !in schema
        when {
            free -> if (sensitive in written.toString()) problems += "$path: a sensitive value under any value"
            written.isNull -> if ("null" !in types) problems += "$path: null, which the schema does not take"
            written.isObject -> walkObject(written, schema, types, path, mark)
            written.isArray -> walkArray(written, schema, types, path, mark)
            else -> walkScalar(written, types, path, mark)
        }
    }

    /**
     * [written] against what [schema] refers to, or against its alternatives, one of which describes it; whether
     * that is all [schema] says. Each member of an `allOf` describes it as well.
     */
    private fun walkComposite(written: JsonNode, schema: Map<String, Any?>, path: String, mark: Boolean): Boolean {
        (schema["\$ref"] as? String)?.let { ref ->
            walk(written, manifest.defs[Manifest.schemaKey(ref)] as Map<String, Any?>, path, mark)
            return true
        }
        (schema["allOf"] as? List<Map<String, Any?>>)?.let { members ->
            walk(written, merged(schema - "allOf", members), path, mark)
            return true
        }
        val branches = (schema["anyOf"] ?: schema["oneOf"]) as? List<Map<String, Any?>> ?: return false
        val taken = branches.any { branch ->
            WrittenWalk(manifest, sensitive).also { it.walk(written, branch, path, mark) }.problems.isEmpty()
        }
        if (!taken) problems += "$path: no alternative describes $written"
        return true
    }

    /** [schema] and the members of its `allOf` as one schema: their properties together, each described once. */
    private fun merged(schema: Map<String, Any?>, members: List<Map<String, Any?>>): Map<String, Any?> {
        val resolved = members.map { member ->
            (member["\$ref"] as? String)?.let { manifest.defs[Manifest.schemaKey(it)] as Map<String, Any?> } ?: member
        }
        val properties = (listOf(schema) + resolved).flatMap {
            (it["properties"] as? Map<String, Any?>).orEmpty().entries
        }.associate { it.key to it.value }
        return (resolved + schema).fold(emptyMap<String, Any?>()) { all, part -> all + part } +
            mapOf("properties" to properties)
    }

    private fun walkObject(written: JsonNode, schema: Map<String, Any?>, types: Set<Any?>, path: String, mark: Boolean) {
        if (types.isNotEmpty() && "object" !in types) problems += "$path: an object, described as $types"
        val properties = schema["properties"] as? Map<String, Map<String, Any?>> ?: emptyMap()
        val additional = schema["additionalProperties"]
        written.properties().forEach { (name, value) ->
            // A key is a name, which no mask reaches (#7833).
            if (name !in properties && sensitive in name) problems += "$path: a sensitive value in the key $name"
            val child = properties[name] ?: (additional as? Map<String, Any?>)
            when {
                child != null -> walk(value, child, "$path.$name", mark && name !in properties)
                additional == true -> if (sensitive in value.toString()) problems += "$path.$name: unmarked"
                else -> problems += "$path.$name: a key the schema does not declare"
            }
        }
    }

    private fun walkArray(written: JsonNode, schema: Map<String, Any?>, types: Set<Any?>, path: String, mark: Boolean) {
        if ("array" !in types) problems += "$path: an array, described as $types"
        val items = schema["items"] as? Map<String, Any?>
        written.forEachIndexed { index, value ->
            if (items == null) {
                problems += "$path[$index]: no items"
            } else {
                walk(value, items, "$path[$index]", mark)
            }
        }
    }

    private fun walkScalar(written: JsonNode, types: Set<Any?>, path: String, mark: Boolean) {
        val kind = when {
            written.isString -> "string"
            written.isIntegralNumber -> "integer"
            written.isNumber -> "number"
            else -> "boolean"
        }
        val described = kind in types || (kind == "integer" && "number" in types)
        if (!described) problems += "$path: a $kind, described as $types"
        if (written.isString && written.asString() == sensitive && !mark) problems += "$path: a sensitive value unmarked"
    }
}
