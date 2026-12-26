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

package me.ahoo.wow.manifest.tools.schema

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.MethodScope
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.KotlinCreators
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenModelWalkHelpers
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor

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
 *   read by the Kotlin module, through the Kotlin function it maps the creator to (a constructor that takes a value
 *   class through the synthetic one beside it, as the module does): required when Jackson marks it so (the Kotlin
 *   module's answer, a non-null parameter of no default, or `@JsonProperty(required = true)`), the parameter has no
 *   default, which the module gives first, and it is no non-null reference as Jackson describes the parameter's type
 *   (an `Optional`, an `AtomicReference`, an `OptionalInt`, whatever `JavaType.isReferenceType` holds of): the module
 *   gives a non-null parameter a body leaves out the absent value Jackson has for it before it refuses the body, and a
 *   reference's is its empty value (an empty `Optional`, an `AtomicReference` of nothing), Wow's mapper keeping
 *   `USE_NULL_FOR_MISSING_REFERENCE_VALUES` off. So a reference a Kotlin creator takes is never required,
 *   `@JsonProperty(required = true)` or not (#7813); a nullable one is decided as any nullable parameter is. A Java
 *   creator is read by Jackson: required when it is marked so, or when the value it is given for a property left
 *   out, `null`, is one the property never holds (a primitive, which Wow's
 *   JSON refuses, `null` or left out, on every Jackson minor; a Kotlin class's non-null property, whose constructor
 *   the creator forwards it to and which refuses `null`).
 * - A property no creator takes is set after the class is built, when a body has it, so a body may leave it out, and
 *   it is not required: the schema says what a body must hold. One kind is the exception, as #7706 drew it: a non-null
 *   Kotlin property of a class body (`var name: String = ""`) that Jackson does not suppress (`@JsonInclude`). The
 *   class's own code gives it its value, no constructor is offered it, and Wow's JSON always writes it, so the schema
 *   describes it as a writer holds it, required. The writer of a write-only one is the mapper that sends a command
 *   ([CommandBodyJson]): one it may leave out is not required either (#8862), as the shared model says of both
 *   ([WrittenNode.Property.suppressed]). A property a constructor declares is an input of the class instead,
 *   and where the creator Jackson reads the class through does not take it (a secondary constructor's class,
 *   `Resized.code`; a subclass that passes it to its superclass's constructor, `class Sub : Base("x")`), a body may
 *   leave it out and it is not required, though it is written as always.
 * - `required` on a field or a setter (`@JsonProperty(required = true)`) changes nothing: Jackson holds it for a
 *   creator's property alone.
 *
 * A field Jackson's reading holds no property for, and a Kotlin class's creator the Kotlin module maps to no function,
 * fail the generation, naming the class and the property: the two would answer by another rule than Wow's JSON's.
 * Each [SchemaIntrospector] has one, so the descriptions it keeps go with that introspector's class loader.
 */
internal class Requiredness(private val models: WrittenModels) {
    /** Jackson's description of each class as Wow's JSON reads it, by class. */
    private val described = ConcurrentHashMap<Class<*>, DescribedClass>()

    /** Whether a body may not leave [field] out, as Wow's JSON reads the class being described. */
    fun required(field: FieldScope): Boolean {
        val property = propertyOf(field)
        val parameter = property.constructorParameter ?: return ofClassBody(field) && !isSuppressed(field)
        return requiredParameter(field, property, parameter)
    }

    /**
     * Whether Wow's JSON reads nothing back into the method-backed property [method]: a true computed getter is
     * `readOnly`, whereas one read by a `@JsonCreator`, a mix-in creator (such as Kotlin's closed ranges) or a setter
     * is not (#8048).
     */
    fun readOnly(method: MethodScope): Boolean = readPropertyOf(method) == null

    /**
     * Whether a body may not leave the method-backed property [method] out: a computed property (read-only) is always
     * written unless its Kotlin type is nullable or Jackson suppresses it (`@JsonInclude`), so required only then; one
     * Wow's JSON reads back follows its creator parameter when a creator takes it, and is optional when set only
     * through a setter (#8048).
     */
    fun required(method: MethodScope): Boolean {
        val property = readPropertyOf(method)
            ?: return KotlinMembers.typeOf(method)?.isMarkedNullable == false && !isSuppressed(method)
        val parameter = property.constructorParameter ?: return false
        return requiredParameter(method, property, parameter)
    }

    private fun requiredParameter(
        member: MemberScope<*, *>,
        property: BeanPropertyDefinition,
        parameter: AnnotatedParameter,
    ): Boolean {
        kotlinParameterOf(member, parameter)?.let {
            return property.isRequired && !it.isOptional && (it.type.isMarkedNullable || !parameter.type.isReferenceType)
        }
        return property.isRequired || !takesNull(member)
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
        KotlinMembers.typeOf(member)?.let { return KotlinMembers.takesNull(it) }
        if (member is FieldScope) {
            propertyOf(member).constructorParameter?.let { kotlinParameterOf(member, it) }
                ?.let { return it.type.isMarkedNullable }
        }
        return !member.type.erasedType.isPrimitive
    }

    /** The property Jackson reads [field] as in the class being described, not the one that declares the field. */
    private fun propertyOf(field: FieldScope): BeanPropertyDefinition {
        val type = field.declarationDetails.schemaTargetType.erasedType
        return describedOf(type).readProperty(field.declaredName) ?: error(
            "Wow's JSON reads no property of ${type.name} for its field ${field.declaredName}, which the " +
                "schema describes: whether a body may leave it out cannot be told as Wow's JSON reads it.",
        )
    }

    /** The property Wow's JSON reads for [method] in the class being described, matched by wire name; null if none. */
    private fun readPropertyOf(method: MethodScope): BeanPropertyDefinition? =
        describedOf(method.declarationDetails.schemaTargetType.erasedType).readUnder(method.name)

    private fun describedOf(type: Class<*>): DescribedClass = described.computeIfAbsent(type) { DescribedClass(it) }

    /**
     * The Kotlin parameter [parameter] is, when the Kotlin module reads the creator it belongs to: a parameter of the
     * creator of a Kotlin class being described (the module reads a Kotlin class's creators alone), through the Kotlin
     * function the module maps it to. Null for a Java class's creator, which Jackson reads.
     */
    private fun kotlinParameterOf(member: MemberScope<*, *>, parameter: AnnotatedParameter): KParameter? {
        val described = member.declarationDetails.schemaTargetType.erasedType
        if (!described.isKotlin()) return null
        return KotlinCreators.parameterOf(parameter) ?: error(
            "The Kotlin module maps the creator of ${described.name} that takes ${member.declaredName} " +
                "(${parameter.owner.member}) to no Kotlin parameter, so whether a body may leave it out cannot be " +
                "told as Wow's JSON reads it.",
        )
    }

    /**
     * Whether [field] is a non-null Kotlin property of a class body, which Wow's JSON always writes: not one the
     * primary constructor of its class declares. A platform type counts as non-null, as Kotlin types it.
     */
    private fun ofClassBody(field: FieldScope): Boolean {
        val property = KotlinMembers.propertyOf(field) ?: return false
        if (property.returnType.isMarkedNullable) return false
        val parameters = field.declaringType.erasedType.kotlin.primaryConstructor?.parameters.orEmpty()
        return parameters.none { it.name == field.declaredName }
    }

    /**
     * Whether Wow's JSON may omit [field] when writing its class (`@JsonInclude` other than `ALWAYS`), a write-only one
     * when the mapper that sends a body writes the class. The model holds no property only read of a class that a
     * deserializer of its own or a converter reads, so [CommandBodyJson.inclusions] says it of that one's: the request
     * of a service's route, as `WrittenSchemaParity` refuses a command read so.
     */
    private fun isSuppressed(field: FieldScope): Boolean {
        val described = field.declarationDetails.schemaTargetType.erasedType
        val owner = writtenObjectOf(described)
        val property = owner?.properties?.firstOrNull { it.internalName == field.declaredName }
            ?: owner?.property(field.name)
        if (property != null) return property.suppressed != WrittenNode.Suppressed.NEVER
        return isSuppressedByCommandBody(described, field)
    }

    private fun isSuppressedByCommandBody(described: Class<*>, field: FieldScope): Boolean {
        val readName = describedOf(described).readPropertyFor(field.declaredName)?.name ?: field.name
        val inclusion = attempt { CommandBodyJson.inclusions(StateJson.mapper.constructType(described))[readName] }
            ?: return false
        return WrittenModelWalkHelpers.suppressedFrom(inclusion.valueInclusion) != WrittenNode.Suppressed.NEVER
    }

    /** Whether Wow's JSON may omit [method] when writing its class (`@JsonInclude` other than `ALWAYS`). */
    private fun isSuppressed(method: MethodScope): Boolean {
        val owner = writtenObjectOf(method.declarationDetails.schemaTargetType.erasedType) ?: return false
        val property = owner.property(method.name) ?: return false
        return property.suppressed != WrittenNode.Suppressed.NEVER
    }

    private fun writtenObjectOf(described: Class<*>): WrittenNode.Object? {
        val model = models.of(described, StateJson.mapper, StateJson.mapper)
        return model.objectOf(model.root) ?: model.objects.firstOrNull { it.type.rawClass == described }
    }

    private fun Class<*>.isKotlin(): Boolean = isAnnotationPresent(Metadata::class.java)
}
