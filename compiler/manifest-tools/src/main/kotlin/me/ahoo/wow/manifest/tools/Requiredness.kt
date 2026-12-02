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

package me.ahoo.wow.manifest.tools

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.kotlinFunction

/**
 * Whether a body may leave a property out, and whether its value takes `null`, as Wow's JSON reads the class being
 * described (#7706, #7728). The witness is Jackson's own description of that class as Wow's mapper reads it
 * ([WowJson.mapper]): the creator Jackson reads the class through (a Kotlin class's primary constructor, a secondary
 * constructor or a factory marked `@JsonCreator`, a record's canonical constructor, a Java `@JsonCreator`), the
 * properties it takes, and Jackson's answer for each, the Kotlin module's for a Kotlin parameter. Not the class that
 * declares the field, and not one constructor found by reflection: a Kotlin class over a Java one, a Java class over a
 * Kotlin one and a secondary constructor are read as Jackson reads them.
 *
 * - A property the creator takes is required when Wow's JSON refuses a body without it. A Kotlin class's creator is
 *   read by the Kotlin module: required when Jackson marks it so (the Kotlin module's answer, a non-null parameter of no
 *   default, or `@JsonProperty(required = true)`) and the parameter has no default, which the module gives first. A
 *   Java creator is read by Jackson: required when it is marked so, or when the value it is given for a property left
 *   out, `null`, is one the property never holds (a primitive, which Wow's JSON refuses `null` for; a Kotlin class's
 *   non-null property, whose constructor the creator forwards it to and which refuses `null`).
 * - A property no creator takes is set after the class is built, when a body has it, so a body may leave it out. It is
 *   required only as a value Wow's JSON always writes that is never null: a Kotlin property of a class body (`var
 *   name: String = ""`), not one a constructor of its class declares.
 * - `required` on a field or a setter (`@JsonProperty(required = true)`) changes nothing: Jackson holds it for a
 *   creator's property alone.
 */
internal object Requiredness {
    /** Jackson's description of each class as Wow's JSON reads it, by class. */
    private val reads = ConcurrentHashMap<Class<*>, BeanDescription>()

    /** Whether a body may not leave [field] out, as Wow's JSON reads the class being described. */
    fun required(field: FieldScope): Boolean {
        val property = propertyOf(field) ?: return ofClassBody(field)
        val parameter = property.constructorParameter ?: return ofClassBody(field)
        kotlinParameterOf(field, parameter)?.let { return property.isRequired && !it.isOptional }
        return property.isRequired || !takesNull(field)
    }

    /**
     * Whether [member]'s value takes `null` as Wow's JSON reads and writes it (#7706): a Kotlin property's by its
     * type, a platform type (one inferred from Java's, `String!`) taking it; a Java field a Kotlin class's creator takes
     * by that parameter's type; any other Java property's unless it is a primitive. A Java reference takes `null`
     * whatever marks it (Jakarta's `@NotNull`, JSpecify's `@NonNull` or `@NullMarked`, JetBrains'): Wow's JSON reads one
     * a body leaves out, or gives `null`, as `null` and writes it back so, and nothing refuses it for an event or a
     * state. A value never `null` is a primitive, or a Kotlin class's non-null property or parameter.
     */
    fun takesNull(member: MemberScope<*, *>): Boolean {
        KotlinMembers.typeOf(member)?.let { type -> return type.isMarkedNullable || KotlinMembers.isPlatform(type) }
        if (member is FieldScope) {
            propertyOf(member)?.constructorParameter?.let { kotlinParameterOf(member, it) }
                ?.let { return it.type.isMarkedNullable }
        }
        return !member.type.erasedType.isPrimitive
    }

    /** The property Jackson reads [field] as in the class being described, not the one that declares the field. */
    private fun propertyOf(field: FieldScope): BeanPropertyDefinition? =
        reads.computeIfAbsent(field.declarationDetails.schemaTargetType.erasedType, ::readingOf).findProperties()
            .firstOrNull { it.internalName == field.declaredName }

    /** Jackson's description of [type] for reading it, from Wow's mapper: its creator and the properties it takes. */
    private fun readingOf(type: Class<*>): BeanDescription {
        val config = WowJson.mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForDeserialization(javaType, introspector.introspectClassAnnotations(javaType))
    }

    /**
     * The Kotlin parameter [parameter] is, when the Kotlin module reads the creator it belongs to: a parameter of a
     * Kotlin class's creator, the class being described of [field] Kotlin too (the module reads a Kotlin class's
     * creators alone). Null for a Java creator, which Jackson reads.
     */
    private fun kotlinParameterOf(field: FieldScope, parameter: AnnotatedParameter): KParameter? {
        if (!field.declarationDetails.schemaTargetType.erasedType.isKotlin()) return null
        return runCatching {
            // A creator is a constructor or a factory method, nothing else.
            val creator = parameter.owner.member
            val function = if (creator is Constructor<*>) creator.kotlinFunction else (creator as Method).kotlinFunction
            function?.valueParameters?.getOrNull(parameter.index)
        }.getOrNull()
    }

    /**
     * Whether [field] is a non-null Kotlin property of a class body, which Wow's JSON always writes: not one the
     * primary constructor of its class declares. A platform type counts as non-null, as Kotlin types it.
     */
    private fun ofClassBody(field: FieldScope): Boolean {
        val property = KotlinMembers.propertyOf(field) ?: return false
        if (property.returnType.isMarkedNullable) return false
        val constructor = runCatching { field.declaringType.erasedType.kotlin.primaryConstructor }.getOrNull()
        return constructor?.parameters.orEmpty().none { it.name == field.declaredName }
    }

    private fun Class<*>.isKotlin(): Boolean = isAnnotationPresent(Metadata::class.java)
}
