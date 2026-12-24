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
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ENUM
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTY_NAMES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownOrObjectTypes
import me.ahoo.wow.manifest.tools.schema.WireTypes

// How a map's keys, a string's parsed class and an array's set uniqueness compare (#10397, #10427).

/**
 * What a map's key is (`propertyNames`), compared as its value is (#10397): a constant removed, or a key parsed as
 * another class, refuses a key that was written. A side that says nothing of its keys, a baseline recorded before the
 * schemas said it or a schema a module declares, is no break: there is nothing to compare.
 */
internal fun Comparison.compareKeys(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
    val oldKey = old[PROPERTY_NAMES]
    val newKey = new[PROPERTY_NAMES]
    when {
        oldKey == newKey -> Unit
        oldKey == null -> additive("$path{key}", "the schema now says what a key is")
        newKey == null -> additive("$path{key}", "the schema no longer says what a key is")
        else -> compare("$path{key}", oldKey, newKey, null)
    }
}

/**
 * A string read into another platform class than the one its writer wrote it from (#8431, #9834, #10427): a plain
 * string (`LocalDateTime`, `ZoneId`, `Locale`) or two classes that share one `format` (`LocalTime` and `OffsetTime`,
 * `Duration` and `Period`, `URI` and `URL`, `Instant` and `Date`) change no JSON type and no format, while Wow's JSON
 * refuses to parse a text the reading class does not take, or loses precision. For what is read (an input, a stored
 * record) the new class must take every text the old one writes ([Comparison.refused]); for an output the old readers'
 * class must take every text the new writer writes ([Comparison.breaking]). A format added, lifted or changed between
 * two different formats is reported by [compareKeywords] whenever that keyword itself already breaks that direction.
 */
internal fun Comparison.compareParsed(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
    if (!isString(old, schemas.baselineDefs, schemas.baselineSource, path)) return
    if (!isString(new, schemas.currentDefs, schemas.currentSource, path)) return
    val mapKey = path.endsWith("{key}")
    if (direction == SchemaDirection.OUTPUT) {
        comparedWritten(path, old, new, mapKey)
    } else {
        comparedRead(path, old, new, mapKey)
    }
}

/**
 * An output's string: the old readers' class takes every text the new class writes. Readers of an enumeration's
 * constants are [Comparison.compareEnums]'s, whichever class reads them.
 */
private fun Comparison.comparedWritten(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    mapKey: Boolean,
) {
    if (ENUM in old) return
    val read = WireTypes.parsedOf(old) ?: return
    val written = WireTypes.parsedOf(new)
    val oldFormat = old[WireTypes.FORMAT]
    if (takes(read, written, mapKey) || oldFormat != null && oldFormat != new[WireTypes.FORMAT]) return
    breaking(path, "written from ${written ?: "a string"}, where its readers read $read")
}

/**
 * An input's or a stored record's string: the new class takes every text the old one writes. A new class of listed
 * constants is [Comparison.compareEnums]'s, whichever class reads them.
 */
private fun Comparison.comparedRead(
    path: String,
    old: Map<String, Any?>,
    new: Map<String, Any?>,
    mapKey: Boolean,
) {
    if (ENUM in new) return
    val read = WireTypes.parsedOf(new) ?: return
    val written = WireTypes.parsedOf(old)
    val newFormat = new[WireTypes.FORMAT]
    if (takes(read, written, mapKey) || newFormat != null && newFormat != old[WireTypes.FORMAT]) return
    val wrote = if (direction == SchemaDirection.STORED) "written" else "sent"
    refused(path, "read as $read, where ${written ?: "a string"} was $wrote")
}

private fun isString(schema: Map<String, Any?>, defs: Map<String, Any?>, source: String, path: String): Boolean =
    ownOrObjectTypes(schema, defs, source, path)?.minus("null") == setOf("string")

/**
 * An array's `uniqueItems` (a `List` vs a `Set`, #10427): turning a list into a set silently drops duplicate items
 * (`["a", "a"]` reads as one item), leaving stored records (events, scheduled commands) unreadable and breaking
 * inputs; turning a set into a list breaks output readers built for a set, while stored records and inputs still read
 * because the writer was the set and never repeated an item.
 */
internal fun Comparison.compareUniqueItems(path: String, old: Map<String, Any?>, new: Map<String, Any?>) {
    val wasUnique = old[WireTypes.UNIQUE_ITEMS] == true
    val nowUnique = new[WireTypes.UNIQUE_ITEMS] == true
    when {
        wasUnique == nowUnique -> Unit
        nowUnique -> narrowed(path, "uniqueItems true imposed")
        else -> widened(path, "uniqueItems true lifted")
    }
}

/**
 * Whether the class [read] parses every text the class [written] writes: itself, or [KEY_PARSED_READS] for a map key
 * (serialized via `toString`) / [VALUE_PARSED_READS] for a JSON value (serialized via `WowJson`).
 */
internal fun takes(read: String, written: String?, mapKey: Boolean = false): Boolean {
    if (read == written) return true
    if (written == null) return false
    val table = if (mapKey) KEY_PARSED_READS else VALUE_PARSED_READS
    return written in table[read].orEmpty()
}

private val PLAIN_PARSED_READS: Map<String, Set<String>> = mapOf(
    "java.time.ZoneId" to setOf("java.time.ZoneOffset"),
)

/**
 * Platform classes whose JSON value text (`WowJson`) another class parses in full, by the class that parses (#9834,
 * #10427).
 * - `Instant`, `OffsetDateTime` and `ZonedDateTime` all read ISO-8601 date-times with nanosecond precision and signed
 *   years (an `OffsetDateTime` or `ZonedDateTime` read as an `Instant` keeps the moment and loses the offset, which
 *   passes on purpose); `Date` and `Calendar` only hold millisecond precision and 4-digit years, so they read only
 *   each other while the `java.time` date-times read them too.
 * - `java.time.Duration` reads every text `kotlin.time.Duration` writes (the Kotlin module serializes via
 *   `toJavaDuration()`), whereas `kotlin.time.Duration` rounds nanoseconds past ~146 years and saturates to infinity.
 * - `ZoneId` reads a `ZoneOffset`'s `+08:00`.
 * - Every other pair (`LocalTime`/`OffsetTime`, `Duration`/`Period`, `URI`/`URL`, `TimeZone`, `Locale`, ...) is
 *   refused: the reader rejects text the writer can produce (for instance `URL` allows spaces in a path that `URI`
 *   refuses) or silently turns unknown values into another value.
 */
private val VALUE_PARSED_READS: Map<String, Set<String>> = PLAIN_PARSED_READS + run {
    val dates = setOf("java.util.Date", "java.util.Calendar")
    val moments = setOf("java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime") + dates
    mapOf(
        "java.time.Instant" to moments,
        "java.time.OffsetDateTime" to moments,
        "java.time.ZonedDateTime" to moments,
        "java.util.Date" to dates,
        "java.util.Calendar" to dates,
        "java.time.Duration" to setOf("kotlin.time.Duration"),
    )
}

/**
 * Platform classes whose map-key text (`toString`) another class's key deserializer parses as the same key (#10397):
 * [PLAIN_PARSED_READS] plus [WireTypes.KEY_READS].
 */
private val KEY_PARSED_READS: Map<String, Set<String>> = PLAIN_PARSED_READS + WireTypes.KEY_READS
