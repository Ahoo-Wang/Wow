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

package me.ahoo.wow.kernel

import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Which classes this node reads an event into, its own and those of the values it holds, and which fields each of them
 * reads: what Jackson's readers of these classes say, found once an event, without reading one.
 */
internal class ReadFields(private val mapper: JsonMapper) {
    private val byEvent = ConcurrentHashMap<Class<*>, Map<String, Set<String>?>>()

    /**
     * Whether [event] is read into the class named [owner], and that class reads no field [field]: it has none of the
     * name, or gives it up. False where Jackson cannot say so: a class that takes any field, or one read as a whole or
     * by a reader of the domain.
     */
    fun leavesOut(event: Class<*>, owner: String, field: String): Boolean {
        val classes = byEvent[event] ?: byEvent.computeIfAbsent(event, ::fieldsOf)
        val fields = classes[owner] ?: return false
        return field !in fields
    }

    /** The fields each class [event] is read into reads, by its name; null for one Jackson cannot say it of. */
    private fun fieldsOf(event: Class<*>): Map<String, Set<String>?> {
        val reading = mapper._deserializationContext()
        val fields = HashMap<String, MutableSet<String>?>()
        val seen = HashSet<JavaType>()
        val met = ArrayDeque(listOf(mapper.constructType(event)))
        while (met.isNotEmpty()) {
            val type = met.removeLast()
            if (!seen.add(type)) continue
            met += listOfNotNull(type.keyType, type.contentType) + subtypesOf(reading, type, null)
            val reader = readerOf(reading, type) as? BeanDeserializer ?: continue
            val name = type.rawClass.name
            val own = namesOf(reader)
            // A generic class met with other type arguments is the same one by its name.
            fields[name] = if (name in fields) own?.let { fields[name]?.apply { addAll(it) } } else own
            val described = reading.introspectBeanDescription(type)
            described.findProperties().filter(::isRead).forEach { property ->
                met += property.primaryType
                met += subtypesOf(reading, valueOf(property.primaryType), property.primaryMember)
            }
            described.findAnySetterAccessor()?.let { met += it.type }
        }
        return fields
    }

    private fun readerOf(reading: DeserializationContext, type: JavaType): ValueDeserializer<Any>? = try {
        reading.findContextualValueDeserializer(type, null)
    } catch (_: JacksonException) {
        // An abstract class, say: its subtypes are read, not it.
        null
    }

    /** The names [reader] reads a field by, former ones and those of its unwrapped members among them. */
    private fun namesOf(reader: BeanDeserializer): MutableSet<String>? {
        val creator = reader.valueInstantiator
        if (reader.hasAnySetter() || creator.canCreateUsingDelegate() || creator.canCreateUsingArrayDelegate()) {
            return null
        }
        val names = if (reader.isCaseInsensitive) TreeSet(String.CASE_INSENSITIVE_ORDER) else HashSet<String>()
        return names.also(reader::collectAllPropertyNamesTo)
    }

    private fun isRead(property: BeanPropertyDefinition): Boolean =
        property.hasConstructorParameter() || property.hasSetter() || property.hasField()

    /** What the innermost of the containers [type] is of holds, or [type] itself: what a property's subtypes are of. */
    private fun valueOf(type: JavaType): JavaType = generateSequence(type) { it.contentType }.last()

    /** The classes a value of [type] may be read as, those the property [member] lists among them. */
    private fun subtypesOf(reading: DeserializationContext, type: JavaType, member: AnnotatedMember?): List<JavaType> {
        val config = reading.config
        val subtypes = if (member == null) {
            config.subtypeResolver
                .collectAndResolveSubtypesByTypeId(config, reading.introspectClassAnnotations(type))
        } else {
            config.subtypeResolver.collectAndResolveSubtypesByTypeId(config, member, type)
        }
        return subtypes.filter { it.type != type.rawClass }.map { mapper.constructType(it.type) }
    }
}
