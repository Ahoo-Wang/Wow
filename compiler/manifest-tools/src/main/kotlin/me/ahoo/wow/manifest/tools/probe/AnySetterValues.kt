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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.model.KotlinCreators
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenObjectWalk
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.convertedFrom
import me.ahoo.wow.manifest.tools.model.isReadWhole
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.impl.ObjectIdValueProperty
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.kotlinFunction
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Refuses an event or a decided command whose `@JsonAnySetter` reads entries into a type the Manifest does not
 * describe (#11115). An open class writes `additionalProperties: true`, so the compatibility check never sees a field
 * removed or turned computed on an entry's class, nor any narrowing between typed values (`String` -> `Int`,
 * `BigDecimal` -> `Int`, `JsonNode` -> `ObjectNode`, `Any?` -> `Any`, `Set`, `Double`, `Date`, enums, or custom
 * codecs).
 *
 * Only `JsonNode` and nullable `Any?` entry values (plus direct `JsonNode`/`ObjectNode` container fields or creator
 * parameters whose entries Jackson reads as `JsonNode`, with `String`/`Any?` keys and no custom deserializer, type
 * info, or key filter on the `@JsonAnySetter`) are allowed on an event or decided command, so no later narrowing can go
 * unseen. States, route payloads, and mounted/system commands are not refused.
 */
internal object AnySetterValues {
    /** Fails, naming each, on any disallowed `@JsonAnySetter` reached by a read-back event or decided command. */
    fun refuse(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels) {
        val roots = eventsOf(fragment, types) + decidedCommandsOf(fragment, types)
        val found = roots.flatMap { (label, read) ->
            targetsOf(models.of(read, StateJson.mapper, StateJson.mapper), models)
                .mapNotNull(::problemOf)
                .distinct()
                .map { "$label: $it" }
        }
        check(found.isEmpty()) {
            "Events or commands whose @JsonAnySetter reads typed values the Manifest does not describe, so a lost " +
                "field, narrowing, or format change would go unnoticed and drop or break stored data: " +
                "${found.joinToString("; ")}. " +
                "An event's or decided command's @JsonAnySetter may take only String keys and JsonNode or Any? " +
                "values, with no custom deserializer, type id, or key filter. Either read the entries as JsonNode " +
                "(or as Any? only when every entry is already a plain JSON primitive, list, or map — never a domain " +
                "object; same JSON and schema, no new revision), or hold them in an ordinary Map<String, V> property " +
                "whose value schema the compatibility check compares (changes the JSON: an event needs a new " +
                "@Revision with @Upgrade; a scheduled command needs a new command)."
        }
    }

    private fun decidedCommandsOf(fragment: Manifest, types: Map<String, Class<*>>): List<Pair<String, Class<*>>> =
        fragment.contexts.flatMap { context ->
            val jobCommands = decidedCommandEntries(context.name, context.commands, types)
            val aggregateCommands = context.aggregates.flatMap { aggregate ->
                decidedCommandEntries("${context.name}.${aggregate.name}", aggregate.commands, types)
            }
            jobCommands + aggregateCommands
        }

    private fun decidedCommandEntries(
        owner: String,
        commands: List<CommandManifest>,
        types: Map<String, Class<*>>,
    ): List<Pair<String, Class<*>>> =
        commands.filter { !it.mounted && !it.system }.mapNotNull { command ->
            types[Manifest.schemaKey(command.schema)]?.let { "$owner command ${command.name} (${it.name})" to it }
        }

    private data class Target(
        val type: JavaType,
        val readerClass: Class<*>,
        val deserializer: BeanDeserializerBase? = null,
    )

    /** Read-back beans carrying an `@JsonAnySetter` reached from [model] (skipping computed getters). */
    private fun targetsOf(model: WrittenModel, models: WrittenModels): List<Target> =
        ReadBackWalk(models).also { it.walk(model, model.root, null) }.targets

    private class ReadBackWalk(private val models: WrittenModels) {
        val targets = mutableListOf<Target>()
        private val reading: DeserializationContext = StateJson.mapper._deserializationContext()
        private val seen = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()
        private val walkedTypes = HashSet<JavaType>()
        private val walkedDeserializers = HashSet<JavaType>()

        fun walk(current: WrittenModel, node: Node, property: Node.Property?) {
            when (node) {
                is Node.Bean -> walkObject(current, current.objectOf(node))
                is Node.Object -> walkObject(current, node)
                is Node.Array -> walk(current, node.element, property)
                is Node.Map -> walk(current, node.value, property)
                is Node.Reference -> walk(current, node.content, property)
                is Node.Union -> walkUnion(current, node, property)
                is Node.Declared -> walkDeclared(current, node, property)
                is Node.Scalar, is Node.Enum, is Node.Tree, is Node.Unknown -> Unit
            }
        }

        private fun walkUnion(current: WrittenModel, node: Node.Union, property: Node.Property?) {
            node.branches.forEach { walk(current, it.node, property) }
            defaultImplOf(node.type, property)?.let(::walkJavaType)
        }

        private fun walkDeclared(current: WrittenModel, node: Node.Declared, property: Node.Property?) {
            if (!wrapped.enter(node)) return
            if (WrappedValues.isReadBack(node, property)) {
                WrappedValues.insideOf(current, node)?.let { walk(current, it, null) }
            }
            if (property != null && isPropertyReadWhole(property)) return
            walkBeanReader(node.type)
            walkDeserializedInput(node.type)
        }

        private fun walkBeanReader(type: JavaType) {
            if (!walkedDeserializers.add(type)) return
            val deserializer = attempt {
                reading.findContextualValueDeserializer(type, null)
            } as? BeanDeserializerBase ?: return
            val creators = deserializer.valueInstantiator ?: return
            val readsProps = !creators.canCreateUsingDelegate() &&
                (creators.canCreateFromObjectWith() || creators.canCreateUsingDefault())
            if (!readsProps) return
            if (deserializer.hasAnySetter() && !UnheldStateMembers.isPlatform(type.rawClass)) {
                targets += Target(type, deserializer.handledType(), deserializer)
            }
            val settables = (deserializer.properties().asSequence() + deserializer.creatorProperties().asSequence())
                .filterNot { it is ObjectIdValueProperty }
                .distinctBy { it.name }
                .toList()
            val coveredNames = HashSet<String>(settables.size)
            settables.forEach { settable ->
                coveredNames += settable.name
                settable.member?.let { walkMemberReadType(it, settable.type) }
            }
            walkUncoveredProperties(type, coveredNames)
        }

        // BeanDeserializerBase.resolve removes setter/field @JsonUnwrapped and EXTERNAL_PROPERTY from properties().
        private fun walkUncoveredProperties(type: JavaType, coveredNames: Set<String>) {
            val desc = reading.introspectBeanDescription(type)
            val ignored = reading.config.getDefaultPropertyIgnorals(type.rawClass, desc.classInfo).ignored
            desc.findProperties()
                .filter { it.name !in coveredNames && it.name !in ignored }
                .forEach { prop ->
                    val member = prop.mutator ?: prop.constructorParameter
                    if (member != null) walkMemberReadType(member, memberReadType(member))
                }
        }

        private fun memberReadType(member: AnnotatedMember): JavaType =
            if (member is AnnotatedMethod && member.parameterCount > 0) member.getParameterType(0) else member.type

        private fun walkMemberReadType(member: AnnotatedMember, propType: JavaType) {
            if (isReadWhole(reading, member, propType)) {
                convertedFrom(reading, member)?.let(::walkJavaType)
            } else {
                walkJavaType(propType)
                val refined = reading.annotationIntrospector.refineDeserializationType(
                    reading.config,
                    member,
                    propType,
                )
                if (refined != propType) walkJavaType(refined)
            }
        }

        private fun walkJavaType(type: JavaType) {
            if (!walkedTypes.add(type)) return
            val nested = models.of(type, StateJson.mapper, StateJson.mapper)
            walk(nested, nested.root, null)
        }

        private fun walkObject(current: WrittenModel, owner: Node.Object) {
            if (!seen.add(owner)) return
            if (!owner.readsProperties) {
                owner.convertedFrom?.let(::walkJavaType)
                walkDeserializedInput(owner.type)
                return
            }
            val anySetter = owner.anySetter
            if (anySetter != null && !UnheldStateMembers.isPlatform(owner.type.rawClass)) {
                targets += Target(owner.type, anySetter)
            }
            owner.properties.forEach { property ->
                if (property.read == null) return@forEach
                if (isPropertyReadWhole(property)) {
                    property.convertedFrom?.let(::walkJavaType)
                    walkPropertyConverters(property)
                } else {
                    walk(current, property.node, property)
                    walkReadOverrides(property)
                }
            }
        }

        private fun isPropertyReadWhole(property: Node.Property): Boolean =
            property.readWhole || property.members.any { isReadWhole(reading, it, property.node.type) }

        private fun walkPropertyConverters(property: Node.Property) {
            val intro = reading.annotationIntrospector
            val config = reading.config
            property.members.forEach { member ->
                val defs = listOfNotNull(
                    intro.findDeserializationConverter(config, member),
                    intro.findDeserializationContentConverter(config, member),
                )
                defs.forEach { def ->
                    val inputType = reading.converterInstance(member, def).getInputType(reading.typeFactory)
                    walkJavaType(inputType)
                }
            }
        }

        private fun walkReadOverrides(property: Node.Property) {
            val intro = reading.annotationIntrospector
            val config = reading.config
            property.parameter?.let { param ->
                val paramType = param.parameter.type
                if (paramType != property.node.type) walkJavaType(paramType)
            }
            property.members.forEach { member ->
                val base = memberReadType(member)
                val refined = intro.refineDeserializationType(config, member, base)
                if (refined != base && refined != property.node.type) walkJavaType(refined)
            }
        }

        private fun defaultImplOf(type: JavaType, property: Node.Property?): JavaType? {
            val intro = reading.annotationIntrospector
            val config = reading.config
            val classInfo = reading.introspectBeanDescription(type).classInfo
            val sources: List<Annotated> = property?.members.orEmpty() + classInfo
            val impl = sources.firstNotNullOfOrNull { source ->
                intro.findPolymorphicTypeInfo(config, source)?.defaultImpl
                    ?.takeIf { it != Void::class.java && it != Nothing::class.java && it != type.rawClass }
            } ?: return null
            return reading.constructType(impl)
        }

        private fun walkDeserializedInput(type: JavaType) {
            val desc = reading.introspectBeanDescription(type)
            val converterDef =
                reading.annotationIntrospector.findDeserializationConverter(reading.config, desc.classInfo)
            if (converterDef != null) {
                val converter = reading.converterInstance(desc.classInfo, converterDef)
                val inputType = converter.getInputType(reading.typeFactory)
                if (inputType != type) walkJavaType(inputType)
            }
            WrittenObjectWalk.delegatingCreatorsOf(desc)
                .filter { it.paramCount() == 1 }
                .map { it.param(0).type }
                .filter { it != type }
                .forEach(::walkJavaType)
        }
    }

    private fun problemOf(target: Target): String? {
        val reading = StateJson.mapper._deserializationContext()
        val setter = checkNotNull(WrittenObjectWalk.anySetterMemberOf(reading, target.type, target.deserializer))
        if (hasCustomDeserialization(reading, setter)) {
            return "@JsonAnySetter of ${target.readerClass.name} uses a custom deserializer"
        }
        if (hasKeyFilter(reading, setter)) {
            return "@JsonAnySetter of ${target.readerClass.name} filters entry keys"
        }
        val resolved = readTypeOf(reading, setter)
        val keyType = keyTypeOf(setter, resolved)
        if (keyType != null && keyType.rawClass !in ALLOWED_MAP_KEYS) {
            return "@JsonAnySetter of ${target.readerClass.name} takes key type ${keyType.toCanonical()}"
        }
        val valueType = valueTypeOf(reading, setter, resolved)
        if (!isAllowedValue(valueType.rawClass)) {
            return "@JsonAnySetter of ${target.readerClass.name} takes ${valueType.toCanonical()}"
        }
        if (valueType.rawClass == Any::class.java && !isNullableAnyValue(target.type, setter)) {
            return "@JsonAnySetter of ${target.readerClass.name} takes non-null kotlin.Any"
        }
        return null
    }

    private fun isJsonNodeContainer(resolved: JavaType): Boolean =
        resolved.rawClass == JsonNode::class.java || resolved.rawClass == ObjectNode::class.java

    private fun keyTypeOf(setter: AnnotatedMember, resolved: JavaType): JavaType? = when {
        setter is AnnotatedMethod -> setter.getParameterType(0)
        isJsonNodeContainer(resolved) -> null
        else -> resolved.keyType
    }

    /** What [setter], an any-setter, is given, as its marks refine it: an entry's value by a method, else them all. */
    private fun readTypeOf(reading: DeserializationContext, setter: AnnotatedMember): JavaType {
        val base = if (setter is AnnotatedMethod) setter.getParameterType(setter.parameterCount - 1) else setter.type
        return reading.annotationIntrospector.refineDeserializationType(reading.config, setter, base)
    }

    /** The type that the value of each entry [setter], an any-setter, takes is read as; null where its type says none. */
    fun anyValueTypeOf(reading: DeserializationContext, setter: AnnotatedMember): JavaType? = attempt {
        val resolved = readTypeOf(reading, setter)
        if (setter !is AnnotatedMethod && !isJsonNodeContainer(resolved) && resolved.contentType == null) {
            null
        } else {
            valueTypeOf(reading, setter, resolved)
        }
    }

    private fun valueTypeOf(reading: DeserializationContext, setter: AnnotatedMember, resolved: JavaType): JavaType =
        when {
            setter is AnnotatedMethod -> resolved
            isJsonNodeContainer(resolved) -> reading.constructType(JsonNode::class.java)
            else -> resolved.contentType
        }

    private fun isNullableAnyValue(ownerType: JavaType, setter: AnnotatedMember): Boolean {
        val valueKType = anyValueKTypeOf(ownerType, setter) ?: return true
        if (KotlinMembers.takesNull(valueKType)) return true
        val parameter = valueKType.classifier as? KTypeParameter ?: return false
        return parameter.upperBounds.all { KotlinMembers.takesNull(it) }
    }

    /** The Kotlin type of [anyValueTypeOf], as the class that declares [setter] says it; null for a Java class's. */
    fun anyValueKTypeOf(ownerType: JavaType, setter: AnnotatedMember): KType? {
        if (!setter.declaringClass.isAnnotationPresent(Metadata::class.java)) return null
        val kType = when (setter) {
            is AnnotatedMethod -> (setter.annotated as Method).kotlinFunction?.valueParameters?.lastOrNull()?.type
            is AnnotatedParameter -> KotlinCreators.parameterOf(setter)?.type
            else -> KotlinMembers.boundTypeOf(ownerType.rawClass, setter.member)
        } ?: return null
        return if (setter is AnnotatedMethod) kType else kType.arguments.getOrNull(1)?.type
    }

    private fun hasCustomDeserialization(reading: DeserializationContext, setter: AnnotatedMember): Boolean {
        val intro = reading.annotationIntrospector
        val config = reading.config
        val markers = listOfNotNull(
            intro.findDeserializer(config, setter),
            intro.findContentDeserializer(config, setter),
            intro.findKeyDeserializer(config, setter),
            intro.findDeserializationConverter(config, setter),
            intro.findDeserializationContentConverter(config, setter),
            intro.findPolymorphicTypeInfo(config, setter),
            intro.findSubtypes(config, setter)?.takeIf { it.isNotEmpty() },
        )
        return markers.isNotEmpty()
    }

    private fun hasKeyFilter(reading: DeserializationContext, setter: AnnotatedMember): Boolean {
        val intro = reading.annotationIntrospector
        val config = reading.config
        val filters = listOfNotNull(
            intro.findPropertyInclusionByName(config, setter).included,
            intro.findPropertyIgnoralByName(config, setter).ignored.takeIf { it.isNotEmpty() },
        )
        return filters.isNotEmpty()
    }

    private fun isAllowedValue(raw: Class<*>): Boolean =
        raw == Any::class.java || raw == JsonNode::class.java

    private val ALLOWED_MAP_KEYS: Set<Class<*>> = setOf(String::class.java, Any::class.java)
}
