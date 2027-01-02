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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.concurrent.ConcurrentHashMap

/** The seven primitive JSON Schema 2020-12 type names. */
@InternalWowApi
enum class JsonType(val keyword: String, val isScalar: Boolean) {
    STRING("string", isScalar = true),
    INTEGER("integer", isScalar = true),
    NUMBER("number", isScalar = true),
    BOOLEAN("boolean", isScalar = true),
    OBJECT("object", isScalar = false),
    ARRAY("array", isScalar = false),
    NULL("null", isScalar = false),
    ;

    @InternalWowApi
    companion object {
        private val BY_KEYWORD: Map<String, JsonType> = entries.associateBy { it.keyword }

        /** The [JsonType] for [keyword], or `null` when unknown. */
        fun parse(keyword: String): JsonType? = BY_KEYWORD[keyword]

        /** The JSON type of a scalar [value] listed in `const` or `enum`. */
        fun ofValue(value: Any?): JsonType = when (value) {
            is String -> STRING
            is Boolean -> BOOLEAN
            is Int, is Long -> INTEGER
            is Number -> NUMBER
            else -> NULL
        }
    }
}

/** What a schema says about undeclared object properties (`additionalProperties`). */
@InternalWowApi
sealed interface Additional {
    /** `additionalProperties` is absent. */
    @InternalWowApi
    data object Unsaid : Additional

    /** `additionalProperties: false`. */
    @InternalWowApi
    data object Closed : Additional

    /** `additionalProperties: true`. */
    @InternalWowApi
    data object Open : Additional

    /** `additionalProperties` is a subschema describing each dynamic value. */
    @InternalWowApi
    data class Of(val schema: Schema) : Additional
}

/** One direct walked subschema child of a [Schema] (`$ref`, `allOf`, `anyOf`/`oneOf`, `properties`, `items`/`prefixItems`, `additionalProperties`). */
@InternalWowApi
sealed interface SchemaChild {
    val schema: Schema

    /** The `$defs` target referenced by `$ref` under [key]. */
    @InternalWowApi
    class Ref(val key: String, override val schema: Schema) : SchemaChild

    /** A conjunction member (`allOf`). */
    @InternalWowApi
    class Part(override val schema: Schema) : SchemaChild

    /** An alternative branch (`anyOf` or `oneOf`). */
    @InternalWowApi
    class Alternative(override val schema: Schema) : SchemaChild

    /** A declared object property [name] (`properties`). */
    @InternalWowApi
    class Property(val name: String, override val schema: Schema) : SchemaChild

    /** An array element schema (`items` or `prefixItems`). */
    @InternalWowApi
    class Item(override val schema: Schema) : SchemaChild

    /** A dynamic map value schema (`additionalProperties` when a schema object). */
    @InternalWowApi
    class MapValue(override val schema: Schema) : SchemaChild

    /** The path to this child below [parent] (`parent.name`, `parent[]`, `parent{}`, or `parent`). */
    fun pathFrom(parent: String): String = when (this) {
        is Property -> if (parent.isEmpty()) name else "$parent.$name"
        is Item -> "$parent[]"
        is MapValue -> "$parent{}"
        is Ref, is Part, is Alternative -> parent
    }

    /** The set of resolving `$defs` keys when descending into this child from [resolving]. */
    fun resolvingFrom(resolving: Set<String>): Set<String> = if (this is Ref) resolving + key else resolving
}

/** Typed view of the validation bounds and constraints on a [Schema]. */
@InternalWowApi
class SchemaBounds internal constructor(private val tree: Map<String, Any?>) {
    val minLength: Long? get() = (tree["minLength"] as? Number)?.toLong()
    val maxLength: Long? get() = (tree["maxLength"] as? Number)?.toLong()
    val minItems: Long? get() = (tree["minItems"] as? Number)?.toLong()
    val maxItems: Long? get() = (tree["maxItems"] as? Number)?.toLong()
    val minProperties: Long? get() = (tree["minProperties"] as? Number)?.toLong()
    val maxProperties: Long? get() = (tree["maxProperties"] as? Number)?.toLong()
    val minimum: Number? get() = tree["minimum"] as? Number
    val exclusiveMinimum: Number? get() = tree["exclusiveMinimum"] as? Number
    val maximum: Number? get() = tree["maximum"] as? Number
    val exclusiveMaximum: Number? get() = tree["exclusiveMaximum"] as? Number
    val pattern: String? get() = tree["pattern"] as? String
    val multipleOf: Number? get() = tree["multipleOf"] as? Number
}

/** Typed view of the annotation keywords on a [Schema]. */
@InternalWowApi
class SchemaWords internal constructor(private val tree: Map<String, Any?>) {
    val comment: String? get() = tree["\$comment"] as? String
    val title: String? get() = tree["title"] as? String
    val description: String? get() = tree["description"] as? String
    val enumDescriptions: Map<String, String>
        get() = (tree[SchemaDialect.ENUM_DESCRIPTIONS] as? Map<*, *>)?.entries
            ?.mapNotNull { (k, v) -> (v as? String)?.let { k.toString() to it } }
            ?.toMap(LinkedHashMap())
            .orEmpty()
    val hasDefault: Boolean get() = "default" in tree
    val defaultValue: Any? get() = tree["default"]
    val examples: List<Any?> get() = (tree["examples"] as? List<*>).orEmpty()
    val deprecated: Boolean get() = tree["deprecated"] == true
    val readOnly: Boolean get() = tree["readOnly"] == true
    val writeOnly: Boolean get() = tree["writeOnly"] == true
}

/**
 * Read-only typed view over a Manifest's `$defs` ([defs]), resolving `#/$defs/<key>` references once per Manifest.
 * Untrusted input validation ([SchemaDialectCheck]) and structural rewrites ([SchemaWalk]) stay on the raw tree.
 */
@InternalWowApi
class Schemas(val defs: Map<String, Any?>) {
    private val cache = ConcurrentHashMap<String, Schema>()

    /** Every key declared in [defs]. */
    val keys: Set<String> get() = defs.keys

    /** Whether [defs] declares [key]. */
    operator fun contains(key: String): Boolean = key in defs

    /** The typed [Schema] for [key], or `null` when absent or not a schema object. */
    operator fun get(key: String): Schema? {
        cache[key]?.let { return it }
        val raw = defs[key] as? Map<*, *> ?: return null
        return cache.computeIfAbsent(key) { Schema(raw, this) }
    }

    /** The typed [Schema] addressed by [ref] (`#/$defs/<key>`), or `null` when not a local ref or absent. */
    fun at(ref: String): Schema? = if (Manifest.isSchemaRef(ref)) get(Manifest.schemaKey(ref)) else null

    /** Wraps an inline or ad-hoc schema object [raw] backed by this [Schemas] for `$ref` resolution. */
    fun of(raw: Map<*, *>): Schema = Schema(raw, this)

    /** The `x-wow-class` binary class name of [key], or `null` when absent. */
    fun classNameOf(key: String): String? = get(key)?.wow?.className

    /** The `x-wow-class` binary class name addressed by [ref] (`#/$defs/<key>`), or `null` when absent. */
    fun classNameAt(ref: String): String? = at(ref)?.wow?.className

    @InternalWowApi
    companion object {
        /** Shared empty [Schemas] view for wrapping standalone schema maps without `$defs`. */
        val EMPTY: Schemas = Schemas(emptyMap())
    }
}

/**
 * Typed read-only view of one JSON Schema 2020-12 node in Wow's closed dialect ([SchemaDialect]).
 * Keeps the backing raw [tree] for diagnostics and structural rewrites while giving every dialect keyword a typed
 * accessor.
 */
@InternalWowApi
class Schema internal constructor(
    raw: Map<*, *>,
    internal val owner: Schemas,
) {
    /** The raw JSON map backing this schema node. */
    val tree: Map<String, Any?> = stringKeyed(raw)

    /** Raw `$ref` string, or `null` when absent. */
    val ref: String? get() = tree[REF] as? String

    /** The local `$defs` key referenced by [ref] (`#/$defs/<key>`), or `null`. */
    val refKey: String? get() = ref?.takeIf(Manifest::isSchemaRef)?.let(Manifest::schemaKey)

    /** The target [Schema] of [refKey] in [owner], or `null`. */
    val target: Schema? get() = refKey?.let(owner::get)

    /** Whether this node explicitly declares `type`. */
    val hasType: Boolean get() = TYPE in tree

    /** Parsed primitive JSON types named by `type`; empty when absent or unparseable. */
    val types: Set<JsonType> by lazy(LazyThreadSafetyMode.PUBLICATION) { parseTypes(tree[TYPE]) }

    /** Whether this node declares `const` (which may hold `null`). */
    val hasConst: Boolean get() = CONST in tree

    /** Value of `const`, or `null` when absent or `const: null`. */
    val constValue: Any? get() = tree[CONST]

    /** Values listed by `enum`, or `null` when absent. */
    val enumValues: List<Any?>? get() = tree[ENUM] as? List<*>

    /** Listed values: `listOf(constValue)` when `const` is present, else `enumValues`. */
    val values: List<Any?>? get() = if (hasConst) listOf(constValue) else enumValues

    /** The `format` string, or `null`. */
    val format: String? get() = tree[FORMAT] as? String

    /** Whether `uniqueItems` is `true`. */
    val uniqueItems: Boolean get() = tree[UNIQUE_ITEMS] == true

    /** Validation bounds and constraints. */
    val bounds: SchemaBounds by lazy(LazyThreadSafetyMode.PUBLICATION) { SchemaBounds(tree) }

    /** Annotation keywords (`title`, `description`, `deprecated`, `readOnly`, `writeOnly`, ...). */
    val words: SchemaWords by lazy(LazyThreadSafetyMode.PUBLICATION) { SchemaWords(tree) }

    /** Typed `x-wow-*` keywords. */
    val wow: WowKeywords by lazy(LazyThreadSafetyMode.PUBLICATION) { WowKeywords(tree) }

    /** Declared object properties keyed by JSON property name. */
    val properties: Map<String, Schema> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        (tree[PROPERTIES] as? Map<*, *>)?.entries
            ?.mapNotNull { (k, v) -> (v as? Map<*, *>)?.let { k.toString() to owner.of(it) } }
            ?.toMap(LinkedHashMap())
            .orEmpty()
    }

    /** Required property names listed by `required`. */
    val required: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        (tree[REQUIRED] as? List<*>)?.mapNotNullTo(LinkedHashSet()) { it as? String }.orEmpty()
    }

    /** Array item subschema when `items` is a schema object; `null` when absent or `false`. */
    val items: Schema? get() = (tree[ITEMS] as? Map<*, *>)?.let(owner::of)

    /** Whether `items` is `false` (closed tuple). */
    val itemsClosed: Boolean get() = tree[ITEMS] == false

    /** Tuple position schemas (`prefixItems`). */
    val prefixItems: List<Schema> by lazy(LazyThreadSafetyMode.PUBLICATION) { schemaList(PREFIX_ITEMS) }

    /** Map key schema (`propertyNames`), or `null`. */
    val propertyNames: Schema? get() = (tree[PROPERTY_NAMES] as? Map<*, *>)?.let(owner::of)

    /** What this schema says about undeclared object properties (`additionalProperties`). */
    val additional: Additional by lazy(LazyThreadSafetyMode.PUBLICATION) {
        when (val value = tree[ADDITIONAL]) {
            false -> Additional.Closed
            true -> Additional.Open
            is Map<*, *> -> Additional.Of(owner.of(value))
            else -> Additional.Unsaid
        }
    }

    /** Conjunction members (`allOf`). */
    val parts: List<Schema> by lazy(LazyThreadSafetyMode.PUBLICATION) { schemaList(ALL_OF) }

    /** `anyOf` branches. */
    val anyOf: List<Schema> by lazy(LazyThreadSafetyMode.PUBLICATION) { schemaList(ANY_OF) }

    /** `oneOf` branches. */
    val oneOf: List<Schema> by lazy(LazyThreadSafetyMode.PUBLICATION) { schemaList(ONE_OF) }

    /** All alternative branches (`anyOf` followed by `oneOf`). */
    val alternatives: List<Schema> get() = anyOf + oneOf

    /**
     * Whether this node is a pure `null` alternative (`type: "null"` or `type: ["null", ...]`), matching
     * [SensitiveSchemas.isNullAlternative].
     */
    val isNullAlternative: Boolean
        get() = when (val type = tree[TYPE]) {
            JsonType.NULL.keyword -> true
            is List<*> -> type.isNotEmpty() && type.all { it == JsonType.NULL.keyword }
            else -> false
        }

    /**
     * Structural kinds ([JsonType.OBJECT] and/or [JsonType.ARRAY]) this node represents: from `type` when present, or
     * inferred from `properties`/`additionalProperties` and `items`/`prefixItems` when absent.
     */
    val structures: Set<JsonType>
        get() = buildSet {
            val named = if (hasType) types else null
            if (named?.contains(JsonType.OBJECT) ?: (PROPERTIES in tree || ADDITIONAL in tree)) add(JsonType.OBJECT)
            if (named?.contains(JsonType.ARRAY) ?: (ITEMS in tree || PREFIX_ITEMS in tree)) add(JsonType.ARRAY)
        }

    /**
     * Whether this schema, as an object, holds no name but those it declares, as the reader reads it: a class
     * (`x-wow-class`) or a schema that lists `properties`, which allows no others (`additionalProperties` absent or
     * `false`), and one that says it allows no other (`additionalProperties: false`) whatever else it says. A `data
     * object` of a sealed type, a class of no property, is closed.
     */
    val closes: Boolean
        get() = additional == Additional.Closed ||
            (wow.className != null || PROPERTIES in tree) && additional == Additional.Unsaid

    /**
     * Effective JSON types of this single layer: explicit `type`, else `const`/`enum` value types, else [structures];
     * `null` when none is implied.
     */
    fun effectiveTypes(): Set<JsonType>? = when {
        hasType -> types
        values != null -> values!!.mapTo(LinkedHashSet(), JsonType::ofValue)
        else -> structures.takeIf { it.isNotEmpty() }
    }

    /**
     * This node followed by its `$ref` target, `allOf` parts, and any sole non-null branch of `anyOf`/`oneOf`, in
     * lookup order, guarding against reference cycles via [resolving].
     */
    fun layers(resolving: Set<String> = emptySet()): List<Schema> = buildList {
        add(this@Schema)
        refKey?.takeIf { it !in resolving }?.let { key ->
            owner[key]?.let { addAll(it.layers(resolving + key)) }
        }
        val singleBranches = listOf(anyOf, oneOf).mapNotNull { group ->
            group.filterNot { it.isNullAlternative }.singleOrNull()
        }
        (parts + singleBranches).forEach { addAll(it.layers(resolving)) }
    }

    /**
     * Direct walked subschema children of this [Schema]: its `$ref` target (when not in [resolving]), `allOf` [parts],
     * `anyOf`/`oneOf` [alternatives], `properties`, `items`, `prefixItems`, and `additionalProperties` schema.
     */
    fun children(resolving: Set<String> = emptySet()): List<SchemaChild> = buildList {
        refKey?.takeIf { it !in resolving }?.let { key ->
            owner[key]?.let { add(SchemaChild.Ref(key, it)) }
        }
        parts.forEach { add(SchemaChild.Part(it)) }
        alternatives.forEach { add(SchemaChild.Alternative(it)) }
        properties.forEach { (name, child) -> add(SchemaChild.Property(name, child)) }
        items?.let { add(SchemaChild.Item(it)) }
        prefixItems.forEach { add(SchemaChild.Item(it)) }
        (additional as? Additional.Of)?.let { add(SchemaChild.MapValue(it.schema)) }
    }

    /** Raw lookup for a keyword on [tree]. */
    operator fun get(keyword: String): Any? = tree[keyword]

    private fun schemaList(keyword: String): List<Schema> =
        (tree[keyword] as? List<*>)?.mapNotNull { (it as? Map<*, *>)?.let(owner::of) }.orEmpty()

    private companion object {
        private const val REF = "\$ref"
        private const val TYPE = "type"
        private const val ENUM = "enum"
        private const val CONST = "const"
        private const val FORMAT = "format"
        private const val UNIQUE_ITEMS = "uniqueItems"
        private const val PROPERTIES = "properties"
        private const val REQUIRED = "required"
        private const val ITEMS = "items"
        private const val PREFIX_ITEMS = "prefixItems"
        private const val PROPERTY_NAMES = "propertyNames"
        private const val ADDITIONAL = "additionalProperties"
        private const val ALL_OF = "allOf"
        private const val ANY_OF = "anyOf"
        private const val ONE_OF = "oneOf"

        @Suppress("UNCHECKED_CAST")
        private fun stringKeyed(raw: Map<*, *>): Map<String, Any?> {
            if (raw.keys.all { it is String }) return raw as Map<String, Any?>
            return LinkedHashMap<String, Any?>(raw.size).also { out ->
                raw.forEach { (k, v) -> out[k.toString()] = v }
            }
        }

        private fun parseTypes(raw: Any?): Set<JsonType> = when (raw) {
            is String -> JsonType.parse(raw)?.let(::setOf).orEmpty()
            is List<*> -> raw.mapNotNullTo(LinkedHashSet()) { (it as? String)?.let(JsonType::parse) }
            else -> emptySet()
        }
    }
}
