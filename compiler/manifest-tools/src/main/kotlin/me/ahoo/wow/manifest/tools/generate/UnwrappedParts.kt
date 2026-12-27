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

package me.ahoo.wow.manifest.tools.generate

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.schema.JsonReading
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Gives the class of an unwrapped member as one flat object, whose properties and required names its holder takes among
 * its own (#10484). The generator writes a class so. A schema the module declares of it (`schemaOverrides`) may refer
 * to a definition (`$ref`) or join several schemas (`allOf`): what they say of the object is written into one. One
 * that tells the object by alternatives (`anyOf`, `oneOf`), or by a reference to no class, has no properties to take,
 * and stops the build, naming the member and the declaration.
 */
internal class UnwrappedParts(private val writer: SchemaWriter) {
    /** The class [declaredOf] whose declared schema the unwrapped [member] takes its properties from. */
    private class Place(val member: String, val declaredOf: String)

    /** The object of [type] the unwrapped [member] (`Holder#member`) holds, flat. */
    fun of(type: SchemaType, member: String): ObjectNode {
        val written = writer.inlined(type)
        val raw = type.raw
        if (!writer.declared.declares(raw)) return written
        return flat(written, Place(member, raw.name), setOf(raw.name)).also { JsonReading.describe(it, raw) }
    }

    /** [schema] with what it refers to and joins written into it; [entered] holds the classes on the way to it. */
    private fun flat(schema: ObjectNode, place: Place, entered: Set<String>): ObjectNode {
        ALTERNATIVES.firstOrNull(schema::has)?.let { refuse(place, "tells its object by \"$it\"") }
        val referred = schema.get(SchemaMerging.REF)?.asString()?.let { referredTo(it, place, entered) }
        val joined = (schema.get(SchemaMerging.ALL_OF) as? ArrayNode)?.filterIsInstance<ObjectNode>().orEmpty()
        if (referred == null && joined.isEmpty()) return schema
        val flat = Json.node()
        schema.properties().filterNot { (keyword) -> keyword in COMPOSING }
            .forEach { (keyword, value) -> flat.set(keyword, value) }
        (listOfNotNull(referred) + joined.map { flat(it, place, entered) }).forEach { join(flat, it) }
        return flat
    }

    private fun referredTo(reference: String, place: Place, entered: Set<String>): ObjectNode {
        val key = Manifest.schemaKey(reference)
        if (key in entered) refuse(place, "refers to itself (${(entered.toList() + key).joinToString(" -> ")})")
        val type = writer.load(key) ?: refuse(place, "refers to $reference, which is no class of the build")
        return flat(writer.inlined(SchemaTypes.of(type)), place, entered + key)
    }

    /** Writes what [part] says into [flat]: the properties and the required names of both, else what [flat] lacks. */
    private fun join(flat: ObjectNode, part: ObjectNode) {
        part.properties().forEach { (keyword, value) ->
            when (keyword) {
                SchemaMerging.PROPERTIES -> joinProperties(flat, value as ObjectNode)
                SchemaMerging.REQUIRED -> joinRequired(flat, value as ArrayNode)
                // How Jackson reads another class is not how it reads the member's.
                in READINGS -> Unit
                else -> if (!flat.has(keyword)) flat.set(keyword, value)
            }
        }
    }

    /** Adds [properties] to those of [flat]; one that both have holds as both, which [SchemaMerging.fold] folds. */
    private fun joinProperties(flat: ObjectNode, properties: ObjectNode) {
        val held = flat.get(SchemaMerging.PROPERTIES) as? ObjectNode ?: flat.putObject(SchemaMerging.PROPERTIES)
        properties.properties().forEach { (name, property) ->
            val other: JsonNode? = held.get(name)
            // Two empty ones may be references yet to be written.
            if (other == property && !property.isEmpty) return@forEach
            held.set(name, if (other == null) property else both(other, property))
        }
    }

    private fun both(one: JsonNode, other: JsonNode): ObjectNode {
        val schema = Json.node()
        schema.putArray(SchemaMerging.ALL_OF).add(one).add(other)
        return schema
    }

    private fun joinRequired(flat: ObjectNode, names: ArrayNode) {
        val required = flat.get(SchemaMerging.REQUIRED) as? ArrayNode ?: flat.putArray(SchemaMerging.REQUIRED)
        val listed = required.values().mapTo(HashSet()) { it.asString() }
        names.values().map { it.asString() }.filter(listed::add).forEach { required.add(it) }
    }

    private fun refuse(place: Place, reason: String): Nothing = error(
        "Unwrapped member ${place.member} takes its properties from the schema schemaOverrides declares of " +
            "${place.declaredOf}, which $reason: an unwrapped class needs a flat object schema, since Wow's JSON " +
            "writes its properties among its holder's. Declare its \"properties\" and \"required\", directly or " +
            "through a \$ref to a class or an allOf of such schemas, or drop @JsonUnwrapped.",
    )

    private companion object {
        /** The keywords that tell an object by several of which one holds. */
        val ALTERNATIVES = listOf(SchemaMerging.ANY_OF, SchemaShapes.ONE_OF)

        /** The keywords whose schemas are written into the flat one. */
        val COMPOSING = setOf(SchemaMerging.REF, SchemaMerging.ALL_OF)

        /** What a schema says of how Jackson reads its own class ([JsonReading.describe]). */
        val READINGS = setOf(JsonReading.ALIAS, JsonReading.GIVEN_UP, JsonReading.READER)
    }
}
