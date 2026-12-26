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

import me.ahoo.wow.api.query.QueryValueKind

/**
 * This declaration with each scalar's value types settled by its `const` or `enum` values ([ManifestSchemaReader]):
 * a scalar no `type` named takes the types of its values; one whose values are not all of the types named is a
 * conflict, as a `string` that is a numeric `const` would be.
 */
internal fun QueryFieldDeclaration.settled(field: String): QueryFieldDeclaration {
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
        // Any integer, as the build and the ClickHouse Sink read it, unless a part names a Long's format or its values.
        integerWidth = integerWidth ?: IntegerWidth.UNBOUNDED.takeIf {
            types == DeclarationValue.Set(setOf(QueryValueType.INTEGER)) && values.isEmpty()
        },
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

internal fun invalidManifestSchema(field: String, keyword: String): Nothing =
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
internal fun QueryFieldDeclaration.withScalarSemantic(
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
internal fun QueryFieldDeclaration.withTemporal(temporal: Temporal, field: String): QueryFieldDeclaration {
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
internal fun QueryFieldDeclaration.withMaskRule(rule: MaskRule, field: String): QueryFieldDeclaration {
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
internal fun QueryFieldDeclaration.withText(field: String): QueryFieldDeclaration = when (inferredKind()) {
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
internal fun requireConsistentMaskRules(alternatives: List<QueryFieldDeclaration>, field: String) {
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
