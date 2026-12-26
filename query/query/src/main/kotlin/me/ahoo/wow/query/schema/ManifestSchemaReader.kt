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
import me.ahoo.wow.manifest.Additional
import me.ahoo.wow.manifest.JsonType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.query.resolve.jsonValue
import tools.jackson.databind.JsonNode

/** A tuple's positions, each its own schema ([ManifestSchemaReader.array]). */
private const val PREFIX_ITEMS = "prefixItems"

/**
 * Reads a typed [Schema] of the Manifest's `$defs` ([Schemas]), as `manifest-tools` writes them with Jackson's own
 * serializers, into a [QueryFieldDeclaration]: local `$ref`s (a recursive one is left opaque, and fails when its values
 * hold a sensitive one, which no mask path below it would reach), `anyOf` and `oneOf` as unions (a `null` branch makes
 * the value nullable), `allOf` merged, `type` (a list with `null` is nullable), `properties` and `required`, `items`
 * and `prefixItems`, `additionalProperties`, `enum` and `const`, `title`, `description`, `deprecated`, an `integer` of
 * no Long's format as [QueryValueSchema.bigInteger], the `date`/`date-time` formats as [Temporal.Date], the `duration`
 * format and the `time` format of a time with its offset as [UnorderedText] (the `time` of a `LocalTime`, named by
 * `x-wow-class`, orders as its text), and the `x-wow-*` keywords ([ManifestQueryKeywords]). A `writeOnly` property
 * ([SensitiveSchemas.writeOnly]) is never answered nor published, sensitive or not (#7711): it is left out of the
 * queries, and its object's declaration names it removed, so a masked read and a writer's mask remove a stored value of
 * it, by its name; a shape where that would not be decided ([SensitiveSchemas.removals]) is refused. A property whose
 * name is not a query path segment is left out of the queries, unless it is sensitive, which fails rather than drop the
 * protection.
 *
 * A `const`, or an `enum` without `type`, narrows a scalar: it names the type of its values only where no `type` beside
 * it does, so `allOf` of `{"type": "string"}` and `{"const": "Shelf"}` is a string, as a sealed type's discriminator
 * property reads. Values of another type than the one named conflict ([settled]).
 *
 * @param schemas the Manifest's typed `$defs`, which `$ref`s point into.
 * @param contextName the bounded context of the model, the one an `x-wow-reference` without `context` names.
 * @param strategies resolves the custom mask strategies `x-wow-mask` names.
 * @param queryFacts which model's query facts (`x-wow-alias`, `deprecated`) are read ([ManifestQueryFacts]): masks read
 * none ([ManifestQueryFacts.NONE]); snapshot and events models each ignore the other model's payload-root aliases.
 */
internal class ManifestSchemaReader(
    private val schemas: Schemas,
    private val contextName: String,
    private val strategies: MaskStrategyResolver,
    private val queryFacts: ManifestQueryFacts = ManifestQueryFacts.ALL,
) {
    constructor(
        defs: Map<String, Any?>,
        contextName: String,
        strategies: MaskStrategyResolver,
        queryFacts: ManifestQueryFacts = ManifestQueryFacts.ALL,
    ) : this(Schemas(defs), contextName, strategies, queryFacts)

    private val defs: Map<String, Any?> get() = schemas.defs

    fun declaration(schema: Map<*, *>, field: QueryField<*>): QueryFieldDeclaration =
        declaration(schemas.of(schema), field)

    fun declaration(schema: Schema, field: QueryField<*>): QueryFieldDeclaration {
        unfollowed(schema, field.path)
        writeOnly(schema, field.path)
        return read(schema, field.path, emptySet()).settled(field.path)
    }

    /**
     * Refuses [schema] when it, or a definition it reaches, holds a reference no walk follows, wherever it sits
     * ([SensitiveSchemas.unfollowedFrom]): what the build passes, the reader follows (#7691).
     */
    private fun unfollowed(schema: Schema, field: String) {
        SensitiveSchemas.unfollowedFrom(schema.tree, defs).firstOrNull()?.let { reference ->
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
    private fun writeOnly(schema: Schema, field: String) {
        SensitiveSchemas.removals(schema, field, unions = false) { it.isValidQueryPathSegment() }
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
        val typed = variants.map(schemas::of)
        typed.forEach { unfollowed(it, field.path) }
        typed.forEach { writeOnly(it, field.path) }
        return QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.ARRAY),
            nullable = DeclarationValue.Set(false),
            items = DeclarationValue.Set(
                union(typed.map { read(it, field.path, emptySet()) }, field.path, oneRule = false),
            ),
        ).settled(field.path)
    }

    private fun read(schema: Schema, field: String, resolving: Set<String>): QueryFieldDeclaration {
        // The build refuses the same value (SensitiveSchemas.unread); a Manifest that holds it fails here, closed.
        SensitiveSchemas.unread(schema.tree, defs).firstOrNull()?.let { key ->
            throw QuerySchemaConflictException(
                "Masked query schema holds a @Sensitive value below $key at [$field], which no read walks.",
            )
        }
        val parts = buildList {
            structure(schema, field, resolving)?.let(::add)
            schema.ref?.let { add(reference(it, field, resolving)) }
            schemaList(schema, "allOf", field).forEach { add(read(it, field, resolving)) }
            listOf("anyOf", "oneOf").forEach { composition ->
                val alternatives = schemaList(schema, composition, field)
                if (alternatives.isNotEmpty()) {
                    // The build refuses the same alternatives by the same rule (SensitiveSchemas).
                    SensitiveSchemas.conflict(alternatives)?.let { conflict ->
                        throw QuerySchemaConflictException(
                            "Masked query schema field [$field]: its alternatives $conflict.",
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
        val target = schemas[key]
            ?: throw QuerySchemaConflictException("Manifest schema [$key] is missing from \$defs, at [$field].")
        if (key in resolving) return recursion(key, target, field)
        return read(target, field, resolving + key)
    }

    /**
     * A recursive type's reference, [key] to [target] at [field], not expanded again: opaque, since no path reaches
     * below it. So one whose values hold a sensitive value fails rather than answer that value raw (#7400); the build
     * refuses such a type.
     */
    private fun recursion(key: String, target: Schema, field: String): QueryFieldDeclaration {
        if (SensitiveSchemas.holdsSensitive(target.tree, defs, setOf(key))) {
            throw QuerySchemaConflictException(
                "Masked query schema holds a sensitive value below the recursive reference [$key] at [$field], " +
                    "which no mask path reaches.",
            )
        }
        // Nor does a removal by name reach below it (#7711): the build refuses the same type.
        SensitiveSchemas.writeOnlyIn(target.tree, defs, setOf(key))?.let { name ->
            throw QuerySchemaConflictException(
                "Masked query schema holds the write-only $name below the recursive reference [$key] at [$field], " +
                    "which no read removes below the recursion.",
            )
        }
        return QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
    }

    /** What `type` (or, without it, `properties` / `items`) says, or `null` when the schema states no structure. */
    private fun structure(schema: Schema, field: String, resolving: Set<String>): QueryFieldDeclaration? {
        val types = types(schema, field) ?: return untyped(schema, field, resolving)
        val nullable = JsonType.NULL in types
        val shapes = types.filter { it != JsonType.NULL }.distinct()
        val scalars = shapes.mapNotNull(SCALAR_TYPES::get).toCollection(linkedSetOf())
        val branches = buildList {
            if (scalars.isNotEmpty()) add(scalar(schema, scalars, nullable))
            if (JsonType.OBJECT in shapes) add(obj(schema, field, resolving, nullable))
            if (JsonType.ARRAY in shapes) add(array(schema, field, resolving, nullable))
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
     * The structure a schema without `type` implies by its keywords, of each kind [Schema.structures] says:
     * an object, an array, or, holding the keywords of both, either, as a `type` that names both reads. Else a scalar
     * its `const` or scalar `enum` values narrow, its type left to [settled]; `null` for none.
     */
    private fun untyped(schema: Schema, field: String, resolving: Set<String>): QueryFieldDeclaration? {
        val kinds = schema.structures.map { kind ->
            if (kind == JsonType.OBJECT) {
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

    /** The validated JSON types `type` names, or `null` when the schema has no `type`. */
    private fun types(schema: Schema, field: String): List<JsonType>? = when (val raw = schema["type"]) {
        null -> null
        is String -> listOf(JsonType.parse(raw) ?: invalidManifestSchema(field, "type"))
        is List<*> -> raw.map { item ->
            (item as? String)?.let(JsonType::parse) ?: invalidManifestSchema(field, "type")
        }
        else -> invalidManifestSchema(field, "type")
    }

    private fun scalar(schema: Schema, types: Set<QueryValueType>, nullable: Boolean): QueryFieldDeclaration {
        val format = schema.format
        return QueryFieldDeclaration(
            kind = DeclarationValue.Set(QueryValueKind.SCALAR),
            valueTypes = DeclarationValue.Set(types),
            nullable = DeclarationValue.Set(nullable),
            semanticType = when {
                types != setOf(QueryValueType.STRING) -> DeclarationValue.Unset
                format in DATE_FORMATS -> DeclarationValue.Set(Temporal.Date)
                // A duration, and a time with its offset, are text that does not order as the values it writes.
                format == DURATION_FORMAT || format == TIME_FORMAT && schema.wow.className != LOCAL_TIME ->
                    DeclarationValue.Set(UnorderedText(format))
                else -> DeclarationValue.Unset
            },
            integerWidth = integerWidthOf(format),
        )
    }

    private fun obj(schema: Schema, field: String, resolving: Set<String>, nullable: Boolean?): QueryFieldDeclaration {
        val required = schema.required
        val properties = linkedMapOf<String, QueryFieldDeclaration>()
        // The names the schema declares that no query path names: a closed object holds them too.
        val unqueried = linkedSetOf<String>()
        // Those of them it describes, which a masked value's walk holds to their schemas all the same (#7827).
        val described = linkedMapOf<String, QueryFieldDeclaration>()
        val removed = linkedSetOf<String>()
        (schema["properties"] as? Map<*, *>)?.forEach { (rawName, child) ->
            val name = rawName as String
            val property = schemas.of(child as? Map<*, *> ?: invalidManifestSchema("$field.$name", "schema"))
            // Never answered nor published (#7711): out of the queries, kept among the names a closed object holds,
            // and removed by its name from what is read and published.
            if (SensitiveSchemas.writeOnly(property)) {
                unqueried += name
                removed += name
                return@forEach
            }
            if (!name.isValidQueryPathSegment()) {
                if (SensitiveSchemas.holdsSensitive(property.tree, defs)) {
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
            closed = if (schema.closes) DeclarationValue.Set(unqueried) else DeclarationValue.Unset,
            removed = removed,
            unqueried = described,
        )
    }

    /** The values of an object schema's other properties (`additionalProperties`): null when it allows none. */
    private fun additional(schema: Schema, field: String, resolving: Set<String>): QueryFieldDeclaration? =
        when (val values = schema.additional) {
            is Additional.Of -> read(values.schema, "$field.{key}", resolving)
            Additional.Open -> QueryFieldDeclaration(kind = DeclarationValue.Set(QueryValueKind.UNKNOWN))
            Additional.Closed, Additional.Unsaid -> null
        }

    /**
     * An array whose items are each of what `items` says and what each position of `prefixItems` does: a tuple's
     * positions, as a type id of `include = WRAPPER_ARRAY` writes `[id, value]`, are read as items of any of them, so a
     * sensitive value at one is masked wherever it stands. Of neither, its items are unknown.
     */
    private fun array(
        schema: Schema,
        field: String,
        resolving: Set<String>,
        nullable: Boolean?,
    ): QueryFieldDeclaration {
        val prefix = schemaList(schema, PREFIX_ITEMS, field).map { read(it, field, resolving) }
        val rest = when {
            schema.items != null -> read(schema.items!!, field, resolving)
            schema.itemsClosed -> null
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
                nullable = DeclarationValue.Set(nullable || values.single().nullable.valueOr(false)),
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

    private fun QueryFieldDeclaration.withMetadata(schema: Schema): QueryFieldDeclaration {
        var result = this
        schema.words.title?.let { result = result.copy(title = DeclarationValue.Set(it)) }
        schema.words.description?.let { result = result.copy(description = DeclarationValue.Set(it)) }
        schema.listedValues()?.let { values ->
            result = result.copy(enumValues = DeclarationValue.Set(values))
            schema.enumDescriptions(values)?.let { descriptions ->
                result = result.copy(enumDescriptions = DeclarationValue.Set(descriptions))
            }
        }
        if (queryFacts != ManifestQueryFacts.NONE && schema.words.deprecated) {
            result = result.copy(deprecated = DeclarationValue.Set(QueryDeprecation()))
        }
        return result
    }

    @Suppress("CyclomaticComplexMethod")
    private fun QueryFieldDeclaration.withKeywords(schema: Schema, field: String): QueryFieldDeclaration {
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
            SensitiveSchemas.unmaskable(schema)?.let { reason ->
                throw QuerySchemaConflictException("Masked query schema field [$field] $reason.")
            }
            result = result.withMaskRule(rule, field)
        }
        if (keywords.text()) result = result.withText(field)
        return result
    }

    /** Validated list of child schemas under [keyword]; fails on non-object entries in malformed schemas. */
    private fun schemaList(schema: Schema, keyword: String, field: String): List<Schema> =
        (schema[keyword] as? List<*>).orEmpty().map { entry ->
            schemas.of(entry as? Map<*, *> ?: invalidManifestSchema(field, "schema"))
        }

    /** The values `const` (one) or `enum` lists, `const` first; `null` when the schema has neither. */
    private fun Schema.listedValues(): List<JsonNode>? = values?.map { it.jsonValue() }

    private fun Schema.enumDescriptions(values: List<JsonNode>): Map<JsonNode, String>? {
        val raw = words.enumDescriptions.takeIf { it.isNotEmpty() } ?: return null
        val mapped = linkedMapOf<JsonNode, String>()
        values.forEach { value ->
            val key = if (value.isString) value.asString() else value.toString()
            raw[key]?.takeIf(String::isNotBlank)?.let { mapped[value] = it }
        }
        return mapped.takeIf { it.isNotEmpty() }
    }

    private companion object {
        val SCALAR_TYPES = mapOf(
            JsonType.STRING to QueryValueType.STRING,
            JsonType.INTEGER to QueryValueType.INTEGER,
            JsonType.NUMBER to QueryValueType.DECIMAL,
            JsonType.BOOLEAN to QueryValueType.BOOLEAN,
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
