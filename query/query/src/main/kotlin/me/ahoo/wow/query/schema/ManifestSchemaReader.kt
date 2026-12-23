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

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.resolve.jsonValue
import tools.jackson.databind.JsonNode

private const val REF = "\$ref"

/** A tuple's positions, each its own schema ([ManifestSchemaReader.array]). */
private const val PREFIX_ITEMS = "prefixItems"

/**
 * Reads a JSON Schema 2020-12 of the Manifest's `$defs`, as `manifest-tools` writes them with Jackson's own
 * serializers, into a [QueryFieldDeclaration]: local `$ref`s (a recursive one is left opaque, and fails when its values
 * hold a sensitive one, which no mask path below it would reach), `anyOf`
 * and `oneOf` as unions (a `null` branch makes the value nullable), `allOf` merged, `type` (a list with `null` is
 * nullable), `properties` and `required`, `items` and `prefixItems`, `additionalProperties`, `enum` and `const`, `title`,
 * `description`, `deprecated`, the `bigint` format as [QueryValueSchema.bigInteger], the `date`/`date-time` formats as
 * [Temporal.Date], the `duration` format and the `time` format of a time with its offset as [UnorderedText] (the `time`
 * of a `LocalTime`, named by `x-wow-class`, orders as its text), and the `x-wow-*` keywords ([ManifestQueryKeywords]). A
 * `writeOnly` property ([SensitiveSchemas.writeOnly]) is never answered nor published,
 * sensitive or not (#7711): it is left out of the queries, and its object's declaration names it removed, so a masked
 * read and a writer's mask remove a stored value of it, by its name; a shape where that would not be decided
 * ([SensitiveSchemas.removals]) is refused. A property whose name is not a query path segment is left out of the
 * queries, unless it is sensitive, which fails rather than drop the protection.
 *
 * A `const`, or an `enum` without `type`, narrows a scalar: it names the type of its values only where no `type` beside
 * it does, so `allOf` of `{"type": "string"}` and `{"const": "Shelf"}` is a string, as a sealed type's discriminator
 * property reads. Values of another type than the one named conflict ([settled]).
 *
 * @param defs the Manifest's `$defs`, which `$ref`s point into.
 * @param contextName the bounded context of the model, the one an `x-wow-reference` without `context` names.
 * @param strategies resolves the custom mask strategies `x-wow-mask` names.
 * @param queryFacts which model's query facts (`x-wow-alias`, `deprecated`) are read ([ManifestQueryFacts]): masks read
 * none ([ManifestQueryFacts.NONE]); snapshot and events models each ignore the other model's payload-root aliases.
 */
internal class ManifestSchemaReader(
    private val defs: Map<String, Any?>,
    private val contextName: String,
    private val strategies: MaskStrategyResolver,
    private val queryFacts: ManifestQueryFacts = ManifestQueryFacts.ALL,
) {
    fun declaration(schema: Map<*, *>, field: QueryField<*>): QueryFieldDeclaration {
        unfollowed(schema, field.path)
        writeOnly(schema, field.path)
        return read(schema, field.path, emptySet()).settled(field.path)
    }

    /**
     * Refuses [schema] when it, or a definition it reaches, holds a reference no walk follows, wherever it sits
     * ([SensitiveSchemas.unfollowedFrom]): what the build passes, the reader follows (#7691).
     */
    private fun unfollowed(schema: Map<*, *>, field: String) {
        SensitiveSchemas.unfollowedFrom(schema, defs).firstOrNull()?.let { reference ->
            throw QuerySchemaConflictException(
                "Masked query schema refers where no walk follows: $reference, at [$field].",
            )
        }
    }

    /**
     * Refuses [schema] when a write-only property in it could not be removed by its name
     * ([SensitiveSchemas.removals]): the build refuses the same schema, and a Manifest that holds it anyway fails here,
     * closed (#7711). A removal below a union is not asked here: the read side decides it by its own reading, where it
     * joins the alternatives (`DeclaredOnly`), when the model is built.
     */
    private fun writeOnly(schema: Map<*, *>, field: String) {
        SensitiveSchemas.removals(schema, defs, field, unions = false) { it.isValidQueryPathSegment() }
            .firstOrNull()?.let { problem ->
                throw QuerySchemaConflictException(
                    "Masked query schema holds a write-only property no read can leave out: $problem.",
                )
            }
    }

    /**
     * [field] as an array whose items are one of [variants], each read as [declaration] reads a schema and each masked
     * by its own rules: the events model's `events[]`, whose events the gateway masks each by its own event's schema
     * (`EventsQueryModelProfile.masksResponses` is false), so two variants may mask one path by different rules. A
     * union within a variant is masked through, and keeps the one rule a union's response value takes.
     */
    fun variants(variants: List<Map<*, *>>, field: QueryField<*>): QueryFieldDeclaration {
        variants.forEach { unfollowed(it, field.path) }
        variants.forEach { writeOnly(it, field.path) }
        return QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.ARRAY),
            nullable = DeclarationValue.Set(false),
            items = DeclarationValue.Set(
                union(variants.map { read(it, field.path, emptySet()) }, field.path, oneRule = false),
            ),
        ).settled(field.path)
    }

    private fun read(schema: Map<*, *>, field: String, resolving: Set<String>): QueryFieldDeclaration {
        // The build refuses the same value (SensitiveSchemas.unread); a Manifest that holds it fails here, closed.
        SensitiveSchemas.unread(schema, defs).firstOrNull()?.let { key ->
            throw QuerySchemaConflictException(
                "Masked query schema holds a @Sensitive value below $key at [$field], which no read walks.",
            )
        }
        val parts = buildList {
            structure(schema, field, resolving)?.let(::add)
            schema.ref()?.let { add(reference(it, field, resolving)) }
            schema.list("allOf").forEach { add(read(it.asSchema(field), field, resolving)) }
            listOf("anyOf", "oneOf").forEach { composition ->
                schema.list(composition).takeIf { it.isNotEmpty() }?.let { branches ->
                    val alternatives = branches.map { it.asSchema(field) }
                    // The build refuses the same alternatives by the same rule (SensitiveSchemas).
                    SensitiveSchemas.conflict(alternatives, defs)?.let { conflict ->
                        throw QuerySchemaConflictException(
                            "Masked query schema field [$field]: its alternatives $conflict."
                        )
                    }
                    add(union(alternatives.map { read(it, field, resolving) }, field))
                }
            }
        }
        val combined = parts.reduceOrNull { left, right -> left.merge(right, field, true) }
            ?: QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
        return combined.withMetadata(schema).withKeywords(schema, field)
    }

    private fun reference(ref: String, field: String, resolving: Set<String>): QueryFieldDeclaration {
        if (!Manifest.isSchemaRef(ref)) {
            throw QuerySchemaConflictException("Manifest schema reference must point into \$defs: [$ref] at [$field].")
        }
        val key = Manifest.schemaKey(ref)
        val target = defs[key] as? Map<*, *>
            ?: throw QuerySchemaConflictException("Manifest schema [$key] is missing from \$defs, at [$field].")
        if (key in resolving) return recursion(key, target, field)
        return read(target, field, resolving + key)
    }

    /**
     * A recursive type's reference, [key] to [target] at [field], not expanded again: opaque, since no path reaches
     * below it. So one whose values hold a sensitive value fails rather than answer that value raw (#7400); the build
     * refuses such a type.
     */
    private fun recursion(key: String, target: Map<*, *>, field: String): QueryFieldDeclaration {
        if (SensitiveSchemas.holdsSensitive(target, defs, setOf(key))) {
            throw QuerySchemaConflictException(
                "Masked query schema holds a sensitive value below the recursive reference [$key] at [$field], " +
                    "which no mask path reaches.",
            )
        }
        // Nor does a removal by name reach below it (#7711): the build refuses the same type.
        SensitiveSchemas.writeOnlyIn(target, defs, setOf(key))?.let { name ->
            throw QuerySchemaConflictException(
                "Masked query schema holds the write-only $name below the recursive reference [$key] at [$field], " +
                    "which no read removes below the recursion.",
            )
        }
        return QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
    }

    /** What `type` (or, without it, `properties` / `items`) says, or `null` when the schema states no structure. */
    private fun structure(schema: Map<*, *>, field: String, resolving: Set<String>): QueryFieldDeclaration? {
        val types = types(schema, field) ?: return untyped(schema, field, resolving)
        val nullable = "null" in types
        val shapes = types.filter { it != "null" }.distinct()
        shapes.firstOrNull { it !in SCALAR_TYPES && it != "object" && it != "array" }?.let { invalid(field, "type") }
        val scalars = shapes.mapNotNull(SCALAR_TYPES::get).toCollection(linkedSetOf())
        val branches = buildList {
            if (scalars.isNotEmpty()) add(scalar(schema, scalars, nullable))
            if ("object" in shapes) add(obj(schema, field, resolving, nullable))
            if ("array" in shapes) add(array(schema, field, resolving, nullable))
        }
        return when (branches.size) {
            0 -> NULL_BRANCH
            1 -> branches.single()
            else -> union(
                branches.map { it.copy(nullable = DeclarationValue.Set(false)) } +
                    listOfNotNull(NULL_BRANCH.takeIf { nullable }),
                field,
            )
        }
    }

    /**
     * The structure a schema without `type` implies by its keywords, of each kind [SensitiveSchemas.structures] says:
     * an object, an array, or, holding the keywords of both, either, as a `type` that names both reads. Else a scalar
     * its `const` or scalar `enum` values narrow, its type left to [settled]; `null` for none.
     */
    private fun untyped(schema: Map<*, *>, field: String, resolving: Set<String>): QueryFieldDeclaration? {
        val kinds = SensitiveSchemas.structures(schema).map { kind ->
            if (kind == SensitiveSchemas.OBJECT) {
                obj(schema, field, resolving, nullable = null)
            } else {
                array(schema, field, resolving, nullable = null)
            }
        }
        return when {
            kinds.size > 1 -> union(kinds, field)
            kinds.isNotEmpty() -> kinds.single()
            schema.listedValues()?.all { it.isValueNode } == true ->
                QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.SCALAR))
            else -> null
        }
    }

    /** The JSON types `type` names, or `null` when the schema has no `type`. */
    private fun types(schema: Map<*, *>, field: String): List<String>? = when (val type = schema["type"]) {
        null -> null
        is String -> listOf(type)
        is List<*> -> type.map { it as? String ?: invalid(field, "type") }
        else -> invalid(field, "type")
    }

    private fun scalar(schema: Map<*, *>, types: Set<QueryValueType>, nullable: Boolean): QueryFieldDeclaration {
        val format = schema["format"] as? String
        return QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.SCALAR),
            valueTypes = DeclarationValue.Set(types),
            nullable = DeclarationValue.Set(nullable),
            semanticType = when {
                types != setOf(QueryValueType.STRING) -> DeclarationValue.Unset
                format in DATE_FORMATS -> DeclarationValue.Set(Temporal.Date)
                // A duration, and a time with its offset, are text that does not order as the values it writes.
                format == DURATION_FORMAT || format == TIME_FORMAT && schema[CLASS_KEYWORD] != LOCAL_TIME ->
                    DeclarationValue.Set(UnorderedText(format))
                else -> DeclarationValue.Unset
            },
            bigInteger = types == setOf(QueryValueType.INTEGER) && format == "bigint",
        )
    }

    private fun obj(schema: Map<*, *>, field: String, resolving: Set<String>, nullable: Boolean?): QueryFieldDeclaration {
        val required = schema.list("required").mapNotNull { it as? String }.toSet()
        val properties = linkedMapOf<String, QueryFieldDeclaration>()
        // The names the schema declares that no query path names: a closed object holds them too.
        val unqueried = linkedSetOf<String>()
        // Those of them it describes, which a masked value's walk holds to their schemas all the same (#7827).
        val described = linkedMapOf<String, QueryFieldDeclaration>()
        val removed = linkedSetOf<String>()
        (schema["properties"] as? Map<*, *>)?.forEach { (name, child) ->
            name as String
            val property = child.asSchema("$field.$name")
            // Never answered nor published (#7711): out of the queries, kept among the names a closed object holds,
            // and removed by its name from what is read and published.
            if (SensitiveSchemas.writeOnly(property, defs)) {
                unqueried += name
                removed += name
                return@forEach
            }
            if (!name.isValidQueryPathSegment()) {
                if (SensitiveSchemas.holdsSensitive(property, defs)) {
                    throw QuerySchemaConflictException(
                        "Masked query schema property is not a valid QueryField: [$field[\"$name\"]].",
                    )
                }
                unqueried += name
                described[name] = read(property, "$field.$name", resolving)
                return@forEach
            }
            // Only a listed property states it: the `required` of `allOf` is that of all its parts together.
            properties[name] = read(property, "$field.$name", resolving)
                .let { if (name in required) it.copy(required = DeclarationValue.Set(true)) else it }
        }
        val additional = additional(schema, field, resolving)
        return QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.OBJECT),
            valueTypes = DeclarationValue.Set(setOf(QueryValueType.OBJECT)),
            nullable = nullable?.let { DeclarationValue.Set(it) } ?: DeclarationValue.Unset,
            properties = DeclarationValue.Set(properties),
            additionalProperties = additional?.let { DeclarationValue.Set(it) } ?: DeclarationValue.Unset,
            closed = if (schema.closes()) DeclarationValue.Set(unqueried) else DeclarationValue.Unset,
            removed = removed,
            unqueried = described,
        )
    }

    /** The values of an object schema's other properties (`additionalProperties`): null when it allows none. */
    private fun additional(schema: Map<*, *>, field: String, resolving: Set<String>): QueryFieldDeclaration? =
        when (val values = schema["additionalProperties"]) {
            is Map<*, *> -> read(values, "$field.{key}", resolving)
            true -> QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
            else -> null
        }

    /**
     * Whether this object schema closes its object: Wow's reading, not JSON Schema's, which allows any property a
     * schema does not refuse. A class (`x-wow-class`), or a schema that lists `properties`, holds only the properties
     * it declares, unless it allows others (`additionalProperties`, which a typed map and a class Jackson writes more
     * of than its properties carry); a schema of neither, a free object, is open.
     */
    private fun Map<*, *>.closes(): Boolean = SensitiveSchemas.closes(this)

    /**
     * An array whose items are each of what `items` says and what each position of `prefixItems` does: a tuple's
     * positions, as a type id of `include = WRAPPER_ARRAY` writes `[id, value]`, are read as items of any of them, so a
     * sensitive value at one is masked wherever it stands. Of neither, its items are unknown.
     */
    private fun array(
        schema: Map<*, *>,
        field: String,
        resolving: Set<String>,
        nullable: Boolean?
    ): QueryFieldDeclaration {
        val prefix = schema.list(PREFIX_ITEMS).map { read(it.asSchema(field), field, resolving) }
        val rest = when (val tail = schema["items"]) {
            is Map<*, *> -> read(tail, field, resolving)
            false -> null
            // Absent, true, or null items allows any value after the prefix; when the sole prefix position removes a
            // write-only name, add UNKNOWN so DeclaredOnly refuses the union instead of over-removing from later
            // elements (#7747), leaving tuples without removals unchanged.
            else -> QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
                .takeIf { prefix.size == 1 && prefix.single().removesAny() }
        }
        val positions = prefix + listOfNotNull(rest)
        val items = when (positions.size) {
            0 -> QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
            1 -> positions.single()
            else -> union(positions, field)
        }
        return QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.ARRAY),
            nullable = nullable?.let { DeclarationValue.Set(it) } ?: DeclarationValue.Unset,
            items = DeclarationValue.Set(items),
        )
    }

    private fun QueryFieldDeclaration.removesAny(): Boolean =
        removed.isNotEmpty() || childDeclarations().any { it.removesAny() }

    private fun QueryFieldDeclaration.childDeclarations(): List<QueryFieldDeclaration> = buildList {
        addAll(properties.valueOr(emptyMap()).values)
        addAll(unqueried.values)
        items.valueOr(null)?.let(::add)
        additionalProperties.valueOr(null)?.let(::add)
        addAll(alternatives.valueOr(emptyList()))
    }

    /**
     * One value of [branches]: a single non-null branch made nullable by a `null` one, else a union, whose alternatives
     * mask each path by one rule when its response value is masked through it ([oneRule]).
     */
    private fun union(
        branches: List<QueryFieldDeclaration>,
        field: String,
        oneRule: Boolean = true,
    ): QueryFieldDeclaration {
        val nullable = branches.any { it.inferredKind() == QueryValueKind.NULL }
        val values = branches.filter { it.inferredKind() != QueryValueKind.NULL }
        return when (values.size) {
            0 -> NULL_BRANCH
            1 -> values.single().copy(
                nullable = DeclarationValue.Set(nullable || values.single().nullable.valueOr(false))
            )
            else -> {
                val alternatives = values.map { it.copy(nullable = DeclarationValue.Set(false)) }
                if (oneRule) requireConsistentMaskRules(alternatives, field)
                QueryFieldDeclaration(
                    kind = DeclarationValue.Set(QueryValueKind.UNION),
                    alternatives = DeclarationValue.Set(alternatives + listOfNotNull(NULL_BRANCH.takeIf { nullable })),
                )
            }
        }
    }

    private fun QueryFieldDeclaration.withMetadata(schema: Map<*, *>): QueryFieldDeclaration {
        var result = this
        (schema["title"] as? String)?.let { result = result.copy(title = DeclarationValue.Set(it)) }
        (schema["description"] as? String)?.let { result = result.copy(description = DeclarationValue.Set(it)) }
        schema.listedValues()?.let { values ->
            result = result.copy(enumValues = DeclarationValue.Set(values))
            schema.enumDescriptions(values)?.let { descriptions ->
                result = result.copy(enumDescriptions = DeclarationValue.Set(descriptions))
            }
        }
        if (queryFacts != ManifestQueryFacts.NONE && schema["deprecated"] == true) {
            result = result.copy(deprecated = DeclarationValue.Set(QueryDeprecation()))
        }
        return result
    }

    @Suppress("CyclomaticComplexMethod")
    private fun QueryFieldDeclaration.withKeywords(schema: Map<*, *>, field: String): QueryFieldDeclaration {
        val keywords = ManifestKeywords(schema, field)
        val semantics = listOfNotNull(
            keywords.temporal(),
            keywords.decimal(),
            keywords.money(),
            keywords.duration(),
            keywords.reference(contextName),
        )
        if (semantics.size > 1) {
            throw QuerySchemaConflictException("A field has one semantic type: [$field] declares several.")
        }
        var result = when (val semantic = semantics.singleOrNull()) {
            null -> this
            is Temporal -> withTemporal(semantic, field)
            else -> withScalarSemantic(semantic, field)
        }
        keywords.aliases(queryFacts)?.let { result = result.copy(aliases = DeclarationValue.Set(it)) }
        keywords.maskRule(strategies)?.let { rule ->
            // The build refuses a sensitive value no read masks by the same rule (SensitiveSchemas).
            SensitiveSchemas.unmaskable(schema, defs)?.let { reason ->
                throw QuerySchemaConflictException("Masked query schema field [$field] $reason.")
            }
            result = result.withMaskRule(rule, field)
        }
        if (keywords.text()) result = result.withText(field)
        return result
    }

    private fun Map<*, *>.ref(): String? = this[REF] as? String

    /** The values `const` (one) or `enum` lists, `const` first; `null` when the schema has neither. */
    private fun Map<*, *>.listedValues(): List<JsonNode>? = when {
        "const" in this -> listOf(this["const"].jsonValue())
        else -> (this["enum"] as? List<*>)?.map { it.jsonValue() }
    }

    private fun Map<*, *>.enumDescriptions(values: List<JsonNode>): Map<JsonNode, String>? {
        val raw = this[SchemaDialect.ENUM_DESCRIPTIONS] as? Map<*, *> ?: return null
        val mapped = linkedMapOf<JsonNode, String>()
        values.forEach { value ->
            val key = if (value.isString) value.asString() else value.toString()
            (raw[key] as? String)?.takeIf(String::isNotBlank)?.let { mapped[value] = it }
        }
        return mapped.takeIf { it.isNotEmpty() }
    }

    private fun Map<*, *>.list(key: String): List<*> = this[key] as? List<*> ?: emptyList<Any?>()

    private fun Any?.asSchema(field: String): Map<*, *> = this as? Map<*, *> ?: invalid(field, "schema")

    private companion object {
        val SCALAR_TYPES = mapOf(
            "string" to QueryValueType.STRING,
            "integer" to QueryValueType.INTEGER,
            "number" to QueryValueType.DECIMAL,
            "boolean" to QueryValueType.BOOLEAN,
        )
        val DATE_FORMATS = setOf("date", "date-time")
        const val DURATION_FORMAT = "duration"
        const val TIME_FORMAT = "time"

        /**
         * The one class `format: time` holds that orders as its text: a time with no offset, its hour, minute and second
         * at fixed widths. Its fraction varies in length, and it still orders: the fraction is left-aligned, and a text
         * that is a prefix of another is the smaller value (`10:00:00.5` before `10:00:00.51`).
         */
        const val LOCAL_TIME = "java.time.LocalTime"
        val NULL_BRANCH = QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.NULL),
            nullable = DeclarationValue.Set(true),
        )
    }
}

/**
 * This declaration with each scalar's value types settled by its `const` or `enum` values ([ManifestSchemaReader]):
 * a scalar no `type` named takes the types of its values; one whose values are not all of the types named is a
 * conflict, as a `string` that is a numeric `const` would be.
 */
private fun QueryFieldDeclaration.settled(field: String): QueryFieldDeclaration {
    val values = enumValues.valueOr(null).orEmpty().filterNot { it.isNull }
    val types = when {
        kind != DeclarationValue.Set(QueryValueKind.SCALAR) || values.isEmpty() -> valueTypes
        valueTypes is DeclarationValue.Set -> valueTypes.also { named ->
            if (values.any { value -> named.value.none { value.fits(it) } }) {
                throw QuerySchemaConflictException("Conflicting query schema declaration: [$field.enumValues].")
            }
        }
        else -> DeclarationValue.Set(values.map { it.valueType() }.toCollection(linkedSetOf()))
    }
    return copyRemoving(
        removed,
        valueTypes = types,
        unqueried = unqueried.mapValues { (name, property) -> property.settled("$field.$name") },
        properties = properties.mapSet { it.mapValues { (name, property) -> property.settled("$field.$name") } },
        items = items.mapSet { it?.settled(field) },
        additionalProperties = additionalProperties.mapSet { it?.settled("$field.{key}") },
        alternatives = alternatives.mapSet { branches -> branches.map { it.settled(field) } },
    )
}

private fun <T> DeclarationValue<T>.mapSet(transform: (T) -> T): DeclarationValue<T> = when (this) {
    is DeclarationValue.Set -> DeclarationValue.Set(transform(value))
    DeclarationValue.Unset -> this
}

/** The value type of a scalar JSON value: a whole number is an integer. */
private fun JsonNode.valueType(): QueryValueType = when {
    isString -> QueryValueType.STRING
    isBoolean -> QueryValueType.BOOLEAN
    isIntegralNumber || isNumber && decimalValue().stripTrailingZeros().scale() <= 0 -> QueryValueType.INTEGER
    else -> QueryValueType.DECIMAL
}

/** Whether this scalar JSON value is one of [type]: an integer is a decimal too. */
private fun JsonNode.fits(type: QueryValueType): Boolean = when (val own = valueType()) {
    QueryValueType.INTEGER -> type == QueryValueType.INTEGER || type == QueryValueType.DECIMAL
    else -> own == type
}

private fun invalid(field: String, keyword: String): Nothing =
    throw QuerySchemaConflictException("Invalid Manifest schema [$keyword] at [$field].")

/**
 * The values of a map, an object of dynamic keys with no named property, or `null` when this declaration is no map:
 * an annotation on a map property is about its values, as on a collection it is about its items.
 */
private fun QueryFieldDeclaration.mapValues(): QueryFieldDeclaration? =
    additionalProperties.valueOr(null)?.takeIf {
        inferredKind() == QueryValueKind.OBJECT && properties.valueOr(emptyMap()).isEmpty()
    }

/**
 * Applies a numeric format, a duration or a reference to every non-null leaf (an array's items, a map's values, a
 * union's alternatives), which must be a scalar; the schema checks the leaf's type and any sibling field the semantic
 * type names.
 */
private fun QueryFieldDeclaration.withScalarSemantic(
    semantic: QuerySemanticType,
    field: String,
): QueryFieldDeclaration = when (inferredKind()) {
    QueryValueKind.ARRAY -> copy(
        items = DeclarationValue.Set(items.valueOr(null)!!.withScalarSemantic(semantic, field)),
    )
    QueryValueKind.UNION -> copy(
        alternatives = DeclarationValue.Set(
            alternatives.valueOr(emptyList()).map { branch ->
                if (branch.inferredKind() == QueryValueKind.NULL) branch else branch.withScalarSemantic(semantic, field)
            },
        ),
    )
    QueryValueKind.SCALAR -> copy(semanticType = DeclarationValue.Set(semantic))
    else -> mapValues()?.let { values ->
        copy(additionalProperties = DeclarationValue.Set(values.withScalarSemantic(semantic, "$field.{key}")))
    } ?: throw QuerySchemaConflictException("A semantic type requires a scalar field, but [$field] is not.")
}

/**
 * Applies a declared time encoding to every non-null leaf (an array's items, a map's values, a union's alternatives),
 * which must have its JSON wire type.
 */
private fun QueryFieldDeclaration.withTemporal(temporal: Temporal, field: String): QueryFieldDeclaration {
    val wire = if (temporal is Temporal.Formatted) QueryValueType.STRING else QueryValueType.INTEGER
    return when (inferredKind()) {
        QueryValueKind.ARRAY -> copy(
            items = DeclarationValue.Set(items.valueOr(null)!!.withTemporal(temporal, field)),
        )
        QueryValueKind.UNION -> copy(
            alternatives = DeclarationValue.Set(
                alternatives.valueOr(emptyList()).map { branch ->
                    if (branch.inferredKind() == QueryValueKind.NULL) branch else branch.withTemporal(temporal, field)
                },
            ),
        )
        QueryValueKind.SCALAR -> {
            if (valueTypes.valueOr(emptySet()) != setOf(wire)) {
                throw QuerySchemaConflictException(
                    "${ManifestQueryKeywords.TEMPORAL} on [$field] requires the ${wire.value.lowercase()} JSON type.",
                )
            }
            copy(semanticType = DeclarationValue.Set(temporal))
        }
        else -> mapValues()?.let { values ->
            copy(additionalProperties = DeclarationValue.Set(values.withTemporal(temporal, "$field.{key}")))
        } ?: throw QuerySchemaConflictException(
            "${ManifestQueryKeywords.TEMPORAL} on [$field] requires the ${wire.value.lowercase()} JSON type.",
        )
    }
}

/**
 * Puts [rule] on the string values this declaration holds: here when it is a string domain (strings, possibly in
 * nested arrays), else on the values of a map, else on each non-null alternative. Any other shape fails closed: the
 * value would otherwise be left unprotected.
 */
private fun QueryFieldDeclaration.withMaskRule(rule: MaskRule, field: String): QueryFieldDeclaration {
    if (isMaskDomain(rule)) return clearDescendantMaskRules().copy(maskRule = DeclarationValue.Set(rule))
    mapValues()?.let { values ->
        return copy(additionalProperties = DeclarationValue.Set(values.withMaskRule(rule, "$field.{key}")))
    }
    if (inferredKind() == QueryValueKind.UNION) {
        return copy(
            alternatives = DeclarationValue.Set(
                alternatives.valueOr(emptyList()).map { branch ->
                    if (branch.inferredKind() == QueryValueKind.NULL) branch else branch.withMaskRule(rule, field)
                },
            ),
        )
    }
    throw QuerySchemaConflictException("Masked query schema field must have STRING value type: [$field].")
}

private fun QueryFieldDeclaration.clearDescendantMaskRules(): QueryFieldDeclaration = copy(
    maskRule = DeclarationValue.Unset,
    items = items.mapSet { it?.clearDescendantMaskRules() },
    alternatives = alternatives.mapSet { branches -> branches.map { it.clearDescendantMaskRules() } },
)

/**
 * Marks the string values this declaration holds as text a reader searches by words: here when it is a string, else
 * an array's items or a union's alternatives. A map's values are matched by key, and any other value holds no words:
 * both fail the build. What a string may not be besides (an enumeration, a semantic type's, a sensitive one) is the
 * schema's own check ([requireTextValues]), which a declaration in code meets too.
 */
private fun QueryFieldDeclaration.withText(field: String): QueryFieldDeclaration = when (inferredKind()) {
    QueryValueKind.ARRAY -> copy(items = DeclarationValue.Set(items.valueOr(null)!!.withText(field)))
    QueryValueKind.UNION -> copy(
        alternatives = DeclarationValue.Set(
            alternatives.valueOr(emptyList()).map { branch ->
                if (branch.inferredKind() == QueryValueKind.NULL) branch else branch.withText(field)
            },
        ),
    )
    QueryValueKind.SCALAR -> if (valueTypes.valueOr(emptySet()) == setOf(QueryValueType.STRING)) {
        copy(text = DeclarationValue.Set(true))
    } else {
        throw QuerySchemaConflictException(
            "${ManifestQueryKeywords.TEXT} on [$field] requires a string field or an array of strings.",
        )
    }
    else -> throw QuerySchemaConflictException(
        if (mapValues() != null) {
            "${ManifestQueryKeywords.TEXT} on [$field] requires a string field or an array of strings, not a map."
        } else {
            "${ManifestQueryKeywords.TEXT} on [$field] requires a string field or an array of strings."
        },
    )
}

/** Alternatives of one value must not mask the same path differently: a response value takes one rule. */
private fun requireConsistentMaskRules(alternatives: List<QueryFieldDeclaration>, field: String) {
    val rules = mutableMapOf<List<String>, MaskRule>()
    fun collect(value: QueryFieldDeclaration, path: List<String>) {
        value.maskRule.valueOr(null)?.let { rule ->
            if (rules.putIfAbsent(path, rule)?.let { it != rule } == true) {
                throw QuerySchemaConflictException("Conflicting query schema declaration: [$field.maskRule].")
            }
        }
        value.properties.valueOr(emptyMap()).forEach { (name, child) -> collect(child, path + name) }
        value.items.valueOr(null)?.let { collect(it, path + "[]") }
        value.additionalProperties.valueOr(null)?.let { collect(it, path + "{}") }
        value.alternatives.valueOr(emptyList()).forEach { collect(it, path) }
    }
    alternatives.forEach { collect(it, emptyList()) }
}
