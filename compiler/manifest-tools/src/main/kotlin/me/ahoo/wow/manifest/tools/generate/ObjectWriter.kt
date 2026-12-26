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
import me.ahoo.wow.manifest.tools.schema.LeftOutMember
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import kotlin.reflect.KClass

/** Writes the objects Wow's JSON writes property by property. */
internal class ObjectWriter(private val writer: SchemaWriter, private val members: MemberWriter) {
    private val held = ObjectMembers(writer.inputs.models)

    /** Writes into [schema] the object a value of [type] is: its properties by name, and those a body must hold. */
    fun write(schema: ObjectNode, type: SchemaType) {
        schema.put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
        val all = held.of(type).sortedBy { it.member.schemaName }
        if (all.isEmpty()) return
        val described = all.distinctBy { it.member.schemaName }
        val properties = schema.putObject(SchemaMerging.PROPERTIES)
        described.forEach { properties.set(it.member.schemaName, members.write(it)) }
        val required = all.filter { members.presence.isRequired(it.member) }.mapTo(HashSet()) { it.member.schemaName }
        if (required.isEmpty()) return
        val names = schema.putArray(SchemaMerging.REQUIRED)
        described.map { it.member.schemaName }.filter(required::contains).forEach { names.add(it) }
    }

    /**
     * The object of [type] and what each of its unwrapped members holds, as the parts of one; null for a class of no
     * such member. A member a reader may find left out requires nothing.
     *
     * Where the property that holds the type writes its type id ([idHeld]), a part's required names stay as its type
     * has them, without the prefix and the suffix, and none is left out.
     */
    fun unwrappedOf(type: SchemaType, idHeld: Boolean): Written? {
        if (!DeclaredSchemas.isOwn(type.raw) || type.raw.isEnum) return null
        val unwrapped = held.unwrappedOf(type)
        if (unwrapped.isEmpty()) return null
        val schema = writer.inlined(type, after = Stage.HELD_UNWRAPPED)
        val parts = schema.get(SchemaMerging.ALL_OF) as? ArrayNode ?: schema.putArray(SchemaMerging.ALL_OF)
        val nullableArguments = type.nullableArguments()
        unwrapped.forEach { member ->
            val heldType = member.type.value
            check(!References.isReference(heldType)) {
                References.unwrappedStopOf(heldType, "${type.raw.name}#${member.property}")
            }
            valueTypeOf(member, heldType)?.let { value ->
                error(
                    "Jackson does not unwrap ${type.raw.name}#${member.property}, a $value: it writes a value " +
                        "type, a value class or a class with a @JsonValue member, as its member's value under the " +
                        "property's own name, which the build would describe unwrapped: drop @JsonUnwrapped, or unwrap " +
                        "the class its member writes.",
                )
            }
            val part = writer.inlined(heldType)
            if (!idHeld && LeftOutMember(type.raw, nullableArguments, member.property) in writer.inputs.leftOut) {
                requireNothing(part)
            }
            rename(part, member.prefix, member.suffix, required = !idHeld)
            parts.add(part)
        }
        return Written(schema)
    }

    private fun valueTypeOf(member: UnwrappedMember, heldType: SchemaType): String? {
        val kotlinType = KotlinMembers.propertyOf(member.rawMember)?.returnType?.takeIf { it.classifier is KClass<*> }
        val declared = (kotlinType?.classifier as? KClass<*>)?.java ?: heldType.raw
        ValueMember.of(declared) ?: return null
        return kotlinType?.toString() ?: declared.name
    }

    private fun requireNothing(schema: ObjectNode) {
        schema.remove(SchemaMerging.REQUIRED)
        partsOf(schema).forEach(::requireNothing)
    }

    /** Names the properties of [schema] and of its parts, and the [required] ones, as Jackson writes them unwrapped. */
    private fun rename(schema: ObjectNode, prefix: String, suffix: String, required: Boolean) {
        if (prefix.isEmpty() && suffix.isEmpty()) return
        (schema.get(SchemaMerging.PROPERTIES) as? ObjectNode)?.let { properties ->
            val entries = properties.properties().map { (name, value) -> name to value }
            properties.removeAll()
            entries.forEach { (name, value) -> properties.set(prefix + name + suffix, value) }
        }
        (schema.get(SchemaMerging.REQUIRED) as? ArrayNode)?.takeIf { required }?.let { names ->
            val renamed = names.values().map { prefix + it.asString() + suffix }
            names.removeAll()
            renamed.forEach { names.add(it) }
        }
        partsOf(schema).forEach { rename(it, prefix, suffix, required) }
    }

    private fun partsOf(schema: ObjectNode): List<ObjectNode> =
        (schema.get(SchemaMerging.ALL_OF) as? ArrayNode)?.filterIsInstance<ObjectNode>().orEmpty()
}
