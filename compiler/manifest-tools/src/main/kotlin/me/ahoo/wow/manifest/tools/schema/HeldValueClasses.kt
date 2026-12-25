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

import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.manifest.tools.probe.JacksonReads
import me.ahoo.wow.manifest.tools.probe.WrittenNode
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Executable
import java.lang.reflect.Type
import kotlin.reflect.KProperty
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.kotlinFunction

/**
 * A type id that a value is written with as one of [family], the type it is declared as, empty where a property's own
 * annotation gives it; [isToldByProperties] where the value's own properties tell it (`DEDUCTION`,
 * `EXISTING_PROPERTY`).
 */
internal data class GivenTypeId(val family: String, val isToldByProperties: Boolean) {
    companion object {
        /** The type id that a `@JsonTypeInfo` of a property's or of the type [family]'s own gives; null for none. */
        fun of(typeInfo: JsonTypeInfo?, family: String = ""): GivenTypeId? =
            typeInfo?.takeIf { it.use != JsonTypeInfo.Id.NONE }?.let {
                GivenTypeId(
                    family,
                    it.use == JsonTypeInfo.Id.DEDUCTION || it.include == JsonTypeInfo.As.EXISTING_PROPERTY,
                )
            }

        /** The type id that [type] has, by its own `@JsonTypeInfo` or a supertype's, its family; null for none. */
        fun ownOf(type: Class<*>): GivenTypeId? =
            PolymorphicTypes.idOwnerOf(type)?.let { of(it.getAnnotation(JsonTypeInfo::class.java), it.name) }
    }
}

/**
 * A value class met, [declared] as its source has it, its arguments among it, and the type that what it holds is [read]
 * and [written] by; [property] is the one that holds it, null for a value within another. [typeId] is the one it is
 * written with as a subtype, and [given] the one that a property gives what it holds.
 */
internal class HeldValueClass(
    val declared: JavaType,
    val read: JavaType,
    val written: JavaType,
    val property: Property? = null,
    val typeId: GivenTypeId? = null,
    val given: GivenTypeId? = null,
) {
    val valueClass: Class<*> get() = declared.rawClass

    /**
     * A property that holds a value class: whether [isUnboxed], and [isReadUnboxed], by a setter, a field or a getter
     * of what the value class holds, a `@JsonAnySetter` function among them ([isAnySetter]); whether what it holds has
     * a type id there ([isTyped]); and what its own annotations say.
     */
    class Property(
        val isUnboxed: Boolean = false,
        val isReadUnboxed: Boolean = false,
        val isAnySetter: Boolean = false,
        val isTyped: Boolean = false,
        val isWrittenByItself: Boolean = false,
        val isTypedOutside: Boolean = false,
    )
}

/**
 * Which value class a place holds, and by which types the JVM lets Jackson read and write what that one holds
 * ([HeldValueClass]), for [UnreadValueClasses] (#11049).
 */
internal class HeldValueClasses(private val reader: JsonMapper, private val types: ValueClassTypes) {
    /**
     * The value class [type] held as itself, which is boxed: written by Wow's serializer, by one that no row classes (the
     * Kotlin module's of a `@JsonValue` function), or, itself a collection or a map, as what it contains.
     */
    fun asItself(type: JavaType, typeId: GivenTypeId? = null, given: GivenTypeId? = null): HeldValueClass {
        val kept = types.keptBy(type)
        return HeldValueClass(type, read = kept, written = kept, typeId = typeId, given = given)
    }

    /**
     * What the `@JsonAnySetter` [setter] of [owner] reads: each value of a map, or its function's second parameter,
     * which the JVM types as what a value class holds.
     */
    fun valuesReadBy(setter: AnnotatedMember, owner: JavaType): HeldValueClass? {
        val given = GivenTypeId.of(setter.getAnnotation(JsonTypeInfo::class.java))
        if (setter !is AnnotatedMethod) {
            val values = valuesOf(setter, owner) ?: return null
            return HeldValueClass(values, values, values, given = given)
        }
        val read = resolved(setter.annotated.genericParameterTypes.last(), owner, setter.declaringClass)
        val declared = runCatching { setter.annotated.kotlinFunction }.getOrNull()?.valueParameters?.last()?.type
            ?.let { types.declaredAs(it, owner.findSuperType(setter.declaringClass) ?: owner) } ?: read
        if (!ValueClassTypes.isValueClass(declared) || declared.rawClass == read.rawClass) {
            return HeldValueClass(read, read, read, given = given)
        }
        val property = HeldValueClass.Property(isReadUnboxed = true, isAnySetter = true)
        return HeldValueClass(declared, read, types.keptBy(declared), property, given = given)
    }

    /** The type of the values of the map that [member] of [owner] is or gives; null for no map. */
    fun valuesOf(member: AnnotatedMember, owner: JavaType): JavaType? =
        resolved(genericTypeOf(member), owner, member.declaringClass).contentType

    /** The JVM's type of [member], with its generics: a field's, a parameter's or what a function gives. */
    private fun genericTypeOf(member: AnnotatedMember): Type = when (member) {
        is AnnotatedField -> member.annotated.genericType
        is AnnotatedParameter -> (member.owner.member as Executable).genericParameterTypes[member.index]
        else -> (member as AnnotatedMethod).annotated.genericReturnType
    }

    /** The value class that [property] of [owner] is declared as; null for a property of any other type. */
    fun by(owner: JavaType, property: WrittenNode.Property): HeldValueClass? {
        val raw = owner.rawClass
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val read = JacksonReads.reading(raw, reader).findProperties().named(property.internalName)?.primaryMember
        val reading = read?.takeIf { property.read != null }
        val member = memberOf(raw, property.internalName)
        val declared = valueClassOf(member, reading, owner) ?: return null
        val written =
            JacksonReads.writing(raw, StateJson.mapper).findProperties().named(property.internalName)?.primaryMember
        val typeWritten = member?.let { writtenAs(it, owner) }
        val kept = reading?.let { readAs(it, owner) } ?: typeWritten ?: return null
        val isReadUnboxed = kept.rawClass != declared.rawClass && reading !is AnnotatedParameter
        val typeInfo = (read ?: written)?.getAnnotation(JsonTypeInfo::class.java)
        val given = GivenTypeId.of(typeInfo)
        return HeldValueClass(
            declared,
            // Read by a setter's, a field's or a getter's own type; by a constructor's parameter as the value class.
            read = if (isReadUnboxed) kept else typeKept(declared, kept),
            written = typeKept(declared, typeWritten ?: kept),
            property = HeldValueClass.Property(
                isUnboxed = kept.rawClass != declared.rawClass,
                isReadUnboxed = isReadUnboxed && reading != null,
                isTyped = isTyped(typeWritten ?: kept, given),
                isWrittenByItself = ValueClassJson.isWriter(written?.getAnnotation(JsonSerialize::class.java)),
                isTypedOutside = property.read == WrittenNode.Read.CREATOR &&
                    typeInfo?.include == JsonTypeInfo.As.EXTERNAL_PROPERTY,
            ),
            given = given,
        )
    }

    /** Whether Jackson asks a value of [type], as a property has it, for a type id: its own, or the one [given] it. */
    private fun isTyped(type: JavaType, given: GivenTypeId?): Boolean = PolymorphicTypes.hasTypeId(type.rawClass) ||
        given != null && !type.isContainerType && !type.isReferenceType

    /** The value class that [member] is declared as or, with none, one that a creator alone takes; null for no value class. */
    private fun valueClassOf(member: KProperty<*>?, reading: AnnotatedMember?, owner: JavaType): JavaType? {
        val type = member?.returnType ?: (reading as? AnnotatedParameter)?.let { KotlinCreators.parameterOf(it) }?.type
        return type?.let { types.declaredAs(it, owner) }?.takeIf(ValueClassTypes::isValueClass)
    }

    /** The type kept of what [declared], a value class that a member types as [member], holds: boxed or unboxed. */
    private fun typeKept(declared: JavaType, member: JavaType): JavaType =
        if (member.rawClass == declared.rawClass) types.keptBy(member) else types.keptUnboxed(declared)

    private fun List<BeanPropertyDefinition>.named(internalName: String) =
        firstOrNull { it.internalName == internalName }

    private fun memberOf(raw: Class<*>, name: String): KProperty<*>? =
        runCatching { raw.kotlin.memberProperties }.getOrNull().orEmpty().firstOrNull { it.name == name }

    /**
     * The type that [member], by which Jackson reads a property of [owner], has: a creator's parameter, a setter's, a
     * field, or a getter whose value is read into (`@JsonMerge`).
     */
    private fun readAs(member: AnnotatedMember, owner: JavaType): JavaType {
        // Kotlin's signature of a parameter keeps less than its getter's: a `Box<Tender>?` is a `Box<Payment>`.
        val type = (member as? AnnotatedMethod)?.annotated?.genericParameterTypes?.singleOrNull() ?: genericTypeOf(member)
        return resolved(type, owner, member.declaringClass)
    }

    private fun writtenAs(property: KProperty<*>, owner: JavaType): JavaType? =
        property.javaGetter?.let { resolved(it.genericReturnType, owner, it.declaringClass) }
            ?: property.javaField?.let { resolved(it.genericType, owner, it.declaringClass) }

    /** [type], of a member that [declaring] declares and [owner] may inherit, its type variables bound. */
    private fun resolved(type: Type, owner: JavaType, declaring: Class<*>): JavaType =
        reader.typeFactory.resolveMemberType(type, (owner.findSuperType(declaring) ?: owner).bindings)

    /**
     * The type id that [property] of [owner] gives what its container holds, or a class that a `@JsonValue` member
     * writes; null for none, and for any other value, whose type id its own node has.
     */
    fun givenBy(owner: Class<*>, property: WrittenNode.Property): GivenTypeId? {
        when (property.node) {
            is WrittenNode.Array, is WrittenNode.Map, is WrittenNode.Reference, is WrittenNode.Declared -> Unit
            else -> return null
        }
        val definition = JacksonReads.reading(owner, reader).findProperties().named(property.internalName)
            ?: JacksonReads.writing(owner, StateJson.mapper).findProperties().named(property.internalName)
        return GivenTypeId.of(definition?.primaryMember?.getAnnotation(JsonTypeInfo::class.java))
    }
}
