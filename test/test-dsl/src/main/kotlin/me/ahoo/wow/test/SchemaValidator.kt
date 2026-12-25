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

package me.ahoo.wow.test

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode

/**
 * Validates and redacts JSON values against the closed JSON Schema 2020-12 dialect that Wow's Manifest `$defs` emit:
 * `$ref` (with sibling keywords), `type`, `const`, `enum`, `properties`, `required`, `additionalProperties` (closed by
 * default whenever an object schema declares `properties`, or declares `x-wow-class` without delegating to
 * `anyOf`/`oneOf`), `items`, `prefixItems`, `allOf`, `anyOf`, `oneOf`, `writeOnly`, and `x-wow-sensitive`.
 */
internal class SchemaValidator(private val defs: Map<String, JsonNode>) {
    /** All schema violations found when checking [value] against [schema] at [path]; empty when valid. */
    fun validate(value: JsonNode, schema: JsonNode, path: String = "$"): List<String> = buildList {
        validateInto(value, schema, path, emptySet(), this)
    }

    /**
     * A copy of [value] with every `writeOnly` property removed and every node whose schema carries `x-wow-sensitive`
     * replaced by `null`, mirroring how a masked read redacts sensitive paths.
     */
    fun redact(value: JsonNode, schema: JsonNode): JsonNode = redactNode(value.deepCopy(), schema, emptySet())

    private fun validateInto(
        value: JsonNode,
        rawSchema: JsonNode,
        path: String,
        seenRefs: Set<String>,
        errors: MutableList<String>,
    ) {
        val (schema, nextRefs) = resolve(rawSchema, seenRefs)
        if (!schema.isObject || schema.size() == 0) return

        schema.arrayField(ALL_OF)?.let { allOf ->
            validateAllOf(value, schema, allOf, path, nextRefs, errors)
            return
        }
        validateSchemaAlternatives(value, schema, path, nextRefs, errors)
        if (!validateKeywords(value, schema, path, errors)) return
        when {
            value.isObject -> validateObject(value, listOf(schema), path, errors)
            value.isArray -> validateArray(value, schema, path, errors)
        }
    }

    private fun validateAllOf(
        value: JsonNode,
        parent: JsonNode,
        allOf: JsonNode,
        path: String,
        seenRefs: Set<String>,
        errors: MutableList<String>,
    ) {
        val parts = flattenParts(parent, allOf, seenRefs)
        var typeOk = true
        for (part in parts) {
            validateSchemaAlternatives(value, part, path, seenRefs, errors)
            if (!validateKeywords(value, part, path, errors)) typeOk = false
        }
        if (!typeOk) return
        when {
            value.isObject -> validateObject(value, parts, path, errors)
            value.isArray -> parts.forEach { validateArray(value, it, path, errors) }
        }
    }

    private fun flattenParts(parent: JsonNode, allOf: JsonNode, seenRefs: Set<String>): List<JsonNode> {
        val parts = mutableListOf<JsonNode>()
        val parentWithoutAllOf = copyWithout(parent, ALL_OF)
        if (parentWithoutAllOf.size() > 0) parts.add(parentWithoutAllOf)
        flattenAllOf(allOf, seenRefs, parts)
        return parts
    }

    private fun flattenAllOf(allOf: JsonNode, seenRefs: Set<String>, into: MutableList<JsonNode>) {
        allOf.forEach { branch ->
            val (resolved, nextRefs) = resolve(branch, seenRefs)
            val nested = resolved.arrayField(ALL_OF)
            if (nested != null) {
                val remainder = copyWithout(resolved, ALL_OF)
                if (remainder.size() > 0) into.add(remainder)
                flattenAllOf(nested, nextRefs, into)
            } else {
                into.add(resolved)
            }
        }
    }

    private fun validateSchemaAlternatives(
        value: JsonNode,
        schema: JsonNode,
        path: String,
        seenRefs: Set<String>,
        errors: MutableList<String>,
    ) {
        schema.arrayField(ANY_OF)?.let { validateAlternatives(value, it, exactOne = false, path, seenRefs, errors) }
        schema.arrayField(ONE_OF)?.let { validateAlternatives(value, it, exactOne = true, path, seenRefs, errors) }
    }

    private fun validateAlternatives(
        value: JsonNode,
        alternatives: JsonNode,
        exactOne: Boolean,
        path: String,
        seenRefs: Set<String>,
        errors: MutableList<String>,
    ) {
        val branchErrors = mutableListOf<List<String>>()
        val branches = mutableListOf<JsonNode>()
        alternatives.forEach { branch ->
            branches.add(branch)
            branchErrors.add(buildList { validateInto(value, branch, path, seenRefs, this) })
        }
        val matched = branchErrors.count { it.isEmpty() }
        if (matched == 1 || (!exactOne && matched > 0)) return
        if (exactOne && matched > 1) {
            errors += "$path: matched $matched oneOf alternatives, expected exactly 1"
            return
        }
        val nonNull = branches.zip(branchErrors).filterNot { (branch, _) -> isNullOnly(branch, seenRefs) }
        if (!value.isNull && nonNull.size == 1) {
            errors += nonNull.single().second
        } else {
            val best = nonNull.minByOrNull { it.second.size }?.second
                ?: branchErrors.minBy { it.size }
            val keyword = if (exactOne) ONE_OF else ANY_OF
            errors += "$path: value did not match any $keyword alternative (${best.joinToString("; ")})"
        }
    }

    private fun validateKeywords(
        value: JsonNode,
        schema: JsonNode,
        path: String,
        errors: MutableList<String>,
    ): Boolean {
        val types = declaredTypes(schema)
        if (types.isNotEmpty() && types.none { matchesType(value, it) }) {
            errors += "$path: expected ${types.joinToString(" or ")}, was ${kindOf(value)}"
            return false
        }
        schema.get(CONST)?.let { constNode ->
            if (!sameJson(value, constNode)) {
                errors += "$path: expected const $constNode, was $value"
            }
        }
        schema.arrayField(ENUM)?.let { enumNode ->
            if (enumNode.none { sameJson(value, it) }) {
                errors += "$path: expected one of $enumNode, was $value"
            }
        }
        return true
    }

    private class MergedObject(
        val properties: Map<String, List<JsonNode>>,
        val required: Set<String>,
        val closed: Boolean,
        val additionalSchema: JsonNode?,
    )

    private fun mergeObject(parts: List<JsonNode>): MergedObject {
        val properties = LinkedHashMap<String, MutableList<JsonNode>>()
        val required = LinkedHashSet<String>()
        var explicitAdditional: JsonNode? = null
        var hasProperties = false
        var hasWowClass = false
        var hasAlternatives = false
        for (part in parts) {
            part.objectField(PROPERTIES)?.let { props ->
                hasProperties = true
                props.properties().forEach { (name, propSchema) ->
                    properties.getOrPut(name) { mutableListOf() }.add(propSchema)
                }
            }
            if (part.has(WOW_CLASS)) hasWowClass = true
            if (part.arrayField(ANY_OF) != null || part.arrayField(ONE_OF) != null) hasAlternatives = true
            part.arrayField(REQUIRED)?.forEach { req ->
                if (req.isString) required += req.asString()
            }
            part.get(ADDITIONAL_PROPERTIES)?.let { add ->
                explicitAdditional = chooseAdditional(explicitAdditional, add)
            }
        }
        val hasClosedMarker = hasProperties || (hasWowClass && !hasAlternatives)
        val closed = explicitAdditional?.let(::isBooleanFalse) ?: hasClosedMarker
        return MergedObject(properties, required, closed, explicitAdditional?.takeIf { it.isObject })
    }

    private fun isBooleanFalse(node: JsonNode): Boolean = node.isBoolean && !node.asBoolean()

    private fun chooseAdditional(current: JsonNode?, candidate: JsonNode): JsonNode = when {
        current == null -> candidate
        isBooleanFalse(candidate) -> candidate
        isBooleanFalse(current) -> current
        candidate.isObject -> candidate
        else -> current
    }

    private fun validateObject(
        value: JsonNode,
        parts: List<JsonNode>,
        path: String,
        errors: MutableList<String>,
    ) {
        val merged = mergeObject(parts)
        value.properties().forEach { (name, child) ->
            validateObjectEntry(name, child, merged, path, errors)
        }
        for (name in merged.required) {
            val propSchemas = merged.properties[name]
            if (!value.has(name) && (propSchemas == null || propSchemas.none(::isWriteOnly))) {
                errors += "$path.$name: missing required property"
            }
        }
    }

    private fun validateObjectEntry(
        name: String,
        child: JsonNode,
        merged: MergedObject,
        path: String,
        errors: MutableList<String>,
    ) {
        val propPath = "$path.$name"
        val propSchemas = merged.properties[name]
        when {
            propSchemas != null && propSchemas.any(::isWriteOnly) ->
                errors += "$propPath: writeOnly property must not be written"
            propSchemas != null ->
                propSchemas.forEach { validateInto(child, it, propPath, emptySet(), errors) }
            merged.closed -> {
                val allowed = if (merged.properties.isEmpty()) {
                    "none"
                } else {
                    merged.properties.keys.sorted().joinToString(", ")
                }
                errors += "$propPath: undeclared property (declared: [$allowed])"
            }
            merged.additionalSchema != null ->
                validateInto(child, merged.additionalSchema, propPath, emptySet(), errors)
        }
    }

    private fun validateArray(
        value: JsonNode,
        schema: JsonNode,
        path: String,
        errors: MutableList<String>,
    ) {
        val prefix = schema.arrayField(PREFIX_ITEMS)
        val items = schema.get(ITEMS)
        val prefixSize = prefix?.size() ?: 0
        for (i in 0 until value.size()) {
            val elem = value.get(i)
            val elemPath = "$path[$i]"
            when {
                i < prefixSize -> validateInto(elem, prefix!!.get(i), elemPath, emptySet(), errors)
                items != null && items.isObject -> validateInto(elem, items, elemPath, emptySet(), errors)
                items != null && items.isBoolean && !items.asBoolean() ->
                    errors += "$elemPath: tuple allows at most $prefixSize items"
            }
        }
    }

    private fun redactNode(node: JsonNode, rawSchema: JsonNode, seenRefs: Set<String>): JsonNode {
        if (node.isNull) return node
        val (schema, nextRefs) = resolve(rawSchema, seenRefs)
        if (!schema.isObject || schema.size() == 0) return node
        if (schema.has(SENSITIVE)) return NullNode.instance

        val allOf = schema.arrayField(ALL_OF)
        if (allOf != null) {
            val parts = flattenParts(schema, allOf, nextRefs)
            if (parts.any { it.has(SENSITIVE) }) return NullNode.instance
            var current = node
            for (part in parts) {
                current = redactAlternatives(current, part, nextRefs)
                if (current.isNull) return current
            }
            return redactContainer(current, parts)
        }
        val afterAlts = redactAlternatives(node, schema, nextRefs)
        if (afterAlts.isNull) return afterAlts
        return redactContainer(afterAlts, listOf(schema))
    }

    private fun redactAlternatives(node: JsonNode, schema: JsonNode, seenRefs: Set<String>): JsonNode {
        var current = node
        for (keyword in ALTERNATIVE_KEYWORDS) {
            val alts = schema.arrayField(keyword) ?: continue
            val matching = mutableListOf<JsonNode>()
            alts.forEach { branch ->
                if (buildList { validateInto(current, branch, "$", seenRefs, this) }.isEmpty()) {
                    matching.add(branch)
                }
            }
            for (branch in matching) {
                current = redactNode(current, branch, seenRefs)
                if (current.isNull) return current
            }
        }
        return current
    }

    private fun redactContainer(node: JsonNode, parts: List<JsonNode>): JsonNode = when (node) {
        is ObjectNode -> redactObject(node, parts)
        is ArrayNode -> redactArray(node, parts)
        else -> node
    }

    private fun redactObject(node: ObjectNode, parts: List<JsonNode>): ObjectNode {
        val properties = LinkedHashMap<String, MutableList<JsonNode>>()
        var additionalSchema: JsonNode? = null
        for (part in parts) {
            part.objectField(PROPERTIES)?.properties()?.forEach { (name, propSchema) ->
                properties.getOrPut(name) { mutableListOf() }.add(propSchema)
            }
            part.objectField(ADDITIONAL_PROPERTIES)?.let { additionalSchema = it }
        }
        for (name in node.propertyNames().toList()) {
            val propSchemas = properties[name]
            if (propSchemas != null) {
                if (propSchemas.any(::isWriteOnly)) {
                    node.remove(name)
                } else {
                    var current = node.get(name)
                    for (propSchema in propSchemas) {
                        current = redactNode(current, propSchema, emptySet())
                        if (current.isNull) break
                    }
                    node.set(name, current)
                }
            } else if (additionalSchema != null) {
                node.set(name, redactNode(node.get(name), additionalSchema, emptySet()))
            }
        }
        return node
    }

    private fun redactArray(node: ArrayNode, parts: List<JsonNode>): ArrayNode {
        for (part in parts) {
            val prefix = part.arrayField(PREFIX_ITEMS)
            val items = part.objectField(ITEMS)
            val prefixSize = prefix?.size() ?: 0
            for (i in 0 until node.size()) {
                val elemSchema = when {
                    i < prefixSize -> prefix!!.get(i)
                    items != null -> items
                    else -> continue
                }
                node.set(i, redactNode(node.get(i), elemSchema, emptySet()))
            }
        }
        return node
    }

    private fun resolve(schema: JsonNode, seenRefs: Set<String>): Pair<JsonNode, Set<String>> {
        val ref = schema.stringField(REF) ?: return schema to seenRefs
        if (ref in seenRefs || !ref.startsWith(DEFS_PREFIX)) return schema to seenRefs
        val target = defs[ref.removePrefix(DEFS_PREFIX)] ?: return schema to seenRefs
        val (resolved, finalSeen) = resolve(target, seenRefs + ref)
        if (schema.size() == 1 || !resolved.isObject) return resolved to finalSeen
        val merged = (resolved as ObjectNode).deepCopy()
        schema.properties().forEach { (key, value) ->
            if (key == REF) return@forEach
            val existingProps = if (key == PROPERTIES && value.isObject) merged.objectField(PROPERTIES) else null
            if (existingProps != null) {
                val mergedProps = (existingProps as ObjectNode).deepCopy()
                value.properties().forEach { (pName, pVal) -> mergedProps.set(pName, pVal) }
                merged.set(PROPERTIES, mergedProps)
            } else {
                merged.set(key, value)
            }
        }
        return merged to finalSeen
    }

    private fun isWriteOnly(schema: JsonNode): Boolean {
        val (resolved, _) = resolve(schema, emptySet())
        return resolved.get(WRITE_ONLY)?.asBoolean() == true
    }

    private fun isNullOnly(schema: JsonNode, seenRefs: Set<String>): Boolean {
        val (resolved, _) = resolve(schema, seenRefs)
        return resolved.isObject && resolved.size() == 1 && resolved.stringField(TYPE) == "null"
    }

    private fun declaredTypes(schema: JsonNode): List<String> {
        val typeNode = schema.get(TYPE) ?: return emptyList()
        return when {
            typeNode.isString -> listOf(typeNode.asString())
            typeNode.isArray -> buildList {
                typeNode.forEach { if (it.isString) add(it.asString()) }
            }
            else -> emptyList()
        }
    }

    private fun matchesType(value: JsonNode, type: String): Boolean = when (type) {
        "object" -> value.isObject
        "array" -> value.isArray
        "string" -> value.isString
        "boolean" -> value.isBoolean
        "integer" -> value.isIntegralNumber
        "number" -> value.isNumber || (value.isString && value.asString() in NON_FINITE_NUMBERS)
        "null" -> value.isNull
        else -> true
    }

    private fun kindOf(value: JsonNode): String = when {
        value.isObject -> "object"
        value.isArray -> "array"
        value.isString -> "string"
        value.isBoolean -> "boolean"
        value.isIntegralNumber -> "integer"
        value.isNumber -> "number"
        else -> "null"
    }

    private fun copyWithout(node: JsonNode, excludedKey: String): ObjectNode {
        val copy = JsonNodeFactory.instance.objectNode()
        node.properties().forEach { (key, value) ->
            if (key != excludedKey) copy.set(key, value)
        }
        return copy
    }

    private fun sameJson(left: JsonNode, right: JsonNode): Boolean =
        if (left.isNumber && right.isNumber) {
            left.decimalValue().compareTo(right.decimalValue()) == 0
        } else {
            left == right
        }

    private fun JsonNode.stringField(name: String): String? = get(name)?.takeIf { it.isString }?.asString()

    private fun JsonNode.objectField(name: String): JsonNode? = get(name)?.takeIf { it.isObject }

    private fun JsonNode.arrayField(name: String): JsonNode? = get(name)?.takeIf { it.isArray }

    private companion object {
        const val DEFS_PREFIX = "#/\$defs/"
        const val REF = "\$ref"
        const val TYPE = "type"
        const val CONST = "const"
        const val ENUM = "enum"
        const val PROPERTIES = "properties"
        const val REQUIRED = "required"
        const val ADDITIONAL_PROPERTIES = "additionalProperties"
        const val ITEMS = "items"
        const val PREFIX_ITEMS = "prefixItems"
        const val ALL_OF = "allOf"
        const val ANY_OF = "anyOf"
        const val ONE_OF = "oneOf"
        const val WRITE_ONLY = "writeOnly"
        const val WOW_CLASS = ManifestKeywords.CLASS
        const val SENSITIVE = ManifestKeywords.SENSITIVE

        val ALTERNATIVE_KEYWORDS = listOf(ANY_OF, ONE_OF)
        val NON_FINITE_NUMBERS = setOf("NaN", "Infinity", "-Infinity")
    }
}
