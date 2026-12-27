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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.ALTERNATIVES
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.CONSTRAINTS
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.HANDLED
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.IGNORED
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.QUERY_SEMANTICS
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.SHAPES
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.CONST
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ENUM
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.FORMAT
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.LOWER_BOUNDS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.NULL
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.UPPER_BOUNDS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownOrObjectTypes
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.refKey
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.WireTypes

/** The keywords no other rule reads: query semantics must not change; a validation keyword may only go. */
internal fun Comparison.compareKeywords(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    nullRefused: Boolean,
) {
    (old.keys + new.keys).filter { it !in HANDLED && it !in IGNORED }.sorted().forEach { keyword ->
        if (keyword == CONST) {
            compareConst(path, old, new, nullRefused)
            return@forEach
        }
        val oldValue = old[keyword]
        val newValue = new[keyword]
        when {
            oldValue == newValue -> Unit
            // A number's range, which its format is part of, where [compareNumbers] compares one.
            keyword == FORMAT && comparesRange(old, new) &&
                listOfNotNull(oldValue, newValue).all(WireTypes::isNumeric) -> Unit
            keyword in QUERY_SEMANTICS -> breaking(path, "$keyword changed from $oldValue to $newValue")
            newValue == null -> widened(path, "$keyword $oldValue lifted")
            oldValue == null -> narrowed(path, "$keyword $newValue imposed", keyword in CONSTRAINTS)
            else -> compareBound(path, keyword, oldValue, newValue)
        }
    }
}

private fun Comparison.compareConst(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    nullRefused: Boolean,
) {
    val had = CONST in old
    val has = CONST in new
    // When either side uses `enum` and not both carry `const`, `compareEnums` compares the allowed value sets.
    val hasEnum = ENUM in old || ENUM in new
    if (hasEnum && !(had && has)) return
    val oldValue = old[CONST]
    val newValue = new[CONST]
    when {
        had && has && enumValueKey(oldValue) == enumValueKey(newValue) -> Unit
        !had -> narrowed(path, keepingNull("$CONST $newValue imposed", nullRefused))
        !has -> widened(path, "$CONST $oldValue lifted")
        else -> refused(path, keepingNull("$CONST changed from $oldValue to $newValue", nullRefused))
    }
}

/**
 * The range of the numbers of [old] and [new], when either describes numbers and the other numbers too or any
 * value ([WireTypes.rangeOf]: the class each reads back as, its format, its type); one range under two
 * spellings is no change. It breaks when its reader does not hold every value its writer writes
 * ([WireTypes.holds]), and says what the reader loses ([WireTypes.lossOf]): an input's and a stored record's
 * reader is the new schema, reading what the old one took; an output's readers are the old schema's.
 */
internal fun Comparison.compareNumbers(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
    if (!comparesRange(old, new)) return
    val oldRange = WireTypes.rangeOf(old)
    val newRange = WireTypes.rangeOf(new)
    if (oldRange == newRange) return
    val description = "range changed from ${WireTypes.describe(old)} to ${WireTypes.describe(new)}"
    val (reader, writer) = if (direction == SchemaDirection.OUTPUT) oldRange to newRange else newRange to oldRange
    if (WireTypes.holds(reader, writer)) {
        additive(path, description)
    } else {
        refused(path, "$description: ${WireTypes.lossOf(reader, writer)}")
    }
}

/**
 * Whether [compareNumbers] compares the range of [old] and [new]: one describes numbers, and the other numbers
 * too or any value. A numeric format on another value, a string's `int64`, is a validation keyword as any other.
 */
private fun comparesRange(old: Map<String, Any?>, new: Map<String, Any?>): Boolean =
    listOf(old, new).any(WireTypes::isNumber) &&
        listOf(old, new).all { WireTypes.isNumber(it) || isAnyValue(it) }

/** Whether [schema] takes any value: it says nothing of a value's shape (a type, a reference, an enum…). */
private fun isAnyValue(schema: Map<String, Any?>): Boolean = SHAPES.none { it in schema }

/**
 * A bound moved: a lower one raised, or an upper one lowered, accepts fewer values (the Jakarta constraints of a
 * command's field, which old clients send); the other way, more. Any other keyword changed is breaking.
 */
private fun Comparison.compareBound(path: String, keyword: String, oldValue: Any, newValue: Any) {
    val old = (oldValue as? Number)?.toString()?.toBigDecimalOrNull()
    val new = (newValue as? Number)?.toString()?.toBigDecimalOrNull()
    val lower = keyword in LOWER_BOUNDS
    val bound = lower || keyword in UPPER_BOUNDS
    if (!bound || old == null || new == null) {
        val description = "$keyword changed from $oldValue to $newValue"
        if (direction == SchemaDirection.STORED && keyword in CONSTRAINTS) {
            additive(path, description)
        } else {
            refused(path, description)
        }
    } else if (old.compareTo(new) == 0) {
        // The same bound, written as another number (1 and 1.0).
        return
    } else if ((new > old) == lower) {
        narrowed(path, "$keyword ${if (lower) "raised" else "lowered"} from $oldValue to $newValue", true)
    } else {
        widened(path, "$keyword ${if (lower) "lowered" else "raised"} from $oldValue to $newValue")
    }
}

/**
 * Earlier Manifest baselines wrote `type: "string"` (with no `format`) for `@JsonValue` enums whose wire constants are
 * JSON numbers, booleans, or nullable scalars. When [old] is such a legacy baseline and [new] has the corrected type,
 * returns the inferred JSON type (preserving nullability) with no numeric format imposed so unchanged enums do not
 * fail the gate.
 */
internal fun Comparison.legacyScalarEnumType(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
): Any? {
    if (WireTypes.FORMAT in old) return null
    val oldTypes = ownOrObjectTypes(old, schemas.baselineDefs, schemas.baselineSource, path) ?: return null
    if (oldTypes.minus(NULL) != setOf("string")) return null
    val values = legacyEnumValues(old, schemas.baselineSource, path) ?: return null
    val newTypes = ownOrObjectTypes(new, schemas.currentDefs, schemas.currentSource, path) ?: return null
    return resolveLegacyType(oldTypes, values, newTypes)
}

private fun resolveLegacyType(oldTypes: Set<String>, values: List<Any?>, newTypes: Set<String>): Any? {
    val newNonNull = newTypes.minus(NULL)
    val hasNull = NULL in oldTypes || values.any { it == null }
    return when {
        newTypes == setOf(NULL) && values.isNotEmpty() && values.all { it == null } -> NULL
        newNonNull == setOf("string") ->
            if (hasNull && NULL !in oldTypes && NULL in newTypes) listOf("string", NULL) else null
        else -> inferredScalarType(values.filterNotNull(), newNonNull)?.let { inferred ->
            if (hasNull) listOf(inferred, NULL) else inferred
        }
    }
}

private fun legacyEnumValues(old: Map<String, Any?>, source: String, path: String): List<Any?>? =
    requireList(old, ENUM, source, path) ?: if (CONST in old) listOf(old[CONST]) else null

private fun inferredScalarType(nonNull: List<Any>, newNonNull: Set<String>): String? = when {
    nonNull.isEmpty() -> null
    nonNull.all { it is Boolean } -> "boolean"
    nonNull.all { it is Number } ->
        if (newNonNull != setOf("number") && nonNull.all(::isIntegralNumber)) "integer" else "number"
    else -> null
}

private val INTEGRAL_TYPES: Set<Class<*>> = setOf(
    java.lang.Byte::class.java,
    java.lang.Short::class.java,
    java.lang.Integer::class.java,
    java.lang.Long::class.java,
    java.math.BigInteger::class.java,
)

private fun isIntegralNumber(value: Any): Boolean = value.javaClass in INTEGRAL_TYPES

/** Normalizes JSON numbers across `Int`/`Long`/`Double`/`BigDecimal` representations when comparing enum/const values. */
internal fun enumValueKey(value: Any?): Any? = when (value) {
    is Number -> value.toString().toBigDecimalOrNull()?.stripTrailingZeros() ?: value
    else -> value
}

/** Whether [old] takes `null` and [new] does not, in snapshots that stay (#10798); both as written ([admitsNull]). */
internal fun Comparison.refusesNull(path: String, old: Any?, new: Any?): Boolean = rewriteRevision != null &&
    admitsNull(path, old, schemas.baselineDefs, schemas.baselineSource) &&
    !admitsNull(path, new, schemas.currentDefs, schemas.currentSource)

/** Attaches [snapshotsKeepNull] when [nullRefused] holds and snapshots stay at [Comparison.rewriteRevision] (#10798). */
internal fun Comparison.keepingNull(text: String, nullRefused: Boolean): String =
    if (nullRefused && rewriteRevision != null) "$text: ${snapshotsKeepNull(rewriteRevision)}" else text

/**
 * Whether [schema], as written in [defs], accepts `null`: each keyword that limits a value's type does (its `$ref`'s
 * definition, its `type`, `enum` and `const`, one alternative of `anyOf` / `oneOf`, every member of `allOf`); a schema
 * that limits none takes any value. Read as written, not resolved, so a nullable reference to an enumeration
 * (`anyOf: [{"type": "null"}, {"$ref": …}]`) accepts `null`. [seen] ends recursive refs.
 */
internal fun Comparison.admitsNull(
    path: String,
    schema: Any?,
    defs: Map<String, Any?> = schemas.currentDefs,
    source: String = schemas.currentSource,
    seen: Set<String> = emptySet(),
): Boolean {
    val written = schema as? Map<*, *> ?: return schema != false
    val key = refKey(written)
    val type = written[TYPE]
    return (key == null || key !in seen && admitsNull(path, defs[key] ?: true, defs, source, seen + key)) &&
        (type == null || type == NULL || type is List<*> && NULL in type) &&
        requireList(written, ENUM, source, path)?.contains(null) != false &&
        (CONST !in written || written[CONST] == null) &&
        ALTERNATIVES.all {
            requireList(written, it, source, path)
                ?.any { member -> admitsNull(path, member, defs, source, seen) } != false
        } &&
        requireList(written, ALL_OF, source, path).orEmpty()
            .all { admitsNull(path, it, defs, source, seen) }
}
