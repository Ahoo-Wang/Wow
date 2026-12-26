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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMethod
import java.lang.annotation.Inherited
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** A property of an object: the [member] its schema is read from, and its [type], its owner's arguments bound. */
internal class ObjectMember(
    val member: DescribedMember,
    val type: SchemaType,
    val internalName: String = member.name,
)

/**
 * A member whose value's properties an object holds in its own place: the name of the [property], the [type] of the
 * value, the JVM [rawMember] declaring it, and the [prefix] and [suffix] its properties take there.
 */
internal class UnwrappedMember(
    val property: String,
    val type: SchemaType,
    val rawMember: java.lang.reflect.Member,
    val prefix: String,
    val suffix: String,
)

/** The properties of each class's object that a schema describes, from its walked model. */
internal class ObjectMembers(private val models: WrittenModels) {
    /**
     * The properties Wow's JSON writes or reads of [type]: those a field holds, a supertype's first, then the computed
     * ones, which only a getter tells. A back reference, an unwrapped member, the place an any-getter's entries take
     * and a property the class passes over are none, nor is one of a type Jackson leaves out of every class.
     */
    fun of(type: SchemaType): List<ObjectMember> {
        val written = objectOf(type.raw) ?: return describedOf(type)
        val fields = fieldsOf(type.raw)
        val kept = keptOf(written)
        val held = fields.mapNotNull { field ->
            kept.filter { isHeldBy(it, field) }.let { found -> found.firstOrNull { it.written } ?: found.firstOrNull() }
                ?.takeIf { kept.any { property -> property.internalName == field.name } }
                ?.let { memberOf(type, field, it.name) }
        }.filterNot { isLeftOut(it.type) }
        val named = fields.mapTo(HashSet()) { it.name }
        val computed = kept.filter { property ->
            property.written && property.accessor is AnnotatedMethod &&
                (property.internalName !in named || isHeldByAnother(property, kept))
        }.map { property ->
            val accessor = checkNotNull(property.accessor).member as Method
            val resolved = resolvedGetterOf(type.raw, accessor)
            ObjectMember(
                DescribedMember.of(type.raw, resolved, property.name),
                SchemaTypes.memberType(type, if (resolved.isBridge) accessor else resolved),
                internalName = property.internalName,
            )
        }
        return held + computed
    }

    /**
     * The concrete method on [owner] or its nearest superclass implementing [accessor]: skips synthetic methods (such
     * as generic-erasure bridges), while keeping `-jvm-default=enable` non-synthetic default-method bridges
     * (`ACC_BRIDGE` without `ACC_SYNTHETIC`); falls back to [accessor] when no class in the hierarchy declares a
     * non-synthetic getter.
     */
    private fun resolvedGetterOf(owner: Class<*>, accessor: Method): Method =
        generateSequence(owner) { it.superclass }.firstNotNullOfOrNull { current ->
            val candidates = current.declaredMethods.filter {
                it.name == accessor.name && it.parameterCount == 0 &&
                    !it.isSynthetic && !Modifier.isStatic(it.modifiers) && !Modifier.isPrivate(it.modifiers)
            }
            candidates.firstOrNull { !it.isBridge } ?: candidates.firstOrNull()
        } ?: accessor

    /** The unwrapped members of [type]: the fields as they are declared, then the getters by their property's name. */
    fun unwrappedOf(type: SchemaType): List<UnwrappedMember> {
        val writtenProps = objectOf(type.raw)?.properties?.associateBy { it.internalName }
        val fields = fieldsOf(type.raw).mapNotNull { field ->
            unwrappedMemberOf(type, field.name, field, writtenProps, unwrappingOf(field))
        }
        val fieldNames = fields.mapTo(HashSet()) { it.property }
        val methods = (listOf(type.raw) + OverriddenMembers.supertypes(type.raw))
            .flatMap { it.declaredMethods.asList() }
            .filter { it.parameterCount == 0 && !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
        // A getter's own mark, an @Inherited bundle on an overridden getter, or an interface mark merged by Jackson.
        val getters = methods.groupBy { it.name }.toSortedMap().values.mapNotNull { overriding ->
            val getter = overriding.first()
            val property = propertyOf(getter)
            if (property in fieldNames) return@mapNotNull null
            val mark = unwrappingOf(getter, overriding.drop(1))
                ?: overriding.takeIf { writtenProps?.get(property)?.unwrapped != null }
                    ?.firstNotNullOfOrNull { unwrappingOf(it) }
            unwrappedMemberOf(type, property, getter, writtenProps, mark)
        }
        return fields + getters.sortedBy { it.property }
    }

    private fun unwrappedMemberOf(
        type: SchemaType,
        property: String,
        member: java.lang.reflect.Member,
        writtenProps: Map<String, WrittenNode.Property>?,
        mark: JsonUnwrapped?,
    ): UnwrappedMember? {
        mark ?: return null
        val effective = if (writtenProps != null && property in writtenProps) {
            writtenProps.getValue(property).unwrapped ?: return null
        } else {
            null
        }
        val rawType = SchemaTypes.memberType(type, member)
        val resolvedType = SchemaTypes.marked(rawType, KotlinMembers.boundTypeOf(type.raw, member)) ?: rawType
        return UnwrappedMember(
            property,
            resolvedType,
            member,
            effective?.prefix ?: mark.prefix,
            effective?.suffix ?: mark.suffix,
        )
    }

    /** The properties of [written] but the ones it writes in no place of theirs, or passes over. */
    private fun keptOf(written: WrittenNode.Object): List<WrittenNode.Property> {
        val config = StateJson.mapper.serializationConfig()
        val ignored = config.annotationIntrospector.findPropertyIgnoralByName(config, annotated(written.type.rawClass))
        val anyGetter = written.open?.anyGetter
        return written.properties.filter { property ->
            (property.written || property.read != null) && !property.backReference && property.unwrapped == null &&
                property.name != anyGetter &&
                (property.internalName !in ignored.ignored || ignored.allowGetters && property.written)
        }
    }

    /**
     * The properties of an application's class that Wow's JSON writes with a serializer of its own: the fields Jackson
     * would write of it. None of a map, or of a class of the platform's.
     */
    private fun describedOf(type: SchemaType): List<ObjectMember> {
        if (!DeclaredSchemas.isOwn(type.raw) || type.isMap) return emptyList()
        val properties = DescribedClass(type.raw, StateJson.mapper).writtenProperties
        return fieldsOf(type.raw).mapNotNull { field ->
            properties.firstOrNull { it.internalName == field.name }?.let { memberOf(type, field, it.name) }
        }
    }

    private fun memberOf(type: SchemaType, member: java.lang.reflect.Member, name: String): ObjectMember =
        ObjectMember(DescribedMember.of(type.raw, member, name), SchemaTypes.memberType(type, member), member.name)

    private fun objectOf(raw: Class<*>): WrittenNode.Object? {
        val model = models.of(raw, StateJson.mapper, StateJson.mapper)
        return model.objectOf(model.root) ?: model.objects.firstOrNull { it.type.rawClass == raw }
    }

    /** The fields of [raw] and of its superclasses, theirs first; one a subclass declares anew is the subclass's. */
    private fun fieldsOf(raw: Class<*>): List<Field> {
        val fields = LinkedHashMap<String, Field>()
        generateSequence(raw) { it.superclass }.toList().asReversed().flatMap { it.declaredFields.asList() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }.forEach { fields[it.name] = it }
        return fields.values.toList()
    }

    private fun isHeldBy(property: WrittenNode.Property, field: Field): Boolean =
        property.internalName == field.name || fieldsOf(property).any { it.name == field.name }

    private fun isHeldByAnother(property: WrittenNode.Property, all: List<WrittenNode.Property>): Boolean =
        all.any { other -> other !== property && fieldsOf(other).any { it.name == property.internalName } }

    private fun fieldsOf(property: WrittenNode.Property): List<AnnotatedField> =
        property.members.filterIsInstance<AnnotatedField>()

    /** Whether Jackson leaves each property of [type] out (`@JsonIgnoreType`). */
    private fun isLeftOut(type: SchemaType): Boolean {
        val config = StateJson.mapper.serializationConfig()
        return config.annotationIntrospector.isIgnorableType(config, annotated(type.value.raw)) == true
    }

    private fun annotated(raw: Class<*>): AnnotatedClass {
        val config = StateJson.mapper.serializationConfig()
        return config.classIntrospectorInstance().introspectClassAnnotations(config.constructType(raw))
    }

    /** The enabled `@JsonUnwrapped` on [own], or in an `@Inherited` bundle on [overridden]; null for none. */
    private fun unwrappingOf(own: AnnotatedElement, overridden: List<AnnotatedElement> = emptyList()): JsonUnwrapped? {
        val inherited = overridden.flatMap { parent ->
            parent.annotations.filter { it.annotationClass.java.isAnnotationPresent(Inherited::class.java) }
        }
        return Annotations.among(own.annotations.asList() + inherited, JsonUnwrapped::class.java, Annotations.JACKSON)
            ?.takeIf { it.enabled }
    }

    /** The name of the property [getter] gives: its own without its `get` or `is`. */
    private fun propertyOf(getter: Method): String {
        val prefix = listOf("get", "is")
            .firstOrNull { getter.name.startsWith(it) && getter.name.getOrNull(it.length)?.isUpperCase() == true }
            ?: return getter.name
        return getter.name.removePrefix(prefix).replaceFirstChar { it.lowercase() }
    }
}
