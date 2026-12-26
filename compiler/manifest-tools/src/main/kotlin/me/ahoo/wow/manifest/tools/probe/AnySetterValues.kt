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

import com.fasterxml.jackson.annotation.JsonCreator
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenObjectWalk
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.TreeNode
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.util.ArrayList
import java.util.Collections
import java.util.HashMap
import java.util.IdentityHashMap
import java.util.LinkedHashMap
import java.util.LinkedList
import java.util.TreeMap
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Refuses an event or a decided command whose `@JsonAnySetter` reads entries into a type the Manifest does not
 * describe (#11115). An open class writes `additionalProperties: true`, so the compatibility check never sees a field
 * removed or turned computed on an entry's class, nor a lossy container/scalar (`Set`, `Double`, `Date`, `Duration`,
 * etc.).
 *
 * Only lossless JSON shapes are allowed on an event's or decided command's `@JsonAnySetter`: `String`/`Any?` keys with
 * `Any?`, `JsonNode`/`TreeNode`, `String`, `Boolean`, integer types, `BigDecimal`, or plain `List`/`Collection`,
 * arrays (except `ByteArray`), `String`-keyed `Map`, and plain `@JvmInline value class` wrappers of them. States, route
 * payloads, and mounted/system commands are not refused.
 */
internal object AnySetterValues {
    /** Fails, naming each, on any disallowed `@JsonAnySetter` reached by a read-back event or decided command. */
    fun refuse(fragment: Manifest, types: Map<String, Class<*>>, models: WrittenModels) {
        val roots = eventsOf(fragment, types) + decidedCommandsOf(fragment, types)
        val found = roots.flatMap { (label, read) ->
            readBackObjectsOf(models.of(read, StateJson.mapper, StateJson.mapper), models)
                .filter { it.readsProperties && !UnheldEventMembers.isPlatform(it.type.rawClass) && it.anySetter != null }
                .mapNotNull(::problemOf)
                .distinct()
                .map { "$label: $it" }
        }
        check(found.isEmpty()) {
            "Events or commands whose @JsonAnySetter reads values the Manifest does not describe, so a lost field, " +
                "duplicate, precision loss or format change would go unnoticed and drop stored data without a word: " +
                "${found.joinToString("; ")}. " +
                "An event's or command's @JsonAnySetter may take only String keys and Any?, JsonNode, String, " +
                "Boolean, integer types, BigDecimal, or lists, arrays, String-keyed maps and plain value " +
                "classes of them. Either read the entries as Any? or JsonNode (same JSON and schema, no new " +
                "revision), or hold them in an ordinary Map<String, V> property whose value schema the compatibility " +
                "check compares (changes the JSON: an event needs a new @Revision with @Upgrade; a scheduled command " +
                "needs a new command)."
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
        commands: List<me.ahoo.wow.manifest.CommandManifest>,
        types: Map<String, Class<*>>,
    ): List<Pair<String, Class<*>>> =
        commands.filter { !it.mounted && !it.system }.mapNotNull { command ->
            types[Manifest.schemaKey(command.schema)]?.let { "$owner command ${command.name} (${it.name})" to it }
        }

    /** Objects of [model] actually deserialized by Jackson (skipping computed getters and custom-read properties). */
    private fun readBackObjectsOf(model: WrittenModel, models: WrittenModels): List<Node.Object> =
        ReadBackWalk(models).also { it.walk(model, model.root, null) }.reached

    private class ReadBackWalk(private val models: WrittenModels) {
        val reached = mutableListOf<Node.Object>()
        private val reading: DeserializationContext = StateJson.mapper._deserializationContext()
        private val seen = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        private val wrapped = EnteredValues()
        private val walkedTypes = HashSet<JavaType>()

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
            walkDeserializedInput(node.type)
        }

        private fun walkJavaType(type: JavaType) {
            if (!walkedTypes.add(type)) return
            val nested = models.of(type, StateJson.mapper, StateJson.mapper)
            walk(nested, nested.root, null)
        }

        private fun walkObject(current: WrittenModel, owner: Node.Object) {
            if (!seen.add(owner)) return
            reached += owner
            if (!owner.readsProperties) {
                owner.convertedFrom?.let(::walkJavaType)
                walkDeserializedInput(owner.type)
                return
            }
            owner.properties.forEach { property ->
                if (property.read == null) return@forEach
                if (property.readWhole) {
                    property.convertedFrom?.let(::walkJavaType)
                } else {
                    walk(current, property.node, property)
                    walkReadOverrides(property)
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
                val refined = intro.refineDeserializationType(config, member, member.type)
                if (refined != member.type && refined != property.node.type) walkJavaType(refined)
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

    private fun problemOf(owner: Node.Object): String? {
        val readerClass = owner.anySetter ?: return null
        val reading = StateJson.mapper._deserializationContext()
        val setter = WrittenObjectWalk.anySetterMemberOf(reading, owner.type)
            ?: return "@JsonAnySetter of ${readerClass.name} has an unreadable value type"
        if (hasCustomDeserialization(reading, setter)) {
            return "@JsonAnySetter of ${readerClass.name} uses a custom deserializer"
        }
        val base = if (setter is AnnotatedMethod) setter.getParameterType(setter.parameterCount - 1) else setter.type
        val resolved = reading.annotationIntrospector.refineDeserializationType(reading.config, setter, base)
        val keyType = keyTypeOf(setter, resolved)
        if (keyType != null && !isAllowedMapKey(keyType)) {
            return "@JsonAnySetter of ${readerClass.name} takes key type ${keyType.toCanonical()}"
        }
        val valueType = valueTypeOf(owner, setter, resolved)
            ?: return "@JsonAnySetter of ${readerClass.name} has an unknown value type"
        return if (isAllowed(reading, valueType, emptySet())) {
            null
        } else {
            "@JsonAnySetter of ${readerClass.name} takes ${valueType.toCanonical()}"
        }
    }

    private fun keyTypeOf(setter: AnnotatedMember, resolved: JavaType): JavaType? = when {
        setter is AnnotatedMethod -> setter.getParameterType(0)
        TreeNode::class.java.isAssignableFrom(resolved.rawClass) -> null
        else -> resolved.keyType
    }

    private fun valueTypeOf(owner: Node.Object, setter: AnnotatedMember, resolved: JavaType): JavaType? = when {
        setter is AnnotatedMethod || TreeNode::class.java.isAssignableFrom(resolved.rawClass) -> resolved
        else -> resolved.contentType ?: owner.anySetterValue?.type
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

    private fun isAllowed(reading: DeserializationContext, type: JavaType, seen: Set<JavaType>): Boolean {
        if (type in seen) return false
        val next = seen + type
        val raw = type.rawClass
        return when {
            isAllowedLeaf(raw) -> true
            raw.isValueClass() -> allowedValueClass(reading, type, next)
            else -> isAllowedContainer(reading, type, next)
        }
    }

    private fun isAllowedLeaf(raw: Class<*>): Boolean =
        raw == Any::class.java || TreeNode::class.java.isAssignableFrom(raw) || raw in ALLOWED_SCALARS

    private fun isAllowedContainer(reading: DeserializationContext, type: JavaType, seen: Set<JavaType>): Boolean {
        val raw = type.rawClass
        return when {
            raw.isArray -> raw != ByteArray::class.java && isAllowed(reading, type.contentType, seen)
            raw in PLAIN_LISTS -> isAllowed(reading, type.contentType, seen)
            raw in PLAIN_MAPS -> isAllowedMapKey(type.keyType) && isAllowed(reading, type.contentType, seen)
            else -> false
        }
    }

    private fun isAllowedMapKey(keyType: JavaType): Boolean = keyType.rawClass in ALLOWED_MAP_KEYS

    private fun allowedValueClass(reading: DeserializationContext, type: JavaType, seen: Set<JavaType>): Boolean {
        val raw = type.rawClass
        if (raw.name.startsWith("kotlin.")) return raw in UNSIGNED_INTEGERS
        val desc = reading.introspectBeanDescription(type)
        if (hasCustomValueCodec(reading, desc, type)) return false
        val field = raw.declaredFields.first { !Modifier.isStatic(it.modifiers) }
        val held = StateJson.mapper.typeFactory.resolveMemberType(field.genericType, type.bindings)
        return isAllowed(reading, held, seen)
    }

    private fun hasCustomValueCodec(reading: DeserializationContext, desc: BeanDescription, type: JavaType): Boolean {
        val classInfo = desc.classInfo
        val deserConfig = reading.config
        val serConfig = StateJson.mapper.serializationConfig()
        val deserIntro = reading.annotationIntrospector
        val serIntro = serConfig.annotationIntrospector
        val codecs = listOfNotNull(
            deserIntro.findPolymorphicTypeInfo(deserConfig, classInfo),
            deserIntro.findDeserializer(deserConfig, classInfo),
            deserIntro.findDeserializationConverter(deserConfig, classInfo),
            deserIntro.refineDeserializationType(deserConfig, classInfo, type).takeIf { it != type },
            serIntro.findSerializer(serConfig, classInfo),
            serIntro.findSerializationConverter(serConfig, classInfo),
            serIntro.refineSerializationType(serConfig, classInfo, type).takeIf { it != type },
            desc.findJsonValueAccessor()?.takeIf { it.name != "unbox-impl" },
        )
        return codecs.isNotEmpty() || hasCustomCreator(reading, desc)
    }

    private fun hasCustomCreator(reading: DeserializationContext, desc: BeanDescription): Boolean {
        val intro = reading.annotationIntrospector
        return WrittenObjectWalk.allCreatorsOf(desc).any { creator ->
            val mode = intro.findCreatorAnnotation(reading.config, creator.creator())
            mode != null && mode != JsonCreator.Mode.DISABLED
        }
    }

    private val ALLOWED_MAP_KEYS: Set<Class<*>> = setOf(String::class.java, Any::class.java)

    private val UNSIGNED_INTEGERS: Set<Class<*>> = setOf(
        UByte::class.java,
        UShort::class.java,
        UInt::class.java,
        ULong::class.java,
    )

    private val ALLOWED_SCALARS: Set<Class<*>> = setOf(
        String::class.java,
        Boolean::class.javaPrimitiveType!!,
        Boolean::class.javaObjectType,
        Byte::class.javaPrimitiveType!!,
        Byte::class.javaObjectType,
        Short::class.javaPrimitiveType!!,
        Short::class.javaObjectType,
        Int::class.javaPrimitiveType!!,
        Int::class.javaObjectType,
        Long::class.javaPrimitiveType!!,
        Long::class.javaObjectType,
        BigInteger::class.java,
        BigDecimal::class.java,
    )

    private val PLAIN_LISTS: Set<Class<*>> = setOf(
        Collection::class.java,
        List::class.java,
        ArrayList::class.java,
        LinkedList::class.java,
    )

    private val PLAIN_MAPS: Set<Class<*>> = setOf(
        Map::class.java,
        LinkedHashMap::class.java,
        HashMap::class.java,
        TreeMap::class.java,
    )
}
