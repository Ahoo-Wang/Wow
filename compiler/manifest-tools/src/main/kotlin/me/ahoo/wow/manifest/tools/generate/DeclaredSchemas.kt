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

import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.schema.JsonValueSchemas
import me.ahoo.wow.manifest.tools.schema.ValueClassProperties
import me.ahoo.wow.manifest.tools.schema.WireTypes
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Modifier

/**
 * The schemas a module declares (`wow { schemaOverrides }`), in place of what the generator would write: of a class, by
 * its binary name, or of a property, by its declaring class's binary name, `#` and its declared name.
 *
 * The classes the ones used refer to (`#/$defs/<class>`) are definitions of the run too ([takeReferences]). Only a
 * schema given to be written ([of]) is recorded in the run's [usage] as applied: whether one is declared ([declares])
 * is a lookup alone.
 */
internal class DeclaredSchemas(
    private val declared: Map<String, ObjectNode>,
    private val usage: OverrideUsage,
) {
    private val described = HashMap<Class<*>, DescribedClass>()
    private val references = LinkedHashSet<String>()

    /** Whether the module declares the schema of the class [type]. */
    fun declares(type: Class<*>): Boolean = type.name in declared

    /** Whether the module declares the schema of the property [member] is. */
    fun declares(member: DescribedMember): Boolean = keyOf(member) in declared

    /** The schema the module declares of the class [type]; null when it declares none. */
    fun of(type: Class<*>): ObjectNode? = copyOf(type.name)

    /**
     * The schema of the property [member] is, which the JVM holds as [held], where its class's own is not what is
     * written: the one the module declares of it, or, of a value class the JVM holds as another value than Wow's JSON
     * writes, the value class's.
     */
    fun of(member: DescribedMember, held: Class<*>): ObjectNode? {
        val key = keyOf(member) ?: return null
        copyOf(key)?.let { return it }
        ValueClassProperties.erasedOf(member.kotlinType, held)?.let { return of(it.wrapper.java) }
        val valued = ValueClassProperties.jsonValueOf(member.kotlinType, held) ?: return null
        return of(valued.wrapper.java) ?: scalarOf(valued.wrapper.java)
    }

    /** The scalar the `@JsonValue` member of the application's class [type] writes; null when it writes none. */
    fun scalarOf(type: Class<*>): ObjectNode? {
        if (!isOwn(type) || type.isEnum || Modifier.isAbstract(type.modifiers)) return null
        if (SchemaGuards.hasOwnSerializer(type) || SchemaGuards.hasObjectIdentity(type)) return null
        return JsonValueSchemas.scalarClassSchemaOf(type, Json.mapper)
    }

    /** The definitions the schemas used since the last call refer to. */
    fun takeReferences(): Set<String> = references.toSet().also { references.clear() }

    private fun copyOf(key: String): ObjectNode? = declared[key]?.deepCopy()?.also {
        usage.record(key)
        references += SchemaWalk.refKeys(Json.mapOf(it))
    }

    /** The key a schema of [member]'s property is declared under: the member Wow's JSON writes, else reads, it by. */
    fun keyOf(member: DescribedMember): String? {
        if (!isOwn(member.declaring)) return null
        val described = described.getOrPut(member.declaring) { DescribedClass(member.declaring, Json.mapper) }
        val name = member.member.name
        val field = member.field
        val written = described.writtenProperties.firstOrNull {
            if (field != null) it.internalName == name else it.getter?.name == name
        }
        written?.accessor?.let { return "${it.declaringClass.name}#${written.internalName}" }
        val read = described.readProperties.firstOrNull {
            if (field != null) isOf(it, name) else it.getter?.name == name || it.setter?.name == name
        } ?: return null
        if (!described.reads(read.internalName)) return null
        val reader = read.field ?: read.setter ?: read.mutator ?: return null
        return "${reader.declaringClass.name}#${read.internalName}"
    }

    private fun isOf(property: BeanPropertyDefinition, field: String): Boolean =
        property.internalName == field || property.field?.name == field

    companion object {
        /** Whether [type] is a class of the application's: none of the platform's, no primitive and no array. */
        fun isOwn(type: Class<*>): Boolean = !type.isArray && !WireTypes.isPlatform(type)
    }
}
