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

package me.ahoo.wow.manifest.tools.generate

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.node.StringNode
import tools.jackson.module.kotlin.KotlinModule

/** The nodes schemas are written with, and the plain map a finished one is given as. */
internal object Json {
    val mapper: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    fun node(): ObjectNode = mapper.createObjectNode()

    @Suppress("UNCHECKED_CAST")
    fun mapOf(schema: ObjectNode): Map<String, Any?> = mapper.convertValue(schema, Map::class.java) as Map<String, Any?>
}

/**
 * How two schemas of one value become one: a place takes what its definition says ([mergeMissing]), a schema takes null
 * ([nullable]), and a conjunction is folded into one schema where its parts agree ([fold]).
 */
internal object SchemaMerging {
    const val REF = "\$ref"
    const val TYPE = "type"
    const val PROPERTIES = "properties"
    const val REQUIRED = "required"
    const val ALL_OF = "allOf"
    const val ANY_OF = "anyOf"
    const val CONST = "const"
    const val ENUM = "enum"
    const val ITEMS = "items"
    const val PREFIX_ITEMS = "prefixItems"
    const val ADDITIONAL_PROPERTIES = "additionalProperties"
    const val NULL = "null"

    /** What a reference to a definition begins with. */
    const val DEFINITIONS = "#/\$defs/"
    private const val ONE_OF = "oneOf"

    /** The keywords that say what a value is by more than its type, so null is an alternative beside them. */
    private val ALTERNATIVES = listOf(REF, ALL_OF, ANY_OF, ONE_OF, CONST, ENUM)

    private val SCHEMAS = listOf(ITEMS, "unevaluatedItems", ADDITIONAL_PROPERTIES, "unevaluatedProperties")
    private val LISTS = listOf(PREFIX_ITEMS, ALL_OF, ANY_OF, ONE_OF)
    private val MAPS = listOf(PROPERTIES, "patternProperties")
    private val UPPER_BOUNDS = setOf("maxItems", "maxProperties", "maximum", "exclusiveMaximum", "maxLength")
    private val LOWER_BOUNDS = setOf("minItems", "minProperties", "minimum", "exclusiveMinimum", "minLength")

    /** The keywords of JSON Schema that two parts of a conjunction may share only when they say the same. */
    private val EQUAL = setOf(
        REF, "title", "description", CONST, ENUM, "default", "readOnly", "writeOnly", "format", "pattern", "multipleOf",
        "uniqueItems", PREFIX_ITEMS, ANY_OF, ONE_OF,
    )

    /** Gives [place] each keyword of [schema] it does not have. */
    fun mergeMissing(place: ObjectNode, schema: ObjectNode) {
        schema.properties().forEach { (keyword, value) -> if (!place.has(keyword)) place.set(keyword, value) }
    }

    /** Whether [schema] can take null by its type, with no alternative beside it. */
    fun takesNullByType(schema: ObjectNode): Boolean = ALTERNATIVES.none(schema::has)

    /** Has [schema] take null too, by its type or by an alternative beside it, and answers it. */
    fun nullable(schema: ObjectNode): ObjectNode {
        if (takesNullByType(schema)) {
            val types = namesOf(schema.get(TYPE)).orEmpty()
            if (types.isNotEmpty() && NULL !in types) {
                schema.putArray(TYPE).apply { (types + NULL).forEach(::add) }
            }
            return schema
        }
        val none = Json.node().put(TYPE, NULL)
        (schema.get(ANY_OF) as? ArrayNode)?.let { alternatives ->
            val index = alternatives.indexOfFirst { it == none }
            if (index >= 0) alternatives.remove(index)
        }
        val given = copyOf(schema)
        schema.removeAll()
        schema.putArray(ANY_OF).add(none).add(given)
        return schema
    }

    /**
     * Folds each conjunction of [roots] and of their [definitions] whose parts agree into one schema, each `anyOf`
     * within an `anyOf` into it, and leaves out of a property what the definition it refers to says already.
     */
    fun fold(roots: Collection<ObjectNode>, definitions: Definitions.Resolved) {
        val schemas = roots + definitions.schemas.values
        schemas.forEach { walk(it, ::foldConjunction) }
        schemas.forEach { walk(it, ::foldAlternatives) }
        val said = definitions.schemas.entries.associate { (name, schema) ->
            DEFINITIONS + name to schema.properties().associate { it.key to it.value }
        }
        val nullableOnly = definitions.nullableOnly.mapTo(HashSet()) { DEFINITIONS + it }
        schemas.forEach { schema -> walk(schema) { leaveOutRepeated(it, said, nullableOnly) } }
    }

    private fun walk(schema: JsonNode, visit: (ObjectNode) -> Unit) {
        if (schema !is ObjectNode) return
        visit(schema)
        SCHEMAS.forEach { keyword -> schema.get(keyword)?.let { walk(it, visit) } }
        LISTS.forEach { keyword -> (schema.get(keyword) as? ArrayNode)?.forEach { walk(it, visit) } }
        MAPS.forEach { keyword -> (schema.get(keyword) as? ObjectNode)?.forEach { walk(it, visit) } }
    }

    /** Writes the parts of [schema]'s `allOf` into it, when they agree on every keyword. */
    private fun foldConjunction(schema: JsonNode) {
        val parts = (schema as? ObjectNode)?.get(ALL_OF) as? ArrayNode ?: return
        parts.forEach(::foldConjunction)
        val own = copyOf(schema).apply { remove(ALL_OF) }
        val merged = merge(listOf(own) + parts) ?: return
        schema.remove(ALL_OF)
        schema.setAll(merged)
    }

    /** The one schema that says what each of [parts] does; null when they disagree on a keyword. */
    private fun merge(parts: List<JsonNode>): ObjectNode? {
        if (parts.any { it.isBoolean && !it.asBoolean() }) return null
        val said = LinkedHashMap<String, MutableList<JsonNode>>()
        parts.filterIsInstance<ObjectNode>().forEach { part ->
            part.properties().forEach { (keyword, value) -> said.getOrPut(keyword, ::mutableListOf).add(value) }
        }
        val merged = Json.node()
        said.forEach { (keyword, values) ->
            merged.set(keyword, values.singleOrNull() ?: agreed(keyword, values) ?: return null)
        }
        return merged
    }

    /** What the [values] two or more parts of a conjunction give one [keyword] come to; null when they disagree. */
    private fun agreed(keyword: String, values: List<JsonNode>): JsonNode? = when (keyword) {
        ALL_OF, REQUIRED -> union(values)
        PROPERTIES -> properties(values)
        TYPE -> types(values)
        in SCHEMAS -> merge(values)
        in UPPER_BOUNDS -> bound(values) { one, other -> if (one.asDouble() < other.asDouble()) one else other }
        in LOWER_BOUNDS -> bound(values) { one, other -> if (one.asDouble() < other.asDouble()) other else one }
        in EQUAL -> values.first().takeIf { first -> values.all { it == first } }
        else -> null
    }

    private fun bound(values: List<JsonNode>, stricter: (JsonNode, JsonNode) -> JsonNode): JsonNode? =
        values.takeIf { it.all(JsonNode::isNumber) }?.reduce(stricter)

    private fun union(values: List<JsonNode>): ArrayNode? {
        if (!values.all { it.isArray }) return null
        return Json.mapper.createArrayNode().apply { values.flatten().distinct().forEach(::add) }
    }

    private fun properties(values: List<JsonNode>): ObjectNode? {
        val merged = Json.node()
        values.forEach { value ->
            if (value !is ObjectNode) return null
            value.properties().forEach { (name, property) ->
                val other = merged.get(name)
                if (other != null && other != property) return null
                merged.set(name, other ?: property)
            }
        }
        return merged
    }

    private fun types(values: List<JsonNode>): JsonNode? {
        val named = values.map { namesOf(it) ?: return null }
        val shared = named.reduce { one, other -> one.filter(other::contains) }
        return when (shared.size) {
            0 -> null
            1 -> StringNode(shared.single())
            else -> Json.mapper.createArrayNode().apply { shared.forEach(::add) }
        }
    }

    private fun namesOf(types: JsonNode?): List<String>? = when {
        types is ArrayNode -> types.values().map { it.asString() }
        types?.isString == true -> listOf(types.asString())
        else -> null
    }

    /** Writes the alternatives of a part of [schema]'s `anyOf` that is nothing but an `anyOf` among its own. */
    private fun foldAlternatives(schema: JsonNode) {
        val alternatives = (schema as? ObjectNode)?.get(ANY_OF) as? ArrayNode ?: return
        alternatives.forEach(::foldAlternatives)
        val folded = alternatives.flatMap { part ->
            (part.get(ANY_OF) as? ArrayNode)?.takeIf { part.size() == 1 } ?: listOf(part)
        }
        schema.putArray(ANY_OF).apply { folded.forEach(::add) }
    }

    /** Leaves out of each property of [schema] what the definition it refers to [said] already. */
    private fun leaveOutRepeated(
        schema: ObjectNode,
        said: Map<String, Map<String, JsonNode>>,
        nullableOnly: Set<String>,
    ) {
        val properties = (schema.get(PROPERTIES) as? ObjectNode)?.values().orEmpty()
        properties.filterIsInstance<ObjectNode>().forEach { property ->
            val reference = property.get(REF)?.asString()
                ?: nullableReferenceOf(property)?.takeIf { it in nullableOnly }
            val definition = said[reference].orEmpty()
            property.properties().filter { (keyword, value) -> value == definition[keyword] }.map { it.key }
                .forEach(property::remove)
        }
    }

    /** What a [property] that holds null beside a reference refers to; null for any other property. */
    private fun nullableReferenceOf(property: ObjectNode): String? {
        val alternatives = property.get(ANY_OF) as? ArrayNode ?: return null
        if (alternatives.size() != 2 || alternatives[0].path(TYPE).stringValue(null) != NULL) return null
        return alternatives[1].takeIf { it.size() == 1 }?.get(REF)?.asString()
    }

    private fun copyOf(schema: ObjectNode): ObjectNode = Json.node().also { it.setAll(schema) }
}
