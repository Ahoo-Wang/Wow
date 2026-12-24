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

import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.JavaType
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializer
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeDeserializer
import tools.jackson.databind.jsontype.impl.SimpleNameIdResolver
import tools.jackson.databind.jsontype.impl.TypeNameIdResolver
import java.io.Serializable
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Which fields this node reads of an event, in its class and in those of the values it holds, as Jackson's readers of
 * these classes tell it: found once an event, without reading one.
 */
internal class ReadFields(private val mapper: JsonMapper) {
    private val byEvent = ConcurrentHashMap<Class<*>, Optional<EventFields>>()

    /**
     * Whether nothing [event] is read into reads a field called [field], in any case; false where that is not told
     * ([FieldWalk]). Which class would lack the field does not matter, and must not: a class may stand at two places of
     * an event, one of which is read into another class by now, which has the field.
     */
    fun leavesOut(event: Class<*>, field: String): Boolean = fieldsOf(event)?.let { field !in it.read } == true

    /**
     * Whether the class called [owner] gives [field] up by its name (`@JsonIgnoreProperties`), so that this node leaves
     * it out of [event] without a word; false where that is not told. The class is one [event] is read into: another
     * one, still there from an earlier release, says nothing of what is read now. `ignoreUnknown` names no field, and
     * neither does a property that holds the class.
     */
    fun givesUp(event: Class<*>, owner: String, field: String): Boolean =
        fieldsOf(event)?.givenUp?.get(owner)?.contains(field) == true

    private fun fieldsOf(event: Class<*>): EventFields? {
        val fields = byEvent[event] ?: byEvent.computeIfAbsent(event) {
            Optional.ofNullable(FieldWalk(mapper).fieldsOf(mapper.constructType(it)))
        }
        return fields.orElse(null)
    }
}

/**
 * The names of the fields an event is [read] by, former ones among them, and those each class it is read into gives up
 * ([givenUp], by the class's full name).
 */
private class EventFields(val read: Set<String>, val givenUp: Map<String, Set<String>>)

/**
 * One walk over the types an event is read into. It ends with no answer at a value whose reader takes any field (a map,
 * a tree, an any-setter) or does not say which it takes (a reader or a converter of the domain).
 */
private class FieldWalk(private val mapper: JsonMapper) {
    private val reading = mapper._deserializationContext()
    private val fields = TreeSet(String.CASE_INSENSITIVE_ORDER)
    private val givenUp = HashMap<String, Set<String>>()
    private val met = HashSet<JavaType>()
    private val open = ArrayDeque<JavaType>()

    /** What [event] is read by; null without an answer. */
    fun fieldsOf(event: JavaType): EventFields? {
        meet(event)
        try {
            while (open.isNotEmpty()) {
                if (!follow(open.removeLast())) return null
            }
        } catch (_: JacksonException) {
            // Jackson has no reader of one of the types: the event does not read either.
            return null
        }
        return EventFields(fields, givenUp)
    }

    private fun meet(type: JavaType?) {
        if (type != null && met.add(type)) open += type
    }

    /** Follows what a value of [type] is read into; false when that is not told. */
    private fun follow(type: JavaType): Boolean {
        if (takesAnyField(type) || hasOwnReader(reading.introspectClassAnnotations(type)) ||
            !followSubtypes(reading.findTypeDeserializer(type), type)
        ) {
            return false
        }
        val reader = reading.findContextualValueDeserializer(type, null)
        if (reader is BeanDeserializer) {
            return followBean(reader)
        }
        val raw = type.rawClass
        meet(type.contentType)
        // A value class of Kotlin is read as the one value it wraps, and an object reads nothing.
        val wrapped = raw.takeIf { it.isAnnotationPresent(JvmInline::class.java) }
            ?.declaredFields?.firstOrNull { !Modifier.isStatic(it.modifiers) }
        wrapped?.let { meet(mapper.constructType(it.genericType)) }
        return reader is AbstractDeserializer || type.contentType != null || type.isPrimitive || type.isEnumType ||
            wrapped != null || StateJson.isPlatform(raw) ||
            raw.declaredFields.any { it.name == "INSTANCE" && it.type == raw }
    }

    /** Whether a value of [type] is read whatever its fields are: a map or an entry of one, or an untyped value. */
    private fun takesAnyField(type: JavaType): Boolean = type.isMapLikeType || type.isJavaLangObject ||
        type.hasRawClass(Serializable::class.java) || type.isTypeOrSubTypeOf(Map.Entry::class.java)

    private fun followBean(reader: BeanDeserializer): Boolean {
        if (reader.hasAnySetter()) return false
        reader.collectAllPropertyNamesTo(fields)
        val type = reader.valueType
        // As Jackson's reader of the class takes them: none of names that `allowSetters` has read.
        reading.config.getDefaultPropertyIgnorals(type.rawClass, reading.introspectClassAnnotations(type))
            ?.findIgnoredForDeserialization()?.takeIf { it.isNotEmpty() }
            ?.let { givenUp[type.rawClass.name] = it }
        // A class read from one value of another type, by a delegating creator.
        meet(reader.valueInstantiator.getDelegateType(reading.config))
        meet(reader.valueInstantiator.getArrayDelegateType(reading.config))
        return reading.introspectBeanDescription(type).findProperties()
            .filter { it.hasConstructorParameter() || it.hasSetter() || it.hasField() }
            .all(::followProperty)
    }

    private fun followProperty(property: BeanPropertyDefinition): Boolean {
        val member = property.primaryMember
        if (hasOwnReader(member) || hasOwnContentReader(member)) return false
        val type = reading.config.annotationIntrospector
            .refineDeserializationType(reading.config, member, property.primaryType)
        meet(type)
        val content = type.contentType
        return if (content == null) {
            followSubtypes(reading.findPropertyTypeDeserializer(type, member), type, member)
        } else {
            followSubtypes(reading.findPropertyContentTypeDeserializer(type, member), content, member)
        }
    }

    /** Whether [annotated], a class or a property, names a reader or a converter of its value itself. */
    private fun hasOwnReader(annotated: Annotated): Boolean = with(reading.config.annotationIntrospector) {
        findDeserializer(reading.config, annotated) != null ||
            findDeserializationConverter(reading.config, annotated) != null
    }

    /** Whether the property [member] names a reader or a converter of its value's elements. */
    private fun hasOwnContentReader(member: AnnotatedMember): Boolean = with(reading.config.annotationIntrospector) {
        findContentDeserializer(reading.config, member) != null ||
            findDeserializationContentConverter(reading.config, member) != null
    }

    /**
     * Follows the classes a value of [type], that of the property [member] if given, is read as by the type id in its
     * JSON, which [typed] reads: true without one, false when Jackson does not read the id as a listed class's name.
     */
    private fun followSubtypes(typed: TypeDeserializer?, type: JavaType, member: AnnotatedMember? = null): Boolean {
        if (typed == null) return true
        val ids: Class<*> = typed.typeIdResolver?.javaClass ?: return false
        if (ids !in NAMES) return false
        typed.propertyName?.let(fields::add)
        typed.defaultImpl?.let { meet(mapper.constructType(it)) }
        val config = reading.config
        val listed = if (member == null) {
            config.subtypeResolver
                .collectAndResolveSubtypesByTypeId(config, reading.introspectClassAnnotations(type))
        } else {
            config.subtypeResolver.collectAndResolveSubtypesByTypeId(config, member, type)
        }
        listed.forEach { meet(mapper.constructType(it.type)) }
        return true
    }

    private companion object {
        /** Jackson's own readers of a type id that is a name; one of the domain may know classes that nothing lists. */
        val NAMES = setOf<Class<*>>(TypeNameIdResolver::class.java, SimpleNameIdResolver::class.java)
    }
}
