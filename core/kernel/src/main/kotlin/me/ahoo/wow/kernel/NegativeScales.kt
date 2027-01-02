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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectWriter
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.ValueSerializerModifier
import tools.jackson.databind.ser.jdk.NumberSerializer
import java.io.OutputStream
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a command, an event or a state holds a decimal of negative scale (`1E+3`) where [mapper] writes one
 * (#10418): its JSON has the integer instead, so the object and what its record reads back as differ, and the kernel
 * goes on from the latter ([SettledCommands], [EventCodec.settledEvents], [EventCodec.settledState]).
 *
 * It is asked on every commit, so it writes no JSON of the value: it walks the members that can hold a decimal, by
 * [mapper]'s own rules of what is written, and a class that can hold none costs a look into a map. A computed property
 * is passed over, since nothing of it is read back.
 */
internal class NegativeScales(private val mapper: JsonMapper) {
    private val probes = ConcurrentHashMap<Class<*>, Optional<ObjectWriter>>()

    private val probe: JsonMapper = mapper.rebuild()
        .addModule(
            SimpleModule("wow-negative-scales")
                .addSerializer(BigDecimal::class.java, Noting)
                .setSerializerModifier(DecimalsAlone()),
        )
        // What is left of a class may be nothing.
        .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
        .build()

    /** Whether [value] holds one; false of a value that cannot be written, which has no record to differ from. */
    fun isIn(value: Any): Boolean {
        val type = value.javaClass
        val writer = (probes[type] ?: probes.computeIfAbsent(type, ::probeOf)).orElse(null) ?: return false
        val met = Met()
        try {
            writer.withAttribute(Met::class.java, met).writeValue(OutputStream.nullOutputStream(), value)
        } catch (failure: JacksonException) {
            StateJson.guardFailure(failure)?.let { throw it }
            // Its own writing tells of it, where it is written.
        }
        return met.negative
    }

    private fun probeOf(type: Class<*>): Optional<ObjectWriter> =
        if (Reach().isWithin(mapper.constructType(type))) Optional.of(probe.writerFor(type)) else Optional.empty()

    private class Met {
        var negative = false
    }

    private object Noting : NumberSerializer(BigDecimal::class.java) {
        override fun serialize(value: Number, g: JsonGenerator, ctxt: SerializationContext) {
            if ((value as BigDecimal).scale() < 0) {
                (ctxt.getAttribute(Met::class.java) as Met).negative = true
            }
            g.writeNumber(0)
        }
    }

    /** Leaves of each class the properties that can hold a decimal and are read back. */
    private inner class DecimalsAlone : ValueSerializerModifier() {
        override fun changeProperties(
            config: SerializationConfig,
            beanDesc: BeanDescription.Supplier,
            beanProperties: List<BeanPropertyWriter>,
        ): List<BeanPropertyWriter> {
            val description = beanDesc.get()
            // An identity may be one of the properties, which Jackson then looks for.
            if (description.objectIdInfo != null) {
                return beanProperties
            }
            val computed = description.findProperties().filter { it.isComputed() }.mapTo(HashSet()) { it.name }
            val reach = Reach()
            return beanProperties.filter { it.name !in computed && reach.canHold(it.member) }
        }
    }

    /**
     * Whether a type can hold a decimal. What cannot be told from the types (a class that may be extended, a serializer
     * or a converter of the domain's own) can.
     */
    private inner class Reach {
        private val context = mapper._serializationContext()
        private val config = context.config
        private val introspector = context.annotationIntrospector

        /** The types looked at to answer one question: of one class ([isWithin]), or of one of its properties. */
        private val met = HashSet<JavaType>()

        /**
         * Whether the property of a class read by [member] can, asked of each property apart: a type met for the one
         * before is looked at again, since this one's value is another.
         */
        fun canHold(member: AnnotatedMember): Boolean {
            met.clear()
            return isAt(member)
        }

        /** Whether a value declared as [type] can. */
        fun isAt(type: JavaType): Boolean {
            val raw = type.rawClass
            return when {
                // A BigDecimal, and what one may be declared as: a Number, a Comparable, an Any.
                raw.isAssignableFrom(BigDecimal::class.java) -> true
                // A tree keeps the numbers it was read with ([me.ahoo.wow.spi.json.WowJson]).
                raw.isPrimitive || raw.isEnum || JsonNode::class.java.isAssignableFrom(raw) -> false
                raw == AggregateRef::class.java -> false
                // Met again on the way to one answer, it is answered where it was met first: any decimal is enough,
                // so each type is looked at once, however many ways lead to it.
                !met.add(type) -> false
                type.isContainerType || type.isReferenceType -> isAt(type.contentType)
                StateJson.isPlatform(raw) -> type.bindings.typeParameters.any { isAt(it) }
                else -> !Modifier.isFinal(raw.modifiers) || isWithin(type)
            }
        }

        /** Whether a value of the class [type] itself can. */
        fun isWithin(type: JavaType): Boolean {
            if (type.isContainerType || StateJson.isPlatform(type.rawClass)) {
                return isAt(type)
            }
            if (type.rawClass.isAnnotationPresent(JvmInline::class.java)) {
                return type.rawClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
                    .any { isAt(mapper.constructType(it.genericType)) }
            }
            val annotated = context.introspectClassAnnotations(type)
            val description = context.introspectBeanDescription(type, annotated)
            val value = description.findJsonValueAccessor()
            return when {
                introspector.findSerializer(config, annotated) != null -> true
                introspector.findSerializationConverter(config, annotated) != null -> true
                description.findAnyGetter() != null -> true
                value != null -> isAt(value.type)
                else -> description.findProperties().filterNot { it.isComputed() }.mapNotNull { it.accessor }
                    .any { isAt(it) }
            }
        }

        /**
         * Whether the value of the property read by [member] can, or it names a serializer or a converter of its own.
         * An annotation names a converter by its class; an instance is the Kotlin module's, which boxes a value class.
         */
        fun isAt(member: AnnotatedMember): Boolean = introspector.findSerializer(config, member) != null ||
            introspector.findSerializationConverter(config, member) is Class<*> ||
            introspector.findContentSerializer(config, member) != null ||
            introspector.findSerializationContentConverter(config, member) != null ||
            isAt(member.type)
    }

    private companion object {
        /** Whether this property is a getter alone, which Wow's JSON writes and reads nothing into. */
        fun BeanPropertyDefinition.isComputed(): Boolean =
            hasGetter() && !hasField() && !hasSetter() && !hasConstructorParameter()
    }
}
