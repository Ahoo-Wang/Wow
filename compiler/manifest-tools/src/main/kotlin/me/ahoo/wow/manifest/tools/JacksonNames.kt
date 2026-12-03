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
import com.github.victools.jsonschema.generator.MethodScope
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.module.jackson.JacksonOption
import com.github.victools.jsonschema.module.jackson.JacksonSchemaModule
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * The Jackson module, also taking a property's name from Jackson's own view of the bean, keeping, of the
 * methods, the getters of the computed properties ([computed]), naming an unwrapped member's properties as
 * Jackson writes them ([UnwrappedMembers]), noting each class's any-getter, whose values [anyGetters] reads, and
 * marking `writeOnly` what Wow's JSON reads and does not write ([getWriteOnlyCheck]).
 */
internal class JacksonNames(
    private val anyGetters: AnyGetterValues,
    vararg options: JacksonOption,
) : JacksonSchemaModule(*options) {
    override fun applyToConfigBuilder(builder: SchemaGeneratorConfigBuilder) {
        // A class's unwrapped members with their names as Jackson writes them, ahead of the module's own.
        builder.forTypesInGeneral().withCustomDefinitionProvider(UnwrappedMembers(builder.forTypesInGeneral()))
        super.applyToConfigBuilder(builder)
        builder.forMethods().withIgnoreCheck { computed(it) == null }
        // The property whose place an any-getter's entries take, a key Wow's JSON never writes (#7761).
        builder.forFields().withIgnoreCheck(::anyGetterPlace)
        // A class Jackson writes more of than its properties is open ([OpenClasses]).
        builder.forTypesInGeneral().withTypeAttributeOverride { attributes, scope, _ ->
            if (OpenClasses.isObject(attributes)) {
                val type = scope.type.erasedType
                val description = getBeanDescriptionForClass(scope.type)
                OpenClasses.describe(attributes, type, description) { written.anyGetterPlace(type) }
                // Its any-getter's values, which the build reads for sensitive ones ([AnyGetterValues]).
                anyGetters.note(scope.type, description) { written.anyGetterPlace(type) }
            }
        }
    }

    /** What Wow's JSON writes of each class ([StateJson.mapper]). */
    private val written = WrittenProperties()

    /** Jackson's description of each class as Wow's JSON reads it ([WowJson.mapper]), by class. */
    private val reads = ConcurrentHashMap<Class<*>, BeanDescription>()

    /** Jackson's description of each class as Wow's JSON writes it ([WowJson.mapper]), by class. */
    private val writes = ConcurrentHashMap<Class<*>, BeanDescription>()

    /**
     * The property Jackson writes by [method], a getter with no field behind it: a computed property, such as a
     * Kotlin `val total: Int get() = ...`, which a snapshot of the state holds. Null for any other method: a
     * function, a getter Jackson ignores (`@get:JsonIgnore`), the getter of a field, and a getter Wow's JSON
     * does not write, of a class it writes with a serializer of its own (an `AggregateRef`'s `isAssigned`).
     */
    fun computed(method: MethodScope): BeanPropertyDefinition? {
        // A getter takes no argument, so a function of arguments is no property's; nor is a static method, which
        // the generator does not offer. A computed container's items are no member of their own: [Containers]
        // writes the container whole, its items referring to their type, so no item scope is offered.
        val raw = method.rawMember
        if (raw.parameterCount != 0) return null
        // The property Jackson writes by a getter of the method's name, of the declaring type or a supertype,
        // and not by that very method: a class Kotlin compiles in its default mode (`-jvm-default=enable`)
        // repeats each default getter of its interfaces as a bridge, which the generator offers and Jackson
        // skips for the interface's getter.
        val property = getBeanDescriptionForClass(method.declaringType).findProperties()
            .firstOrNull { it.getter?.name == raw.name } ?: return null
        val declaring = method.declaringType.erasedType
        val backed = generateSequence(declaring) { it.superclass }.any { type ->
            type.declaredFields.any { it.name == property.internalName && !Modifier.isStatic(it.modifiers) }
        }
        val writes = property.name in written.names(declaring)
        return property.takeIf { !backed && writes }
    }

    /**
     * Whether [field]'s property is the one whose place the entries of its class's any-getter take, which is no
     * property of the schema ([OpenClasses.isAnyGetterPlace]). Asked of the class being described, whose any-getter
     * may override the getter of a superclass's field.
     */
    private fun anyGetterPlace(field: FieldScope): Boolean {
        val described = field.declaringTypeMembers.allTypesAndOverrides().first().type
        return OpenClasses.isAnyGetterPlace(field.declaredName, getBeanDescriptionForClass(described)) {
            written.anyGetterPlace(described.erasedType)
        }
    }

    /**
     * Whether [member]'s property is write-only (#7835): Wow's JSON reads it from a body and writes none of it, as
     * Jackson's own descriptions of the class being described say, Wow's mapper's for reading the class and for
     * writing it ([WowJson.mapper]). Read is a property with a constructor parameter, a setter or a field left to set
     * it by, a `val`'s private field among them; written, one with a getter or a field left to get it by. Jackson
     * splits a property whose accessors it names apart into one property of each name, so the field's is read, or
     * written, when any property Jackson holds for it is. Jackson
     * decides both, so every way its marks drop an accessor counts as Jackson counts it (`@JsonProperty(access = …)`
     * on any of the property's members or on one it overrides, in an annotation that bundles one, the creator being
     * the class's own, whichever class declares the property; an ignored getter beside a named setter; a private
     * constructor property, which has no getter), and none of the annotations is read here. A method the schema keeps
     * is a computed property's getter ([computed]), which Wow's JSON writes: never write-only.
     */
    override fun getWriteOnlyCheck(member: MemberScope<*, *>): Boolean {
        val field = member as? FieldScope ?: return false
        val described = field.declarationDetails.schemaTargetType.erasedType
        val read = reads.computeIfAbsent(described) { describe(it, reading = true) }
            .holds(field) { it.hasConstructorParameter() || it.hasSetter() || it.hasField() }
        return read && !writes.computeIfAbsent(described) { describe(it, reading = false) }.holds(field) {
            it.couldSerialize()
        }
    }

    /** Whether a property Jackson holds for [field] in this description, by the field's name, is [such]. */
    private fun BeanDescription.holds(field: FieldScope, such: (BeanPropertyDefinition) -> Boolean): Boolean =
        findProperties().any { it.internalName == field.declaredName && such(it) }

    /** Jackson's description of [type] by Wow's mapper, for [reading] it or for writing it. */
    private fun describe(type: Class<*>, reading: Boolean): BeanDescription {
        val config = if (reading) WowJson.mapper.deserializationConfig() else WowJson.mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        val annotated = introspector.introspectClassAnnotations(javaType)
        return if (reading) {
            introspector.introspectForDeserialization(javaType, annotated)
        } else {
            introspector.introspectForSerialization(javaType, annotated)
        }
    }

    override fun getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member: MemberScope<*, *>): String? {
        super.getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member)?.let { return it }
        // A computed property is named as Jackson writes it: `total` of `getTotal()`.
        if (member is MethodScope) {
            return computed(member)?.name
        }
        if (member !is FieldScope) {
            return null
        }
        // A Kotlin constructor parameter's @JsonProperty is seen by Jackson, not on the field victools reads.
        val property = getBeanDescriptionForClass(member.declaringType).findProperties()
            .firstOrNull { it.internalName == member.declaredName }
        return property?.name?.takeIf { it != member.declaredName }
    }
}
