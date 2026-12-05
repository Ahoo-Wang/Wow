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

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.manifest.ContractShapes.Shape
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.deser.CreatorProperty
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.deser.impl.MethodProperty
import tools.jackson.databind.deser.impl.ObjectIdValueProperty
import tools.jackson.databind.deser.impl.SetterlessProperty
import tools.jackson.databind.introspect.AnnotatedField
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.VirtualBeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanAsArraySerializer
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.ser.jackson.JacksonSerializableSerializer
import tools.jackson.databind.ser.jackson.JsonValueSerializer
import tools.jackson.databind.ser.jdk.EnumSerializer
import tools.jackson.databind.ser.std.StdContainerSerializer
import tools.jackson.databind.ser.std.StdConvertingSerializer
import tools.jackson.databind.util.NameTransformer
import java.io.StringWriter
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import me.ahoo.wow.manifest.tools.WrittenNode as Node

/**
 * The one walk of what [writer] writes and [reader] reads of a type, the serializers and deserializers they build
 * (the H7 probe's calls, #7812), into a [WrittenModel]. A node is classed by its serializer's class where nothing else
 * tells ([WrittenShapes.SERIALIZERS]): a converter's by what it converts to, a class that serializes itself by whether
 * it is a tree. The shapes no class tells ([WrittenShapes.UNCLASSED]) are read from the writers' and the readers'
 * state. The mappers' contexts are entered through their underscored accessors, public and called here only.
 */
internal class WrittenModelWalk(private val writer: JsonMapper, private val reader: JsonMapper) {
    private val writing = writer._serializationContext()
    private val reading = reader._deserializationContext()
    private val config = writing.config
    private val introspector = config.annotationIntrospector
    private val objects = mutableListOf<Node.Object?>()

    /** Each object's index, by the serializer met (the same instance) and its type. */
    private val foundBy = HashMap<Triple<JavaType, AnnotatedMember?, Boolean>, ValueSerializer<*>?>()
    private val refs = IdentityHashMap<ValueSerializer<*>, MutableMap<JavaType, Int>>()
    private val growing = GrowingTypes()

    /** How many times Jackson's stack ended as it built for this walk ([built]). */
    private var overflows = 0

    /** The names an unwrapped value's properties take in the owner's place, while the walk is in one. */
    private var unwrapping: NameTransformer = NameTransformer.NOP

    /** The classes of the unwrapped values the walk is in, outermost first: none outside an unwrapped value. */
    private var unwrappedClasses: List<Class<*>> = emptyList()

    fun model(root: JavaType): WrittenModel {
        val node = nodeOf(root, attempt { writing.findTypeSerializer(root) }, null, null)
        return WrittenModel(node, objects.requireNoNulls())
    }

    /**
     * [type] as written, by [serializer] when a property chose its own; [typed] its type id's serializer when it is
     * polymorphic; [property] the property it is the value of, or whose container or reference holds it, which the
     * writer gives the serializers it finds as it writes the value.
     */
    private fun nodeOf(
        type: JavaType,
        typed: TypeSerializer?,
        property: BeanProperty?,
        serializer: ValueSerializer<*>?,
    ): Node {
        if (typed != null) return unionOf(type, typed, property)
        // Written as its runtime class, unless the property gave it a serializer of its own.
        val open = isOpenHierarchy(type) && (serializer == null || isPlain(serializer, type))
        if (open) {
            // Its named subtypes; else the one class the reader reads it as, which reads back whatever was written.
            val leaves = leavesOf(type.rawClass, property).ifEmpty { readAs(type, property) }
            if (leaves.isNotEmpty()) return Node.Union(type, null, branchesOf(type, leaves, null, property))
        }
        // Jackson would build another type at each level of it, each deeper, until its stack ends.
        if (growing.isGrowing(type.rawClass)) return Node.Unknown(type, "", "a type whose arguments grow at each level")
        // Contextual, as the writer writes a value: a class's own format (an array's shape) applies.
        val before = overflows
        val found = serializer ?: found(type, property, content = true)
            ?: return Node.Unknown(type, "", if (overflows != before) WRITER_OVERFLOWED else NO_SERIALIZER)
        // Not the abstract type's own getters: the writer writes each value as its own class, which none names.
        if (open && found is BeanSerializerBase) {
            return Node.Unknown(type, found.javaClass.name, "an abstract type no subtype of which is named")
        }
        return classed(type, found, property)
    }

    /**
     * The serializer the writer finds for a value of [type] as it writes it: [property]'s own value's, or its
     * container's or reference's [content], the property's annotations applied. Found once for each property and type:
     * Jackson builds another instance at each call, which would never end a recursive type's walk.
     */
    private fun found(type: JavaType, property: BeanProperty?, content: Boolean = false): ValueSerializer<*>? =
        foundBy.getOrPut(Triple(type, property?.member, content)) {
            built {
                when {
                    property == null -> writing.findRootValueSerializer(type)
                    content -> writing.findContentValueSerializer(type, property)
                    else -> writing.findPrimaryPropertySerializer(type, property)
                }
            }
        }

    private fun isPlain(serializer: ValueSerializer<*>, type: JavaType) =
        serializer.javaClass == attempt { writing.findValueSerializer(type) }?.javaClass

    private fun classed(type: JavaType, serializer: ValueSerializer<*>, property: BeanProperty?): Node =
        when (serializer) {
            is BeanSerializerBase -> beanOf(type, serializer)
            is StdConvertingSerializer -> convertedOf(type, serializer)
            is JacksonSerializableSerializer -> selfWrittenOf(type)
            // An enumeration's constants, by its names or a scalar `@JsonValue`; any other `@JsonValue` is its own value.
            is JsonValueSerializer, is EnumSerializer -> enumValuesOf(type, serializer)?.let { Node.Enum(type, it) }
                ?: Node.Declared(type, "its @JsonValue")
            else -> rowedOf(type, serializer, property)
        }

    /** A value its serializer's class alone classes, by the serializer's row. */
    private fun rowedOf(type: JavaType, serializer: ValueSerializer<*>, property: BeanProperty?): Node {
        val name = serializer.javaClass.name
        return when (val shapeOf = WrittenShapes.SERIALIZERS[name]) {
            Shape.SCALAR -> Node.Scalar(type, name)
            Shape.CONTAINER -> containerOf(type, serializer, property)
            Shape.REFERENCE -> referenceOf(type, property)
            null -> if (name.startsWith(JACKSON)) {
                Node.Unknown(type, name, "no row classes its serializer")
            } else {
                Node.Declared(type, "its own serializer $name")
            }
            // The unknown row (a class the writer finds no property of), and a row of no value's place.
            else -> Node.Unknown(type, name, "its serializer's row is $shapeOf")
        }
    }

    /** A class that writes itself: Jackson's tree, or any other value of its own. */
    private fun selfWrittenOf(type: JavaType): Node = if (JsonNode::class.java.isAssignableFrom(type.rawClass)) {
        Node.Tree(type)
    } else {
        Node.Declared(type, "it serializes itself (JacksonSerializable)")
    }

    /**
     * A value converted before it is written: a scalar Wow describes when the converter takes one and gives one
     * (`kotlin.time.Duration` to `java.time.Duration`), else a value of its own (a value class, unboxed at its root
     * and boxed at a property, which then writes it as its class does; a converter an application gives).
     */
    private fun convertedOf(type: JavaType, serializer: StdConvertingSerializer): Node {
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
    private fun enumValuesOf(type: JavaType, serializer: ValueSerializer<*>): List<Node.EnumValue>? {
        val constants = type.rawClass.enumConstants?.map { it as Enum<*> } ?: return null
        val written = constants.map { writtenBy(serializer, it) ?: return null }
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
    private fun writtenBy(serializer: ValueSerializer<*>, value: Any): JsonNode? = attempt {
        val out = StringWriter()
        writer.createGenerator(out).use { (serializer as ValueSerializer<Any>).serialize(value, it, writing) }
        writer.readTree(out.toString())
    }

    private fun containerOf(type: JavaType, serializer: ValueSerializer<*>, property: BeanProperty?): Node {
        // None for a content type the writer finds a serializer of as it writes each element, with the property's.
        val content = (serializer as? StdContainerSerializer<*>)?.contentSerializer
        fun contentOf(contentType: JavaType) =
            nodeOf(contentType, typeSerializerOf(contentType, property), property, content)
        return when {
            type.isMapLikeType -> Node.Map(type, keyOf(type.keyType), contentOf(type.contentType))
            type.isArrayType || type.isCollectionLikeType -> Node.Array(type, contentOf(type.contentType))
            else -> Node.Unknown(type, serializer.javaClass.name, "a container's serializer of no container type")
        }
    }

    /** A map's key, which is written as a name: an enumeration's constants, or text by the key serializer. */
    private fun keyOf(type: JavaType): Node {
        val constants = type.rawClass.enumConstants?.map { it as Enum<*> }
            ?: return Node.Scalar(type, writing.findKeySerializer(type, null).javaClass.name)
        // The name a constant is written under, as the writer writes a map holding it.
        return Node.Enum(
            type,
            constants.map { constant ->
                val key = attempt { writer.valueToTree<JsonNode>(mapOf(constant to 0)).propertyNames().single() }
                    ?: return Node.Scalar(type, writing.findKeySerializer(type, null).javaClass.name)
                Node.EnumValue(constant.name, key, Node.JsonKind.STRING)
            },
        )
    }

    private fun referenceOf(type: JavaType, property: BeanProperty?): Node {
        // Jackson's type factory gives `Optional`, `AtomicReference` and their subclasses their content type.
        val content = type.referencedType ?: return Node.Unknown(type, "", "a reference whose content type is not known")
        return Node.Reference(type, nodeOf(content, typeSerializerOf(content, property), property, null))
    }

    /** The type id's serializer of a value of [type] that [property] holds: the property's own, else its type's. */
    private fun typeSerializerOf(type: JavaType, property: BeanProperty?): TypeSerializer? = attempt {
        property?.member?.let { writing.findPropertyTypeSerializer(type, it) } ?: writing.findTypeSerializer(type)
    }

    private fun unionOf(type: JavaType, typed: TypeSerializer, owner: BeanProperty?): Node {
        val member = owner?.member
        val resolver = typed.typeIdResolver
        // An existing property's serializer names none: the property is the one `@JsonTypeInfo` names.
        val property = typed.propertyName ?: attempt {
            val annotated = config.classIntrospectorInstance().introspectClassAnnotations(type)
            (
                member?.let { introspector.findPolymorphicTypeInfo(config, it) }
                    ?: introspector.findPolymorphicTypeInfo(config, annotated)
                )?.propertyName
        }
        val kind = resolver?.mechanism ?: JsonTypeInfo.Id.DEDUCTION
        val typeId = Node.TypeId(
            Node.TypeIdInclusion.valueOf(typed.typeInclusion.name),
            property,
            Node.TypeIdKind.valueOf(kind.name),
        )
        return Node.Union(type, typeId, branchesOf(type, leavesOf(type.rawClass, owner), typed, owner))
    }

    private fun branchesOf(type: JavaType, leaves: List<Class<*>>, typed: TypeSerializer?, property: BeanProperty?) =
        leaves.map { leaf ->
            // With the type's arguments bound, as a value of `Result<Money>` is an `Ok<Money>`.
            val specialized = attempt { writing.typeFactory.constructSpecializedType(type, leaf) }
                ?: writing.constructType(leaf)
            val name = typed?.typeIdResolver?.let { attempt { it.idFromValueAndType(writing, null, leaf) } }
            // The runtime class's serializer, as the writer finds it for the property, its annotations applied.
            Node.Branch(name, nodeOf(specialized, null, property, found(specialized, property)))
        }

    /**
     * The classes a value of [type] is written as: [type] itself when it is concrete, and the subtypes the
     * introspector finds (`@JsonSubTypes`, a mix-in's, a sealed type's, and those [property] lists itself), an
     * abstract one by its own, at any depth.
     */
    private fun leavesOf(type: Class<*>, property: BeanProperty?): List<Class<*>> {
        val listed = property?.member?.let { attempt { introspector.findSubtypes(config, it) } }.orEmpty()
        return (
            leavesOf(type, HashSet()) + listed.map { it.type }.filter { type.isAssignableFrom(it) }
                .flatMap { leavesOf(it, HashSet()) }
            ).distinct()
    }

    private fun leavesOf(type: Class<*>, seen: MutableSet<Class<*>>): List<Class<*>> {
        if (!seen.add(type)) return emptyList()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(writing.constructType(type))
        val subtypes = attempt { introspector.findSubtypes(config, annotated) }.orEmpty()
            .map { it.type }.filter { type.isAssignableFrom(it) }
        return (listOf(type).filterNot(::isAbstract) + subtypes.flatMap { leavesOf(it, seen) }).distinct()
    }

    /**
     * The class the reader reads a value of abstract [type] as, at [property]: `@JsonDeserialize(as = …)` on the
     * property, then on the class it names or on [type]'s. None where it names none, an abstract class or a class that
     * is no subtype: Jackson reads such a value nowhere (it cannot construct it, or refuses to narrow the type).
     */
    private fun readAs(type: JavaType, property: BeanProperty?): List<Class<*>> {
        val reads = reading.config
        val refined = attempt {
            val byProperty = property?.member
                ?.let { reads.annotationIntrospector.refineDeserializationType(reads, it, type) } ?: type
            val annotated = reads.classIntrospectorInstance().introspectClassAnnotations(byProperty)
            reads.annotationIntrospector.refineDeserializationType(reads, annotated, byProperty)
        } ?: return emptyList()
        return listOf(refined.rawClass).filter { it != type.rawClass && !isAbstract(it) }
    }

    /** Whether [type] is an application's abstract class or interface, whose values are written as their own classes. */
    private fun isOpenHierarchy(type: JavaType): Boolean {
        val raw = type.rawClass
        return !type.isContainerType && !type.isReferenceType && !raw.isPrimitive && !raw.isEnum && isAbstract(raw) &&
            WrittenShapes.UNWALKED_PACKAGES.none { raw.name.startsWith(it) }
    }

    private fun isAbstract(type: Class<*>) = type.isInterface || Modifier.isAbstract(type.modifiers)

    private fun beanOf(type: JavaType, serializer: BeanSerializerBase): Node {
        // The object met at this position: the same class has another where a property gave it a serializer of its own.
        val met = refs.getOrPut(serializer) { HashMap() }
        met[type]?.let { return Node.Bean(type, it) }
        // Not the root's, which a type id's reader wraps: the bean's own reader. One Jackson refuses to build, by an
        // exception or by its stack ending, reads no property.
        val deserializer = built { reading.findContextualValueDeserializer(type, null) } as? BeanDeserializerBase
        val ref = objects.size
        objects += null
        met[type] = ref
        val writes = writing.introspectBeanDescription(type).findProperties()
        val reads = reading.introspectBeanDescription(type).findProperties()
        val shapes = objectShapesOf(serializer, writes + reads)
        val (unwrappedCreators, named) = settablesOf(deserializer).partition { it.name.startsWith(UNWRAPPED_CREATOR) }
        val settable = named.associateBy { it.name }
        val builder = deserializer is BuilderBasedDeserializer
        var anyGetter: String? = null
        val appended = mutableListOf<String>()
        val properties = mutableListOf<Node.Property>()
        val paired = HashSet<String>()
        // A bean serializer holds its writers as bean property writers, whatever its iterator's type says.
        for (written in serializer.properties().asSequence().filterIsInstance<BeanPropertyWriter>()) {
            when (written) {
                is AnyGetterWriter -> anyGetter = written.name
                is VirtualBeanPropertyWriter -> appended += written.name
                else -> {
                    // Inside an unwrapped value, a writer is renamed: its definition's name is the one the reader reads.
                    val read = settable[definitionOf(written, writes)?.name ?: written.name]
                        ?: unwrappedCreators.firstOrNull { written.isUnwrapping && it.type == written.type }
                    read?.let { paired += it.name }
                    properties += writtenOf(written, read, builder, writes, reads)
                }
            }
        }
        // What the reader sets under a name no writer is paired with, though it may share a written one's member.
        settable.values.filter { it.name !in paired }.forEach { properties += readOf(it, builder, writes, reads) }
        val open = if (anyGetter != null || appended.isNotEmpty()) Node.Open(anyGetter, appended) else null
        objects[ref] =
            Node.Object(type, properties, open, deserializer?.hasAnySetter() == true, readsProperties(deserializer), shapes)
        return Node.Bean(type, ref)
    }

    /**
     * Whether [deserializer] reads an object property by property, as Jackson does with no delegating creator and a
     * creator of properties or none: a delegating creator, or one only of a scalar, reads the value whole.
     */
    private fun readsProperties(deserializer: BeanDeserializerBase?): Boolean {
        val creators = deserializer?.valueInstantiator ?: return false
        return !creators.canCreateUsingDelegate() && (creators.canCreateFromObjectWith() || creators.canCreateUsingDefault())
    }

    /** The shapes an object's serializer shows in its state: identity, filter, array shape, managed reference. */
    private fun objectShapesOf(serializer: BeanSerializerBase, definitions: List<BeanPropertyDefinition>) = buildSet {
        if (serializer.usesObjectId()) add(Shape.OBJECT_IDENTITY)
        if (serializer.filterId != null) add(Shape.FILTER)
        if (serializer is BeanAsArraySerializer) add(Shape.SHAPE_FORMAT)
        if (definitions.any { definition -> membersOf(definition).any(::isManagedReference) }) {
            add(Shape.MANAGED_REFERENCE)
        }
    }

    /**
     * What the bean's reader sets, by name. An object id's property is the object's identity, not a property; an
     * unwrapped creator parameter is its unwrapped property's.
     */
    private fun settablesOf(deserializer: BeanDeserializerBase?): List<SettableBeanProperty> =
        deserializer?.let { bean ->
            (bean.properties().asSequence() + bean.creatorProperties().asSequence())
                .filterNot { it is ObjectIdValueProperty }.distinctBy { it.name }.toList()
        }.orEmpty()

    private fun writtenOf(
        written: BeanPropertyWriter,
        settable: SettableBeanProperty?,
        builder: Boolean,
        writes: List<BeanPropertyDefinition>,
        reads: List<BeanPropertyDefinition>,
    ): Node.Property {
        val member = written.member
        val definition = definitionOf(written, writes)
        val internalName = definition?.internalName ?: written.name
        val unwrapping = written.takeIf { it.isUnwrapping }?.getAnnotation(JsonUnwrapped::class.java)
            ?.let { Node.Unwrapping(it.prefix, it.suffix) }
        val names = unwrapping?.let {
            NameTransformer.chainedTransformer(this.unwrapping, NameTransformer.simpleTransformer(it.prefix, it.suffix))
        }
        // An unwrapped value's serializer is the one written in the owner's place, as the writer unwraps it at runtime
        // where it has none yet; a final type's keeps only its own prefix and suffix, which Jackson gave it first.
        val own = written.serializer ?: found(written.type, written)?.let { found ->
            if (names == null) found else attempt { found.unwrappingSerializer(names) }
        }
        val plain = attempt { writing.findValueSerializer(written.type) }
        val suppressed = suppressedOf(written)
        // An unwrapped value's reader is no settable property: the owner's description says how it is read.
        val read = settable?.let { readOf(it, builder) }
            ?: if (unwrapping != null) reads.firstOrNull { it.internalName == internalName }?.let(::readOf) else null
        return Node.Property(
            name = written.name,
            internalName = internalName,
            declaring = member?.declaringClass,
            node = if (names != null && written.type.rawClass in unwrappedClasses) {
                // Jackson builds another unwrapping serializer at each level: a walk of it would never end.
                Node.Unknown(written.type, "", "a value that unwraps a value of its own class")
            } else {
                unwrappedIn(names, written.type.rawClass) { nodeOf(written.type, written.typeSerializer, written, own) }
            },
            written = true,
            read = read,
            required = settable?.isRequired == true,
            suppressed = suppressed,
            unwrapped = unwrapping,
            ownSerializer = own?.takeIf { unwrapping == null && plain != null && it.javaClass != plain.javaClass }
                ?.javaClass?.name,
            sensitive = isSensitive(member, written.type),
            writeOnlyMark = writeOnlyMarked(internalName, writes, reads),
            shapes = writtenShapesOf(written, definition, internalName, suppressed, read),
        )
    }

    /** The shapes a property's writer shows in its state: rename, inclusion, view, managed reference, access. */
    private fun writtenShapesOf(
        written: BeanPropertyWriter,
        definition: BeanPropertyDefinition?,
        internalName: String,
        suppressed: Node.Suppressed,
        read: Node.Read?,
    ) = buildSet {
        val member = written.member
        if (internalName != (definition?.name ?: written.name)) add(Shape.RENAME)
        if (suppressed != Node.Suppressed.NEVER) add(Shape.INCLUSION)
        if (!written.views.isNullOrEmpty()) add(Shape.VIEW)
        if (member != null && isManagedReference(member)) add(Shape.MANAGED_REFERENCE)
        if (read == null) add(Shape.ACCESS)
    }

    /** [written]'s definition: by its member, as a writer inside an unwrapped value is renamed, else by its name. */
    private fun definitionOf(written: BeanPropertyWriter, writes: List<BeanPropertyDefinition>) =
        written.member?.let { member -> writes.firstOrNull { member in membersOf(it) } }
            ?: writes.firstOrNull { it.name == written.name }

    /**
     * [block]'s node, walked with [names] as an unwrapped value's names in its owner's place, when it is one; a value
     * that is not unwrapped is written under its own names, wherever its owner is.
     */
    private fun unwrappedIn(names: NameTransformer?, type: Class<*>, block: () -> Node): Node {
        val outer = unwrapping
        val outerClasses = unwrappedClasses
        unwrapping = names ?: NameTransformer.NOP
        unwrappedClasses = if (names == null) emptyList() else outerClasses + type
        try {
            return block()
        } finally {
            unwrapping = outer
            unwrappedClasses = outerClasses
        }
    }

    /** The values [written] is not written for, by its inclusion, with the class's and the mapper's merged in. */
    private fun suppressedOf(written: BeanPropertyWriter): Node.Suppressed =
        when (attempt { written.findPropertyInclusion(config, written.type.rawClass).valueInclusion }) {
            JsonInclude.Include.NON_NULL -> Node.Suppressed.NULL
            JsonInclude.Include.NON_ABSENT -> Node.Suppressed.ABSENT
            JsonInclude.Include.NON_EMPTY -> Node.Suppressed.EMPTY
            JsonInclude.Include.NON_DEFAULT -> Node.Suppressed.DEFAULT
            JsonInclude.Include.CUSTOM -> Node.Suppressed.CUSTOM
            else -> Node.Suppressed.NEVER
        }

    /** A property only read: its reader's name, member and type. */
    private fun readOf(
        settable: SettableBeanProperty,
        builder: Boolean,
        writes: List<BeanPropertyDefinition>,
        reads: List<BeanPropertyDefinition>,
    ): Node.Property {
        val member = settable.member
        val internalName = reads.firstOrNull { it.name == settable.name }?.internalName ?: settable.name
        val shapes = buildSet {
            add(Shape.ACCESS)
            if (internalName != settable.name) add(Shape.RENAME)
            if (settable.managedReferenceName != null) add(Shape.MANAGED_REFERENCE)
        }
        return Node.Property(
            name = settable.name,
            internalName = internalName,
            declaring = member?.declaringClass,
            node = unwrappedIn(null, settable.type.rawClass) {
                nodeOf(settable.type, typeSerializerOf(settable.type, settable), settable, null)
            },
            written = false,
            read = readOf(settable, builder),
            required = settable.isRequired,
            suppressed = Node.Suppressed.NEVER,
            unwrapped = null,
            ownSerializer = null,
            sensitive = isSensitive(member, settable.type),
            writeOnlyMark = writeOnlyMarked(internalName, writes, reads),
            shapes = shapes,
        )
    }

    private fun readOf(settable: SettableBeanProperty, builder: Boolean): Node.Read = when (settable) {
        is CreatorProperty -> Node.Read.CREATOR
        else -> if (builder) {
            Node.Read.BUILDER
        } else {
            when (settable) {
                // Jackson 3 sets a field and a setter by one class of property: the member tells them apart.
                is MethodProperty -> if (settable.member is AnnotatedField) Node.Read.FIELD else Node.Read.SETTER
                is SetterlessProperty -> Node.Read.SETTERLESS
                else -> Node.Read.OTHER
            }
        }
    }

    private fun readOf(definition: BeanPropertyDefinition): Node.Read? = when {
        definition.hasConstructorParameter() -> Node.Read.CREATOR
        definition.hasSetter() -> Node.Read.SETTER
        definition.hasField() -> Node.Read.FIELD
        else -> null
    }

    /** Whether a member Jackson holds for the property [internalName], to write it or to read it, says `WRITE_ONLY`. */
    private fun writeOnlyMarked(
        internalName: String,
        writes: List<BeanPropertyDefinition>,
        reads: List<BeanPropertyDefinition>,
    ): Boolean = (writes + reads).filter { it.internalName == internalName }.flatMap(::membersOf)
        .any { introspector.findPropertyAccess(config, it) == JsonProperty.Access.WRITE_ONLY }

    // Each accessor asked alone: Jackson refuses to choose among conflicting setters it never needs to write.
    private fun membersOf(definition: BeanPropertyDefinition): List<AnnotatedMember> =
        listOfNotNull(attempt { definition.field }, attempt { definition.getter }, attempt { definition.setter }) +
            definition.constructorParameters.asSequence().toList()

    private fun isManagedReference(member: AnnotatedMember) = attempt {
        introspector.findReferenceType(config, member)
    } != null

    /** Whether `@Sensitive` stands on [member], on an annotation class it carries, or on its value's class [type]. */
    private fun isSensitive(member: AnnotatedMember?, type: JavaType): Boolean {
        val annotations = member?.annotations()?.toList().orEmpty()
        return annotations.any { it is Sensitive || it.annotationClass.java.isAnnotationPresent(Sensitive::class.java) } ||
            type.rawClass.isAnnotationPresent(Sensitive::class.java)
    }

    /**
     * What Jackson builds in [block], a serializer or a deserializer, or null where it refuses to: by an exception, or
     * by overflowing its own stack on a class that holds a type whose arguments grow ([GrowingTypes]), as it resolves
     * the serializers of a final class's properties and every property's deserializer at once, a level deeper each
     * time. An overflow is counted ([overflows]) and both mappers' caches are cleared: Jackson caches a serializer
     * before it resolves it and keeps it when the resolution fails, so a later walk would find it half built.
     */
    // The one error caught, at the two calls that build: anywhere else, an error is a walk gone wrong.
    @Suppress("SwallowedException")
    private inline fun <T> built(block: () -> T): T? = try {
        attempt(block)
    } catch (refused: StackOverflowError) {
        overflows++
        writer.clearCaches()
        reader.clearCaches()
        null
    }

    /** [block]'s answer, or null where Jackson refuses to build what it asks. */
    // An exception only: an error (a stack overflow among them) is a walk gone wrong, which fails loudly.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (refused: Exception) {
        null
    }

    private companion object {
        const val JACKSON = "tools.jackson."

        /** The name Jackson gives a creator's parameter it unwraps (`@JsonUnwrapped`), its index after it. */
        const val UNWRAPPED_CREATOR = "@JsonUnwrapped"

        const val NO_SERIALIZER = "the writer finds no serializer of it"
        const val WRITER_OVERFLOWED = "the writer's stack ends as it builds a serializer of it"
    }
}
