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
import com.github.victools.jsonschema.generator.Option
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.module.jackson.JacksonOption
import com.github.victools.jsonschema.module.jackson.JacksonSchemaModule
import me.ahoo.wow.manifest.tools.model.DeclaredProperties
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * The Jackson module, also taking a property's name from Jackson's own view of the bean, keeping, of the
 * methods, the getters of the computed properties ([computed]), naming an unwrapped member's properties as
 * Jackson writes them and requiring none of a member in [leftOut] ([UnwrappedMembers]), noting each class's
 * any-getter, whose values [anyGetters] reads, and marking `writeOnly` what Wow's JSON reads and does not write
 * ([WriteOnlyMarks]).
 */
internal class JacksonNames(
    private val anyGetters: AnyGetterValues,
    private val marks: WriteOnlyMarks,
    private val leftOut: Set<String>,
    models: WrittenModels,
    vararg options: JacksonOption,
) : JacksonSchemaModule(*options) {
    override fun applyToConfigBuilder(builder: SchemaGeneratorConfigBuilder) {
        // A class's unwrapped members and @EnumNaming enumerations as Jackson writes them, ahead of the module's own.
        val general = builder.forTypesInGeneral()
        general.withCustomDefinitionProvider(UnwrappedMembers(general, leftOut))
        general.withCustomDefinitionProvider(EnumNamingSchemas(general))
        // Keep transient fields in candidate scanning so one written through its public getter is described (#7961);
        // super.applyToConfigBuilder still ignores transient fields Jackson omits from BeanDescription.findProperties().
        builder.with(Option.TRANSIENT_FIELDS)
        super.applyToConfigBuilder(builder)
        builder.forMethods().withIgnoreCheck { computed(it) == null }
        // Omit any-getter places (#7761) and properties of @JsonIgnoreType classes (#7961).
        builder.forFields().withIgnoreCheck { anyGetterPlace(it) || ignorableType(it) }
        builder.forFields().withInstanceAttributeOverride { a, field, _ -> JsonReading.describe(a, field) }
        // A class Jackson writes more of than its properties is open ([OpenClasses]).
        builder.forTypesInGeneral().withTypeAttributeOverride { attributes, scope, _ ->
            if (OpenClasses.isObject(attributes)) {
                val type = scope.type.erasedType
                val description = getBeanDescriptionForClass(scope.type)
                OpenClasses.describe(attributes, type, description) { written.anyGetterPlace(type) }
                JsonReading.describe(attributes, type)
                // Its any-getter's values, which the build reads for sensitive ones ([AnyGetterValues]).
                anyGetters.note(scope.type, description) { written.anyGetterPlace(type) }
            }
        }
    }

    /** What Wow's JSON writes of each class ([StateJson.mapper]). */
    private val written = DeclaredProperties(models)

    /** Jackson's descriptions of each class as Wow's JSON reads and writes it, for write-only property names. */
    private val describedClasses = ConcurrentHashMap<Class<*>, DescribedClass>()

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
        val described = method.declaringTypeMembers.allTypesAndOverrides().first().type
        val properties = getBeanDescriptionForClass(described).findProperties()
        val property = properties.firstOrNull { it.getter?.name == raw.name } ?: return null
        val declaring = described.erasedType
        val fieldOwnedByOther = properties.any { it !== property && it.field?.name == property.internalName }
        val backed = !fieldOwnedByOther && generateSequence(declaring) { it.superclass }.any { type ->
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

    /** Whether Jackson ignores properties of [field]'s declared type (`@JsonIgnoreType`, direct, inherited or bundled). */
    private fun ignorableType(field: FieldScope): Boolean {
        val config = StateJson.mapper.serializationConfig()
        val classInfo = getBeanDescriptionForClass(field.type).classInfo
        return config.annotationIntrospector.isIgnorableType(config, classInfo) == true
    }

    /**
     * Keeps fields listed in `@JsonIgnoreProperties(allowGetters = true)` that Wow's JSON still writes (#7717):
     * victools' [JacksonSchemaModule.shouldIgnoreField] reads `JsonIgnoreProperties.Value.getIgnored()` rather than
     * serialization ignorals and drops them. Kept fields are marked `readOnly` by [getReadOnlyCheck].
     */
    override fun shouldIgnoreField(field: FieldScope): Boolean {
        if (!super.shouldIgnoreField(field)) return false
        val described = field.declaringTypeMembers.allTypesAndOverrides().first().type
        val description = getBeanDescriptionForClass(described)
        val config = StateJson.mapper.serializationConfig()
        val ignoral = config.annotationIntrospector.findPropertyIgnoralByName(config, description.classInfo)
        val declared = field.declaredName
        if (!ignoral.allowGetters || declared !in ignoral.ignored) return true
        val property = description.findProperties().firstOrNull {
            it.internalName == declared || it.internalName == field.name
        } ?: return true
        return property.name !in written.names(described.erasedType)
    }

    /**
     * Whether [member]'s property is read-only, as Wow's JSON reads and writes the class being described
     * ([WriteOnlyMarks.readOnly]): written by Wow's JSON and not read back (#7852). Overrides victools'
     * annotation-only check, which can emit `readOnly` alongside `writeOnly` or misread conflicting access marks.
     * Method-backed properties are handled by [Requiredness.readOnly].
     */
    override fun getReadOnlyCheck(member: MemberScope<*, *>): Boolean =
        (member as? FieldScope)?.let(marks::readOnly) ?: false

    /**
     * Whether [member]'s property is write-only, as Wow's JSON reads and writes the class being described
     * ([WriteOnlyMarks.writeOnly], which notes a write-only mark Wow's JSON does not take). A method the schema keeps is
     * a computed property's getter ([computed]), which Wow's JSON writes: never write-only, but still checked for an
     * untaken `WRITE_ONLY` mark on its setter or creator parameter (#7852).
     */
    override fun getWriteOnlyCheck(member: MemberScope<*, *>): Boolean = when (member) {
        is FieldScope -> marks.writeOnly(member)
        is MethodScope -> {
            computed(member)?.let { marks.noteComputed(member, it.internalName) }
            false
        }
        else -> false
    }

    override fun getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member: MemberScope<*, *>): String? {
        // Ask Jackson's BeanDescription of the concrete described type first, so later @JacksonAnnotationsInside
        // bundles, subclass constructor parameter renames and subclass @JsonNaming strategies match Jackson (#7973).
        if (member is MethodScope) {
            return computed(member)?.name ?: super.getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member)
        }
        if (member is FieldScope) {
            val described = member.declaringTypeMembers.allTypesAndOverrides().first().type
            val erased = described.erasedType
            val matches = getBeanDescriptionForClass(described).findProperties()
                .filter { it.internalName == member.declaredName || it.field?.name == member.declaredName }
            val property = matches.firstOrNull { it.name in written.names(erased) }
                ?: describedClasses.computeIfAbsent(erased, ::DescribedClass).readPropertyFor(member.declaredName)
                ?: matches.firstOrNull()
            if (property != null) {
                return property.name.takeIf { it != member.declaredName }
            }
        }
        return super.getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member)
    }
}
