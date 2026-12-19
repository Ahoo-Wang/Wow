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
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.wow.manifest.ContractShapes.Shape
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.SettableBeanProperty
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.deser.impl.NullsAsEmptyProvider
import tools.jackson.databind.deser.impl.NullsConstantProvider
import tools.jackson.databind.deser.impl.ObjectIdValueProperty
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.VirtualBeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanAsArraySerializer
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.ser.bean.UnwrappingBeanSerializer
import tools.jackson.databind.ser.jackson.JacksonSerializableSerializer
import tools.jackson.databind.ser.jackson.JsonValueSerializer
import tools.jackson.databind.ser.jdk.EnumSerializer
import tools.jackson.databind.ser.std.ReferenceTypeSerializer
import tools.jackson.databind.ser.std.StdContainerSerializer
import tools.jackson.databind.ser.std.StdConvertingSerializer
import tools.jackson.databind.util.IgnorePropertiesUtil
import tools.jackson.databind.util.NameTransformer
import java.io.StringWriter
import java.lang.reflect.Method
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
    private val hierarchies = WrittenHierarchies(writing, reading)
    private val objects = mutableListOf<Node.Object?>()

    private val lookups = WrittenLookups(writer, reader, writing, reading)

    /** Each object's index, by serializer identity, contextual deserializer identity, written type, and read target type. */
    private val refs = HashMap<BeanRefKey, Int>()
    private val growing = GrowingTypes(writing, reading, hierarchies, writer, lookups)

    /** The names an unwrapped value's properties take in the owner's place, while the walk is in one. */
    private var unwrapping: NameTransformer = NameTransformer.NOP

    /** The classes of the unwrapped values the walk is in, outermost first: none outside an unwrapped value. */
    private var unwrappedClasses: List<Class<*>> = emptyList()

    fun model(root: JavaType): WrittenModel {
        val node = nodeOf(root, attempt { writing.findTypeSerializer(root) }, null, null)
        return WrittenModel(node, objects.requireNoNulls())
    }

    /** [type] as written: by [serializer], [typed] type id, [property]/[holder] context, and [static] typing. */
    private fun nodeOf(
        type: JavaType,
        typed: TypeSerializer?,
        property: BeanProperty?,
        serializer: ValueSerializer<*>?,
        holder: JavaType? = null,
        static: Boolean = false,
        readProperty: BeanProperty? = null,
        readMembers: List<AnnotatedMember> = emptyList(),
        checkMapKey: Boolean = true,
    ): Node {
        // Each branch written by the property's own serializer (or declared type's under static typing, #8096 item 3).
        if (typed != null) return unionOf(type, typed, property, serializer, static, readProperty)
        // Written as its runtime class, unless the property gave it a serializer of its own.
        val open = hierarchies.isOpen(type) && (serializer == null || isPlain(serializer, type))
        if (open) openUnionOf(type, property, holder, static, readProperty)?.let { return it }
        // Stop before Jackson builds infinitely deep generic types (unless the property uses its own serializer).
        if (growing.isGrowing(type.rawClass) && (serializer == null || serializer is BeanSerializerBase)) {
            return Node.Unknown(type, "", "a type whose arguments grow at each level")
        }
        // Contextual, as the writer writes a value: a class's own format (an array's shape) applies.
        val found = serializer ?: lookups.found(type, property, content = true)
            ?: return Node.Unknown(type, "", lookups.refusedFor(type, property))
        // Not the abstract type's own getters: the writer writes each value as its own class, which none names.
        if (open && !static && found is BeanSerializerBase) {
            return Node.Unknown(type, found.javaClass.name, "an abstract type no subtype of which is named")
        }
        return classed(type, found, property, holder, readProperty, readMembers, checkMapKey)
    }

    /**
     * The union a value of open [type] is when written as each value's class: its named subtypes (with any
     * `@JsonDeserialize(as = …)` target noted, #8096 item 2), else the class the reader reads it as. None under static
     * typing (#8096 item 4), where it is the declared type's object.
     */
    private fun openUnionOf(
        type: JavaType,
        property: BeanProperty?,
        holder: JavaType?,
        static: Boolean,
        readProperty: BeanProperty?,
    ): Node.Union? {
        if (static) return null
        val named = hierarchies.leavesOf(type.rawClass, property)
        val read = hierarchies.readClassesOf(type, property, holder)
        val leaves = if (named.isNotEmpty()) named else read
        if (leaves.isEmpty()) return null
        val branches = branchesOf(type, leaves, null, property, readProperty = readProperty)
        return Node.Union(
            type,
            null,
            branches,
            hierarchies.listedOf(type.rawClass, property),
            named.isEmpty(),
            read.singleOrNull(),
        )
    }

    private fun isPlain(serializer: ValueSerializer<*>, type: JavaType) =
        serializer is UnwrappingBeanSerializer || serializer.javaClass == lookups.plainOf(type)?.javaClass

    private fun classed(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        holder: JavaType?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
    ): Node = when (serializer) {
        is BeanSerializerBase -> beanOf(type, serializer, property, holder, readProperty)
        is StdConvertingSerializer -> convertedOf(type, serializer)
        is JacksonSerializableSerializer -> selfWrittenOf(type)
        // An enumeration's constants, by its names or a scalar `@JsonValue`; any other `@JsonValue` is its own value.
        is JsonValueSerializer, is EnumSerializer -> enumValuesOf(type, serializer)?.let { Node.Enum(type, it) }
            ?: Node.Declared(type, "its @JsonValue")
        else -> rowedOf(type, serializer, property, readProperty, readMembers, checkMapKey)
    }

    /** A value its serializer's class alone classes, by the serializer's row. */
    private fun rowedOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
    ): Node {
        val name = serializer.javaClass.name
        return when (val shapeOf = WrittenShapes.SERIALIZERS[name]) {
            Shape.SCALAR -> Node.Scalar(type, name)
            Shape.CONTAINER -> containerOf(type, serializer, property, readProperty, readMembers, checkMapKey)
            Shape.REFERENCE -> referenceOf(type, serializer, property, readProperty, checkMapKey)
            Shape.VALUE -> Node.Declared(type, "its serializer $name")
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

    private fun containerOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        readMembers: List<AnnotatedMember>,
        checkMapKey: Boolean,
    ): Node {
        // None for a content type the writer finds a serializer of as it writes each element, with the property's.
        val content = (serializer as? StdContainerSerializer<*>)?.contentSerializer
        val static = isStaticContent(writing, property)
        fun contentOf(contentType: JavaType) = nodeOf(
            contentType,
            typeSerializerOf(contentType, property),
            property,
            content,
            type,
            static,
            readProperty = readProperty,
            checkMapKey = checkMapKey,
        )
        return when {
            // One element written alone is no array: no schema of one describes it.
            !type.isMapLikeType && lookups.unwrapsSingle(serializer, property) ->
                Node.Unknown(type, serializer.javaClass.name, "an array written unwrapped when it holds one element")
            type.isMapLikeType -> Node.Map(
                type,
                keyOf(type.keyType),
                contentOf(type.contentType),
                readableKey = !checkMapKey || lookups.hasKeyReader(type.keyType, readProperty, readMembers),
            )
            type.isArrayType || type.isCollectionLikeType -> Node.Array(type, contentOf(type.contentType))
            Iterable::class.java.isAssignableFrom(type.rawClass) -> {
                val elem = type.findTypeParameters(Iterable::class.java).firstOrNull()
                    ?: writing.constructType(Any::class.java)
                Node.Array(type, contentOf(elem))
            }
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

    private fun referenceOf(
        type: JavaType,
        serializer: ValueSerializer<*>,
        property: BeanProperty?,
        readProperty: BeanProperty?,
        checkMapKey: Boolean,
    ): Node {
        // Jackson's type factory gives `Optional`, `AtomicReference` and their subclasses their content type.
        val content = type.referencedType ?: return Node.Unknown(type, "", "a reference whose content type is not known")
        val referred = (serializer as? ReferenceTypeSerializer<*>)?.referredType ?: content
        val contentSerializer = referenceContentSerializer(writing, property)
        if (contentSerializer == null && isOrderDependentReferenceTyping(writing, content, referred, property)) {
            return Node.Unknown(
                type,
                serializer.javaClass.name,
                "a reference whose static typing depends on serialization order",
            )
        }
        val static = isStaticReference(writing, referred, property)
        return Node.Reference(
            type,
            nodeOf(
                content,
                typeSerializerOf(content, property),
                property,
                contentSerializer,
                type,
                static,
                readProperty = readProperty,
                checkMapKey = checkMapKey,
            ),
        )
    }

    /** The type id's serializer of a value of [type] that [property] holds: the property's own, else its type's. */
    private fun typeSerializerOf(type: JavaType, property: BeanProperty?): TypeSerializer? = attempt {
        property?.member?.let { writing.findPropertyTypeSerializer(type, it) } ?: writing.findTypeSerializer(type)
    }

    private fun unionOf(
        type: JavaType,
        typed: TypeSerializer,
        owner: BeanProperty?,
        serializer: ValueSerializer<*>?,
        static: Boolean,
        readProperty: BeanProperty?,
    ): Node {
        val own = serializer?.takeUnless { !static && isPlain(it, type) }
        val member = owner?.member
        val resolver = typed.typeIdResolver
        val typeInfo = attempt {
            val annotated = config.classIntrospectorInstance().introspectClassAnnotations(type)
            member?.let { introspector.findPolymorphicTypeInfo(config, it) }
                ?: introspector.findPolymorphicTypeInfo(config, annotated)
        }
        // An existing property's serializer names none: the property is the one `@JsonTypeInfo` names.
        val property = typed.propertyName ?: typeInfo?.propertyName
        val visible = typeInfo?.idVisible == true
        val kind = resolver?.mechanism ?: JsonTypeInfo.Id.DEDUCTION
        val branchSerializer = own ?: if (static) lookups.found(type, owner, content = true) else null
        val branches = branchesOf(
            type,
            hierarchies.leavesOf(type.rawClass, owner),
            typed,
            owner,
            branchSerializer,
            readProperty,
        )
        // A value no object holds the type id of: Jackson writes the id and the value in an array (`writeTypePrefix`).
        val inclusion = typed.typeInclusion.takeUnless {
            (it == JsonTypeInfo.As.PROPERTY || it == JsonTypeInfo.As.EXISTING_PROPERTY) &&
                own != null && branches.all { branch -> branch.node is Node.Scalar }
        } ?: JsonTypeInfo.As.WRAPPER_ARRAY
        val typeId = Node.TypeId(
            Node.TypeIdInclusion.valueOf(inclusion.name),
            property,
            Node.TypeIdKind.valueOf(kind.name),
            visible,
        )
        return Node.Union(type, typeId, branches, hierarchies.listedOf(type.rawClass, owner))
    }

    private fun branchesOf(
        type: JavaType,
        leaves: List<Class<*>>,
        typed: TypeSerializer?,
        property: BeanProperty?,
        own: ValueSerializer<*>? = null,
        readProperty: BeanProperty? = null,
    ) = leaves.map { leaf ->
        // With the type's arguments bound, as a value of `Result<Money>` is an `Ok<Money>`.
        val specialized = attempt { writing.typeFactory.constructSpecializedType(type, leaf) }
            ?: writing.constructType(leaf)
        val name = typed?.typeIdResolver?.let { attempt { it.idFromValueAndType(writing, null, leaf) } }
        if (leaf in unwrappedClasses) {
            return@map Node.Branch(name, Node.Unknown(specialized, "", "a value that unwraps a value of its own class"))
        }
        // The property's own serializer, else the runtime class's as the writer finds it for the property.
        val found = own ?: if (growing.isGrowing(leaf)) null else lookups.found(specialized, property)
        val unwrap = own == null && unwrapping !== NameTransformer.NOP
        val serializer = if (unwrap && found != null && found !is UnwrappingBeanSerializer) {
            attempt { found.unwrappingSerializer(unwrapping) } ?: found
        } else {
            found
        }
        val node = if (unwrappedClasses.isNotEmpty()) {
            unwrappedIn(
                unwrapping,
                leaf
            ) { nodeOf(specialized, null, property, serializer, readProperty = readProperty) }
        } else {
            nodeOf(specialized, null, property, serializer, readProperty = readProperty)
        }
        Node.Branch(name, node)
    }

    private fun readTargetOf(type: JavaType, property: BeanProperty?, holder: JavaType?): JavaType {
        val target = hierarchies.readClassesOf(type, property, holder).singleOrNull() ?: return type
        return attempt { writing.typeFactory.constructSpecializedType(type, target) } ?: writing.constructType(target)
    }

    private fun beanOf(
        type: JavaType,
        serializer: BeanSerializerBase,
        property: BeanProperty?,
        holder: JavaType?,
        readProperty: BeanProperty?,
    ): Node {
        val readType = readTargetOf(type, property, holder)
        val rawDeserializer = lookups.readerOf(readType, readProperty)
        val key = BeanRefKey(serializer, rawDeserializer, type, readType)
        refs[key]?.let { return Node.Bean(type, it) }
        val deserializer = rawDeserializer as? BeanDeserializerBase
        val readerKind = readerKindOf(rawDeserializer, deserializer)
        val ref = objects.size
        objects += null
        refs[key] = ref
        val holderReadIgnored = holderReadIgnoredOf(reading, readProperty)
        val holderWriteIgnored = holderWriteIgnoredOf(config, introspector, property)
        val holderIncluded = holderIncludedOf(reading, config, introspector, readProperty, property)
        val writes = writing.introspectBeanDescription(type).findProperties()
        val reads = attempt { reading.introspectBeanDescription(readType).findProperties() }.orEmpty()
        val shapes = objectShapesOf(serializer, writes + reads)
        val (unwrappedCreators, named) = settablesOf(deserializer, readType, holderReadIgnored, holderIncluded)
            .partition { it.name.startsWith(UNWRAPPED_CREATOR) }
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
                    properties += writtenOf(written, read, builder, deserializer == null, writes, reads)
                }
            }
        }
        // What the reader sets under a name no writer is paired with, though it may share a written one's member.
        val pairedNames = reads.filter { it.name in paired }.mapTo(HashSet()) { it.internalName }
        val pairedSetters = paired.mapNotNullTo(HashSet()) { (settable[it]?.member?.member as? Method) }
        settable.values.filter { it.name !in paired && !isKotlinSetterOf(it, pairedNames) }
            .forEach { properties += readOf(it, builder, writes, reads, isCreatorOfPairedSetter(it, pairedSetters)) }
        val open = if (anyGetter != null || appended.isNotEmpty()) Node.Open(anyGetter, appended) else null
        // A builder's reader handles the builder, whose any-setter reads the names.
        val anySetter = deserializer?.takeIf { it.hasAnySetter() }?.handledType()
        objects[ref] = Node.Object(
            type,
            properties,
            open,
            anySetter,
            readerKind,
            shapes,
            holderReadIgnored,
            holderWriteIgnored,
            holderIncluded,
        )
        return Node.Bean(type, ref)
    }

    private fun readerKindOf(raw: ValueDeserializer<*>?, bean: BeanDeserializerBase?): Node.ReaderKind = when {
        raw == null || raw is AbstractDeserializer -> Node.ReaderKind.UNREADABLE
        bean == null -> Node.ReaderKind.CUSTOM
        readsProperties(bean) -> Node.ReaderKind.PROPERTIES
        else -> Node.ReaderKind.DELEGATING
    }

    /** Whether [settable] reads its value through Jackson's placeholder [AbstractDeserializer] with no type id. */
    private fun hasAbstractDeserializer(settable: SettableBeanProperty?): Boolean =
        settable != null && !settable.hasValueTypeDeserializer() && settable.valueDeserializer is AbstractDeserializer

    /**
     * Whether [deserializer] reads an object property by property, as Jackson does with no delegating creator and a
     * creator of properties or none: a delegating creator, or one only of a scalar, reads the value whole.
     */
    private fun readsProperties(deserializer: BeanDeserializerBase): Boolean {
        val creators = deserializer.valueInstantiator ?: return false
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
     * unwrapped creator parameter is its unwrapped property's. For a Java record, Jackson's property-based creator
     * also drops creator parameters excluded by contextual `@JsonIgnoreProperties` / `@JsonIncludeProperties`.
     */
    private fun settablesOf(
        deserializer: BeanDeserializerBase?,
        readType: JavaType,
        holderReadIgnored: Set<String>,
        holderIncluded: Set<String>?,
    ): List<SettableBeanProperty> = deserializer?.let { bean ->
        val creators = bean.creatorProperties().asSequence().filterNot { prop ->
            readType.isRecordType && IgnorePropertiesUtil.shouldIgnore(prop.name, holderReadIgnored, holderIncluded)
        }
        (bean.properties().asSequence() + creators)
            .filterNot { it is ObjectIdValueProperty }.distinctBy { it.name }.toList()
    }.orEmpty()

    private fun writtenOf(
        written: BeanPropertyWriter,
        settable: SettableBeanProperty?,
        builder: Boolean,
        unreadableOwner: Boolean,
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
        val own = written.serializer ?: lookups.found(written.type, written)?.let { found ->
            if (names == null) found else attempt { found.unwrappingSerializer(names) }
        }
        val plain = lookups.plainOf(written.type)
        val inclusion = attempt { written.findPropertyInclusion(config, written.type.rawClass) }
        val suppressed = suppressedFrom(inclusion?.valueInclusion)
        val contentSuppressed = suppressedFrom(inclusion?.contentInclusion)
        // An unwrapped value's reader is no settable property: the owner's description says how it is read.
        val read = settable?.let { readKindOf(it, builder) }
            ?: if (unwrapping != null) reads.firstOrNull { it.internalName == internalName }?.let(::readKindOf) else null
        return Node.Property(
            name = written.name,
            internalName = internalName,
            declaring = member?.declaringClass,
            reading = settable?.member?.declaringClass,
            node = writtenPropertyNode(written, settable, unreadableOwner, reads, names, own),
            written = true,
            read = read,
            required = settable?.isRequired == true,
            suppressed = suppressed,
            unwrapped = unwrapping,
            // Its own where the value's type has none Jackson can build.
            ownSerializer = own?.takeIf { unwrapping == null && it.javaClass != plain?.javaClass }
                ?.javaClass?.name,
            sensitive = isSensitive(member, written.type),
            writeOnlyMark = writeOnlyMarked(internalName, writes, reads),
            shapes = writtenShapesOf(written, definition, internalName, suppressed, contentSuppressed, read),
            unreadableValue = hasAbstractDeserializer(settable),
            nullHandling = nullHandlingOf(settable),
            contentSuppressed = contentSuppressed,
            contentNullHandling = contentNullHandlingOf(settable),
        )
    }

    private fun writtenPropertyNode(
        written: BeanPropertyWriter,
        settable: SettableBeanProperty?,
        unreadableOwner: Boolean,
        reads: List<BeanPropertyDefinition>,
        names: NameTransformer?,
        own: ValueSerializer<*>?,
    ): Node {
        if (names != null && written.type.rawClass in unwrappedClasses) {
            // Jackson builds another unwrapping serializer at each level: a walk of it would never end.
            return Node.Unknown(written.type, "", "a value that unwraps a value of its own class")
        }
        // A serializer the writer resolved for a type not final is the declared type's (static typing).
        val readDef = reads.firstOrNull { it.name == (settable?.name ?: written.name) }
        val readMembers = readDef?.let(::membersOf).orEmpty()
        val checkMapKey = settable != null || (unreadableOwner && readDef?.let(::readKindOf) != null)
        return unwrappedIn(names, written.type.rawClass) {
            nodeOf(
                written.type,
                written.typeSerializer,
                written,
                own,
                static = written.serializer != null,
                readProperty = settable,
                readMembers = readMembers,
                checkMapKey = checkMapKey,
            )
        }
    }

    /** The shapes a property's writer shows in its state: rename, inclusion, view, managed reference, access. */
    private fun writtenShapesOf(
        written: BeanPropertyWriter,
        definition: BeanPropertyDefinition?,
        internalName: String,
        suppressed: Node.Suppressed,
        contentSuppressed: Node.Suppressed,
        read: Node.Read?,
    ) = buildSet {
        val member = written.member
        if (internalName != (definition?.name ?: written.name)) add(Shape.RENAME)
        if (suppressed != Node.Suppressed.NEVER || contentSuppressed != Node.Suppressed.NEVER) add(Shape.INCLUSION)
        if (!written.views.isNullOrEmpty()) add(Shape.VIEW)
        if (member != null && isManagedReference(member)) add(Shape.MANAGED_REFERENCE)
        if (read == null) add(Shape.ACCESS)
    }

    /** [written]'s definition: by its member, as a writer inside an unwrapped value is renamed, else by its name. */
    private fun definitionOf(written: BeanPropertyWriter, writes: List<BeanPropertyDefinition>) =
        written.member?.let { member -> writes.firstOrNull { member in membersOf(it) } }
            ?: writes.firstOrNull { it.name == written.name }

    /** [block]'s node with [names] active for unwrapped properties of [type]. */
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

    /** Maps a Jackson [JsonInclude.Include] (value or content) to [Node.Suppressed]. */
    private fun suppressedFrom(include: JsonInclude.Include?): Node.Suppressed = when (include) {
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
        setAgain: Boolean,
    ): Node.Property {
        val member = settable.member
        val internalName = reads.firstOrNull { it.name == settable.name }?.internalName ?: settable.name
        val shapes = buildSet {
            add(Shape.ACCESS)
            if (internalName != settable.name) add(Shape.RENAME)
            // By the member's mark, as for a written property: a back reference has no managed reference's name.
            if (member != null && isManagedReference(member)) add(Shape.MANAGED_REFERENCE)
        }
        return Node.Property(
            name = settable.name,
            internalName = internalName,
            declaring = member?.declaringClass,
            reading = member?.declaringClass,
            node = if (isReadWhole(reading, settable.member, settable.type)) {
                // The walk goes on to nothing such a reader reads ([GrowingTypes] holds none of it).
                Node.Declared(settable.type, "a deserializer of its property's own")
            } else {
                val readMembers = reads.firstOrNull { it.name == settable.name }?.let(::membersOf)
                    ?: listOfNotNull(settable.member)
                unwrappedIn(null, settable.type.rawClass) {
                    nodeOf(
                        settable.type,
                        typeSerializerOf(settable.type, settable),
                        settable,
                        null,
                        readProperty = settable,
                        readMembers = readMembers,
                    )
                }
            },
            written = false,
            read = readKindOf(settable, builder),
            required = settable.isRequired,
            suppressed = Node.Suppressed.NEVER,
            // Read in its owner's place where its reader unwraps it, though no writer writes it there.
            unwrapped = member?.getAnnotation(JsonUnwrapped::class.java)?.takeIf { it.enabled }
                ?.let { Node.Unwrapping(it.prefix, it.suffix) },
            ownSerializer = null,
            sensitive = isSensitive(member, settable.type),
            writeOnlyMark = writeOnlyMarked(internalName, writes, reads),
            shapes = shapes,
            setAgain = setAgain,
            unreadableValue = hasAbstractDeserializer(settable),
            nullHandling = nullHandlingOf(settable),
            contentNullHandling = contentNullHandlingOf(settable),
            backReference = member != null && isBackReference(member),
        )
    }

    /** How [settable]'s reader handles a JSON `null`: sets it, skips it (`Nulls.SKIP`), or replaces it (`Nulls.AS_EMPTY`). */
    private fun nullHandlingOf(settable: SettableBeanProperty?): Node.NullHandling {
        if (settable == null) return Node.NullHandling.SET
        val provider = attempt { settable.nullValueProvider }
        if (provider != null && NullsConstantProvider.isSkipper(provider)) return Node.NullHandling.SKIP
        if (provider is NullsAsEmptyProvider) return Node.NullHandling.AS_EMPTY
        return when (settable.metadata?.valueNulls) {
            Nulls.SKIP -> Node.NullHandling.SKIP
            Nulls.AS_EMPTY -> Node.NullHandling.AS_EMPTY
            else -> Node.NullHandling.SET
        }
    }

    /** How [settable]'s container reader handles a JSON `null` element or map value (`@JsonSetter(contentNulls = ...)`). */
    private fun contentNullHandlingOf(settable: SettableBeanProperty?): Node.NullHandling =
        when (settable?.metadata?.contentNulls) {
            Nulls.SKIP -> Node.NullHandling.SKIP
            Nulls.AS_EMPTY -> Node.NullHandling.AS_EMPTY
            else -> Node.NullHandling.SET
        }

    /** Whether a member Jackson holds for the property [internalName], to write it or to read it, says `WRITE_ONLY`. */
    private fun writeOnlyMarked(
        internalName: String,
        writes: List<BeanPropertyDefinition>,
        reads: List<BeanPropertyDefinition>,
    ): Boolean = (writes + reads).filter { it.internalName == internalName }.flatMap(::membersOf)
        .any { introspector.findPropertyAccess(config, it) == JsonProperty.Access.WRITE_ONLY }

    private fun isManagedReference(member: AnnotatedMember) = attempt {
        introspector.findReferenceType(config, member)
    } != null

    private fun isBackReference(member: AnnotatedMember) = attempt {
        introspector.findReferenceType(config, member)?.isBackReference
    } == true

    private companion object {
        const val JACKSON = "tools.jackson."

        /** The name Jackson gives a creator's parameter it unwraps (`@JsonUnwrapped`), its index after it. */
        const val UNWRAPPED_CREATOR = "@JsonUnwrapped"
    }
}

private const val BEAN_REF_HASH_MULTIPLIER = 31

/**
 * Lookup key for bean references: identity equality on [serializer] and contextual [deserializer], structural
 * equality on [type] and [readType], so one class held at two positions with different holder-level read ignorals
 * (such as `allowGetters = true`) gets two distinct objects even when Jackson reuses its serializer (#9195).
 */
private class BeanRefKey(
    val serializer: ValueSerializer<*>,
    val deserializer: ValueDeserializer<*>?,
    val type: JavaType,
    val readType: JavaType,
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

private fun holderReadIgnoredOf(
    reading: tools.jackson.databind.DeserializationContext,
    readProperty: BeanProperty?,
): Set<String> = readProperty?.member?.let { member ->
    attempt {
        reading.annotationIntrospector.findPropertyIgnoralByName(reading.config, member)
            .findIgnoredForDeserialization()
    }
}.orEmpty()

private fun holderWriteIgnoredOf(
    config: tools.jackson.databind.SerializationConfig,
    introspector: tools.jackson.databind.AnnotationIntrospector,
    property: BeanProperty?,
): Set<String> = property?.member?.let { member ->
    attempt { introspector.findPropertyIgnoralByName(config, member).findIgnoredForSerialization() }
}.orEmpty()

private fun holderIncludedOf(
    reading: tools.jackson.databind.DeserializationContext,
    config: tools.jackson.databind.SerializationConfig,
    introspector: tools.jackson.databind.AnnotationIntrospector,
    readProperty: BeanProperty?,
    property: BeanProperty?,
): Set<String>? {
    val readIncluded = readProperty?.member?.let { member ->
        attempt { reading.annotationIntrospector.findPropertyInclusionByName(reading.config, member).included }
    }
    val writeIncluded = property?.member?.let { member ->
        attempt { introspector.findPropertyInclusionByName(config, member).included }
    }
    return IgnorePropertiesUtil.combineNamesToInclude(readIncluded, writeIncluded)
}
