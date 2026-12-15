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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.resolve.jsonValue
import tools.jackson.databind.JsonNode
import java.util.concurrent.TimeUnit

/**
 * Declares a model's fields in code, in the vocabulary of the capability descriptor: the programmatic source of
 * declarations ([BeanQuerySchemaSource]) beside the Manifest's ([ManifestQuerySchemaSource]), and how tests describe a model.
 */
@InternalWowApi
class QuerySchemaDeclarationBuilder {
    private val fields = linkedMapOf<QueryField<*>, QueryFieldDeclaration>()

    fun field(field: String, block: QueryFieldDeclarationBuilder.() -> Unit) {
        val logicalField = QueryField(field)
        val declaration = QueryFieldDeclarationBuilder().apply(block).build()
        fields[logicalField] = fields[logicalField]
            ?.merge(declaration, field, rejectDifferent = true)
            ?: declaration
    }

    fun build(): QuerySchemaDeclaration = QuerySchemaDeclaration(fields.toMap())
}

/** One field or nested value: its shape (kind, types, nullability, structure) and semantics (enum, time, text). */
@ExperimentalWowApi
class QueryFieldDeclarationBuilder {
    private var kind: DeclarationValue<QueryValueKind> = DeclarationValue.Unset
    private var types: DeclarationValue<Set<QueryValueType>> = DeclarationValue.Unset
    private var nullable: DeclarationValue<Boolean> = DeclarationValue.Unset
    private val enumValues = mutableListOf<JsonNode>()
    private val enumDescriptions = linkedMapOf<JsonNode, String>()
    private var semantic: DeclarationValue<QuerySemanticType?> = DeclarationValue.Unset
    private var description: DeclarationValue<String?> = DeclarationValue.Unset
    private var properties: DeclarationValue<Map<String, QueryFieldDeclaration>> = DeclarationValue.Unset
    private var items: DeclarationValue<QueryFieldDeclaration?> = DeclarationValue.Unset
    private var values: DeclarationValue<QueryFieldDeclaration?> = DeclarationValue.Unset
    private var title: DeclarationValue<String?> = DeclarationValue.Unset
    private var required: DeclarationValue<Boolean> = DeclarationValue.Unset
    private var aliases: DeclarationValue<Set<QueryField<*>>> = DeclarationValue.Unset
    private var deprecated: DeclarationValue<QueryDeprecation?> = DeclarationValue.Unset
    private var text: DeclarationValue<Boolean> = DeclarationValue.Unset

    /**
     * `SCALAR`, `OBJECT` or `ARRAY`; implied by [types], [property]/[values] or [items] when not stated. `OBJECT`
     * also opens a value a lower source declares opaque (kind `UNKNOWN`), so its properties can be declared.
     */
    fun kind(value: QueryValueKind) {
        require(value in DECLARABLE_KINDS) { "Declared kind must be one of $DECLARABLE_KINDS." }
        kind = kind.set(value, "kind")
    }

    fun types(vararg value: QueryValueType) {
        require(value.isNotEmpty() && value.all { it != QueryValueType.OBJECT }) { "Declared types must be scalar." }
        types = types.set(value.toSet(), "types")
    }

    fun nullable(value: Boolean) {
        nullable = nullable.set(value, "nullable")
    }

    /** Adds one declared value, with what it means. */
    fun enumValue(value: Any?, description: String? = null) {
        val node = value.jsonValue()
        require(node !in enumValues) { "Declared enum value [$node] is repeated." }
        enumValues.add(node)
        description?.let { enumDescriptions[node] = it }
    }

    fun semantic(value: QuerySemanticType) {
        semantic = semantic.set(value, "semantic")
    }

    fun temporalEpoch(unit: TimeUnit = TimeUnit.MILLISECONDS) {
        semantic(Temporal.Epoch(unit))
    }

    fun temporalFormatted(pattern: String) {
        semantic(Temporal.Formatted(pattern))
    }

    /** A fixed-point decimal with [scale] fraction digits (`DECIMAL`); sets `exactNumber = true` in descriptors. */
    fun decimal(scale: Int) {
        semantic(NumericFormat.Decimal(scale))
    }

    /**
     * A monetary amount in fixed ISO 4217 [currency], defaulting [scale] to the currency's standard fraction digits
     * (`MONEY`); sets `exactNumber = true` in descriptors.
     */
    @JvmOverloads
    fun money(currency: String, scale: Int? = null) {
        semantic(NumericFormat.Money.of(currency = currency, scale = scale))
    }

    /**
     * A monetary amount whose ISO 4217 currency is held in sibling string field [currencyField] with [scale]
     * fraction digits (`MONEY`); sets `exactNumber = true` in descriptors.
     */
    fun moneyByField(currencyField: String, scale: Int) {
        semantic(NumericFormat.Money.of(currencyField = currencyField, scale = scale))
    }

    /** A numeric length of time counted in [unit] (`DURATION`). */
    @JvmOverloads
    fun duration(unit: TimeUnit = TimeUnit.MILLISECONDS) {
        semantic(TimeSpan(unit))
    }

    /** The value is the id of an aggregate: [aggregateName] of the bounded context [contextName] (`REFERENCE`). */
    @JvmOverloads
    fun reference(contextName: String, aggregateName: String, tenantField: String? = null) {
        semantic(Reference(contextName = contextName, aggregateName = aggregateName, tenantField = tenantField))
    }

    fun description(value: String) {
        description = description.set(value, "description")
    }

    fun title(value: String) {
        title = title.set(value, "title")
    }

    /** Whether every record holds the value; a required value is never missing. */
    fun required(value: Boolean) {
        required = required.set(value, "required")
    }

    /** Other logical paths that name this value, which admission replaces with its own. */
    fun aliases(vararg value: String) {
        aliases = aliases.set(value.mapTo(linkedSetOf(), ::QueryField), "aliases")
    }

    /** Keeps the value only for existing callers; [message] says why, or what to use instead. */
    fun deprecated(message: String? = null) {
        deprecated = deprecated.set(QueryDeprecation(message), "deprecated")
    }

    /**
     * The value is prose a reader searches by words, as `@QueryText` marks it: a backend that indexes text by word
     * indexes it so. Only a string leaf takes it, never an enumeration, a semantic type's value, a sensitive value or a
     * map's values; for a list of strings, mark its [items].
     */
    fun text() {
        text = text.set(true, "text")
    }

    fun property(name: String, block: QueryFieldDeclarationBuilder.() -> Unit) {
        requireQueryPathSegment(name)
        val declaration = QueryFieldDeclarationBuilder().apply(block).build()
        val children = properties.valueOr(emptyMap()).toMutableMap()
        children[name] = children[name]?.merge(declaration, name, true) ?: declaration
        properties = DeclarationValue.Set(children)
    }

    /** The element of an array. */
    fun items(block: QueryFieldDeclarationBuilder.() -> Unit) {
        items(QueryFieldDeclarationBuilder().apply(block).build())
    }

    fun items(value: QueryFieldDeclaration) {
        items = items.set(value, "items")
    }

    /** The value of every key of a map. */
    fun values(block: QueryFieldDeclarationBuilder.() -> Unit) {
        values(QueryFieldDeclarationBuilder().apply(block).build())
    }

    fun values(value: QueryFieldDeclaration) {
        values = values.set(value, "values")
    }

    fun build(): QueryFieldDeclaration = QueryFieldDeclaration(
        kind = kind,
        valueTypes = types,
        nullable = nullable,
        enumValues = if (enumValues.isEmpty()) DeclarationValue.Unset else DeclarationValue.Set(enumValues.toList()),
        enumDescriptions = if (enumValues.isEmpty()) {
            DeclarationValue.Unset
        } else {
            DeclarationValue.Set(
                enumDescriptions.toMap()
            )
        },
        semanticType = semantic,
        description = description,
        title = title,
        required = required,
        properties = properties,
        items = items,
        additionalProperties = values,
        aliases = aliases,
        deprecated = deprecated,
        text = text,
    )

    private fun <T> DeclarationValue<T>.set(value: T, leaf: String): DeclarationValue<T> {
        if (this is DeclarationValue.Set && this.value != value) {
            throw QuerySchemaConflictException("Conflicting query schema field leaf: [$leaf].")
        }
        return DeclarationValue.Set(value)
    }

    private companion object {
        val DECLARABLE_KINDS = setOf(QueryValueKind.SCALAR, QueryValueKind.OBJECT, QueryValueKind.ARRAY)
    }
}

/** The declaration [block] builds. */
@InternalWowApi
fun querySchema(block: QuerySchemaDeclarationBuilder.() -> Unit): QuerySchemaDeclaration =
    QuerySchemaDeclarationBuilder().apply(block).build()

/** The declaration [block] builds for [aggregateType]'s [model]. */
internal fun querySchemaRegistration(
    aggregateType: AggregateType,
    model: QueryModel,
    block: QuerySchemaDeclarationBuilder.() -> Unit,
): QuerySchemaRegistration = QuerySchemaRegistration(
    context = QuerySchemaContext(aggregateType, model),
    declaration = querySchema(block),
)
