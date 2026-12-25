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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.SchemaProperties
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.spi.json.WowJson

/**
 * The declared type metadata of one JSON sub-path inside a Wow table's `state` column, serialized into
 * `wow_catalog.path_types`:
 *
 * - [path]: canonical path matching `wow_catalog.declared_paths` (`state.items`, `state.items.amount`,
 *   `state.wallets.{key}.balance`).
 * - [kind]: structural kind (`scalar`, `array`, `object`, or `unknown` on conflicting unions).
 * - [valueType]: JSON scalar type (`string`, `integer`, `number`, `boolean`) for [SCALAR] paths, and for [ARRAY]
 *   paths whose elements resolve to a single scalar; `null` otherwise.
 * - [format]: JSON Schema `format` (`decimal`, `int32`, `int64`, `date-time`, etc.) when known; `null` otherwise.
 * - [arrayDepth]: exact count of enclosing array (`items` / `prefixItems`) ancestors strictly above [path] (`0` for
 *   top-level fields and top-level arrays, `1` for fields directly inside one array, `2` inside nested arrays).
 */
@InternalWowApi
data class CatalogPathType(
    val path: String,
    val kind: String,
    val valueType: String? = null,
    val format: String? = null,
    val arrayDepth: Int = 0,
) {
    @InternalWowApi
    companion object {
        const val SCALAR: String = "scalar"
        const val ARRAY: String = "array"
        const val OBJECT: String = "object"
        const val UNKNOWN: String = "unknown"
    }
}

/** Serialization and schema-walk helpers for `wow_catalog.path_types`. */
@InternalWowApi
object CatalogPathTypes {
    /** Serializes [entries] into the canonical compact JSON array stored in `wow_catalog.path_types`, or `""` when empty. */
    fun toJson(entries: List<CatalogPathType>): String {
        if (entries.isEmpty()) return ""
        val sorted = entries.sortedBy { it.path }
        return WowJson.mapper.writeValueAsString(
            WowJson.mapper.createArrayNode().apply {
                sorted.forEach { entry ->
                    addObject().apply {
                        put("path", entry.path)
                        put("kind", entry.kind)
                        entry.valueType?.let { put("valueType", it) }
                        entry.format?.let { put("format", it) }
                        put("arrayDepth", entry.arrayDepth)
                    }
                }
            },
        )
    }

    /** Collects declared sub-path type metadata for the state schema [ref] in [defs], prefixed by [prefix]. */
    fun of(defs: Map<String, Any?>, ref: String, prefix: String = CatalogEntries.STATE): List<CatalogPathType> =
        SchemaPathTypes(defs).walkOf(ref, prefix)
}

/**
 * Resolves a Manifest state schema into one [CatalogPathType] per declared sub-path below [prefix].
 *
 * Unlike [SchemaMarks], this walker resolves a node's effective layers (`$ref`, `allOf`, nullable single-branch
 * `anyOf`/`oneOf`) before classifying it, records array containers and their elements separately, counts `prefixItems`
 * as one array level, and merges entries only across genuine multi-branch unions (`anyOf`/`oneOf` with >= 2 non-null
 * alternatives) or tuple positions sharing child names.
 */
private class SchemaPathTypes(private val defs: Map<String, Any?>) {
    fun walkOf(ref: String, prefix: String): List<CatalogPathType> {
        val collected = LinkedHashMap<String, CatalogPathType>()
        visitNode(
            schema = mapOf(SchemaMarks.REF to ref),
            path = prefix,
            prefix = prefix,
            arrayDepth = 0,
            resolving = emptySet(),
            emitSelf = false,
            out = collected,
        )
        return collected.values.sortedBy { it.path }
    }

    @Suppress("LongParameterList")
    private fun visitNode(
        schema: Map<*, *>,
        path: String,
        prefix: String,
        arrayDepth: Int,
        resolving: Set<String>,
        emitSelf: Boolean,
        out: MutableMap<String, CatalogPathType>,
    ) {
        val cycleRef = SensitiveSchemas.refKey(schema)?.takeIf { it in resolving }
        if (cycleRef != null) {
            // Stop recursion at the cycle edge, but classify the cycle property itself using its target definition.
            if (emitSelf && path.isNotEmpty() && path != prefix) {
                val peekLayers = (defs[cycleRef] as? Map<*, *>)?.let { SchemaProperties.layersOf(it, defs, resolving) }
                    ?: listOf(schema)
                record(out, classifyLayers(path, peekLayers, arrayDepth, resolving))
            }
            return
        }
        val layers = SchemaProperties.layersOf(schema, defs, resolving)
        val nextResolving = resolving + refKeysOf(layers)
        val unionBranches = multiBranchUnionOf(layers)
        if (unionBranches != null) {
            visitUnion(unionBranches, path, prefix, arrayDepth, nextResolving, emitSelf, out)
            return
        }
        val entry = classifyLayers(path, layers, arrayDepth, nextResolving)
        if (emitSelf && path.isNotEmpty() && path != prefix) {
            record(out, entry)
        }
        descendLayers(layers, entry.kind, path, prefix, arrayDepth, nextResolving, out)
    }

    @Suppress("LongParameterList")
    private fun visitUnion(
        branches: List<Map<*, *>>,
        path: String,
        prefix: String,
        arrayDepth: Int,
        resolving: Set<String>,
        emitSelf: Boolean,
        out: MutableMap<String, CatalogPathType>,
    ) {
        val branchMaps = branches.map { branch ->
            LinkedHashMap<String, CatalogPathType>().also { branchOut ->
                visitNode(branch, path, prefix, arrayDepth, resolving, emitSelf, branchOut)
            }
        }
        val merged = mergeBranchMaps(branchMaps)
        merged.forEach { (_, entry) -> record(out, entry) }
    }

    @Suppress("LongParameterList")
    private fun descendLayers(
        layers: List<Map<*, *>>,
        kind: String,
        path: String,
        prefix: String,
        arrayDepth: Int,
        resolving: Set<String>,
        out: MutableMap<String, CatalogPathType>,
    ) {
        when (kind) {
            CatalogPathType.OBJECT -> descendObject(layers, path, prefix, arrayDepth, resolving, out)
            CatalogPathType.ARRAY -> descendArray(layers, path, prefix, arrayDepth, resolving, out)
            else -> Unit
        }
    }

    @Suppress("LongParameterList")
    private fun descendObject(
        layers: List<Map<*, *>>,
        path: String,
        prefix: String,
        arrayDepth: Int,
        resolving: Set<String>,
        out: MutableMap<String, CatalogPathType>,
    ) {
        val groupedProperties = LinkedHashMap<String, MutableList<Map<*, *>>>()
        layers.forEach { layer ->
            (layer["properties"] as? Map<*, *>)?.forEach { (name, child) ->
                (child as? Map<*, *>)?.let { groupedProperties.getOrPut(name.toString()) { mutableListOf() }.add(it) }
            }
        }
        groupedProperties.forEach { (name, schemas) ->
            val combined = if (schemas.size == 1) schemas.single() else mapOf("allOf" to schemas)
            visitNode(combined, join(path, name), prefix, arrayDepth, resolving, emitSelf = true, out = out)
        }
        val additionalSchemas = layers.mapNotNull { it["additionalProperties"] as? Map<*, *> }
            .filter { child -> child.keys.any { it in SchemaMarks.SCHEMA_SHAPE_KEYS } }
        if (additionalSchemas.isNotEmpty()) {
            val combined = if (additionalSchemas.size == 1) {
                additionalSchemas.single()
            } else {
                mapOf("allOf" to additionalSchemas)
            }
            visitNode(
                schema = combined,
                path = join(path, SchemaMarks.KEY),
                prefix = prefix,
                arrayDepth = arrayDepth,
                resolving = resolving,
                emitSelf = true,
                out = out,
            )
        }
    }

    @Suppress("LongParameterList")
    private fun descendArray(
        layers: List<Map<*, *>>,
        path: String,
        prefix: String,
        arrayDepth: Int,
        resolving: Set<String>,
        out: MutableMap<String, CatalogPathType>,
    ) {
        val prefixItems = layers.flatMap { (it["prefixItems"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>() }
        val itemsSchema = layers.firstNotNullOfOrNull { it["items"] as? Map<*, *> }
        val elements = buildList {
            addAll(prefixItems)
            if (itemsSchema != null) add(itemsSchema)
        }
        if (elements.isEmpty()) return
        // Descend into array elements at arrayDepth + 1 without re-emitting the array container path itself.
        if (elements.size == 1) {
            visitNode(elements.single(), path, prefix, arrayDepth + 1, resolving, emitSelf = false, out = out)
        } else {
            visitUnion(elements, path, prefix, arrayDepth + 1, resolving, emitSelf = false, out = out)
        }
    }

    private fun classifyLayers(
        path: String,
        layers: List<Map<*, *>>,
        arrayDepth: Int,
        resolving: Set<String>,
    ): CatalogPathType {
        val types = layers.firstNotNullOfOrNull(SchemaProperties::typesOf).orEmpty()
        val nonNull = types - NULL
        return when {
            nonNull == setOf(SensitiveSchemas.ARRAY) -> classifyArray(path, layers, arrayDepth, resolving)
            nonNull == setOf(SensitiveSchemas.OBJECT) ->
                CatalogPathType(path, CatalogPathType.OBJECT, arrayDepth = arrayDepth)
            nonNull.size == 1 && nonNull.single() in SensitiveSchemas.SCALARS -> CatalogPathType(
                path = path,
                kind = CatalogPathType.SCALAR,
                valueType = nonNull.single(),
                format = formatOf(layers),
                arrayDepth = arrayDepth,
            )
            nonNull.isNotEmpty() && nonNull.all { it in SensitiveSchemas.SCALARS } ->
                CatalogPathType(path, CatalogPathType.SCALAR, valueType = null, format = null, arrayDepth = arrayDepth)
            else -> CatalogPathType(path, CatalogPathType.UNKNOWN, arrayDepth = 0)
        }
    }

    private fun classifyArray(
        path: String,
        layers: List<Map<*, *>>,
        arrayDepth: Int,
        resolving: Set<String>,
    ): CatalogPathType {
        val prefixItems = layers.flatMap { (it["prefixItems"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>() }
        val itemsSchema = layers.firstNotNullOfOrNull { it["items"] as? Map<*, *> }
        if (prefixItems.isNotEmpty() || itemsSchema == null) {
            return CatalogPathType(path, CatalogPathType.ARRAY, arrayDepth = arrayDepth)
        }
        val elementLayers = SchemaProperties.layersOf(itemsSchema, defs, resolving)
        if (multiBranchUnionOf(elementLayers) != null) {
            return CatalogPathType(path, CatalogPathType.ARRAY, arrayDepth = arrayDepth)
        }
        val elementTypes = elementLayers.firstNotNullOfOrNull(SchemaProperties::typesOf).orEmpty() - NULL
        val scalar = elementTypes.singleOrNull()?.takeIf { it in SensitiveSchemas.SCALARS }
        return CatalogPathType(
            path = path,
            kind = CatalogPathType.ARRAY,
            valueType = scalar,
            format = scalar?.let { formatOf(elementLayers) },
            arrayDepth = arrayDepth,
        )
    }

    private fun multiBranchUnionOf(layers: List<Map<*, *>>): List<Map<*, *>>? {
        for (layer in layers) {
            for (keyword in SensitiveSchemas.ALTERNATIVES) {
                val branches = (layer[keyword] as? List<*>)
                    ?.filterNot(SensitiveSchemas::isNullAlternative)
                    ?.filterIsInstance<Map<*, *>>()
                    .orEmpty()
                if (branches.size >= 2) {
                    return branches
                }
            }
        }
        return null
    }

    private fun refKeysOf(layers: List<Map<*, *>>): Set<String> =
        layers.mapNotNullTo(LinkedHashSet(), SensitiveSchemas::refKey)

    private fun formatOf(layers: List<Map<*, *>>): String? =
        layers.firstNotNullOfOrNull { it[FORMAT] as? String }

    private fun join(path: String, name: String): String = if (path.isEmpty()) name else "$path.$name"

    private fun record(out: MutableMap<String, CatalogPathType>, entry: CatalogPathType) {
        val existing = out[entry.path]
        out[entry.path] = if (existing == null) entry else mergePair(existing, entry)
    }

    private fun mergeBranchMaps(maps: List<Map<String, CatalogPathType>>): Map<String, CatalogPathType> {
        val merged = LinkedHashMap<String, CatalogPathType>()
        maps.forEach { map ->
            map.forEach { (_, entry) -> record(merged, entry) }
        }
        return merged
    }

    /**
     * Merges two [CatalogPathType] entries discovered at the same path across genuine union branches or tuple
     * positions. On any `kind` or `arrayDepth` disagreement, degrades cleanly to [CatalogPathType.UNKNOWN] (depth 0)
     * so downstream depth checks skip conflicting union paths instead of falsely rejecting valid references.
     */
    private fun mergePair(left: CatalogPathType, right: CatalogPathType): CatalogPathType {
        if (left == right) return left
        if (left.kind != right.kind || left.arrayDepth != right.arrayDepth || left.kind == CatalogPathType.UNKNOWN) {
            return CatalogPathType(left.path, CatalogPathType.UNKNOWN, valueType = null, format = null, arrayDepth = 0)
        }
        val valueType = if (left.valueType == right.valueType) left.valueType else null
        val format = when {
            valueType == null -> null
            left.format == right.format -> left.format
            valueType == "integer" && left.format in SchemaProperties.LONG_FORMATS && right.format in SchemaProperties.LONG_FORMATS ->
                "int64"
            else -> null
        }
        return CatalogPathType(left.path, left.kind, valueType, format, left.arrayDepth)
    }

    private companion object {
        const val NULL = "null"
        const val FORMAT = "format"
    }
}
