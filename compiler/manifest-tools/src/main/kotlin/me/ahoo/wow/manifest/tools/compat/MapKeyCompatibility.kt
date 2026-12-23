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
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTY_NAMES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve
import me.ahoo.wow.manifest.tools.schema.WireTypes

// How a map's keys compare, and which class parses the text another one writes, a key's or a value's.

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
        else -> {
            compareKeyClass("$path{key}", oldKey, newKey)
            compare("$path{key}", oldKey, newKey, null)
        }
    }
}

/**
 * Two keys of one format and two classes: refused where the class that reads does not take the text the other's key is
 * written as ([WireTypes.KEY_READS]). A value of the format is written alike whichever class writes it, a key by its
 * class's own text; any other difference is [Comparison.compare]'s.
 */
private fun Comparison.compareKeyClass(path: String, oldKey: Any, newKey: Any) {
    val old = resolve(oldKey, schemas.baselineDefs, source = schemas.baselineSource, path = path)
    val new = resolve(newKey, schemas.currentDefs, source = schemas.currentSource, path = path)
    val (reader, writer) = if (direction == SchemaDirection.OUTPUT) old to new else new to old
    val format = reader[WireTypes.FORMAT]
    val read = WireTypes.parsedOf(reader)
    if (read == null || format == null || format != writer[WireTypes.FORMAT]) return
    val written = WireTypes.parsedOf(writer)
    if (!takes(read, written)) refused(path, "read as $read, where $written was written")
}

/** Whether the class [read] parses every text the class [written] writes: itself, or [PARSED_READS]. */
internal fun takes(read: String, written: String?): Boolean =
    read == written || written != null && written in PARSED_READS[read].orEmpty()

/**
 * The platform classes of a plain string ([WireTypes.parsedOf]) that parse every text another one writes, by the class
 * that parses: a `ZoneId` reads a `ZoneOffset`'s `+08:00` (#9834). A `TimeZone` and a `Locale` take any text only by
 * turning one they do not know into another value, so they read no other class's text here.
 */
private val PARSED_READS: Map<String, Set<String>> = mapOf(
    "java.time.ZoneId" to setOf("java.time.ZoneOffset"),
) + WireTypes.KEY_READS
