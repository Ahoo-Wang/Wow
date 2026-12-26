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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import tools.jackson.databind.JsonNode

/**
 * One immutable logical value shape, shared by backend schema snapshots: its [kind], the scalar [valueTypes], an
 * object's [properties] and [additionalProperties], an array's [items], a union's [alternatives], and what the
 * sources declare about it ([semanticType], [maskRule], [aliases], [deprecated], [text]). The core builds it from the model's
 * sources; a storage adapter reads it, through [LogicalQuerySchema], to report what its storage serves.
 * Collection inputs are snapshotted; mutable enum JSON is detached on read.
 */
@WowSpi
class QueryValueSchema @InternalWowApi constructor(
    val kind: QueryValueKind,
    val title: String? = null,
    val description: String? = null,
    enumValues: List<JsonNode>? = null,
    enumDescriptions: Map<JsonNode, String> = emptyMap(),
    valueTypes: Set<QueryValueType> = if (kind == QueryValueKind.OBJECT) setOf(QueryValueType.OBJECT) else emptySet(),
    properties: Map<String, QueryValueSchema> = emptyMap(),
    val items: QueryValueSchema? = null,
    val additionalProperties: QueryValueSchema? = null,
    alternatives: List<QueryValueSchema> = emptyList(),
    val nullable: Boolean = kind != QueryValueKind.UNION || alternatives.any { it.nullable },
    val required: Boolean = false,
    val semanticType: QuerySemanticType? = null,
    /** The sensitivity of this string value: its level and how responses mask it; `null` when it is not sensitive. */
    val maskRule: MaskRule? = null,
    /** The discriminator value when this value is one variant of a variant payload, such as an event's `bodyType`. */
    val variant: String? = null,
    aliases: Set<QueryField<*>> = emptySet(),
    /** Set when the field is kept only for existing callers. */
    val deprecated: QueryDeprecation? = null,
    /**
     * Whether this string value is prose a reader searches by words (`@QueryText`, the Manifest's `x-wow-text`): a
     * backend that indexes text by word indexes it so, and its model-wide search searches it. Only a single-valued
     * string leaf carries it, never an enumeration, a semantic type's value, a sensitive value or a map's values.
     */
    val text: Boolean = false,
    declaredNames: Set<String>? = null,
    removedNames: Set<String> = emptySet(),
    unqueried: Map<String, QueryValueSchema> = emptyMap(),
    /**
     * The declared width of an integer value (`INT32`, `INT64`, or `UNBOUNDED` for `BigInteger`/`ULong`/unformatted
     * integers); `null` when not stated.
     */
    @property:InternalWowApi
    val integerWidth: IntegerWidth? = null,
) {
    /**
     * Whether this integer may be past a `Long`, a `BigInteger` or a `ULong`: a storage whose index holds 64 bits
     * serves no operation there that reads its value.
     */
    @InternalWowApi
    val bigInteger: Boolean
        get() = integerWidth == IntegerWidth.UNBOUNDED

    /**
     * This object's properties whose names no query path takes (`名字`, `a.b`), by their schemas: no field of the
     * model, each held to its schema by a masked value's walk (`DeclaredOnly`, #7827) as a named property is.
     */
    internal val unqueried: Map<String, QueryValueSchema> = java.util.Collections.unmodifiableMap(
        LinkedHashMap(unqueried)
    )

    /**
     * The names of this object's properties its schema marks write-only (#7711): a masked read and a writer's mask
     * remove them by their name (`DeclaredOnly`), whatever they hold, the object closed or open.
     */
    internal val removedNames: Set<String> = java.util.Collections.unmodifiableSet(LinkedHashSet(removedNames))

    /**
     * The names of every property this object may hold when its schema closes it: its [properties]' and those the
     * schema declares that no query path names. A masked read answers no other (`DeclaredOnly`). Null for an open
     * object, a typed map's or a free one, and for any other value.
     */
    val declaredNames: Set<String>? = declaredNames?.let { java.util.Collections.unmodifiableSet(LinkedHashSet(it)) }

    /** Other logical paths that name this value. */
    val aliases: Set<QueryField<*>> = java.util.Collections.unmodifiableSet(LinkedHashSet(aliases))

    private val enumSnapshot: List<JsonNode>? = enumValues?.map { it.deepCopy() }
    val enumValues: List<JsonNode>?
        get() = enumSnapshot?.map { it.deepCopy() }

    /** What each enum value means, by value; values without a description are absent. */
    val enumDescriptions: Map<JsonNode, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(enumDescriptions))
    val valueTypes: Set<QueryValueType> = java.util.Collections.unmodifiableSet(LinkedHashSet(valueTypes))
    val properties: Map<String, QueryValueSchema> = java.util.Collections.unmodifiableMap(LinkedHashMap(properties))
    val alternatives: List<QueryValueSchema> = java.util.List.copyOf(alternatives)

    val cardinality: QueryCardinality? = when (kind) {
        QueryValueKind.UNKNOWN -> null
        QueryValueKind.ARRAY -> QueryCardinality.MANY
        QueryValueKind.UNION -> this.alternatives.map { it.cardinality }.distinct().singleOrNull()
        else -> QueryCardinality.SINGLE
    }

    init {
        require((kind == QueryValueKind.ARRAY) == (items != null)) { "Only an array value must have items." }
        require(
            kind == QueryValueKind.OBJECT || this.properties.isEmpty() && this.unqueried.isEmpty() && additionalProperties == null
        ) {
            "Only an object value can have named or dynamic properties."
        }
        require(this.declaredNames == null || kind == QueryValueKind.OBJECT && additionalProperties == null) {
            "Only an object value without dynamic properties is closed."
        }
        require((kind == QueryValueKind.UNION) == this.alternatives.isNotEmpty()) {
            "Only a union value must have alternatives."
        }
        when (kind) {
            QueryValueKind.SCALAR -> require(
                this.valueTypes.isNotEmpty() && QueryValueType.OBJECT !in this.valueTypes
            ) {
                "A scalar value requires non-object value types."
            }
            QueryValueKind.OBJECT -> require(this.valueTypes == setOf(QueryValueType.OBJECT)) {
                "An object value requires the object value type."
            }
            else -> require(
                this.valueTypes.isEmpty()
            ) { "Value types belong to scalar or object nodes, not their containers." }
        }
        if (kind == QueryValueKind.NULL) require(nullable) { "A null value must allow null." }
        if (kind == QueryValueKind.UNION) {
            require(this.alternatives.size > 1) { "A union value requires at least two alternatives." }
            require(
                nullable == this.alternatives.any { it.nullable }
            ) { "Union nullability must reflect every alternative." }
        }
        this.properties.keys.forEach(::requireQueryPathSegment)
    }
}

/**
 * Where a storage keeps a logical value for one capability, as its adapter reports it ([of]): the [physicalPath] in
 * the stored record, whose `*` key slots the core fills from the logical path; the native [storageTypes] there, or
 * `null` when the storage does not know them; the [physicalScope], the container whose elements the storage indexes
 * as separate documents (an Elasticsearch `nested` mapping), when there is one; and whether an index backs it
 * ([indexed], for a sort: one the model declares or the storage's own leads with it, after the tenant;
 * [QueryFieldBinding.indexed] says what it means), `null` when the storage does not say. [indexed] never gates a
 * capability: the descriptor publishes it.
 */
@WowSpi
class QueryFieldBindingTemplate @InternalWowApi constructor(
    val physicalPath: QueryPathTemplate,
    storageTypes: Set<QueryStorageType>?,
    val physicalScope: QueryField<*>? = null,
    val indexed: Boolean? = null,
) {
    val storageTypes: Set<QueryStorageType>? = storageTypes?.let {
        java.util.Collections.unmodifiableSet(LinkedHashSet(it))
    }

    init {
        require(this.storageTypes == null || this.storageTypes.isNotEmpty()) { "Known storage types cannot be empty." }
    }

    override fun equals(other: Any?): Boolean = other is QueryFieldBindingTemplate &&
        physicalPath == other.physicalPath && storageTypes == other.storageTypes &&
        physicalScope == other.physicalScope && indexed == other.indexed

    override fun hashCode(): Int =
        31 * (31 * (31 * physicalPath.hashCode() + (storageTypes?.hashCode() ?: 0)) + (physicalScope?.hashCode() ?: 0)) +
            (indexed?.hashCode() ?: 0)

    companion object {
        /** The binding at [physicalPath], of the native [storageTypes] (null: unknown), in [physicalScope]. */
        @JvmStatic
        @JvmOverloads
        fun of(
            physicalPath: QueryPathTemplate,
            storageTypes: Set<QueryStorageType>?,
            physicalScope: QueryField<*>? = null,
            indexed: Boolean? = null,
        ): QueryFieldBindingTemplate = QueryFieldBindingTemplate(physicalPath, storageTypes, physicalScope, indexed)
    }
}

/**
 * What a storage serves at one logical path, as its adapter reports it ([of]): the [bindings], the location each
 * capability it can execute reads, where a projection takes the value from ([projectionPath]) and a response
 * returns it ([responsePath]), `null` where the storage cannot project or return it, which plain-field numeric
 * aggregations round ([rounding]), whether the stored value is itself a binary float ([floating]), and whether the
 * index leaves out strings past its length cap ([skipsOverlong]).
 */
@WowSpi
class QueryValueBindings @InternalWowApi constructor(
    bindings: Map<QueryCapability, QueryFieldBindingTemplate> = emptyMap(),
    val projectionPath: QueryPathTemplate? = null,
    val responsePath: QueryPathTemplate? = null,
    rounding: Map<AggregationFunction, NumericArithmetic> = emptyMap(),
    val floating: Boolean = false,
    val skipsOverlong: Boolean = false,
) {
    val bindings: Map<QueryCapability, QueryFieldBindingTemplate> = java.util.Collections.unmodifiableMap(
        LinkedHashMap(bindings)
    )
    val rounding: Map<AggregationFunction, NumericArithmetic> = java.util.Collections.unmodifiableMap(
        LinkedHashMap(rounding)
    )

    init {
        require(ROUNDABLE_AGGREGATION_FUNCTIONS.containsAll(this.rounding.keys)) {
            "Only $ROUNDABLE_AGGREGATION_FUNCTIONS can declare storage rounding: ${this.rounding.keys}."
        }
    }

    companion object {
        /** The [bindings] of each capability, with projection/response paths and precision/overlong storage facts. */
        @JvmStatic
        @JvmOverloads
        fun of(
            bindings: Map<QueryCapability, QueryFieldBindingTemplate>,
            projectionPath: QueryPathTemplate? = null,
            responsePath: QueryPathTemplate? = null,
            rounding: Map<AggregationFunction, NumericArithmetic> = emptyMap(),
            floating: Boolean = false,
            skipsOverlong: Boolean = false,
        ): QueryValueBindings = QueryValueBindings(
            bindings,
            projectionPath,
            responsePath,
            rounding,
            floating,
            skipsOverlong,
        )
    }
}
