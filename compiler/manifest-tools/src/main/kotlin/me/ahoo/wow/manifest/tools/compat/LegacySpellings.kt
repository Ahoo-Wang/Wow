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

import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.tools.SchemaDirection
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility.Comparison
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ALL_OF
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.CONST
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ENUM
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.FALSE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.PROPERTIES
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.READ_ONLY
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.TYPE
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.isReadOnly
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.ownParts
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.properties
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.requireList
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.required
import me.ahoo.wow.manifest.tools.schema.SchemaShapes.resolve

// What a baseline of generator revision 2 or earlier spells otherwise than revision 3 does (#10484), read as what it
// says, so that a class nobody changed compares as no change:
//
// - A type id the class holds as a property of its own (`EXISTING_PROPERTY`) was the `allOf` of the class's object and
//   a part giving the property its `const`: the property was both ([asTypeIdAgainst]). It is one schema now.
// - That property was required where the class's object required it, though a value of the type's `defaultImpl` is read
//   without it ([requiredOf]). It is not required now.
// - An unwrapped member was an `allOf` part. Its properties had the member's prefix and suffix; its former names, and
//   what it required where the holding property wrote the type id, had not ([unwrappedNameIn]). All have them now.
//
// The first two are read so only against a side that does not spell them so too: two schemas of one spelling, declared
// ones among them, compare part by part as they are written.

/** The keywords by which a type id's property says what values its `const` is one of: an enumeration's, or any text. */
private val VALUE_KINDS = setOf(TYPE, ENUM, CLASS_KEYWORD)

/** Whether [schema] is nothing but a `const`, as the part of a type id gives its property. */
private fun isConstAlone(schema: Any?): Boolean = (schema as? Map<*, *>)?.keys == setOf(CONST)

/** Whether [property] is spelled as what its class says of it and, apart, the `const` of its type id. */
private fun holdsTypeIdApart(property: Any?): Boolean =
    property is Map<*, *> && ALL_OF in property && SubtypeIds.isTypeId(property)

/**
 * [schema] as it compares with [other]: when it is the property of a type id in the earlier spelling, the `allOf` of
 * what the class says of it and its `const`, and [other] is not, the one schema that says both, which no reader leaves
 * out as computed; else [schema] as it is.
 *
 * It holds one value whatever type or enumeration the class gives it, so where [other] holds a `const` too, the two
 * compare by their values, with what [other] says of the kind: one of an enumeration says none beside its `const`.
 */
internal fun asTypeIdAgainst(
    schema: Map<String, Any?>,
    other: Map<String, Any?>,
    defs: Map<String, Any?>,
    source: String,
    path: String,
): Map<String, Any?> {
    if (schema.keys != setOf(ALL_OF) || ALL_OF in other) return schema
    val (ids, declared) = requireList(schema, ALL_OF, source, path).orEmpty().partition(::isConstAlone)
    val id = ids.singleOrNull() as? Map<*, *> ?: return schema
    val held = declared.singleOrNull()?.let { resolve(it, defs, source = source, path = path) } ?: return schema
    if (held === FALSE) return schema
    val said = held - READ_ONLY + (CONST to id[CONST])
    return if (CONST in other) said - VALUE_KINDS + other.filterKeys { it in VALUE_KINDS } else said
}

/**
 * The names [schema] requires of its [properties], as they compare with an object of the properties [others]: a reader
 * is never asked for a `readOnly` one, but for a type id, which it reads whoever computes it.
 */
internal fun Comparison.requiredOf(
    schema: Map<String, Any?>,
    properties: Map<String, Any?>,
    others: Map<String, Any?>,
    defs: Map<String, Any?>,
    source: String,
    path: String,
): Set<String> {
    val parts = ownParts(schema, defs, source, path)
    val names = parts.flatMapTo(linkedSetOf<String>()) { part ->
        val listed = required(part, source, path)
        if (part === schema) listed else listed.map { unwrappedNameIn(part, it, properties.keys) }
    }
    names.removeAll { name ->
        name in others && holdsTypeIdApart(properties[name]) && !holdsTypeIdApart(others[name]) &&
            isLeftOutByDefault(name, parts, source, path)
    }
    if (direction == SchemaDirection.OUTPUT) return names
    return names.filterTo(linkedSetOf()) { name ->
        SubtypeIds.isTypeId(properties[name]) ||
            !isReadOnly(properties[name], defs, source = source, path = "$path.$name")
    }
}

/** Whether the part of [parts] that gives the type id [name] its `const` does not require it: a `defaultImpl`'s. */
private fun isLeftOutByDefault(
    name: String,
    parts: List<Map<String, Any?>>,
    source: String,
    path: String,
): Boolean {
    val ids = parts.filter { isConstAlone(properties(it, source, path)[name]) }
    return ids.isNotEmpty() && ids.none { name in required(it, source, path) }
}

/**
 * The name among [properties], an object's, of what [part], an unwrapped member's, calls [name] without the member's
 * prefix and suffix: the one that has around [name] what every property of [part] has around its own. [name] itself
 * where the object has it, or where no one such name can be told.
 */
internal fun unwrappedNameIn(part: Map<*, *>, name: String, properties: Set<String>): String {
    if (name in properties) return name
    val written = (part[PROPERTIES] as? Map<*, *>).orEmpty().keys.map { it.toString() }
    return written
        .flatMap { full ->
            full.indices.filter { full.startsWith(name, it) }.map { full.take(it) to full.drop(it + name.length) }
        }
        .filter { (prefix, suffix) ->
            written.all { it.length >= prefix.length + suffix.length && it.startsWith(prefix) && it.endsWith(suffix) }
        }
        .mapTo(linkedSetOf<String>()) { (prefix, suffix) -> prefix + name + suffix }
        .singleOrNull() ?: name
}
