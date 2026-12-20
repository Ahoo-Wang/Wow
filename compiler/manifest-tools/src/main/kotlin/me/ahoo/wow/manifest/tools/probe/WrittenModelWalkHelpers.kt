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

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.manifest.tools.schema.WireTypes
import tools.jackson.databind.AnnotationIntrospector
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationConfig
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanAsArraySerializer
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.ser.std.StdConvertingSerializer
import java.io.StringWriter
import me.ahoo.wow.manifest.tools.probe.WrittenNode as Node

/** Stateless inspection and shape-classification helpers for [WrittenModelWalk]. */
internal object WrittenModelWalkHelpers {
    /** A class that writes itself: Jackson's tree, or any other value of its own. */
    fun selfWrittenOf(type: JavaType): Node = if (JsonNode::class.java.isAssignableFrom(type.rawClass)) {
        Node.Tree(type)
    } else {
        Node.Declared(type, "it serializes itself (JacksonSerializable)")
    }

    /**
     * A value converted before it is written: a scalar Wow describes when the converter takes one and gives one
     * (`kotlin.time.Duration` to `java.time.Duration`), else a value of its own (a value class, unboxed at its root
     * and boxed at a property, which then writes it as its class does; a converter an application gives).
     */
    fun convertedOf(writing: SerializationContext, type: JavaType, serializer: StdConvertingSerializer): Node {
        val source = attempt { serializer.converter.getInputType(writing.typeFactory) }
        val target = attempt { serializer.converter.getOutputType(writing.typeFactory) }
        return if (source?.rawClass in WireTypes.SCALARS && target?.rawClass in WireTypes.SCALARS) {
            Node.Scalar(type, serializer.javaClass.name)
        } else {
            Node.Declared(
                type,
                "its converter ${serializer.converter.javaClass.name}"
            )
        }
    }

    /**
     * What the enumeration's own [serializer] at this position writes of each constant, in declaration order: its
     * name, its `@JsonProperty`, its `@EnumNaming`, its `@JsonValue`, its ordinal where a format asks for one, the
     * property's format over the class's; null when a constant is written as no scalar.
     */
    fun enumValuesOf(
        writer: JsonMapper,
        writing: SerializationContext,
        type: JavaType,
        serializer: ValueSerializer<*>
    ): List<Node.EnumValue>? {
        val constants = type.rawClass.enumConstants?.map { it as Enum<*> } ?: return null
        val written = constants.map { writtenBy(writer, writing, serializer, it) ?: return null }
        if (written.any { !it.isValueNode }) return null
        return constants.zip(written) { constant, node ->
            when {
                node.isNull -> Node.EnumValue(constant.name, null, Node.JsonKind.NULL)
                node.isString -> Node.EnumValue(constant.name, node.asString(), Node.JsonKind.STRING)
                node.isBoolean -> Node.EnumValue(constant.name, node.toString(), Node.JsonKind.BOOLEAN)
                node.isIntegralNumber -> Node.EnumValue(constant.name, node.toString(), Node.JsonKind.INTEGER)
                else -> Node.EnumValue(constant.name, node.toString(), Node.JsonKind.NUMBER)
            }
        }
    }

    /** What [serializer] writes of [value], read back as a tree; null where it refuses to. */
    @Suppress("UNCHECKED_CAST")
    private fun writtenBy(
        writer: JsonMapper,
        writing: SerializationContext,
        serializer: ValueSerializer<*>,
        value: Any
    ): JsonNode? = attempt {
        val out = StringWriter()
        writer.createGenerator(out).use { (serializer as ValueSerializer<Any>).serialize(value, it, writing) }
        writer.readTree(out.toString())
    }

    /** The shapes an object's serializer shows in its state: identity, filter, array shape, managed reference. */
    fun objectShapesOf(
        config: SerializationConfig,
        introspector: AnnotationIntrospector,
        serializer: BeanSerializerBase,
        definitions: List<BeanPropertyDefinition>
    ) = buildSet {
        if (serializer.usesObjectId()) add(Shape.OBJECT_IDENTITY)
        if (serializer.filterId != null) add(Shape.FILTER)
        if (serializer is BeanAsArraySerializer) add(Shape.SHAPE_FORMAT)
        val hasManagedRef = definitions.any { definition ->
            membersOf(definition).any { isManagedReference(config, introspector, it) }
        }
        if (hasManagedRef) {
            add(Shape.MANAGED_REFERENCE)
        }
    }

    /** The shapes a property's writer shows in its state: rename, inclusion, view, managed reference, access. */
    fun writtenShapesOf(
        config: SerializationConfig,
        introspector: AnnotationIntrospector,
        written: BeanPropertyWriter,
        definition: BeanPropertyDefinition?,
        internalName: String,
        suppressed: Node.Suppressed,
        contentSuppressed: Node.Suppressed,
        read: Node.Read?
    ) = buildSet {
        val member = written.member
        if (internalName != (definition?.name ?: written.name)) add(Shape.RENAME)
        if (suppressed != Node.Suppressed.NEVER || contentSuppressed != Node.Suppressed.NEVER) add(Shape.INCLUSION)
        if (!written.views.isNullOrEmpty()) add(Shape.VIEW)
        if (member != null && isManagedReference(config, introspector, member)) add(Shape.MANAGED_REFERENCE)
        if (read == null) add(Shape.ACCESS)
    }

    /** [written]'s definition: by its member, as a writer inside an unwrapped value is renamed, else by its name. */
    fun definitionOf(written: BeanPropertyWriter, writes: List<BeanPropertyDefinition>) =
        written.member?.let { member -> writes.firstOrNull { member in membersOf(it) } }
            ?: writes.firstOrNull { it.name == written.name }

    /** Maps a Jackson [JsonInclude.Include] (value or content) to [Node.Suppressed]. */
    fun suppressedFrom(include: JsonInclude.Include?): Node.Suppressed = when (include) {
        JsonInclude.Include.NON_NULL -> Node.Suppressed.NULL
        JsonInclude.Include.NON_ABSENT -> Node.Suppressed.ABSENT
        JsonInclude.Include.NON_EMPTY -> Node.Suppressed.EMPTY
        JsonInclude.Include.NON_DEFAULT -> Node.Suppressed.DEFAULT
        JsonInclude.Include.CUSTOM -> Node.Suppressed.CUSTOM
        else -> Node.Suppressed.NEVER
    }

    /** Whether a member Jackson holds for the property [internalName], to write it or to read it, says `WRITE_ONLY`. */
    fun writeOnlyMarked(
        config: SerializationConfig,
        introspector: AnnotationIntrospector,
        internalName: String,
        writes: List<BeanPropertyDefinition>,
        reads: List<BeanPropertyDefinition>
    ): Boolean = (writes + reads).filter { it.internalName == internalName }.flatMap(::membersOf)
        .any { introspector.findPropertyAccess(config, it) == JsonProperty.Access.WRITE_ONLY }

    fun isManagedReference(
        config: SerializationConfig,
        introspector: AnnotationIntrospector,
        member: AnnotatedMember
    ) = attempt {
        introspector.findReferenceType(config, member)
    } != null

    fun isBackReference(
        config: SerializationConfig,
        introspector: AnnotationIntrospector,
        member: AnnotatedMember
    ) = attempt {
        introspector.findReferenceType(config, member)?.isBackReference
    } == true
}

private const val BEAN_REF_HASH_MULTIPLIER = 31

/**
 * Lookup key for bean references: identity equality on [serializer] and contextual [deserializer], structural
 * equality on [type] and [readType], so one class held at two positions with different holder-level read ignorals
 * (such as `allowGetters = true`) gets two distinct objects even when Jackson reuses its serializer (#9195).
 */
internal class BeanRefKey(
    val serializer: ValueSerializer<*>,
    val deserializer: ValueDeserializer<*>?,
    val type: JavaType,
    val readType: JavaType
) {
    override fun equals(other: Any?): Boolean = other is BeanRefKey &&
        serializer === other.serializer &&
        deserializer === other.deserializer &&
        type == other.type &&
        readType == other.readType

    override fun hashCode(): Int {
        var result = System.identityHashCode(serializer)
        result = BEAN_REF_HASH_MULTIPLIER * result + System.identityHashCode(deserializer)
        result = BEAN_REF_HASH_MULTIPLIER * result + type.hashCode()
        result = BEAN_REF_HASH_MULTIPLIER * result + readType.hashCode()
        return result
    }
}
