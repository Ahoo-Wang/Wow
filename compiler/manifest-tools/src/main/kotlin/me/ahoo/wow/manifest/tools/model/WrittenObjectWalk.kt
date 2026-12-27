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

package me.ahoo.wow.manifest.tools.model

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.spi.json.CommandBodyJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.PotentialCreator
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.VirtualBeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import java.lang.reflect.Method
import kotlin.reflect.KType
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The part of a [walk] that is at a bean: the [Node.Object] of each bean serializer the writer builds, once for each
 * reader and type it is met with, so a recursive type ends on the object it is already in.
 */
internal class WrittenObjectWalk(private val scope: WalkScope, private val walk: WrittenModelWalk) {
    private val reading = scope.reading
    private val properties = WrittenPropertyWalk(scope, walk)
    private val objects = mutableListOf<Node.Object?>()

    /**
     * Each object's index, by serializer identity, contextual deserializer identity, written type, read target type, and
     * where the type's Kotlin arguments take null.
     */
    private val refs = HashMap<BeanRefKey, Int>()

    /** How many objects the walk has met. */
    val size: Int get() = objects.size

    /** The object of the index [ref], once walked. */
    fun objectAt(ref: Int): Node.Object = checkNotNull(objects[ref])

    /** The object [serializer] writes of a value of [type], [kotlin]'s, at [property], read there at [readProperty]. */
    fun beanOf(
        type: JavaType,
        serializer: BeanSerializerBase,
        property: BeanProperty?,
        holder: JavaType?,
        readProperty: BeanProperty?,
        kotlin: KType?,
    ): Node {
        val readType = readTargetOf(type, property, holder)
        val deserializer = scope.lookups.readerOf(readType, readProperty)
        val seen = KotlinArguments.seenAs(type, kotlin)
        val key = BeanRefKey(serializer, deserializer, type, readType, KotlinArguments.nullableIn(seen))
        refs[key]?.let { return Node.Bean(type, it) }
        val ref = objects.size
        objects += null
        refs[key] = ref
        objects[ref] = objectOf(type, readType, serializer, deserializer, property, readProperty, seen)
        return Node.Bean(type, ref)
    }

    private fun readTargetOf(type: JavaType, property: BeanProperty?, holder: JavaType?): JavaType {
        val writing = scope.writing
        val target = scope.hierarchies.readClassesOf(type, property, holder).singleOrNull() ?: return type
        return attempt { writing.typeFactory.constructSpecializedType(type, target) } ?: writing.constructType(target)
    }

    private fun objectOf(
        type: JavaType,
        readType: JavaType,
        serializer: BeanSerializerBase,
        rawDeserializer: ValueDeserializer<*>?,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        kotlin: KType?,
    ): Node.Object {
        val deserializer = rawDeserializer as? BeanDeserializerBase
        val holderReadIgnored = holderReadIgnoredOf(reading, readProperty)
        val holderIncluded = holderIncludedOf(reading, scope.config, scope.introspector, readProperty, property)
        val owner = WalkedOwner(
            type,
            writes = scope.writing.introspectBeanDescription(type).findProperties(),
            reads = attempt { reading.introspectBeanDescription(readType).findProperties() }.orEmpty(),
            builder = deserializer is BuilderBasedDeserializer,
            unreadable = deserializer == null,
            kotlin = KotlinHolder(type.rawClass, kotlin),
        ) { sentInclusionsOf(type) }
        // A bean serializer holds its writers as bean property writers, whatever its iterator's type says.
        val writers = serializer.properties().asSequence().filterIsInstance<BeanPropertyWriter>().toList()
        val anyGetter = writers.lastOrNull { it is AnyGetterWriter }?.name
        val appended = writers.filterIsInstance<VirtualBeanPropertyWriter>()
        val named = writers.filterNot { it is AnyGetterWriter || it is VirtualBeanPropertyWriter }
        // A builder's reader handles the builder, whose any-setter reads the names.
        val anySetter = deserializer?.takeIf { it.hasAnySetter() }?.handledType()
        return Node.Object(
            type,
            propertiesOf(owner, named, settablesOf(deserializer, readType, holderReadIgnored, holderIncluded)),
            if (anyGetter != null || appended.isNotEmpty()) Node.Open(anyGetter, appended.map { it.name }) else null,
            anySetter,
            readerKindOf(rawDeserializer, deserializer),
            WrittenModelWalkHelpers.objectShapesOf(
                scope.config,
                scope.introspector,
                serializer,
                owner.writes + owner.reads,
            ),
            holderReadIgnored,
            holderWriteIgnoredOf(scope.config, scope.introspector, property),
            holderIncluded,
            convertedFrom(rawDeserializer),
            anyGetterValue = anyGetter?.let { anyGetterValueOf(owner) },
            anySetterValue = anySetter?.let { anySetterValueOf(readType, deserializer) },
            anySetterReadWhole = anySetter?.let { hasAnySetterReader(it, readType) } == true,
            appendedTypes = appended.associate { it.name to it.type },
            kotlinType = kotlin,
        )
    }

    /** The properties of [owner] the writer writes by [writers], in its order, then those the reader only sets. */
    private fun propertiesOf(
        owner: WalkedOwner,
        writers: List<BeanPropertyWriter>,
        settables: List<SettableBeanProperty>,
    ): List<Node.Property> {
        val (unwrappedCreators, named) = settables.partition { it.name.startsWith(UNWRAPPED_CREATOR) }
        val settable = named.associateBy { it.name }
        val paired = HashSet<String>()
        val written = writers.map { writer ->
            // Inside an unwrapped value, a writer is renamed: its definition's name is the one the reader reads.
            val read = settable[WrittenModelWalkHelpers.definitionOf(writer, owner.writes)?.name ?: writer.name]
                ?: unwrappedCreators.firstOrNull { writer.isUnwrapping && it.type == writer.type }
            read?.let { paired += it.name }
            properties.writtenOf(writer, read, owner)
        }
        // What the reader sets under a name no writer is paired with, though it may share a written one's member.
        val pairedNames = owner.reads.filter { it.name in paired }.mapTo(HashSet()) { it.internalName }
        val pairedSetters = paired.mapNotNullTo(HashSet()) { (settable[it]?.member?.member as? Method) }
        val onlyRead = settable.values.filter { it.name !in paired && !isKotlinSetterOf(it, pairedNames) }
        return written + onlyRead.map { properties.readOf(it, owner, isCreatorOfPairedSetter(it, pairedSetters)) }
    }

    /**
     * What a command's body leaves each property of a [type] out for, by the mapper that alone writes a property the
     * writer never does, a write-only one; none for a class it cannot write.
     */
    private fun sentInclusionsOf(type: JavaType): Map<String, JsonInclude.Value> =
        scope.lookups.built(clearWriterOnException = false) { CommandBodyJson.inclusions(type) }.orEmpty()

    /** A value of the map the any-getter of [owner] gives; null where its type says none. */
    private fun anyGetterValueOf(owner: WalkedOwner): Node.Later? {
        val getter = attempt { scope.writing.introspectBeanDescription(owner.type).findAnyGetter() } ?: return null
        val given = attempt { getter.type } ?: return null
        val value = given.contentType ?: return null
        val kotlin = KotlinArguments.contentOf(given, owner.kotlin.typeOf(listOf(getter)))
        return walk.laterOf(value, kotlin = kotlin)
    }

    /**
     * A value the any-setter of [readType] (or its builder) takes: a method's last parameter, a `JsonNode`/`ObjectNode`
     * field/parameter (whose entries Jackson reads as `JsonNode`), or a value of the map a field or a creator's
     * parameter is; null where its type says none.
     */
    private fun anySetterValueOf(
        readType: JavaType,
        deserializer: BeanDeserializerBase,
    ): Node.Later? = attempt {
        val setter = anySetterMemberOf(reading, readType, deserializer) ?: return@attempt null
        val base = if (setter is AnnotatedMethod) setter.getParameterType(setter.parameterCount - 1) else setter.type
        val resolved = scope.introspector.refineDeserializationType(reading.config, setter, base)
        when {
            setter is AnnotatedMethod -> resolved
            resolved.rawClass == JsonNode::class.java || resolved.rawClass == ObjectNode::class.java ->
                reading.constructType(JsonNode::class.java)
            else -> resolved.contentType
        }
    }?.let { walk.laterOf(it) }

    private fun hasAnySetterReader(reader: Class<*>, readType: JavaType): Boolean = attempt {
        val type = if (reader == readType.rawClass) readType else reading.constructType(reader)
        val setter = reading.introspectBeanDescription(type).findAnySetterAccessor() ?: return@attempt false
        hasValueReader(setter) || hasContentReader(setter)
    } == true

    internal companion object {
        /** The name Jackson gives a creator's parameter it unwraps (`@JsonUnwrapped`), its index after it. */
        const val UNWRAPPED_CREATOR = "@JsonUnwrapped"

        /**
         * The `@JsonAnySetter` member of [ownerType] (constructor/factory creator parameter, method, or field),
         * including its builder when [deserializer] is a [BuilderBasedDeserializer].
         */
        fun anySetterMemberOf(
            reading: DeserializationContext,
            ownerType: JavaType,
            deserializer: BeanDeserializerBase? = null,
        ): AnnotatedMember? = attempt {
            val resolvedDeserializer = deserializer
                ?: (reading.findContextualValueDeserializer(ownerType, null) as? BeanDeserializerBase)
            val description = if (resolvedDeserializer is BuilderBasedDeserializer) {
                val built = reading.introspectBeanDescription(ownerType)
                reading.introspectBeanDescriptionForBuilder(resolvedDeserializer.valueType, built)
            } else {
                reading.introspectBeanDescription(resolvedDeserializer?.valueType ?: ownerType)
            }
            anySetterParameterOf(reading, description) ?: description.findAnySetterAccessor()
        }

        fun delegatingCreatorsOf(description: BeanDescription): List<PotentialCreator> {
            val creators = description.potentialCreators
            return creators.explicitDelegating +
                creators.implicitDelegatingConstructors +
                creators.implicitDelegatingFactories
        }

        fun allCreatorsOf(description: BeanDescription): List<PotentialCreator> =
            listOfNotNull(description.potentialCreators.propertiesBased) + delegatingCreatorsOf(description)

        private fun anySetterParameterOf(
            reading: DeserializationContext,
            description: BeanDescription,
        ): AnnotatedParameter? {
            val introspector = reading.annotationIntrospector
            return allCreatorsOf(description).asSequence()
                .flatMap { creator -> (0 until creator.paramCount()).asSequence().map(creator::param) }
                .firstOrNull { param -> introspector.hasAnySetter(reading.config, param) == true }
        }
    }
}
