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

import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.CONSTRAINTS
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.HANDLED
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.IGNORED
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.QUERY_SEMANTICS
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Companion.SHAPES
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.FORMAT
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.LOWER_BOUNDS
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.UPPER_BOUNDS
import me.ahoo.wow.manifest.tools.schema.WireTypes

/** The keywords no other rule reads: query semantics must not change; a validation keyword may only go. */
internal fun Comparison.compareKeywords(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
    (old.keys + new.keys).filter { it !in HANDLED && it !in IGNORED }.sorted().forEach { keyword ->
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
 * A property's write-only mark, resolved through its references and parts ([SensitiveSchemas.writeOnly]), to its
 * readers ([SchemaDirection.OUTPUT]): no node answers or publishes a write-only property (#7711), so the mark
 * added removes the property for them, and removed adds it. A client sends it either way, and the service reads
 * its own records back with it, so an input and a stored record see no change. A generator change that alters
 * how the mark is emitted bumps [SchemaIntrospector.REVISION], which [BaselineGate] reports as a generator
 * revision mismatch instead of comparing across revisions (#8551). Whether the property is write-only on both
 * sides, its readers then comparing nothing below it.
 */
internal fun Comparison.compareWriteOnly(path: String, old: Any?, new: Any?): Boolean {
    if (direction != SchemaDirection.OUTPUT) return false
    val was = SensitiveSchemas.writeOnly(old, schemas.baselineDefs)
    val now = SensitiveSchemas.writeOnly(new, schemas.currentDefs)
    if (now && !was) breaking(path, "field made write-only: its readers no longer get it")
    if (was && !now) additive(path, WRITE_ONLY_REMOVED)
    return was && now
}
