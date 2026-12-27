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

import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.schema.JsonReading
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import kotlin.reflect.KClass

/** Writes the objects Wow's JSON writes property by property. */
internal class ObjectWriter(private val writer: SchemaWriter, private val members: MemberWriter) {
    private val held = ObjectMembers(writer.inputs.models)
    private val parts = UnwrappedParts(writer)

    /** Writes into [schema] the object a value of [type] is: its properties by name (always `{}` when empty) and required names. */
    fun write(schema: ObjectNode, type: SchemaType) {
        schema.put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
        val all = held.of(type).sortedBy { it.member.schemaName }
        val properties = schema.putObject(SchemaMerging.PROPERTIES)
        if (all.isEmpty()) return
        val described = all.distinctBy { it.member.schemaName }
        described.forEach { properties.set(it.member.schemaName, members.write(it)) }
        val required = all.filter { members.presence.isRequired(it.member) }.mapTo(HashSet()) { it.member.schemaName }
        if (required.isEmpty()) return
        val names = schema.putArray(SchemaMerging.REQUIRED)
        described.map { it.member.schemaName }.filter(required::contains).forEach { names.add(it) }
    }

    /**
     * The object of [type] with each unwrapped member's properties and required names merged directly into its own
     * `properties` and `required` (no `allOf` part, #10484); null for a class of no unwrapped member. A member a reader
     * may find left out requires none of its properties, a colliding wire property name is refused, and so is a class
     * whose declared schema is no flat object ([UnwrappedParts]).
     */
    fun unwrappedOf(type: SchemaType): Written? {
        if (!DeclaredSchemas.isOwn(type.raw) || type.raw.isEnum) return null
        val unwrapped = held.unwrappedOf(type)
        if (unwrapped.isEmpty()) return null
        val schema = writer.inlined(type, after = Stage.UNWRAPPED)
        val merged = MergedUnwrapped(schema, type.raw.name)
        unwrapped.forEach { mergeUnwrapped(type, it, merged) }
        merged.writeTo(schema)
        if (!schema.has(JsonReading.READER)) {
            schema.put(JsonReading.READER, JsonReading.UNWRAPPED)
        }
        return Written(schema, described = false)
    }

    private fun mergeUnwrapped(type: SchemaType, member: UnwrappedMember, merged: MergedUnwrapped) {
        val heldType = member.type.value
        val source = "${type.raw.name}#${member.property}"
        check(!References.isReference(heldType)) { References.unwrappedStopOf(heldType, source) }
        valueTypeOf(member, heldType)?.let { value ->
            error(
                "Jackson does not unwrap $source, a $value: it writes a value " +
                    "type, a value class or a class with a @JsonValue member, as its member's value under the " +
                    "property's own name, which the build would describe unwrapped: drop @JsonUnwrapped, or unwrap " +
                    "the class its member writes.",
            )
        }
        val part = parts.of(heldType, source)
        val leftOut = writer.inputs.leftOut.contains(type, member.property)
        merged.merge(part, member, source, leftOut)
    }

    private class MergedUnwrapped(private val schema: ObjectNode, ownerName: String) {
        private val properties = linkedMapOf<String, JsonNode>()
        private val owners = linkedMapOf<String, String>()
        private val required = linkedSetOf<String>()
        private val aliases = linkedMapOf<String, MutableSet<String>>()

        init {
            (schema.get(SchemaMerging.PROPERTIES) as? ObjectNode)?.properties()?.forEach { (name, value) ->
                properties[name] = value
                owners[name] = ownerName
            }
            (schema.get(SchemaMerging.REQUIRED) as? ArrayNode)?.values()?.forEach { required += it.asString() }
            (schema.get(JsonReading.ALIAS) as? ObjectNode)?.properties()?.forEach { (prop, names) ->
                val target = aliases.getOrPut(prop) { linkedSetOf() }
                (names as? ArrayNode)?.values()?.forEach { target += it.asString() }
            }
        }

        fun merge(part: ObjectNode, member: UnwrappedMember, source: String, leftOut: Boolean) {
            (part.get(SchemaMerging.PROPERTIES) as? ObjectNode)?.properties()?.forEach { (name, value) ->
                val wireName = member.prefix + name + member.suffix
                owners[wireName]?.let { existing ->
                    error(
                        "Unwrapped member $source writes property '$wireName', which collides with a property " +
                            "already declared by $existing: rename one of them, or give @JsonUnwrapped a prefix or suffix.",
                    )
                }
                properties[wireName] = value
                owners[wireName] = source
            }
            if (!leftOut) {
                (part.get(SchemaMerging.REQUIRED) as? ArrayNode)?.values()?.forEach {
                    required += member.prefix + it.asString() + member.suffix
                }
            }
            (part.get(JsonReading.ALIAS) as? ObjectNode)?.properties()?.forEach { (prop, names) ->
                val target = aliases.getOrPut(member.prefix + prop + member.suffix) { linkedSetOf() }
                (names as? ArrayNode)?.values()?.forEach { target += it.asString() }
            }
            part.get(SchemaMerging.ADDITIONAL_PROPERTIES)?.let { extra ->
                if (!schema.has(SchemaMerging.ADDITIONAL_PROPERTIES)) {
                    schema.set(SchemaMerging.ADDITIONAL_PROPERTIES, extra)
                }
            }
        }

        fun writeTo(target: ObjectNode) {
            val propertiesNode = target.putObject(SchemaMerging.PROPERTIES)
            properties.keys.sorted().forEach { name -> propertiesNode.set(name, properties.getValue(name)) }
            if (required.isEmpty()) {
                target.remove(SchemaMerging.REQUIRED)
            } else {
                val requiredNode = target.putArray(SchemaMerging.REQUIRED)
                required.sorted().forEach(requiredNode::add)
            }
            if (aliases.isNotEmpty()) {
                val aliasNode = target.putObject(JsonReading.ALIAS)
                aliases.keys.sorted().forEach { prop ->
                    aliasNode.putArray(prop).let { arr -> aliases.getValue(prop).sorted().forEach(arr::add) }
                }
            }
        }
    }

    private fun valueTypeOf(member: UnwrappedMember, heldType: SchemaType): String? {
        val kotlinType = KotlinMembers.propertyOf(member.rawMember)?.returnType?.takeIf { it.classifier is KClass<*> }
        val declared = (kotlinType?.classifier as? KClass<*>)?.java ?: heldType.raw
        ValueMember.of(declared) ?: return null
        return kotlinType?.toString() ?: declared.name
    }
}
